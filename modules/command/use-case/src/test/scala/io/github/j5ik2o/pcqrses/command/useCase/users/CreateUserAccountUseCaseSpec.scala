package io.github.j5ik2o.pcqrses.command.useCase.users

import com.typesafe.config.ConfigFactory
import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress,
  FirstName,
  LastName,
  UserAccountId,
  UserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol
import io.github.j5ik2o.pcqrses.infrastructure.effect.PekkoInterop
import org.apache.pekko.actor.testkit.typed.scaladsl.{ManualTime, ScalaTestWithActorTestKit}
import org.apache.pekko.util.Timeout
import org.scalatest.wordspec.AnyWordSpecLike
import zio.Runtime

import java.util.concurrent.TimeoutException
import scala.concurrent.Future
import scala.concurrent.duration.*

class CreateUserAccountUseCaseSpec
  extends ScalaTestWithActorTestKit(
    // Pekko gRPC brings in older Pekko modules on this project's test classpath.
    ManualTime.config.withFallback(ConfigFactory.parseString("pekko.fail-mixed-versions = off")))
  with AnyWordSpecLike {

  private val askTimeout = Timeout(30.millis)
  private implicit val runtime: Runtime[Any] = Runtime.default
  private val name = UserAccountName(FirstName("Ada"), LastName("Lovelace"))
  private val email = EmailAddress("ada@example.com")

  "CreateUserAccountUseCase" should {
    "send one Create with a generated ULID and the supplied values, then return the reply ID" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val useCase =
        CreateUserAccountUseCase(aggregate.ref)(using
          askTimeout,
          system.scheduler,
          system.executionContext)
      val result: Future[Either[UserAccountUseCaseError, UserAccountId]] =
        PekkoInterop.toFutureEither(useCase.execute(name, email))

      val command = aggregate.expectMessageType[UserAccountProtocol.Create]
      UserAccountId.parseFromString(command.id.asString) shouldBe Right(command.id)
      command.name shouldBe name
      command.emailAddress shouldBe email

      val replyId = UserAccountId.from("00000000000000000000000000")
      command.id should not be replyId
      command.replyTo ! UserAccountProtocol.CreateSucceeded(replyId)

      result.futureValue shouldBe Right(replyId)
      // A marker sent after completion drains earlier commands from the local probe's mailbox.
      val marker = UserAccountProtocol.Stop(replyId)
      aggregate.ref ! marker
      aggregate.expectMessage(marker)
    }

    "preserve the ask timeout exception as the cause of UnexpectedError" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val useCase =
        CreateUserAccountUseCase(aggregate.ref)(using
          askTimeout,
          system.scheduler,
          system.executionContext)
      val result: Future[Either[UserAccountUseCaseError, UserAccountId]] =
        PekkoInterop.toFutureEither(useCase.execute(name, email))

      aggregate.expectMessageType[UserAccountProtocol.Create]
      ManualTime()(system).timePasses(askTimeout.duration)

      result.futureValue match {
        case Left(UserAccountUseCaseError.UnexpectedError(_, Some(cause))) =>
          cause shouldBe a[TimeoutException]
        case other => fail(s"Expected an UnexpectedError with an ask timeout cause, got $other")
      }
    }
  }
}
