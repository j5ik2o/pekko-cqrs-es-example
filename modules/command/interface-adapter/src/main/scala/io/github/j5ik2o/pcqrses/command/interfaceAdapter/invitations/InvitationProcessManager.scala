package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import com.github.j5ik2o.pekko.persistence.effector.scaladsl.{
  PersistEventFailedException,
  PersistenceEffector,
  PersistenceEffectorConfig,
  PersistenceId,
  PersistenceMode
}
import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationStatus.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ProcessEvent.*
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import java.time.{Clock, Duration as JavaDuration}
import scala.concurrent.duration.*

object InvitationProcessManager {
  final case class Settings(responseTimeout: FiniteDuration = 30.seconds, maxAttempts: Int = 3) {
    require(responseTimeout > Duration.Zero && maxAttempts > 0)
  }

  final case class Dispatch(
    target: InvitationTarget,
    pending: PendingStep,
    responseWait: FiniteDuration,
    replyTo: ActorRef[InvitationCommand])

  private enum State(val status: InvitationStatus) {
    case NotStarted extends State(Idle)
    case Waiting(target: InvitationTarget, pending: PendingStep)
      extends State(pending.key.step match {
        case InvitationStep.AddMember => MemberAdding
        case InvitationStep.SendNotification => NotificationSending
        case InvitationStep.RemoveMember => Compensating
      })
    case Finished(result: InvitationStatus) extends State(result)
  }

  private case object TimerKey

  def persistenceId(id: InvitationId): PersistenceId =
    PersistenceId.of(id.entityTypeName, id.asString, "-")

  private def applyEvent(id: InvitationId, state: State, event: ProcessEvent): State = {
    def waiting(
      target: InvitationTarget,
      pending: PendingStep,
      step: InvitationStep,
      attempt: Int): State = {
      require(
        pending.key == InvitationKey(id, step) && pending.attempt == attempt,
        "Invalid persisted pending step")
      State.Waiting(target, pending)
    }

    (state, event) match {
      case (State.NotStarted, MemberAddingStarted(target, pending)) =>
        waiting(target, pending, InvitationStep.AddMember, 1)
      case (s: State.Waiting, AddMemberRetried(pending)) if s.status == MemberAdding =>
        waiting(s.target, pending, InvitationStep.AddMember, s.pending.attempt + 1)
      case (s: State.Waiting, NotificationSendingStarted(pending)) if s.status == MemberAdding =>
        waiting(s.target, pending, InvitationStep.SendNotification, 1)
      case (s: State.Waiting, SendNotificationRetried(pending))
          if s.status == NotificationSending =>
        waiting(s.target, pending, InvitationStep.SendNotification, s.pending.attempt + 1)
      case (s: State.Waiting, CompensationStarted(pending))
          if s.status == MemberAdding || s.status == NotificationSending =>
        waiting(s.target, pending, InvitationStep.RemoveMember, 1)
      case (s: State.Waiting, RemoveMemberRetried(pending)) if s.status == Compensating =>
        waiting(s.target, pending, InvitationStep.RemoveMember, s.pending.attempt + 1)
      case (_, InvitationRejected) if state.status == MemberAdding => State.Finished(Rejected)
      case (_, InvitationCompleted) if state.status == NotificationSending =>
        State.Finished(Completed)
      case (_, InvitationNotificationUnconfirmed) if state.status == NotificationSending =>
        State.Finished(NotificationUnconfirmed)
      case (_, InvitationCompensated) if state.status == Compensating => State.Finished(Compensated)
      case (_, CompensationExhausted) if state.status == Compensating => State.Finished(Failed)
      case _ =>
        throw new IllegalStateException(s"Invalid invitation event $event in ${state.status}")
    }
  }

