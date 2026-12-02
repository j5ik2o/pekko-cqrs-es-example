package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import org.apache.pekko.actor.typed.{ActorRef, Behavior, Scheduler}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

object InvitationOutbound {
  // Keep the existing reply lifetime for short waits. Retries reuse the same key.
  private val MinimumAskTimeout = 30.seconds

  enum Delivery {
    case Delivered, Rejected, Unconfirmed
  }

  final case class SendNotification(
    target: InvitationTarget,
    key: InvitationKey,
    replyTo: ActorRef[Delivery])

  def apply(
    conversations: ActorRef[ConversationCommand],
    notifications: ActorRef[SendNotification]
  ): Behavior[InvitationProcessManager.Dispatch] = Behaviors.setup { context =>
    given Scheduler = context.system.scheduler
    given ExecutionContext = context.executionContext
    val log = context.log

    Behaviors.receiveMessage { dispatch =>
      given Timeout =
        Timeout(math.max(MinimumAskTimeout.toNanos, dispatch.responseWait.toNanos).nanos)
      val target = dispatch.target
      val key = dispatch.pending.key
      key.step match {
        case InvitationStep.AddMember =>
          conversations
            .ask[AddResult](AddMember(target.conversationId, key.invitation, target.memberId, _))
            .foreach {
              case AddResult.KeyConflict =>
                log.error("Conflicting invitation add key {}", key.value)
              case result => dispatch.replyTo ! AddReply(key, result)
            }
        case InvitationStep.SendNotification =>
          notifications.ask[Delivery](SendNotification(target, key, _)).foreach {
            case Delivery.Delivered => dispatch.replyTo ! NotificationReply(key, true)
            case Delivery.Rejected => dispatch.replyTo ! NotificationReply(key, false)
            case Delivery.Unconfirmed => ()
          }
        case InvitationStep.RemoveMember =>
          conversations
            .ask[RemoveResult](
              RemoveMember(target.conversationId, key.invitation, target.memberId, _))
            .foreach {
              case RemoveResult.KeyConflict =>
                log.error("Conflicting invitation remove key {}", key.value)
              case RemoveResult.Removed => dispatch.replyTo ! RemoveReply(key, true)
            }
      }
      Behaviors.same
    }
  }
}
