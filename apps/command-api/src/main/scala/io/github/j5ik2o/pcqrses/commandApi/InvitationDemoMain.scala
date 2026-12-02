package io.github.j5ik2o.pcqrses.commandApi

import com.typesafe.config.ConfigFactory
import io.github.j5ik2o.pcqrses.command.domain.conversations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.ConversationCommand.CreateConversation
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.invitations.InvitationCommand.{
  GetInvitationStatus,
  StartInvitation
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationOutbound.{
  Delivery,
  SendNotification
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationRuntime
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.invitations.InvitationRuntime.Command.*
import org.apache.pekko.actor.typed.{ActorSystem, Behavior, Scheduler}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.{Path, StandardOpenOption}
import java.util.Locale
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Using

object InvitationDemoMain {
  private enum Operation {
    case Create(id: ConversationId, owner: MemberId)
    case Start(id: InvitationId, target: InvitationTarget)
    case Resume(id: InvitationId)
  }

  private def consoleNotification: Behavior[SendNotification] = Behaviors.receiveMessage {
    message =>
      val target = message.target
      System.out.println(
        s"invitation-notification ${message.key.value} ${target.conversationId.value} ${target.memberId.value}")
      message.replyTo ! (if (System.out.checkError()) Delivery.Unconfirmed else Delivery.Delivered)
      Behaviors.same
  }

  private def commandLineId(value: String): String = {
    require(value.forall(_ <= '\u007f'), "Expected a canonical ULID")
    value.toUpperCase(Locale.ROOT)
  }

  def main(args: Array[String]): Unit = {
    val operation = args.toList match {
      case "create" :: conversation :: owner :: Nil =>
        Operation.Create(
          ConversationId(commandLineId(conversation)),
          MemberId(commandLineId(owner)))
      case "start" :: invitation :: conversation :: member :: Nil =>
        Operation.Start(
          InvitationId(commandLineId(invitation)),
          InvitationTarget(
            ConversationId(commandLineId(conversation)),
            MemberId(commandLineId(member))))
      case "resume" :: invitation :: Nil =>
        Operation.Resume(InvitationId(commandLineId(invitation)))
      case _ =>
        throw new IllegalArgumentException(
          "Usage: create <conversationId> <ownerId> | start <invitationId> <conversationId> <memberId> | resume <invitationId>")
    }

    val config = ConfigFactory.load()
    require(
      !config.getBoolean("pekko.cluster.enabled") && config.getString(
        "pekko.actor.provider") == "local",
      "Invitation demo requires the local actor provider")
    val journal = config.getConfig("j5ik2o.dynamo-db-journal")
    val snapshot = config.getConfig("j5ik2o.dynamo-db-snapshot")
    val journalEndpoint = URI.create(journal.getString("dynamo-db-client.endpoint"))
    val snapshotEndpoint = URI.create(snapshot.getString("dynamo-db-client.endpoint"))
    val localHosts = Set("localhost", "127.0.0.1", "[::1]")
    require(
      localHosts.contains(journalEndpoint.getHost) && localHosts.contains(snapshotEndpoint.getHost),
      "Invitation demo requires loopback DynamoDB endpoints")
    val journalTable = journal.getString("table-name")
    require(
      journalTable.startsWith("InvitationDemo") && journal
        .getString("head.table-name")
        .startsWith("InvitationDemo") &&
        snapshot.getString("table-name").startsWith("InvitationDemo"),
      "Invitation demo requires isolated tables with the InvitationDemo prefix"
    )

    val lockFile = Path.of(
      System.getProperty("java.io.tmpdir"),
      s"invitation-demo-${journalEndpoint.getPort}-$journalTable.lock")
    Using.resource(FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      channel =>
        Using.resource(
          Option(channel.tryLock()).getOrElse(
            throw new IllegalStateException("Another invitation demo owns these tables"))) { _ =>
          val system =
            ActorSystem(InvitationRuntime(consoleNotification), "invitation-demo", config)
          try run(operation, system)
          finally {
            system.terminate()
            Await.ready(system.whenTerminated, 15.seconds)
          }
        }
    }
  }

  private def run(operation: Operation, system: ActorSystem[InvitationRuntime.Command]): Unit = {
    given Scheduler = system.scheduler
    given Timeout = Timeout(5.seconds)

    def observe(id: InvitationId, started: Boolean): Unit = {
      def status() = Await.result(
        system.ask[InvitationStatus](r => ToInvitation(GetInvitationStatus(id, r))),
        5.seconds)
      val limit = 5.minutes.fromNow
      var current = status()
      while (limit
          .hasTimeLeft() && !current.finished && (started || current != InvitationStatus.Idle)) {
        Thread.sleep(100)
        current = status()
      }
      System.out.println(s"invitation-status ${id.value} $current")
      require(
        current == InvitationStatus.Completed || current == InvitationStatus.NotificationUnconfirmed,
        s"Invitation did not complete successfully: $current")
    }

    operation match {
      case Operation.Create(id, owner) =>
        val created = Await.result(
          system.ask[Boolean](r => ToConversation(CreateConversation(id, owner, r))),
          5.seconds)
        require(created, s"Conversation already exists: ${id.value}")
        System.out.println(s"conversation-created ${id.value}")
      case Operation.Start(id, target) =>
        system ! ToInvitation(StartInvitation(id, target))
        observe(id, started = true)
      case Operation.Resume(id) =>
        observe(id, started = false)
    }
  }
}
