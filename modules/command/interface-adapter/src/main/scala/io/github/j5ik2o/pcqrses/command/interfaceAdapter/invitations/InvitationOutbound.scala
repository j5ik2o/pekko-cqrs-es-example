package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import org.apache.pekko.actor.typed.{ActorRef, Behavior, Scheduler}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import java.io.PrintStream
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

object InvitationOutbound {
  enum Delivery {
    case Delivered, Rejected, Unconfirmed
  }

  final case class SendNotification(
    target: InvitationTarget,
    key: InvitationKey,
    replyTo: ActorRef[Delivery])

  def console(output: PrintStream): Behavior[SendNotification] = Behaviors.receiveMessage {
    message =>
      val target = message.target
      output.println(
        s"invitation-notification ${message.key.value} ${target.conversationId.value} ${target.memberId.value}")
      message.replyTo ! (if (output.checkError()) Delivery.Unconfirmed else Delivery.Delivered)
      Behaviors.same
  }

  def apply(
    conversations: ActorRef[ConversationCommand],
    notifications: ActorRef[SendNotification]
  ): Behavior[InvitationProcessManager.Dispatch] = Behaviors.setup { context =>
    given Scheduler = context.system.scheduler
    given ExecutionContext = context.executionContext
    given Timeout = Timeout(30.seconds)
    val log = context.log

    Behaviors.receiveMessage { dispatch =>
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
