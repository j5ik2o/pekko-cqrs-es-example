package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.support.DomainEventId
import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress as DomainEmailAddress,
  FirstName,
  LastName,
  UserAccountEvent as DomainUserAccountEvent,
  UserAccountId as DomainUserAccountId,
  UserAccountName as DomainUserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.basic.UserAccountName as ProtoUserAccountName
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.*
import org.apache.pekko.serialization.SerializerWithStringManifest

class UserAccountEventSerializer extends SerializerWithStringManifest {

  override def identifier: Int = 20002

  // マニフェストはEnvelope内のtype/versionと重複するため固定文字列に統一
  override def manifest(o: AnyRef): String = "Envelope"

  override def toBinary(o: AnyRef): Array[Byte] = {
    val envelope: UserAccountEvent_Envelope = o match {
      case DomainUserAccountEvent.Created_V1(id, entityId, name, emailAddress, occurredAt) =>
        val payload = UserAccountEvent_Created_V1(
          eventId = id.asString,
          userAccountId = entityId.asString,
          userName = Some(
            ProtoUserAccountName(
              name.breachEncapsulationOfFirstName.asString,
              name.breachEncapsulationOfLastName.asString
            )),
          emailAddress = emailAddress.asString,
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )
        UserAccountEvent_Envelope(
          userAccountId = entityId.asString,
          eventTypeName = "UserAccountEvent.Created",
          eventTypeVersion = "V1",
          payload = com.google.protobuf.ByteString.copyFrom(payload.toByteArray),
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )

      case DomainUserAccountEvent.Renamed_V1(id, entityId, oldName, newName, occurredAt) =>
        val payload = UserAccountEvent_Renamed_V1(
          eventId = id.asString,
          userAccountId = entityId.asString,
          oldName = Some(
            ProtoUserAccountName(
              oldName.breachEncapsulationOfFirstName.asString,
              oldName.breachEncapsulationOfLastName.asString
            )),
          newName = Some(
            ProtoUserAccountName(
              newName.breachEncapsulationOfFirstName.asString,
              newName.breachEncapsulationOfLastName.asString
            )),
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )
        UserAccountEvent_Envelope(
          userAccountId = entityId.asString,
          eventTypeName = "UserAccountEvent.Renamed",
          eventTypeVersion = "V1",
          payload = com.google.protobuf.ByteString.copyFrom(payload.toByteArray),
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )

      case DomainUserAccountEvent.Deleted_V1(id, entityId, occurredAt) =>
        val payload = UserAccountEvent_Deleted_V1(
          eventId = id.asString,
          userAccountId = entityId.asString,
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )
        UserAccountEvent_Envelope(
          userAccountId = entityId.asString,
          eventTypeName = "UserAccountEvent.Deleted",
          eventTypeVersion = "V1",
          payload = com.google.protobuf.ByteString.copyFrom(payload.toByteArray),
          occurredAt = {
            val sn = occurredAt.toSecondsAndNanos
            Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
          }
        )
    }
    envelope.toByteArray
  }

  private def parseEventId(value: String): DomainEventId =
    DomainEventId.parseFromString(value) match {
      case Right(v) => v
      case Left(e) =>
        throw new IllegalStateException(s"Invalid eventId in UserAccountEvent: ${e.message}")
    }

  private def parseUserAccountId(value: String): DomainUserAccountId =
    DomainUserAccountId.parseFromString(value) match {
      case Right(v) => v
      case Left(e) =>
        throw new IllegalStateException(s"Invalid userAccountId in UserAccountEvent: ${e.message}")
    }

  private def parseUserAccountName(
    field: String,
    value: Option[ProtoUserAccountName]): DomainUserAccountName =
    value match {
      case None =>
        throw new IllegalStateException(s"Missing $field in UserAccountEvent")
      case Some(protoName) =>
        val firstName = FirstName.parseFromString(protoName.firstName) match {
          case Right(v) => v
          case Left(e) =>
            throw new IllegalStateException(
              s"Invalid $field.firstName in UserAccountEvent: ${e.message}")
        }
        val lastName = LastName.parseFromString(protoName.lastName) match {
          case Right(v) => v
          case Left(e) =>
            throw new IllegalStateException(
              s"Invalid $field.lastName in UserAccountEvent: ${e.message}")
        }
        DomainUserAccountName(firstName, lastName)
    }

  private def parseEmailAddress(value: String): DomainEmailAddress =
    DomainEmailAddress.parseFromString(value) match {
      case Right(v) => v
      case Left(e) =>
        throw new IllegalStateException(s"Invalid emailAddress in UserAccountEvent: ${e.message}")
    }

  private def occurredAtDateTime(value: Option[com.google.protobuf.timestamp.Timestamp]): DateTime =
    value match {
      case None =>
        throw new IllegalStateException("Missing occurredAt in UserAccountEvent")
      case Some(ts) =>
        DateTime.parseFromSecondsAndNanos(ts.seconds, ts.nanos) match {
          case Right(v) => v
          case Left(e) =>
            throw new IllegalStateException(s"Invalid occurredAt in UserAccountEvent: ${e.message}")
        }
    }

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef = {
    val envelope = UserAccountEvent_Envelope.parseFrom(bytes)
    (envelope.eventTypeName, envelope.eventTypeVersion) match {
      case ("UserAccountEvent.Created", "V1") =>
        val value = UserAccountEvent_Created_V1.parseFrom(envelope.payload.toByteArray)
        DomainUserAccountEvent.Created_V1(
          id = parseEventId(value.eventId),
          entityId = parseUserAccountId(value.userAccountId),
          name = parseUserAccountName("userName", value.userName),
          emailAddress = parseEmailAddress(value.emailAddress),
          occurredAt = occurredAtDateTime(value.occurredAt)
        )

      case ("UserAccountEvent.Renamed", "V1") =>
        val value = UserAccountEvent_Renamed_V1.parseFrom(envelope.payload.toByteArray)
        DomainUserAccountEvent.Renamed_V1(
          id = parseEventId(value.eventId),
          entityId = parseUserAccountId(value.userAccountId),
          oldName = parseUserAccountName("oldName", value.oldName),
          newName = parseUserAccountName("newName", value.newName),
          occurredAt = occurredAtDateTime(value.occurredAt)
        )

      case ("UserAccountEvent.Deleted", "V1") =>
        val value = UserAccountEvent_Deleted_V1.parseFrom(envelope.payload.toByteArray)
        DomainUserAccountEvent.Deleted_V1(
          id = parseEventId(value.eventId),
          entityId = parseUserAccountId(value.userAccountId),
          occurredAt = occurredAtDateTime(value.occurredAt)
        )

      case (name, ver) =>
        throw new IllegalStateException(
          s"Unexpected event type: name=$name, version=$ver in UserAccount_Envelope")
    }
  }
}
