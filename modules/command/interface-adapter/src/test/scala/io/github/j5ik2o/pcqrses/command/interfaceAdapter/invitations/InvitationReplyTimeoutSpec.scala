package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationOutbound.{
  Delivery,
  SendNotification
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationRuntime.Command.*
import org.apache.pekko.actor.testkit.typed.scaladsl.{ManualTime, ScalaTestWithActorTestKit}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin
import org.scalatest.wordspec.AnyWordSpecLike
import wvlet.airframe.ulid.ULID

import java.time.{Clock, Instant, ZoneOffset}
import scala.concurrent.duration.*

class InvitationReplyTimeoutSpec
  extends ScalaTestWithActorTestKit(ManualTime.config.withFallback(PersistenceTestKitPlugin.config))
  with AnyWordSpecLike {
  private val manual = ManualTime()
  private val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)

  private def compensateAfterLateRejection(
    initialWait: FiniteDuration,
    recoveredWait: Option[FiniteDuration],
    replyDelay: FiniteDuration
  ): Unit = {
    val id = InvitationId(ULID.newULID.toString)
    val conversation = ConversationId(ULID.newULID.toString)
    val owner = MemberId(ULID.newULID.toString)
    val member = MemberId(ULID.newULID.toString)
    val notifications = createTestProbe[SendNotification]()
    def runtime(wait: FiniteDuration) = spawn(
      InvitationRuntime(
        Behaviors.receiveMessage[SendNotification] { message =>
          notifications.ref ! message
          Behaviors.same
        },
        clock,
        InvitationProcessManager.Settings(responseTimeout = wait)
      ))

    val first = runtime(initialWait)
    val created = createTestProbe[Boolean]()
    first ! ToConversation(CreateConversation(conversation, owner, created.ref))
    created.expectMessage(true)
    first ! ToInvitation(StartInvitation(id, InvitationTarget(conversation, member)))
    val firstNotification = notifications.receiveMessage()
    val status = createTestProbe[InvitationStatus]()

    val (active, notification) = recoveredWait match {
      case Some(wait) =>
        testKit.stop(first)
        val recovered = runtime(wait)
        recovered ! ToInvitation(GetInvitationStatus(id, status.ref))
        status.expectMessage(InvitationStatus.NotificationSending)
        val resent = notifications.receiveMessage()
        assert(resent.key == firstNotification.key)
        (recovered, resent)
      case None => (first, firstNotification)
    }

    manual.timePasses(replyDelay)
    if (replyDelay > initialWait)
      assert(notifications.receiveMessage().key == firstNotification.key)
    notification.replyTo ! Delivery.Rejected
    status.awaitAssert {
      active ! ToInvitation(GetInvitationStatus(id, status.ref))
      status.expectMessage(InvitationStatus.Compensated)
    }
    val members = createTestProbe[Option[Conversation]]()
    active ! ToConversation(GetConversation(conversation, members.ref))
    assert(members.receiveMessage().get.members == Map(owner -> None))
    testKit.stop(active)
  }

  "An invitation notification" should {
    "compensate when a rejection arrives at 45 seconds within the 60 second wait" in
      compensateAfterLateRejection(60.seconds, None, 45.seconds)

    "compensate within the persisted wait after recovery with a shorter setting" in
      compensateAfterLateRejection(60.seconds, Some(30.seconds), 45.seconds)

    "accept the first attempt's late rejection after a short wait triggers a retry" in
      compensateAfterLateRejection(15.seconds, None, 20.seconds)
  }
}
