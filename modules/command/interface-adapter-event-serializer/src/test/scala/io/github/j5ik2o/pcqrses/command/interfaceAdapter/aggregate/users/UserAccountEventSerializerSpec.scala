package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.ByteString
import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.support.DomainEventId
import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress,
  FirstName,
  LastName,
  UserAccountEvent,
  UserAccountId,
  UserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.basic.UserAccountName as ProtoUserAccountName
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.{
  UserAccountEvent_Created_V1,
  UserAccountEvent_Deleted_V1,
  UserAccountEvent_Envelope,
  UserAccountEvent_Renamed_V1
}
import org.scalatest.funsuite.AnyFunSuiteLike
import org.scalatest.matchers.should.Matchers

class UserAccountEventSerializerSpec extends AnyFunSuiteLike with Matchers {

  private val serializer = new UserAccountEventSerializer

  test("identifier should be constant") {
    serializer.identifier shouldBe 20002
  }

  test("manifest should return expected strings") {
    val id = DomainEventId.generate()
    val entityId = UserAccountId.generate()
    val name = UserAccountName(FirstName("Taro"), LastName("Yamada"))
    val email = EmailAddress("taro.yamada@example.com")
    val occurredAt = DateTime.fromSecondsAndNanos(1710000000L, 123456789)

    serializer.manifest(
      UserAccountEvent.Created_V1(id, entityId, name, email, occurredAt)) shouldBe "Envelope"
    serializer.manifest(
      UserAccountEvent.Renamed_V1(id, entityId, name, name, occurredAt)) shouldBe "Envelope"
    serializer.manifest(UserAccountEvent.Deleted_V1(id, entityId, occurredAt)) shouldBe "Envelope"
  }

