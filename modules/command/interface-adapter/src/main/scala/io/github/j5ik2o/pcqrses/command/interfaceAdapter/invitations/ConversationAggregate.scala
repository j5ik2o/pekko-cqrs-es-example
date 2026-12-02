package io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations

import com.github.j5ik2o.pekko.persistence.effector.scaladsl.{
  PersistEventFailedException,
  PersistenceEffector,
  PersistenceEffectorConfig,
  PersistenceId,
  PersistenceMode
}
import io.github.j5ik2o.pcqrses.command.domain.conversations.ConversationId
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.*
import org.apache.pekko.actor.typed.{ActorRef, Behavior, SupervisorStrategy}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

import java.time.Clock
import scala.concurrent.duration.*

object ConversationAggregate {
  def persistenceId(id: ConversationId): PersistenceId =
    PersistenceId.of(id.entityTypeName, id.asString, "-")

  def apply(id: ConversationId, clock: Clock): Behavior[ConversationCommand] =
    Behaviors
      .supervise(Behaviors.setup[ConversationCommand] { implicit context =>
        val config = PersistenceEffectorConfig
          .create[ConversationState, ConversationRecord, ConversationCommand](
            persistenceId(id),
            ConversationState(),
            (state, record) => state.applyRecord(record)
          )
          .withPersistenceMode(PersistenceMode.Persisted)

        PersistenceEffector.fromConfig(config) { (recovered, effector) =>
          def handle(state: ConversationState): Behavior[ConversationCommand] = {
            def resolve[A](result: A, record: Option[ConversationRecord], replyTo: ActorRef[A])
              : Behavior[ConversationCommand] =
              record match {
                case None =>
                  replyTo ! result
                  Behaviors.same
                case Some(event) =>
                  effector.persistEvent(event) { _ =>
                    replyTo ! result
                    handle(state.applyRecord(event))
                  }
              }

            Behaviors.receiveMessage {
              case command if command.id != id => Behaviors.same
              case CreateConversation(_, owner, replyTo) =>
                val newConversation = state.conversation.isEmpty
                resolve(
                  newConversation,
                  Option.when(newConversation)(ConversationRecord.ConversationCreated_V1(owner)),
                  replyTo)
              case GetConversation(_, replyTo) =>
                replyTo ! state.conversation
                Behaviors.same
              case AddMember(_, invitation, member, replyTo) =>
                val (result, record) = state.add(invitation, member, clock.instant())
                resolve(result, record, replyTo)
              case RemoveMember(_, invitation, member, replyTo) =>
                val (result, record) = state.remove(invitation, member)
                resolve(result, record, replyTo)
            }
          }
          handle(recovered)
        }
      })
      .onFailure[PersistEventFailedException](SupervisorStrategy
        .restartWithBackoff(200.millis, 10.seconds, 0.2))
}
