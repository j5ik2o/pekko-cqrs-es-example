package io.github.j5ik2o.pcqrses.command.domain.conversations

import io.github.j5ik2o.pcqrses.command.domain.support.EntityId

private object Identifier {
  def checked(value: String): String = {
    require(value.matches("[0-7][0-9A-HJKMNP-TV-Z]{25}"), "Expected a canonical ULID")
    value
  }
}

final case class ConversationId(value: String) extends EntityId {
  val asString: String = Identifier.checked(value)
  val entityTypeName = "Conversation"
}

final case class InvitationId(value: String) extends EntityId {
  val asString: String = Identifier.checked(value)
  val entityTypeName = "InvitationProcessManager"
}

final case class MemberId(value: String) {
  Identifier.checked(value)
}

final case class InvitationTarget(conversationId: ConversationId, memberId: MemberId)

enum AddResult {
  case Added, ConversationNotCreated, MemberLimitExceeded, AlreadyMember, Cancelled, KeyConflict
}

enum RemoveResult {
  case Removed, KeyConflict
}

final case class Conversation(members: Map[MemberId, Option[InvitationId]]) {
  def canAdd(member: MemberId): AddResult =
    if (members.size >= Conversation.MaxMembers) AddResult.MemberLimitExceeded
    else if (members.contains(member)) AddResult.AlreadyMember
    else AddResult.Added
}

object Conversation {
  val MaxMembers = 100
}
