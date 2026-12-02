package io.github.j5ik2o.pcqrses.command.interfaceAdapter.graphql

import io.circe.Json
import io.github.j5ik2o.pcqrses.command.domain.users.UserAccountId
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol
import io.github.j5ik2o.pcqrses.command.useCase.users.CreateUserAccountUseCase
import org.apache.pekko.actor.testkit.typed.scaladsl.{
  ManualTime,
  ScalaTestWithActorTestKit,
  TestProbe
}
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.Timeout
import org.scalatest.OptionValues
import org.scalatest.wordspec.AnyWordSpecLike
import zio.Runtime

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

class CreateUserAccountMutationSpec
  extends ScalaTestWithActorTestKit(ManualTime.config)
  with AnyWordSpecLike
  with OptionValues {

  private val askTimeout = Timeout(30.millis)
  private implicit val executionContext: ExecutionContext = system.executionContext
  private implicit val runtime: Runtime[Any] = Runtime.default
  private val email = "ada@example.com"
  private val replyId = UserAccountId.from("00000000000000000000000000")
  private val mutation = """
    mutation CreateAccount($input: CreateUserAccountInput!) {
      createUserAccount(input: $input) {
        id
      }
    }
  """

  "GraphQL createUserAccount" should {
    "send the variable input in one Create and return the actor's reply ID" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val result = executeMutation(aggregate.ref, "Ada", "Lovelace", email)

      val command = aggregate.expectMessageType[UserAccountProtocol.Create]
      UserAccountId.parseFromString(command.id.asString) shouldBe Right(command.id)
      command.name.breachEncapsulationOfFirstName.asString shouldBe "Ada"
      command.name.breachEncapsulationOfLastName.asString shouldBe "Lovelace"
      command.emailAddress.asString shouldBe email
      command.id should not be replyId
      command.replyTo ! UserAccountProtocol.CreateSucceeded(replyId)

      result.futureValue shouldBe successResponse
      expectNoCommands(aggregate)
    }

    "accept empty first and last names with a valid email" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val result = executeMutation(aggregate.ref, "", "", email)

      val command = aggregate.expectMessageType[UserAccountProtocol.Create]
      command.name.breachEncapsulationOfFirstName.asString shouldBe ""
      command.name.breachEncapsulationOfLastName.asString shouldBe ""
      command.emailAddress.asString shouldBe email
      command.replyTo ! UserAccountProtocol.CreateSucceeded(replyId)

      result.futureValue shouldBe successResponse
    }

    "return both validation errors with ValidationError extensions without sending Create" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val response = executeMutation(aggregate.ref, "a" * 257, "Lovelace", "invalid").futureValue

      val errors = response.hcursor.get[Vector[Json]]("errors").toOption.value
      errors should have size 1
      expectNoCommands(aggregate)
      val error = errors.head.hcursor
      val expectedMessages = Vector(
        "Invalid first name: First name is too long",
        "Invalid email: Invalid email format"
      )
      withClue(s"Response was ${response.noSpaces}: ") {
        val message = error.get[String]("message").toOption.value
        message.split(", ").toVector should contain theSameElementsAs expectedMessages
        val extensions = error.downField("extensions")
        extensions.get[String]("type") shouldBe Right("ValidationError")
        extensions.get[Vector[String]]("errors").toOption.value should
          contain theSameElementsAs expectedMessages
      }
    }

    "return CommandError extensions when the actor ask times out" in {
      val aggregate = createTestProbe[UserAccountProtocol.Command]()
      val result = executeMutation(aggregate.ref, "Ada", "Lovelace", email)

      aggregate.expectMessageType[UserAccountProtocol.Create]
      ManualTime()(system).timePasses(askTimeout.duration)

      val response = result.futureValue
      val errors = response.hcursor.get[Vector[Json]]("errors").toOption.value
      errors should have size 1
      val error = errors.head.hcursor
      withClue(s"Response was ${response.noSpaces}: ") {
        response.hcursor.get[Json]("data") shouldBe Right(Json.Null)
        error.get[Vector[String]]("path") shouldBe Right(Vector("createUserAccount"))
        error.get[String]("message").toOption.value should startWith(
          "Failed to create user account: UnexpectedError(Failed to communicate with actor: Ask timed out")
        val extensions = error.downField("extensions")
        extensions.get[String]("type") shouldBe Right("CommandError")
        extensions.get[String]("code") shouldBe Right("CREATE_USER_FAILED")
      }
    }
  }

  private def executeMutation(
    aggregate: ActorRef[UserAccountProtocol.Command],
    firstName: String,
    lastName: String,
    emailAddress: String
  ): Future[Json] = {
    val useCase =
      CreateUserAccountUseCase(aggregate)(using askTimeout, system.scheduler, executionContext)
    GraphQLService(useCase).executeQuery(
      mutation,
      operationName = Some("CreateAccount"),
      variables = Some(
        Json.obj(
          "input" -> Json.obj(
            "firstName" -> Json.fromString(firstName),
            "lastName" -> Json.fromString(lastName),
            "emailAddress" -> Json.fromString(emailAddress)
          )))
    )
  }

  private def successResponse: Json =
    Json.obj(
      "data" -> Json.obj(
        "createUserAccount" -> Json.obj("id" -> Json.fromString(replyId.asString))))

  private def expectNoCommands(aggregate: TestProbe[UserAccountProtocol.Command]): Unit = {
    // A marker sent after completion drains earlier commands from the local probe's mailbox.
    val marker = UserAccountProtocol.Stop(replyId)
    aggregate.ref ! marker
    aggregate.expectMessage(marker)
  }
}
