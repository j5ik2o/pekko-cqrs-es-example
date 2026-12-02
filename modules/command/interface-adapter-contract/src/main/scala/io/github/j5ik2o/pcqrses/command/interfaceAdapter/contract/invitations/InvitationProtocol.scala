package io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations

import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import org.apache.pekko.actor.typed.ActorRef

import java.time.Instant

enum InvitationStep {
  case AddMember, SendNotification, RemoveMember
}

final case class InvitationKey(invitation: InvitationId, step: InvitationStep) {
  def value: String = {
    val suffix = step match {
      case InvitationStep.AddMember => "add-member"
      case InvitationStep.SendNotification => "send-notification"
      case InvitationStep.RemoveMember => "remove-member"
    }
    s"${invitation.value}:$suffix"
  }
}

final case class PendingStep(key: InvitationKey, deadline: Instant, attempt: Int) {
  require(attempt > 0, "Expected a positive attempt")
}

enum InvitationStatus {
  case Idle, MemberAdding, NotificationSending, Compensating, Completed, NotificationUnconfirmed,
    Rejected, Compensated, Failed

  def finished: Boolean = this match {
    case Idle | MemberAdding | NotificationSending | Compensating => false
    case _ => true
  }
}

enum InvitationCommand(val id: InvitationId) {
  case StartInvitation(invitation: InvitationId, target: InvitationTarget)
    extends InvitationCommand(invitation)
  case GetInvitationStatus(invitation: InvitationId, replyTo: ActorRef[InvitationStatus])
    extends InvitationCommand(invitation)
  case AddReply(key: InvitationKey, result: AddResult) extends InvitationCommand(key.invitation)
  case NotificationReply(key: InvitationKey, delivered: Boolean)
    extends InvitationCommand(key.invitation)
  case RemoveReply(key: InvitationKey, succeeded: Boolean) extends InvitationCommand(key.invitation)
  case Timeout(key: InvitationKey, attempt: Int) extends InvitationCommand(key.invitation)
  case ResumePending(key: InvitationKey) extends InvitationCommand(key.invitation)
}

enum ProcessEvent {
  case MemberAddingStarted(target: InvitationTarget, pending: PendingStep)
  case NotificationSendingStarted(pending: PendingStep)
  case CompensationStarted(pending: PendingStep)
  case AddMemberRetried(pending: PendingStep)
  case SendNotificationRetried(pending: PendingStep)
  case RemoveMemberRetried(pending: PendingStep)
  case InvitationCompleted, InvitationNotificationUnconfirmed, InvitationRejected,
    InvitationCompensated, CompensationExhausted
}