  def apply(
    id: InvitationId,
    outbound: ActorRef[Dispatch],
    clock: Clock,
    settings: Settings = Settings()
  ): Behavior[InvitationCommand] =
    Behaviors
      .supervise(Behaviors.setup[InvitationCommand] { implicit context =>
        Behaviors.withTimers { timers =>
          val config = PersistenceEffectorConfig
            .create[State, ProcessEvent, InvitationCommand](
              persistenceId(id),
              State.NotStarted,
              applyEvent(id, _, _))
            .withPersistenceMode(PersistenceMode.Persisted)

          def deadline = clock.instant().plusNanos(settings.responseTimeout.toNanos)
          def newStep(step: InvitationStep) = PendingStep(InvitationKey(id, step), deadline, 1)

          def send(state: State.Waiting): Unit = {
            val pending = state.pending
            val remaining = JavaDuration.between(clock.instant(), pending.deadline)
            val remainingNanos = if (remaining.isNegative) 0L else remaining.toNanos
            timers.startSingleTimer(
              TimerKey,
              Timeout(pending.key, pending.attempt),
              remainingNanos.nanos)
            val responseWait = math.max(remainingNanos, settings.responseTimeout.toNanos).nanos
            outbound ! Dispatch(state.target, pending, responseWait, context.self)
          }

          PersistenceEffector.fromConfig(config) { (recovered, effector) =>
            def persist(state: State, event: ProcessEvent): Behavior[InvitationCommand] = {
              val next = applyEvent(id, state, event)
              effector.persistEvent(event) { _ =>
                next match {
                  case waiting: State.Waiting => send(waiting)
                  case _ => timers.cancel(TimerKey)
                }
                handle(next)
              }
            }

            def waiting(
              state: State.Waiting,
              retry: PendingStep => ProcessEvent,
              exhausted: => ProcessEvent
            ): PartialFunction[InvitationCommand, Behavior[InvitationCommand]] = {
              case ResumePending(key) if key == state.pending.key =>
                send(state)
                Behaviors.same
              case Timeout(key, attempt)
                  if key == state.pending.key && attempt == state.pending.attempt =>
                if (attempt < settings.maxAttempts)
                  persist(
                    state,
                    retry(state.pending.copy(deadline = deadline, attempt = attempt + 1)))
                else persist(state, exhausted)
            }

            def handleMemberAdding(state: State.Waiting)
              : PartialFunction[InvitationCommand, Behavior[InvitationCommand]] = ({
              case AddReply(key, AddResult.Added) if key == state.pending.key =>
                persist(state, NotificationSendingStarted(newStep(InvitationStep.SendNotification)))
              case AddReply(key, result)
                  if key == state.pending.key && result != AddResult.KeyConflict =>
                persist(state, InvitationRejected)
            }: PartialFunction[InvitationCommand, Behavior[InvitationCommand]]).orElse(
              waiting(
                state,
                AddMemberRetried.apply,
                CompensationStarted(newStep(InvitationStep.RemoveMember))))

            def handleNotificationSending(state: State.Waiting)
              : PartialFunction[InvitationCommand, Behavior[InvitationCommand]] = ({
              case NotificationReply(key, true) if key == state.pending.key =>
                persist(state, InvitationCompleted)
              case NotificationReply(key, false) if key == state.pending.key =>
                persist(state, CompensationStarted(newStep(InvitationStep.RemoveMember)))
            }: PartialFunction[InvitationCommand, Behavior[InvitationCommand]]).orElse(
              waiting(state, SendNotificationRetried.apply, InvitationNotificationUnconfirmed))

            def handleCompensating(state: State.Waiting)
              : PartialFunction[InvitationCommand, Behavior[InvitationCommand]] = ({
              case RemoveReply(key, true) if key == state.pending.key =>
                persist(state, InvitationCompensated)
              case RemoveReply(key, false) if key == state.pending.key =>
                persist(state, CompensationExhausted)
            }: PartialFunction[InvitationCommand, Behavior[InvitationCommand]])
              .orElse(waiting(state, RemoveMemberRetried.apply, CompensationExhausted))

            def handle(state: State): Behavior[InvitationCommand] = {
              val onCommand: PartialFunction[InvitationCommand, Behavior[InvitationCommand]] =
                state match {
                  case State.NotStarted => { case StartInvitation(`id`, target) =>
                    persist(state, MemberAddingStarted(target, newStep(InvitationStep.AddMember)))
                  }
                  case s: State.Waiting =>
                    s.pending.key.step match {
                      case InvitationStep.AddMember => handleMemberAdding(s)
                      case InvitationStep.SendNotification => handleNotificationSending(s)
                      case InvitationStep.RemoveMember => handleCompensating(s)
                    }
                  case _: State.Finished => PartialFunction.empty
                }
              Behaviors.receiveMessage {
                case GetInvitationStatus(`id`, replyTo) =>
                  replyTo ! state.status
                  Behaviors.same
                case command =>
                  onCommand.applyOrElse(command, (_: InvitationCommand) => Behaviors.same)
              }
            }

            recovered match {
              case s: State.Waiting => context.self ! ResumePending(s.pending.key)
              case _ => ()
            }
            handle(recovered)
          }
        }
      })
      .onFailure[PersistEventFailedException](SupervisorStrategy
        .restartWithBackoff(200.millis, 10.seconds, 0.2))
}
