package io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import org.apache.pekko.actor.typed.ActorRef

enum ConversationCommand(val id: ConversationId) {
  case CreateConversation(
    conversationId: ConversationId,
    owner: MemberId,
    replyTo: ActorRef[Boolean]) extends ConversationCommand(conversationId)
  case GetConversation(conversationId: ConversationId, replyTo: ActorRef[Option[Conversation]])
    extends ConversationCommand(conversationId)
  case AddMember(
    conversationId: ConversationId,
    invitation: InvitationId,
    member: MemberId,
    replyTo: ActorRef[AddResult]) extends ConversationCommand(conversationId)
  case RemoveMember(
    conversationId: ConversationId,
    invitation: InvitationId,
    member: MemberId,
    replyTo: ActorRef[RemoveResult]) extends ConversationCommand(conversationId)
}