  test("toBinary should encode Created correctly") {
    val id = DomainEventId.generate()
    val entityId = UserAccountId.generate()
    val name = UserAccountName(FirstName("Hanako"), LastName("Suzuki"))
    val email = EmailAddress("hanako.suzuki@example.com")
    val occurredAt = DateTime.fromSecondsAndNanos(1720000000L, 111222333)

    val ev = UserAccountEvent.Created_V1(id, entityId, name, email, occurredAt)
    val bytes = serializer.toBinary(ev)
    val env = UserAccountEvent_Envelope.parseFrom(bytes)
    env.userAccountId shouldBe entityId.asString
    env.eventTypeName shouldBe "UserAccountEvent.Created"
    env.eventTypeVersion shouldBe "V1"
    (env.occurredAt.get.seconds, env.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos

    val c = UserAccountEvent_Created_V1.parseFrom(env.payload.toByteArray)
    c.eventId shouldBe id.asString
    c.userAccountId shouldBe entityId.asString
    c.userName.get.firstName shouldBe name.breachEncapsulationOfFirstName.asString
    c.userName.get.lastName shouldBe name.breachEncapsulationOfLastName.asString
    c.emailAddress shouldBe email.asString
    (c.occurredAt.get.seconds, c.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos
  }

  test("toBinary should encode Renamed correctly") {
    val id = DomainEventId.generate()
    val entityId = UserAccountId.generate()
    val oldName = UserAccountName(FirstName("Bob"), LastName("Johnson"))
    val newName = UserAccountName(FirstName("Robert"), LastName("Johnson"))
    val occurredAt = DateTime.fromSecondsAndNanos(1730000000L, 222333444)

    val ev = UserAccountEvent.Renamed_V1(id, entityId, oldName, newName, occurredAt)
    val bytes = serializer.toBinary(ev)
    val env = UserAccountEvent_Envelope.parseFrom(bytes)
    env.userAccountId shouldBe entityId.asString
    env.eventTypeName shouldBe "UserAccountEvent.Renamed"
    env.eventTypeVersion shouldBe "V1"
    (env.occurredAt.get.seconds, env.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos

    val r = UserAccountEvent_Renamed_V1.parseFrom(env.payload.toByteArray)
    r.eventId shouldBe id.asString
    r.userAccountId shouldBe entityId.asString
    r.oldName.get.firstName shouldBe oldName.breachEncapsulationOfFirstName.asString
    r.oldName.get.lastName shouldBe oldName.breachEncapsulationOfLastName.asString
    r.newName.get.firstName shouldBe newName.breachEncapsulationOfFirstName.asString
    r.newName.get.lastName shouldBe newName.breachEncapsulationOfLastName.asString
    (r.occurredAt.get.seconds, r.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos
  }

  test("toBinary should encode Deleted correctly") {
    val id = DomainEventId.generate()
    val entityId = UserAccountId.generate()
    val occurredAt = DateTime.fromSecondsAndNanos(1740000000L, 333444555)

    val ev = UserAccountEvent.Deleted_V1(id, entityId, occurredAt)
    val bytes = serializer.toBinary(ev)
    val env = UserAccountEvent_Envelope.parseFrom(bytes)
    env.userAccountId shouldBe entityId.asString
    env.eventTypeName shouldBe "UserAccountEvent.Deleted"
    env.eventTypeVersion shouldBe "V1"
    (env.occurredAt.get.seconds, env.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos

    val d = UserAccountEvent_Deleted_V1.parseFrom(env.payload.toByteArray)
    d.eventId shouldBe id.asString
    d.userAccountId shouldBe entityId.asString
    (d.occurredAt.get.seconds, d.occurredAt.get.nanos) shouldBe occurredAt.toSecondsAndNanos
  }

  private val validName = Some(ProtoUserAccountName("Taro", "Yamada"))
  private val validNewName = Some(ProtoUserAccountName("Jiro", "Yamada"))
  private val validEmail = "taro.yamada@example.com"
  private val validOccurredAt = Some(Timestamp(1710000000L, 123456789))
  private val tooLongName = "a" * 257

  private def validCreatedPayload: UserAccountEvent_Created_V1 =
    UserAccountEvent_Created_V1(
      eventId = DomainEventId.generate().asString,
      userAccountId = UserAccountId.generate().asString,
      userName = validName,
      emailAddress = validEmail,
      occurredAt = validOccurredAt
    )

  private def validRenamedPayload: UserAccountEvent_Renamed_V1 =
    UserAccountEvent_Renamed_V1(
      eventId = DomainEventId.generate().asString,
      userAccountId = UserAccountId.generate().asString,
      oldName = validName,
      newName = validNewName,
      occurredAt = validOccurredAt
    )

  private def validDeletedPayload: UserAccountEvent_Deleted_V1 =
    UserAccountEvent_Deleted_V1(
      eventId = DomainEventId.generate().asString,
      userAccountId = UserAccountId.generate().asString,
      occurredAt = validOccurredAt
    )

  private def envelopeBytes(
    eventTypeName: String,
    payload: Array[Byte],
    userAccountId: String): Array[Byte] =
    UserAccountEvent_Envelope(
      userAccountId = userAccountId,
      eventTypeName = eventTypeName,
      eventTypeVersion = "V1",
      payload = ByteString.copyFrom(payload),
      occurredAt = validOccurredAt
    ).toByteArray

  private def bytesOf(p: UserAccountEvent_Created_V1): Array[Byte] =
    envelopeBytes("UserAccountEvent.Created", p.toByteArray, p.userAccountId)

  private def bytesOf(p: UserAccountEvent_Renamed_V1): Array[Byte] =
    envelopeBytes("UserAccountEvent.Renamed", p.toByteArray, p.userAccountId)

  private def bytesOf(p: UserAccountEvent_Deleted_V1): Array[Byte] =
    envelopeBytes("UserAccountEvent.Deleted", p.toByteArray, p.userAccountId)

  test("fromBinary should fail with IllegalStateException on Empty event") {
    val empty = UserAccountEvent_Envelope().toByteArray
    val ex = intercept[IllegalStateException] {
      serializer.fromBinary(empty, "")
    }
    ex.getMessage should include("Unexpected event type")
  }

  test("fromBinary of Created should fail with IllegalStateException on invalid eventId") {
    for (badId <- Seq("", "not-a-ulid", "~" * 26)) {
      val bytes = bytesOf(validCreatedPayload.copy(eventId = badId))
      intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
    }
  }

  test("fromBinary of Created should fail with IllegalStateException on invalid userAccountId") {
    for (badId <- Seq("", "not-a-ulid", "~" * 26)) {
      val bytes = bytesOf(validCreatedPayload.copy(userAccountId = badId))
      intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
    }
  }

  test("fromBinary of Created should fail with IllegalStateException when userName is missing") {
    val bytes = bytesOf(validCreatedPayload.copy(userName = None))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Created should fail with IllegalStateException on invalid firstName") {
    val bytes =
      bytesOf(
        validCreatedPayload.copy(userName = Some(ProtoUserAccountName(tooLongName, "Yamada"))))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Created should fail with IllegalStateException on invalid lastName") {
    val bytes =
      bytesOf(validCreatedPayload.copy(userName = Some(ProtoUserAccountName("Taro", tooLongName))))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Created should fail with IllegalStateException on invalid emailAddress") {
    val bytes = bytesOf(validCreatedPayload.copy(emailAddress = "not-an-email"))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test(
    "fromBinary of Created should fail with IllegalStateException on missing or invalid occurredAt") {
    val missing = bytesOf(validCreatedPayload.copy(occurredAt = None))
    intercept[IllegalStateException](serializer.fromBinary(missing, "Envelope"))

    val badNanos =
      bytesOf(validCreatedPayload.copy(occurredAt = Some(Timestamp(1710000000L, 1000000000))))
    intercept[IllegalStateException](serializer.fromBinary(badNanos, "Envelope"))

    val badSeconds =
      bytesOf(validCreatedPayload.copy(occurredAt = Some(Timestamp(Long.MaxValue, 0))))
    intercept[IllegalStateException](serializer.fromBinary(badSeconds, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException on invalid eventId") {
    val bytes = bytesOf(validRenamedPayload.copy(eventId = "not-a-ulid"))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException on invalid userAccountId") {
    val bytes = bytesOf(validRenamedPayload.copy(userAccountId = ""))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException when oldName is missing") {
    val bytes = bytesOf(validRenamedPayload.copy(oldName = None))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException on invalid oldName") {
    val badFirst =
      bytesOf(validRenamedPayload.copy(oldName = Some(ProtoUserAccountName(tooLongName, "Yamada"))))
    intercept[IllegalStateException](serializer.fromBinary(badFirst, "Envelope"))

    val badLast =
      bytesOf(validRenamedPayload.copy(oldName = Some(ProtoUserAccountName("Taro", tooLongName))))
    intercept[IllegalStateException](serializer.fromBinary(badLast, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException when newName is missing") {
    val bytes = bytesOf(validRenamedPayload.copy(newName = None))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Renamed should fail with IllegalStateException on invalid newName") {
    val badFirst =
      bytesOf(validRenamedPayload.copy(newName = Some(ProtoUserAccountName(tooLongName, "Yamada"))))
    intercept[IllegalStateException](serializer.fromBinary(badFirst, "Envelope"))

    val badLast =
      bytesOf(validRenamedPayload.copy(newName = Some(ProtoUserAccountName("Jiro", tooLongName))))
    intercept[IllegalStateException](serializer.fromBinary(badLast, "Envelope"))
  }

  test(
    "fromBinary of Renamed should fail with IllegalStateException on missing or invalid occurredAt") {
    val missing = bytesOf(validRenamedPayload.copy(occurredAt = None))
    intercept[IllegalStateException](serializer.fromBinary(missing, "Envelope"))

    val badNanos =
      bytesOf(validRenamedPayload.copy(occurredAt = Some(Timestamp(1710000000L, 1000000000))))
    intercept[IllegalStateException](serializer.fromBinary(badNanos, "Envelope"))
  }

  test("fromBinary of Deleted should fail with IllegalStateException on invalid eventId") {
    val bytes = bytesOf(validDeletedPayload.copy(eventId = "not-a-ulid"))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test("fromBinary of Deleted should fail with IllegalStateException on invalid userAccountId") {
    val bytes = bytesOf(validDeletedPayload.copy(userAccountId = ""))
    intercept[IllegalStateException](serializer.fromBinary(bytes, "Envelope"))
  }

  test(
    "fromBinary of Deleted should fail with IllegalStateException on missing or invalid occurredAt") {
    val missing = bytesOf(validDeletedPayload.copy(occurredAt = None))
    intercept[IllegalStateException](serializer.fromBinary(missing, "Envelope"))

    val badSeconds =
      bytesOf(validDeletedPayload.copy(occurredAt = Some(Timestamp(Long.MaxValue, 0))))
    intercept[IllegalStateException](serializer.fromBinary(badSeconds, "Envelope"))
  }
}
