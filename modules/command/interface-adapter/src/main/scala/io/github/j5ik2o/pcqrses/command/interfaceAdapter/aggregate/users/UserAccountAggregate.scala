package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.github.j5ik2o.pekko.persistence.effector.scaladsl.{
  PersistenceEffector,
  PersistenceEffectorConfig,
  PersistenceId,
  PersistenceMode,
  RetentionCriteria,
  SnapshotCriteria
}
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.{
  GetError,
  UserAccount,
  UserAccountEvent,
  UserAccountId
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors

object UserAccountAggregate {

  private val SnapshotInterval: Int = 1000

  private def handleNotCreated(
    state: UserAccountAggregateState.NotCreated,
    effector: PersistenceEffector[UserAccountAggregateState, UserAccountEvent, Command])
    : Behavior[Command] = Behaviors.receiveMessagePartial {
    case Create(id, name, emailAddress, replyTo) if state.id == id =>
      val (newState, event) = UserAccount(id, name, emailAddress, DateTime.now())
      val next: UserAccountAggregateState.Created = UserAccountAggregateState.Created(newState)
      effector
        .persistEventWithSnapshot(event, next) { _ =>
          replyTo ! CreateSucceeded(id)
          handleCreated(next, effector)
        }
    case Get(id, replyTo) if state.id == id =>
      replyTo ! GetFailed(id, GetError.NotFound)
      Behaviors.same
    case Stop(_) =>
      Behaviors.stopped
  }

  private def handleCreated(
    state: UserAccountAggregateState.Created,
    effector: PersistenceEffector[UserAccountAggregateState, UserAccountEvent, Command])
    : Behavior[Command] =
    Behaviors.receiveMessagePartial {
      case Rename(id, newName, replyTo) if state.user.id == id =>
        state.user.rename(newName, DateTime.now()) match {
          case Left(reason) =>
            replyTo ! RenameFailed(id, reason)
            Behaviors.same
          case Right((newUser, event)) =>
            val next: UserAccountAggregateState.Created = state.copy(user = newUser)
            effector.persistEventWithSnapshot(event, next) { _ =>
              replyTo ! RenameSucceeded(id)
              handleCreated(next, effector)
            }
        }
      case Delete(id, replyTo) if state.user.id == id =>
        state.user.delete(DateTime.now()) match {
          case Left(reason) =>
            replyTo ! DeleteFailed(id, reason)
            Behaviors.same
          case Right((newUser, event)) =>
            val next: UserAccountAggregateState.Deleted = UserAccountAggregateState.Deleted(newUser)
            effector.persistEventWithSnapshot(event, next) { _ =>
              replyTo ! DeleteSucceeded(id)
              handleDeleted(next, effector)
            }
        }
      case Get(id, replyTo) if state.user.id == id =>
        replyTo ! GetSucceeded(state.user)
        Behaviors.same
      case Stop(_) =>
        Behaviors.stopped
    }

  private def handleDeleted(
    state: UserAccountAggregateState.Deleted,
    effector: PersistenceEffector[UserAccountAggregateState, UserAccountEvent, Command])
    : Behavior[Command] = Behaviors.receiveMessagePartial {
    case Get(id, replyTo) =>
      replyTo ! GetFailed(id, GetError.NotFound)
      Behaviors.same
    case Stop(_) =>
      Behaviors.stopped
  }

  /**
   * 保存する persistence id は `UserAccount-<ULID>`。
   *
   * Effector の既定の区切り文字は `|` だが、PPD のキー計算（`persistence-id-separator` の既定 `-`）と RMU の接頭辞
   * `UserAccount-` に合わせて `-` を明示する。entity id が区切り文字を含むと、Effector は保存の前に IllegalArgumentException
   * で拒否する。
   */
  def persistenceId(id: UserAccountId): PersistenceId =
    PersistenceId.of(id.entityTypeName, id.asString, "-")

  def apply(id: UserAccountId): Behavior[Command] = {
    val config = PersistenceEffectorConfig
      .create[UserAccountAggregateState, UserAccountEvent, Command](
        persistenceId = persistenceId(id),
        initialState = UserAccountAggregateState.NotCreated(id),
        applyEvent = (state, event) => state.applyEvent(event)
      )
      .withPersistenceMode(PersistenceMode.Persisted)
      .withSnapshotCriteria(SnapshotCriteria.every(SnapshotInterval))
      .withRetentionCriteria(RetentionCriteria.snapshotEvery(SnapshotInterval, keepNSnapshots = 2))
    Behaviors.setup[Command] { implicit ctx =>
      PersistenceEffector
        .fromConfig[UserAccountAggregateState, UserAccountEvent, Command](
          config
        ) {
          case (initialState: UserAccountAggregateState.NotCreated, effector) =>
            handleNotCreated(initialState, effector)
          case (initialState: UserAccountAggregateState.Created, effector) =>
            handleCreated(initialState, effector)
          case (initialState: UserAccountAggregateState.Deleted, effector) =>
            handleDeleted(initialState, effector)
        }
    }
  }
}
