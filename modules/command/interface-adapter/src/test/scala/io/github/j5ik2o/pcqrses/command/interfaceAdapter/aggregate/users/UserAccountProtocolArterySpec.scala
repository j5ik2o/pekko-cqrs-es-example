package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.typesafe.config.ConfigFactory
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.{ActorRef, ActorRefResolver}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.util.Timeout
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Await
import scala.concurrent.duration.*

class UserAccountProtocolArterySpec extends AnyFunSuite {
  private val id = UserAccountId.generate()
  private val missing = UserAccountId.generate()
  private val name = UserAccountName(FirstName("花子"), LastName("山田"))
  private val email = EmailAddress("user@example.org")
  private val user = UserAccount(id, name, email, DateTime.now())._1

  private def node(label: String, unbound: Option[Class[?]]): ActorTestKit = {
    val overrideBinding =
      unbound.fold("")(t => s"""pekko.actor.serialization-bindings."${t.getName}" = none""")
    ActorTestKit(
      label,
      ConfigFactory
        .parseString(s"""
      pekko.actor.provider = remote
      pekko.actor.allow-java-serialization = off
      pekko.remote.artery.canonical.hostname = "127.0.0.1"
      pekko.remote.artery.canonical.port = 0
      $overrideBinding
    """).withFallback(ConfigFactory.load())
    )
  }

  private def check(unbound: Option[Class[?]])(
    run: (ActorTestKit, ActorRef[Command], AtomicInteger) => Unit): Unit = {
    val a = node("Caller", unbound.filter(_ == classOf[Command]))
    try {
      val b = node("Responder", unbound.filter(_ == classOf[CreateReply]))
      try {
        val received = new AtomicInteger()
        val target = b.spawn(Behaviors.receiveMessage[Command] { command =>
          received.incrementAndGet()
          command match {
            case Create(i, _, _, r) => r ! CreateSucceeded(i)
            case Rename(i, _, r) =>
              r ! (if (i == id) RenameSucceeded(i) else RenameFailed(i, RenameError.FamilyNameSame))
            case Delete(i, r) =>
              r ! (if (i == id) DeleteSucceeded(i) else DeleteFailed(i, DeleteError.AlreadyDeleted))
            case Get(i, r) =>
              r ! (if (i == id) GetSucceeded(user) else GetFailed(i, GetError.NotFound))
            case Stop(_) => ()
          }
          Behaviors.same
        })
        val path = ActorRefResolver(b.system).toSerializationFormat(target)
        val remote = ActorRefResolver(a.system).resolveActorRef[Command](path)
        assert(remote.path.address == b.system.address && b.system.address != a.system.address)
        unbound.foreach { t =>
          val sender = if (t == classOf[Command]) a else b
          val message = if (t == classOf[Command]) Stop(id) else CreateSucceeded(id)
          assert(
            SerializationExtension(sender.system)
              .findSerializerFor(message)
              .getClass
              .getSimpleName == "DisabledJavaSerializer")
        }
        run(a, remote, received)
      } finally b.shutdownTestKit()
    } finally a.shutdownTestKit()
  }

  test("Artery で別ノードに問い合わせ、全7種類の応答が元の ask に届く") {
    check(None) { (a, remote, _) =>
      given org.apache.pekko.actor.typed.Scheduler = a.system.scheduler
      given Timeout = Timeout(10.seconds)
      def ask[R](f: ActorRef[R] => Command): R = Await.result(remote.ask[R](f), 12.seconds)
      assert(ask[CreateReply](Create(id, name, email, _)) == CreateSucceeded(id))
      assert(ask[RenameReply](Rename(id, name, _)) == RenameSucceeded(id))
      assert(
        ask[RenameReply](Rename(missing, name, _)) == RenameFailed(
          missing,
          RenameError.FamilyNameSame))
      assert(ask[DeleteReply](Delete(id, _)) == DeleteSucceeded(id))
      assert(
        ask[DeleteReply](Delete(missing, _)) == DeleteFailed(missing, DeleteError.AlreadyDeleted))
      assert(ask[GetReply](Get(id, _)) == GetSucceeded(user))
      assert(ask[GetReply](Get(missing, _)) == GetFailed(missing, GetError.NotFound))
    }
  }

  for (t <- List(classOf[Command], classOf[CreateReply]))
    test(s"${t.getSimpleName} の送信側だけ束縛を外すと ask が時間切れになる") {
      check(Some(t)) { (a, remote, received) =>
        given org.apache.pekko.actor.typed.Scheduler = a.system.scheduler
        given Timeout = Timeout(2.seconds)
        val result = remote.ask[CreateReply](Create(id, name, email, _))
        Await.ready(result, 5.seconds)
        assert(result.value.get.failed.get.isInstanceOf[TimeoutException])
        assert(received.get() == (if (t == classOf[Command]) 0 else 1))
      }
    }
}
