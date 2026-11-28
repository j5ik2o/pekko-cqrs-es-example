package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.{
  CreatedSnapshot,
  DeletedSnapshot,
  NotCreatedSnapshot,
  UserAccountSnapshot
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.basic.UserAccountName as ProtoUserAccountName

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.{
  UserAccount as DomainUserAccount,
  UserAccountId as DomainUserAccountId
}
import UserAccountAggregateState.{Created, Deleted, NotCreated}
import org.apache.pekko.serialization.SerializerWithStringManifest

import java.time.DateTimeException

class UserAccountSnapshotSerializer extends SerializerWithStringManifest {

  override def identifier: Int = 20001

  override def manifest(o: AnyRef): String =
    o match {
      case _: NotCreated => "NotCreated"
      case _: Created => "Created"
      case _: Deleted => "Deleted"
    }

  override def toBinary(o: AnyRef): Array[Byte] = {
    val snapshot = o match {
      case NotCreated(id) =>
        UserAccountSnapshot(
          UserAccountSnapshot.State.NotCreated(
            NotCreatedSnapshot(
              userAccountId = id.asString
            )
          )
        )
      case Created(userAccount) =>
        UserAccountSnapshot(
          UserAccountSnapshot.State.Created(
            CreatedSnapshot(
              userAccountId = userAccount.id.asString,
              userName = Some(
                ProtoUserAccountName(
                  userAccount.name.breachEncapsulationOfFirstName.asString,
                  userAccount.name.breachEncapsulationOfLastName.asString
                )
              ),
              emailAddress = userAccount.emailAddress.asString,
              createdAt = {
                val sn = userAccount.createdAt.toSecondsAndNanos
                Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
              },
              updatedAt = {
                val sn = userAccount.updatedAt.toSecondsAndNanos
                Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
              }
            )
          )
        )
      case Deleted(userAccount) =>
        UserAccountSnapshot(
          UserAccountSnapshot.State.Deleted(
            DeletedSnapshot(
              userAccountId = userAccount.id.asString,
              userName = Some(
                ProtoUserAccountName(
                  userAccount.name.breachEncapsulationOfFirstName.asString,
                  userAccount.name.breachEncapsulationOfLastName.asString
                )
              ),
              emailAddress = userAccount.emailAddress.asString,
              createdAt = {
                val sn = userAccount.createdAt.toSecondsAndNanos
                Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
              },
              updatedAt = {
                val sn = userAccount.updatedAt.toSecondsAndNanos
                Some(com.google.protobuf.timestamp.Timestamp(sn._1, sn._2))
              }
            )
          )
        )
    }
    snapshot.toByteArray
  }

  private def timestampToDateTime(field: String, value: Option[Timestamp]): DateTime =
    value match {
      case None =>
        throw new IllegalStateException(s"Missing $field in UserAccountSnapshot")
      case Some(ts) =>
        if (ts.nanos < 0 || ts.nanos > 999999999) {
          throw new IllegalStateException(
            s"Invalid nanos for $field in UserAccountSnapshot: ${ts.nanos}")
        }
        try
          DateTime.fromSecondsAndNanos(ts.seconds, ts.nanos)
        catch {
          case e: DateTimeException =>
            throw new IllegalStateException(
              s"Invalid timestamp for $field in UserAccountSnapshot: ${ts.seconds}",
              e)
          case e: ArithmeticException =>
            throw new IllegalStateException(
              s"Invalid timestamp for $field in UserAccountSnapshot: ${ts.seconds}",
              e)
        }
    }

  private def requireUserName(
    field: String,
    value: Option[ProtoUserAccountName]): ProtoUserAccountName =
    value match {
      case None =>
        throw new IllegalStateException(s"Missing $field in UserAccountSnapshot")
      case Some(v) => v
    }

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef = {
    val snapshot = UserAccountSnapshot.parseFrom(bytes)
    snapshot.state match {
      case UserAccountSnapshot.State.NotCreated(notCreated) =>
        DomainUserAccountId.parseFromString(notCreated.userAccountId) match {
          case Right(id) => NotCreated(id)
          case Left(e) =>
            throw new IllegalStateException(
              s"Invalid userAccountId in NotCreated snapshot: ${e.message}")
        }

      case UserAccountSnapshot.State.Created(created) =>
        val userName = requireUserName("userName", created.userName)
        val userAccount = DomainUserAccount.reconstitute(
          id = created.userAccountId,
          firstName = userName.firstName,
          lastName = userName.lastName,
          emailAddress = created.emailAddress,
          deleted = false,
          createdAt = timestampToDateTime("createdAt", created.createdAt),
          updatedAt = timestampToDateTime("updatedAt", created.updatedAt)
        )
        Created(userAccount)

      case UserAccountSnapshot.State.Deleted(deleted) =>
        val userName = requireUserName("userName", deleted.userName)
        val userAccount = DomainUserAccount.reconstitute(
          id = deleted.userAccountId,
          firstName = userName.firstName,
          lastName = userName.lastName,
          emailAddress = deleted.emailAddress,
          deleted = true,
          createdAt = timestampToDateTime("createdAt", deleted.createdAt),
          updatedAt = timestampToDateTime("updatedAt", deleted.updatedAt)
        )
        Deleted(userAccount)

      case UserAccountSnapshot.State.Empty =>
        throw new IllegalStateException("Unexpected empty state in UserAccountSnapshot")
    }
  }
}
