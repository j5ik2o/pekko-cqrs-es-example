package io.github.j5ik2o.pcqrses.commandApi

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationOutbound.{
  Delivery,
  SendNotification
}
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.scalatest.wordspec.AnyWordSpecLike
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import wvlet.airframe.ulid.ULID

import java.net.URI
import java.time.Clock
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class InvitationPublishedDynamoDBSpec
  extends ScalaTestWithActorTestKit(PersistenceFailureDynamoDBSpec.config)
  with AnyWordSpecLike {
  private val enabled = sys.env.get("INVITATION_PPD_IT").contains("true")
  private val clock = Clock.systemUTC()
  private val owner = MemberId(ULID.newULID.toString)
  private val journal = system.settings.config.getConfig("j5ik2o.dynamo-db-journal")
  private lazy val client = {
    val endpoint = URI.create(journal.getString("dynamo-db-client.endpoint"))
    require(
      endpoint.getHost == "127.0.0.1" && journal
        .getString("table-name")
        .startsWith("InvitationDemo"))
    DynamoDbClient
      .builder()
      .endpointOverride(endpoint)
      .region(Region.AP_NORTHEAST_1)
      .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create(sys.env("AWS_ACCESS_KEY_ID"), sys.env("AWS_SECRET_ACCESS_KEY"))))
      .build()
  }

  override def withFixture(test: NoArgTest): org.scalatest.Outcome = {
    assume(enabled, "Run scripts/test-invitation-e2e.sh to enable DynamoDB Local")
    super.withFixture(test)
  }

  override def afterAll(): Unit =
    try
      if (enabled) client.close()
    finally super.afterAll()

  private def sequence(id: String): (Vector[Long], Long) = {
    val key = Map("persistence-id" -> AttributeValue.fromS(id)).asJava
    val records = client
      .scan(builder =>
        builder
          .tableName(journal.getString("table-name"))
          .consistentRead(true)
          .filterExpression("#pid = :id")
          .expressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
          .expressionAttributeValues(Map(":id" -> AttributeValue.fromS(id)).asJava))
      .items()
      .asScala
      .toVector
      .map(_.get("sequence-nr").n().toLong)
      .sorted
    val head = client
      .getItem(builder =>
        builder.tableName(journal.getString("head.table-name")).consistentRead(true).key(key))
      .item()
      .get("sequence-nr")
      .n()
      .toLong
    (records, head)
  }

  private def create(ref: ActorRef[ConversationCommand], target: InvitationTarget): Unit = {
    val created = createTestProbe[Boolean]()
    ref ! CreateConversation(target.conversationId, owner, created.ref)
    created.expectMessage(true)
  }

  private def expectStatus(
    ref: ActorRef[InvitationCommand],
    id: InvitationId,
    expected: InvitationStatus): Unit = {
    val status = createTestProbe[InvitationStatus]()
    status.awaitAssert {
      ref ! GetInvitationStatus(id, status.ref)
      status.expectMessage(500.millis, expected)
    }
  }

  "The published journals and serializers" should {
    "recover a committed add after losing its reply and complete the invitation exactly once" in {
      val id = InvitationId(ULID.newULID.toString)
      val target =
        InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
      val firstReceiver = spawn(ConversationAggregate(target.conversationId, clock))
      create(firstReceiver, target)
      val held = createTestProbe[InvitationProcessManager.Dispatch]()
      val firstPm = spawn(InvitationProcessManager(id, held.ref, clock))
      firstPm ! StartInvitation(id, target)
      val dispatched = held.receiveMessage()
      val lost = createTestProbe[AddResult]()
      firstReceiver ! AddMember(
        target.conversationId,
        dispatched.pending.key.invitation,
        target.memberId,
        lost.ref)
      lost.expectMessage(AddResult.Added)
      // Reply reached the adapter boundary, then was lost before reaching the Process Manager.
      expectStatus(firstPm, id, InvitationStatus.MemberAdding)
      testKit.stop(firstReceiver)
      testKit.stop(firstPm)

      val notifications = createTestProbe[SendNotification]()
      val receiver = spawn(ConversationAggregate(target.conversationId, clock))
      val outbound = spawn(InvitationOutbound(receiver, notifications.ref))
      val pm = spawn(InvitationProcessManager(id, outbound, clock))
      val sent = notifications.receiveMessage()
      sent.replyTo ! Delivery.Delivered
      expectStatus(pm, id, InvitationStatus.Completed)
      pm ! StartInvitation(id, target)
      expectStatus(pm, id, InvitationStatus.Completed)
      notifications.expectNoMessage(150.millis)
      val view = createTestProbe[Option[Conversation]]()
      receiver ! GetConversation(target.conversationId, view.ref)
      assert(view.receiveMessage().get.members == Map(owner -> None, target.memberId -> Some(id)))
      assert(
        sequence(ConversationAggregate.persistenceId(target.conversationId).asString) == (
          Vector(1L, 2L),
          2L))
      assert(
        sequence(InvitationProcessManager.persistenceId(id).asString) == (Vector(1L, 2L, 3L), 3L))
      testKit.stop(pm)
      val finished = spawn(InvitationProcessManager(id, outbound, clock))
      expectStatus(finished, id, InvitationStatus.Completed)
      notifications.expectNoMessage(150.millis)
      testKit.stop(finished)
      testKit.stop(outbound)
      testKit.stop(receiver)
    }

    "replay a stored rejection after the conversation changes" in {
      val id = InvitationId(ULID.newULID.toString)
      val target =
        InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
      val before = spawn(ConversationAggregate(target.conversationId, clock))
      val lost = createTestProbe[AddResult]()
      before ! AddMember(target.conversationId, id, target.memberId, lost.ref)
      lost.expectMessage(AddResult.ConversationNotCreated)
      testKit.stop(before)
      val restored = spawn(ConversationAggregate(target.conversationId, clock))
      create(restored, target)
      restored ! AddMember(target.conversationId, id, target.memberId, lost.ref)
      lost.expectMessage(AddResult.ConversationNotCreated)
      assert(
        sequence(ConversationAggregate.persistenceId(target.conversationId).asString) == (
          Vector(1L, 2L),
          2L))
      testKit.stop(restored)
    }

    "allow the same notification to reach its receiver twice and keep the member when replies are missing" in {
      val id = InvitationId(ULID.newULID.toString)
      val target =
        InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
      val receiver = spawn(ConversationAggregate(target.conversationId, clock))
      create(receiver, target)
      val notifications = createTestProbe[SendNotification]()
      val outbound = spawn(InvitationOutbound(receiver, notifications.ref))
      val pm = spawn(
        InvitationProcessManager(
          id,
          outbound,
          clock,
          InvitationProcessManager.Settings(maxAttempts = 2)))
      pm ! StartInvitation(id, target)
      val first = notifications.receiveMessage()
      first.replyTo ! Delivery.Unconfirmed
      pm ! Timeout(first.key, 1)
      val second = notifications.receiveMessage()
      assert(first.target == second.target && first.key == second.key)
      second.replyTo ! Delivery.Unconfirmed
      pm ! Timeout(second.key, 2)
      expectStatus(pm, id, InvitationStatus.NotificationUnconfirmed)
      val view = createTestProbe[Option[Conversation]]()
      receiver ! GetConversation(target.conversationId, view.ref)
      assert(view.receiveMessage().get.members.contains(target.memberId))
      assert(
        sequence(ConversationAggregate.persistenceId(target.conversationId).asString) == (
          Vector(1L, 2L),
          2L))
      assert(
        sequence(InvitationProcessManager.persistenceId(id).asString) == (
          Vector(1L, 2L, 3L, 4L),
          4L))
      testKit.stop(pm)
      testKit.stop(outbound)
      testKit.stop(receiver)
    }

    "persist compensation without deleting the existing owner or changing the first add result" in {
      val id = InvitationId(ULID.newULID.toString)
      val target =
        InvitationTarget(ConversationId(ULID.newULID.toString), MemberId(ULID.newULID.toString))
      val receiver = spawn(ConversationAggregate(target.conversationId, clock))
      create(receiver, target)
      val notifications = createTestProbe[SendNotification]()
      val outbound = spawn(InvitationOutbound(receiver, notifications.ref))
      val pm = spawn(InvitationProcessManager(id, outbound, clock))
      pm ! StartInvitation(id, target)
      notifications.receiveMessage().replyTo ! Delivery.Rejected
      expectStatus(pm, id, InvitationStatus.Compensated)
      testKit.stop(pm)
      testKit.stop(outbound)
      testKit.stop(receiver)

      val recovered = spawn(ConversationAggregate(target.conversationId, clock))
      val reply = createTestProbe[AddResult]()
      recovered ! AddMember(target.conversationId, id, target.memberId, reply.ref)
      reply.expectMessage(AddResult.Added)
      val view = createTestProbe[Option[Conversation]]()
      recovered ! GetConversation(target.conversationId, view.ref)
      assert(view.receiveMessage().get.members == Map(owner -> None))
      assert(
        sequence(ConversationAggregate.persistenceId(target.conversationId).asString) == (
          Vector(1L, 2L, 3L),
          3L))
      assert(
        sequence(InvitationProcessManager.persistenceId(id).asString) == (
          Vector(1L, 2L, 3L, 4L),
          4L))
      testKit.stop(recovered)
    }
  }
}
