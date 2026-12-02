package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.{ConversationId, InvitationId}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.{
  ConversationCommand,
  InvitationCommand
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.registry.GenericLocalAggregateRegistry
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import java.time.Clock

object InvitationRuntime {
  enum Command {
    case ToConversation(command: ConversationCommand)
    case ToInvitation(command: InvitationCommand)
  }

  def apply(
    notification: Behavior[InvitationOutbound.SendNotification],
    clock: Clock = Clock.systemUTC(),
    settings: InvitationProcessManager.Settings = InvitationProcessManager.Settings()
  ): Behavior[Command] = Behaviors.setup { context =>
    val conversations = context.spawn(
      GenericLocalAggregateRegistry.create[ConversationId, ConversationCommand]("conversations")(
        _.asString)(ConversationAggregate(_, clock)),
      "conversations"
    )
    val outbound = context.spawn(
      InvitationOutbound(conversations, context.spawn(notification, "notifications")),
      "outbound")
    val invitations = context.spawn(
      GenericLocalAggregateRegistry.create[InvitationId, InvitationCommand]("invitations")(
        _.asString)(InvitationProcessManager(_, outbound, clock, settings)),
      "invitations"
    )
    Behaviors.receiveMessage {
      case Command.ToConversation(command) =>
        conversations ! command
        Behaviors.same
      case Command.ToInvitation(command) =>
        invitations ! command
        Behaviors.same
    }
  }
}
