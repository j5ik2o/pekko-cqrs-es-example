package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.{
  DeleteError,
  EmailAddress,
  FirstName,
  LastName,
  UserAccount,
  UserAccountId,
  UserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.basic.UserAccountName as ProtoUserAccountName
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.{
  CreatedSnapshot,
  DeletedSnapshot,
  NotCreatedSnapshot,
  UserAccountSnapshot
}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

class UserAccountSnapshotSerializerSpec extends AnyFreeSpec with Matchers {

  import UserAccountAggregateState.{Created, Deleted, NotCreated}

  private val serializer = new UserAccountSnapshotSerializer

  // #33 の R6〜R12：proto からバイト列を直接組み、1つの欄だけを壊す。ほかの欄は正しい値にする。
  private val validName = Some(ProtoUserAccountName("Taro", "Yamada"))
  private val validEmail = "taro.yamada@example.com"
  private val validCreatedAt = Some(Timestamp(1577934245L, 123456789))
  private val validUpdatedAt = Some(Timestamp(1609556645L, 987654321))

  private def validCreated: CreatedSnapshot =
    CreatedSnapshot(
      userAccountId = UserAccountId.generate().asString,
      userName = validName,
      emailAddress = validEmail,
      createdAt = validCreatedAt,
      updatedAt = validUpdatedAt
    )

  private def validDeleted: DeletedSnapshot =
    DeletedSnapshot(
      userAccountId = UserAccountId.generate().asString,
      userName = validName,
      emailAddress = validEmail,
      createdAt = validCreatedAt,
      updatedAt = validUpdatedAt
    )

  private def bytesOf(created: CreatedSnapshot): Array[Byte] =
    UserAccountSnapshot(UserAccountSnapshot.State.Created(created)).toByteArray

  private def bytesOf(deleted: DeletedSnapshot): Array[Byte] =
    UserAccountSnapshot(UserAccountSnapshot.State.Deleted(deleted)).toByteArray

  "UserAccountSnapshotSerializer" - {

    "identifier should be constant" in {
      serializer.identifier shouldBe 20001
    }

    "manifest should return expected strings" in {
      val id = UserAccountId.generate()
      val user = UserAccount.reconstitute(
        id = id.asString,
        firstName = "John",
        lastName = "Doe",
        emailAddress = "john.doe@example.com",
        deleted = false,
        createdAt = DateTime.fromSecondsAndNanos(1710000000L, 123456789),
        updatedAt = DateTime.fromSecondsAndNanos(1710001111L, 987654321)
      )
      serializer.manifest(NotCreated(id)) shouldBe "NotCreated"
      serializer.manifest(Created(user)) shouldBe "Created"
      serializer.manifest(Deleted(user)) shouldBe "Deleted"
    }

    "toBinary should encode NotCreated correctly" in {
      val id = UserAccountId.generate()
      val state = NotCreated(id)
      val bytes = serializer.toBinary(state)
      val snapshot = UserAccountSnapshot.parseFrom(bytes)
      snapshot.state.isNotCreated shouldBe true
      snapshot.getNotCreated.userAccountId shouldBe id.asString
    }

    "toBinary should encode Created correctly" in {
      val id = UserAccountId.generate()
      val name = UserAccountName(FirstName("Alice"), LastName("Smith"))
      val email = EmailAddress("alice.smith@example.com")
      val createdAt = DateTime.fromSecondsAndNanos(1720000000L, 111222333)
      val updatedAt = DateTime.fromSecondsAndNanos(1720001234L, 444555666)
      val user = UserAccount.reconstitute(
        id = id.asString,
        firstName = name.breachEncapsulationOfFirstName.asString,
        lastName = name.breachEncapsulationOfLastName.asString,
        emailAddress = email.asString,
        deleted = false,
        createdAt = createdAt,
        updatedAt = updatedAt
      )

      val state = Created(user)
      val bytes = serializer.toBinary(state)
      val snapshot = UserAccountSnapshot.parseFrom(bytes)
      snapshot.state.isCreated shouldBe true
      val s = snapshot.getCreated
      s.userAccountId shouldBe id.asString
      s.userName.get.firstName shouldBe name.breachEncapsulationOfFirstName.asString
      s.userName.get.lastName shouldBe name.breachEncapsulationOfLastName.asString
      s.emailAddress shouldBe email.asString
      (s.createdAt.get.seconds, s.createdAt.get.nanos) shouldBe createdAt.toSecondsAndNanos
      (s.updatedAt.get.seconds, s.updatedAt.get.nanos) shouldBe updatedAt.toSecondsAndNanos
    }

    "toBinary should encode Deleted correctly" in {
      val id = UserAccountId.generate()
      val name = UserAccountName(FirstName("Bob"), LastName("Johnson"))
      val email = EmailAddress("bob.johnson@example.com")
      val createdAt = DateTime.fromSecondsAndNanos(1730000000L, 101010101)
      val deletedAt = DateTime.fromSecondsAndNanos(1730002222L, 202020202)
      val (user0, _) = UserAccount(id, name, email, createdAt)
      val deletedUser = user0.delete(deletedAt) match {
        case Right((u, _)) => u
        case Left(err) => fail(s"Failed to delete user in test setup: $err")
      }

      val state = Deleted(deletedUser)
      val bytes = serializer.toBinary(state)
      val snapshot = UserAccountSnapshot.parseFrom(bytes)
      snapshot.state.isDeleted shouldBe true
      val s = snapshot.getDeleted
      s.userAccountId shouldBe id.asString
      s.userName.get.firstName shouldBe name.breachEncapsulationOfFirstName.asString
      s.userName.get.lastName shouldBe name.breachEncapsulationOfLastName.asString
      s.emailAddress shouldBe email.asString
      (s.createdAt.get.seconds, s.createdAt.get.nanos) shouldBe createdAt.toSecondsAndNanos
      (s.updatedAt.get.seconds, s.updatedAt.get.nanos) shouldBe deletedAt.toSecondsAndNanos
    }

    "fromBinary should fail on Empty state" in {
      val emptyBytes = UserAccountSnapshot().toByteArray // oneof state is not set
      val ex = intercept[IllegalStateException] {
        serializer.fromBinary(emptyBytes, "")
      }
      ex.getMessage should include("Unexpected empty state in UserAccountSnapshot")
    }

    "R6: fromBinary of Deleted keeps the deleted flag（戻した利用者の delete は拒否される）" in {
      val Deleted(user) = serializer.fromBinary(bytesOf(validDeleted), "Deleted"): @unchecked
      user.delete(DateTime.fromSecondsAndNanos(1640000000L, 0)) shouldBe Left(
        DeleteError.AlreadyDeleted)
    }

    "規則から外れたスナップショットの値で IllegalStateException で落ちる" - {
      "R7: Created のメールの形が不正" in {
        val bytes = bytesOf(validCreated.copy(emailAddress = "not-an-email"))
        intercept[IllegalStateException](serializer.fromBinary(bytes, "Created"))
      }

      "R8: Deleted の userName が無い" in {
        val bytes = bytesOf(validDeleted.copy(userName = None))
        intercept[IllegalStateException](serializer.fromBinary(bytes, "Deleted"))
      }

      "R9: Created の createdAt が無い" in {
        val bytes = bytesOf(validCreated.copy(createdAt = None))
        intercept[IllegalStateException](serializer.fromBinary(bytes, "Created"))
      }

      "R10: Deleted の updatedAt の nanos が 1,000,000,000" in {
        val bytes = bytesOf(validDeleted.copy(updatedAt = Some(Timestamp(1609556645L, 1000000000))))
        intercept[IllegalStateException](serializer.fromBinary(bytes, "Deleted"))
      }

      "R11: Created の createdAt の秒が Long.MaxValue" in {
        val bytes = bytesOf(validCreated.copy(createdAt = Some(Timestamp(Long.MaxValue, 0))))
        intercept[IllegalStateException](serializer.fromBinary(bytes, "Created"))
      }

      "R12: NotCreated の id が空" in {
        val bytes =
          UserAccountSnapshot(
            UserAccountSnapshot.State.NotCreated(NotCreatedSnapshot(""))).toByteArray
        intercept[IllegalStateException](serializer.fromBinary(bytes, "NotCreated"))
      }
    }
  }
}
