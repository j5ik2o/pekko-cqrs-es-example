package io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence

import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationRecord.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ProcessEvent.*
import org.apache.pekko.serialization.SerializerWithStringManifest

import java.time.Instant

final class InvitationEventSerializer extends SerializerWithStringManifest {
  override def identifier: Int = 10002

  override def manifest(event: AnyRef): String = event match {
    case _: ConversationCreated_V1 => "Conversation.Created.V1"
    case _: MemberAdded_V1 => "Conversation.MemberAdded.V1"
    case _: AddMemberRejectedRecorded_V1 => "Conversation.AddMemberRejectedRecorded.V1"
    case _: InvitationCancelled_V1 => "Conversation.InvitationCancelled.V1"
    case _: MemberAddingStarted => "Invitation.MemberAddingStarted.V1"
    case _: NotificationSendingStarted => "Invitation.NotificationSendingStarted.V1"
    case _: CompensationStarted => "Invitation.CompensationStarted.V1"
    case _: AddMemberRetried => "Invitation.AddMemberRetried.V1"
    case _: SendNotificationRetried => "Invitation.SendNotificationRetried.V1"
    case _: RemoveMemberRetried => "Invitation.RemoveMemberRetried.V1"
    case InvitationCompleted => "Invitation.Completed.V1"
    case InvitationNotificationUnconfirmed => "Invitation.NotificationUnconfirmed.V1"
    case InvitationRejected => "Invitation.Rejected.V1"
    case InvitationCompensated => "Invitation.Compensated.V1"
    case CompensationExhausted => "Invitation.CompensationExhausted.V1"
    case _ =>
      throw new IllegalArgumentException(s"Unsupported invitation event: ${event.getClass.getName}")
  }

  private def timestamp(value: Instant): Option[Timestamp] = Some(
    Timestamp(value.getEpochSecond, value.getNano))

  private def instant(value: Option[Timestamp]): Instant = {
    val t = value.getOrElse(throw new IllegalArgumentException("Missing timestamp"))
    require(t.nanos >= 0 && t.nanos < 1000000000, "Invalid timestamp nanoseconds")
    Instant.ofEpochSecond(t.seconds, t.nanos.toLong)
  }

  private def rejectionCode(result: AddResult): String = result match {
    case AddResult.ConversationNotCreated => "conversation-not-created"
    case AddResult.MemberLimitExceeded => "member-limit-exceeded"
    case AddResult.AlreadyMember => "already-member"
    case AddResult.Cancelled => "cancelled"
    case _ => throw new IllegalArgumentException(s"Cannot persist rejection $result")
  }

  private def rejection(code: String): AddResult = code match {
    case "conversation-not-created" => AddResult.ConversationNotCreated
    case "member-limit-exceeded" => AddResult.MemberLimitExceeded
    case "already-member" => AddResult.AlreadyMember
    case "cancelled" => AddResult.Cancelled
    case _ => throw new IllegalArgumentException(s"Unknown invitation rejection $code")
  }

  private def pendingBytes(p: PendingStep): InvitationProcessEventV1 =
    InvitationProcessEventV1(
      invitationId = p.key.invitation.value,
      deadline = timestamp(p.deadline),
      attempt = p.attempt)

  override def toBinary(event: AnyRef): Array[Byte] = event match {
    case ConversationCreated_V1(owner) => ConversationRecordV1(memberId = owner.value).toByteArray
    case MemberAdded_V1(id, member, at) =>
      ConversationRecordV1(
        invitationId = id.value,
        memberId = member.value,
        occurredAt = timestamp(at)).toByteArray
    case AddMemberRejectedRecorded_V1(id, member, result, at) =>
      ConversationRecordV1(id.value, member.value, rejectionCode(result), timestamp(at)).toByteArray
    case InvitationCancelled_V1(id, member, removed) =>
      ConversationRecordV1(
        invitationId = id.value,
        memberId = member.value,
        removed = removed).toByteArray
    case MemberAddingStarted(target, p) =>
      pendingBytes(p)
        .copy(conversationId = target.conversationId.value, memberId = target.memberId.value)
        .toByteArray
    case NotificationSendingStarted(p) => pendingBytes(p).toByteArray
    case CompensationStarted(p) => pendingBytes(p).toByteArray
    case AddMemberRetried(p) => pendingBytes(p).toByteArray
    case SendNotificationRetried(p) => pendingBytes(p).toByteArray
    case RemoveMemberRetried(p) => pendingBytes(p).toByteArray
    case InvitationCompleted | InvitationNotificationUnconfirmed | InvitationRejected |
        InvitationCompensated | CompensationExhausted =>
      Array.emptyByteArray
    case _ =>
      throw new IllegalArgumentException(s"Unsupported invitation event: ${event.getClass.getName}")
  }

  override def fromBinary(bytes: Array[Byte], name: String): AnyRef = {
    lazy val record = ConversationRecordV1.parseFrom(bytes)
    lazy val process = InvitationProcessEventV1.parseFrom(bytes)
    def member = MemberId(record.memberId)
    def invitation = InvitationId(record.invitationId)
    def pending(step: InvitationStep) =
      PendingStep(
        InvitationKey(InvitationId(process.invitationId), step),
        instant(process.deadline),
        process.attempt)
    def terminal(event: ProcessEvent): ProcessEvent = {
      require(bytes.isEmpty, s"Unexpected payload for $name")
      event
    }
    name match {
      case "Conversation.Created.V1" => ConversationCreated_V1(member)
      case "Conversation.MemberAdded.V1" =>
        MemberAdded_V1(invitation, member, instant(record.occurredAt))
      case "Conversation.AddMemberRejectedRecorded.V1" =>
        AddMemberRejectedRecorded_V1(
          invitation,
          member,
          rejection(record.rejection),
          instant(record.occurredAt))
      case "Conversation.InvitationCancelled.V1" =>
        InvitationCancelled_V1(invitation, member, record.removed)
      case "Invitation.MemberAddingStarted.V1" =>
        MemberAddingStarted(
          InvitationTarget(ConversationId(process.conversationId), MemberId(process.memberId)),
          pending(InvitationStep.AddMember))
      case "Invitation.NotificationSendingStarted.V1" =>
        NotificationSendingStarted(pending(InvitationStep.SendNotification))
      case "Invitation.CompensationStarted.V1" =>
        CompensationStarted(pending(InvitationStep.RemoveMember))
      case "Invitation.AddMemberRetried.V1" => AddMemberRetried(pending(InvitationStep.AddMember))
      case "Invitation.SendNotificationRetried.V1" =>
        SendNotificationRetried(pending(InvitationStep.SendNotification))
      case "Invitation.RemoveMemberRetried.V1" =>
        RemoveMemberRetried(pending(InvitationStep.RemoveMember))
      case "Invitation.Completed.V1" => terminal(InvitationCompleted)
      case "Invitation.NotificationUnconfirmed.V1" => terminal(InvitationNotificationUnconfirmed)
      case "Invitation.Rejected.V1" => terminal(InvitationRejected)
      case "Invitation.Compensated.V1" => terminal(InvitationCompensated)
      case "Invitation.CompensationExhausted.V1" => terminal(CompensationExhausted)
      case _ => throw new IllegalArgumentException(s"Unknown invitation manifest $name")
    }
  }
}
