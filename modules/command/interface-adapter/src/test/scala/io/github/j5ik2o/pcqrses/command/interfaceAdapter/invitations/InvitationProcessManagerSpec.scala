package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationStatus.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ProcessEvent.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.InvitationEventSerializer
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin
import org.apache.pekko.persistence.testkit.scaladsl.PersistenceTestKit
import org.scalatest.wordspec.AnyWordSpecLike
import wvlet.airframe.ulid.ULID

import java.time.{Clock, Instant, ZoneOffset}
import scala.concurrent.duration.*

class InvitationProcessManagerSpec
  extends ScalaTestWithActorTestKit(PersistenceTestKitPlugin.config)
  with AnyWordSpecLike {
  private val journal = PersistenceTestKit(system)
  private val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)
  private val target =
    InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
  private val owner = MemberId(ULID.newULID.toString)

  private def status(
    pm: ActorRef[InvitationCommand],
    id: InvitationId,
    expected: InvitationStatus): Unit = {
    val query = createTestProbe[InvitationStatus]()
    pm ! GetInvitationStatus(id, query.ref)
    query.expectMessage(expected)
  }

  "The invitation receiver" should {
    "serialize concurrent requests and preserve the first result after actor reuse" in {
      val target =
        InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
      val id = InvitationId(ULID.newULID.toString)
      val pid = ConversationAggregate.persistenceId(target.conversationId).asString
      val actor = spawn(ConversationAggregate(target.conversationId, clock))
      val created = createTestProbe[Boolean]()
      actor ! CreateConversation(target.conversationId, owner, created.ref)
      created.expectMessage(true)
      val replies = Vector.fill(6)(createTestProbe[AddResult]())
      val conflict = createTestProbe[AddResult]()
      replies.foreach(p => actor ! AddMember(target.conversationId, id, target.memberId, p.ref))
      actor ! AddMember(target.conversationId, id, owner, conflict.ref)
      replies.foreach(_.expectMessage(AddResult.Added))
      conflict.expectMessage(AddResult.KeyConflict)
      assert(
        journal
          .persistedInStorage(pid)
          .count(_.isInstanceOf[ConversationRecord.MemberAdded_V1]) == 1)
      testKit.stop(actor)
      val recovered = spawn(ConversationAggregate(target.conversationId, clock))
      recovered ! AddMember(target.conversationId, id, target.memberId, replies.head.ref)
      replies.head.expectMessage(AddResult.Added)
      assert(journal.persistedInStorage(pid).size == 2)
      testKit.stop(recovered)
    }

    "scope the same invitation key to each conversation and keep separate outcomes for different keys" in {
      val id = InvitationId(ULID.newULID.toString)
      val otherId = InvitationId(ULID.newULID.toString)
      val otherConversation = ConversationId(ULID.newULID.toString)
      val left = spawn(ConversationAggregate(target.conversationId, clock))
      val right = spawn(ConversationAggregate(otherConversation, clock))
      val created = createTestProbe[Boolean]()
      val reply = createTestProbe[AddResult]()
      val removed = createTestProbe[RemoveResult]()

      left ! CreateConversation(target.conversationId, owner, created.ref)
      right ! CreateConversation(otherConversation, target.memberId, created.ref)
      created.expectMessage(true)
      created.expectMessage(true)
      left ! AddMember(target.conversationId, id, target.memberId, reply.ref)
      reply.expectMessage(AddResult.Added)
      right ! AddMember(otherConversation, id, target.memberId, reply.ref)
      reply.expectMessage(AddResult.AlreadyMember)
      left ! AddMember(target.conversationId, otherId, target.memberId, reply.ref)
      reply.expectMessage(AddResult.AlreadyMember)
      left ! RemoveMember(target.conversationId, id, target.memberId, removed.ref)
      removed.expectMessage(RemoveResult.Removed)
      left ! AddMember(target.conversationId, otherId, target.memberId, reply.ref)
      reply.expectMessage(AddResult.AlreadyMember)
      testKit.stop(left)
      testKit.stop(right)
    }

    "publish neither a member nor an outcome when the journal rejects the first write" in {
      val cid = ConversationId(ULID.newULID.toString)
      val id = InvitationId(ULID.newULID.toString)
      val actor = spawn(ConversationAggregate(cid, clock))
      val created = createTestProbe[Boolean]()
      val result = createTestProbe[AddResult]()
      val read = createTestProbe[Option[Conversation]]()
      val pid = ConversationAggregate.persistenceId(cid).asString
      actor ! CreateConversation(cid, owner, created.ref)
      created.expectMessage(true)
      journal.failNextPersisted(pid)
      actor ! AddMember(cid, id, target.memberId, result.ref)
      result.expectNoMessage(500.millis)
      actor ! GetConversation(cid, read.ref)
      assert(!read.receiveMessage(5.seconds).get.members.contains(target.memberId))
      assert(
        journal.persistedInStorage(pid) == Seq(ConversationRecord.ConversationCreated_V1(owner)))
      actor ! AddMember(cid, id, target.memberId, result.ref)
      result.expectMessage(AddResult.Added)
      assert(journal.persistedInStorage(pid).size == 2)
      testKit.stop(actor)
    }
  }

  "The process manager" should {
    "recover all three waiting states and ignore duplicate, stale and wrong-key messages" in {
      val currentId = InvitationId(ULID.newULID.toString)
      val outbound = createTestProbe[InvitationProcessManager.Dispatch]()
      val pid = InvitationProcessManager.persistenceId(currentId).asString
      def spawnPm() = spawn(InvitationProcessManager(currentId, outbound.ref, clock))
      var pm = spawnPm()
      val start = StartInvitation(currentId, target)
      pm ! start
      val add = outbound.receiveMessage().pending
      pm ! start
      pm ! AddReply(InvitationKey(currentId, InvitationStep.RemoveMember), AddResult.Added)
      pm ! Timeout(add.key, 2)
      status(pm, currentId, MemberAdding)
      outbound.expectNoMessage(100.millis)
      assert(journal.persistedInStorage(pid) == Seq(MemberAddingStarted(target, add)))

      testKit.stop(pm)
      pm = spawnPm()
      assert(outbound.receiveMessage().pending == add)
      pm ! AddReply(add.key, AddResult.Added)
      val notify = outbound.receiveMessage().pending
      testKit.stop(pm)
      pm = spawnPm()
      assert(outbound.receiveMessage().pending == notify)
      pm ! ResumePending(add.key)
      pm ! NotificationReply(notify.key, delivered = false)
      val remove = outbound.receiveMessage().pending
      assert(remove.key.step == InvitationStep.RemoveMember)

      testKit.stop(pm)
      pm = spawnPm()
      assert(outbound.receiveMessage().pending == remove)
      pm ! NotificationReply(notify.key, delivered = true)
      pm ! RemoveReply(remove.key, succeeded = true)
      status(pm, currentId, Compensated)
      pm ! start
      pm ! Timeout(remove.key, 1)
      status(pm, currentId, Compensated)
      outbound.expectNoMessage(100.millis)
      assert(
        journal.persistedInStorage(pid) == Seq(
          MemberAddingStarted(target, add),
          NotificationSendingStarted(notify),
          CompensationStarted(remove),
          InvitationCompensated))
      testKit.stop(pm)
    }

    "retry notifications with the original key then finish unconfirmed without compensation" in {
      val currentId = InvitationId(ULID.newULID.toString)
      val outbound = createTestProbe[InvitationProcessManager.Dispatch]()
      val pm = spawn(InvitationProcessManager(currentId, outbound.ref, clock))
      pm ! StartInvitation(currentId, target)
      pm ! AddReply(outbound.receiveMessage().pending.key, AddResult.Added)
      val first = outbound.receiveMessage().pending
      pm ! Timeout(first.key, 1)
      val second = outbound.receiveMessage().pending
      assert(second == first.copy(attempt = 2))
      pm ! Timeout(first.key, 1)
      pm ! Timeout(first.key, 2)
      val third = outbound.receiveMessage().pending
      assert(third == first.copy(attempt = 3))
      pm ! Timeout(first.key, 3)
      status(pm, currentId, NotificationUnconfirmed)
      pm ! NotificationReply(first.key, delivered = true)
      pm ! StartInvitation(currentId, target)
      status(pm, currentId, NotificationUnconfirmed)
      outbound.expectNoMessage(100.millis)
      val pid = InvitationProcessManager.persistenceId(currentId).asString
      assert(
        journal.persistedInStorage(pid).takeRight(3) == Seq(
          SendNotificationRetried(second),
          SendNotificationRetried(third),
          InvitationNotificationUnconfirmed))
      testKit.stop(pm)
    }

    "distinguish rejection from an unknown add outcome and an exhausted compensation" in {
      val outbound = createTestProbe[InvitationProcessManager.Dispatch]()
      val deniedId = InvitationId(ULID.newULID.toString)
      val denied = spawn(InvitationProcessManager(deniedId, outbound.ref, clock))
      denied ! StartInvitation(deniedId, target)
      val first = outbound.receiveMessage().pending
      denied ! AddReply(first.key, AddResult.AlreadyMember)
      status(denied, deniedId, Rejected)
      outbound.expectNoMessage(100.millis)
      assert(
        journal
          .persistedInStorage(InvitationProcessManager.persistenceId(deniedId).asString)
          .last == InvitationRejected)
      testKit.stop(denied)

      val currentId = InvitationId(ULID.newULID.toString)
      val unknown = spawn(
        InvitationProcessManager(
          currentId,
          outbound.ref,
          clock,
          InvitationProcessManager.Settings(maxAttempts = 2)))
      unknown ! StartInvitation(currentId, target)
      val add = outbound.receiveMessage().pending
      unknown ! Timeout(add.key, 1)
      assert(outbound.receiveMessage().pending == add.copy(attempt = 2))
      unknown ! Timeout(add.key, 2)
      val remove = outbound.receiveMessage().pending
      unknown ! Timeout(remove.key, 1)
      assert(outbound.receiveMessage().pending == remove.copy(attempt = 2))
      unknown ! Timeout(remove.key, 2)
      status(unknown, currentId, Failed)
      outbound.expectNoMessage(100.millis)
      testKit.stop(unknown)
    }

    "finish failed when the compensation receiver explicitly refuses the remove" in {
      val id = InvitationId(ULID.newULID.toString)
      val outbound = createTestProbe[InvitationProcessManager.Dispatch]()
      val pm = spawn(InvitationProcessManager(id, outbound.ref, clock))
      pm ! StartInvitation(id, target)
      pm ! AddReply(outbound.receiveMessage().pending.key, AddResult.Added)
      pm ! NotificationReply(outbound.receiveMessage().pending.key, delivered = false)
      pm ! RemoveReply(outbound.receiveMessage().pending.key, succeeded = false)
      status(pm, id, Failed)
      assert(
        journal
          .persistedInStorage(InvitationProcessManager.persistenceId(id).asString)
          .last == CompensationExhausted)
      testKit.stop(pm)
    }
  }

  "The invitation serializer" should {
    "round trip every V1 journal record and preserve nanosecond deadlines" in {
      val serializer = new InvitationEventSerializer()
      val id = InvitationId(ULID.newULID.toString)
      val at = Instant.parse("2026-12-02T00:00:30.123456789Z")
      def pending(step: InvitationStep, attempt: Int = 1) =
        PendingStep(InvitationKey(id, step), at, attempt)
      val records: List[AnyRef] = List(
        ConversationRecord.ConversationCreated_V1(owner),
        ConversationRecord.MemberAdded_V1(id, target.memberId, at),
        ConversationRecord.AddMemberRejectedRecorded_V1(
          id,
          target.memberId,
          AddResult.MemberLimitExceeded,
          at),
        ConversationRecord.InvitationCancelled_V1(id, target.memberId, removed = true),
        MemberAddingStarted(target, pending(InvitationStep.AddMember)),
        NotificationSendingStarted(pending(InvitationStep.SendNotification)),
        CompensationStarted(pending(InvitationStep.RemoveMember)),
        AddMemberRetried(pending(InvitationStep.AddMember, 2)),
        SendNotificationRetried(pending(InvitationStep.SendNotification, 2)),
        RemoveMemberRetried(pending(InvitationStep.RemoveMember, 2)),
        InvitationCompleted,
        InvitationNotificationUnconfirmed,
        InvitationRejected,
        InvitationCompensated,
        CompensationExhausted
      )
      assert(records.map(serializer.manifest).distinct.size == records.size)
      records.foreach(record =>
        assert(
          serializer
            .fromBinary(serializer.toBinary(record), serializer.manifest(record)) == record))
    }
  }
}
