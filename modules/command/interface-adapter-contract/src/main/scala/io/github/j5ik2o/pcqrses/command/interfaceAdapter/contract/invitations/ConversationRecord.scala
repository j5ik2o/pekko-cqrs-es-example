package io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*

import java.time.Instant

enum ConversationRecord {
  case ConversationCreated_V1(owner: MemberId)
  case MemberAdded_V1(invitation: InvitationId, member: MemberId, occurredAt: Instant)
  case AddMemberRejectedRecorded_V1(
    invitation: InvitationId,
    member: MemberId,
    result: AddResult,
    occurredAt: Instant)
  case InvitationCancelled_V1(invitation: InvitationId, member: MemberId, removed: Boolean)
}

final case class ConversationState(
  conversation: Option[Conversation] = None,
  receipts: Map[InvitationId, (MemberId, AddResult)] = Map.empty,
  cancellations: Map[InvitationId, MemberId] = Map.empty
) {
  import ConversationRecord.*

  def applyRecord(record: ConversationRecord): ConversationState = record match {
    case ConversationCreated_V1(owner) =>
      copy(conversation = Some(Conversation(Map(owner -> None))))
    case MemberAdded_V1(invitation, member, _) =>
      val current =
        conversation.getOrElse(throw new IllegalStateException("MemberAdded before creation"))
      copy(
        conversation =
          Some(current.copy(members = current.members.updated(member, Some(invitation)))),
        receipts = receipts.updated(invitation, (member, AddResult.Added))
      )
    case AddMemberRejectedRecorded_V1(invitation, member, result, _) =>
      copy(receipts = receipts.updated(invitation, (member, result)))
    case InvitationCancelled_V1(invitation, member, removed) =>
      val next =
        if (removed) conversation.map(c => c.copy(members = c.members - member)) else conversation
      copy(conversation = next, cancellations = cancellations.updated(invitation, member))
  }

  def add(
    invitation: InvitationId,
    member: MemberId,
    now: Instant
  ): (AddResult, Option[ConversationRecord]) =
    receipts.get(invitation) match {
      case Some((original, result)) =>
        (if (original == member) result else AddResult.KeyConflict, None)
      case None if cancellations.get(invitation).exists(_ != member) =>
        (AddResult.KeyConflict, None)
      case None =>
        val result =
          if (cancellations.contains(invitation)) AddResult.Cancelled
          else conversation.fold(AddResult.ConversationNotCreated)(_.canAdd(member))
        val record =
          if (result == AddResult.Added) MemberAdded_V1(invitation, member, now)
          else AddMemberRejectedRecorded_V1(invitation, member, result, now)
        (result, Some(record))
    }

  def remove(
    invitation: InvitationId,
    member: MemberId): (RemoveResult, Option[ConversationRecord]) = {
    val conflicts = receipts.get(invitation).exists(_._1 != member) ||
      cancellations.get(invitation).exists(_ != member)
    if (conflicts) (RemoveResult.KeyConflict, None)
    else {
      val ownsMember = conversation.exists(_.members.get(member).flatten.contains(invitation))
      (
        RemoveResult.Removed,
        Option.unless(cancellations.contains(invitation))(
          InvitationCancelled_V1(invitation, member, ownsMember)))
    }
  }
}
