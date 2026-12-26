package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.ByteString
import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.wire.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.wire.users.Protocol.Payload
import org.apache.pekko.actor.{ActorPath, ExtendedActorSystem}
import org.apache.pekko.actor.typed.{ActorRef, ActorRefResolver}
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.serialization.SerializerWithStringManifest

import java.io.NotSerializableException
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.control.NonFatal

final class UserAccountProtocolSerializer(system: ExtendedActorSystem)
  extends SerializerWithStringManifest {
  override val identifier: Int = 20003
  private val version = "UserAccount.Protocol.V1"
  private lazy val resolver = ActorRefResolver(system.toTyped)

  override def manifest(o: AnyRef): String = o match {
    case _: Create | _: Rename | _: Delete | _: Get | _: Stop | _: CreateSucceeded |
        _: RenameSucceeded | _: RenameFailed | _: DeleteSucceeded | _: DeleteFailed |
        _: GetSucceeded | _: GetFailed =>
      version
    case _ => invalid("message")
  }

  private final class InvalidField(field: String) extends NotSerializableException(s"$field が不正です")
  private def invalid(field: String): Nothing = throw new InvalidField(field)

  // 外部の例外には入力値が含まれるため、そのメッセージや原因を引き継がない。
  private def checked[A](field: String)(op: => A): A =
    try op
    catch {
      case e: InvalidField => throw e
      case NonFatal(_) => invalid(field)
    }

  private def path[T](ref: ActorRef[T]): String = checked("replyTo") {
    if (ref.path.elements == system.deadLetters.path.elements) invalid("replyTo")
    resolver.toSerializationFormat(ref)
  }

  private def reply[T](value: String): ActorRef[T] = checked("replyTo") {
    val target = ActorPath.fromString(value)
    if (target.elements == system.deadLetters.path.elements) invalid("replyTo")
    val ref = resolver.resolveActorRef[T](value)
    if (ref.toClassic == system.deadLetters) invalid("replyTo")
    ref
  }

  private def encodeName(name: UserAccountName): Option[Name] = checked("name") {
    def bytes(value: String) =
      Some(ByteString.copyFrom(UTF_8.newEncoder().encode(CharBuffer.wrap(value))))
    Some(
      Name(
        bytes(name.breachEncapsulationOfFirstName.asString),
        bytes(name.breachEncapsulationOfLastName.asString)))
  }

  private def decodeName(value: Option[Name]): UserAccountName = checked("name") {
    def text(bytes: Option[ByteString]) =
      UTF_8.newDecoder().decode(bytes.getOrElse(invalid("name")).asReadOnlyByteBuffer()).toString
    val name = value.getOrElse(invalid("name"))
    UserAccountName(FirstName(text(name.first)), LastName(text(name.last)))
  }

  private def timestamp(value: DateTime): Option[Timestamp] = {
    val (seconds, nanos) = value.toSecondsAndNanos
    Some(Timestamp(seconds, nanos))
  }

  private def date(value: Option[Timestamp]): DateTime = {
    val t = value.getOrElse(invalid("timestamp"))
    DateTime.fromSecondsAndNanos(t.seconds, t.nanos)
  }

  override def toBinary(o: AnyRef): Array[Byte] = checked("message") {
    val payload = o match {
      case Create(id, name, email, r) =>
        Payload.Create(CreateRequest(id.asString, encodeName(name), email.asString, path(r)))
      case Rename(id, name, r) =>
        Payload.Rename(RenameRequest(id.asString, encodeName(name), path(r)))
      case Delete(id, r) => Payload.Delete(Request(id.asString, path(r)))
      case Get(id, r) => Payload.Get(Request(id.asString, path(r)))
      case Stop(id) => Payload.Stop(id.asString)
      case CreateSucceeded(id) => Payload.CreateSucceeded(id.asString)
      case RenameSucceeded(id) => Payload.RenameSucceeded(id.asString)
      case RenameFailed(id, RenameError.FamilyNameSame) =>
        Payload.RenameFailed(RenameFailure(id.asString, RenameFailure.Reason.FAMILY_NAME_SAME))
      case DeleteSucceeded(id) => Payload.DeleteSucceeded(id.asString)
      case DeleteFailed(id, DeleteError.AlreadyDeleted) =>
        Payload.DeleteFailed(DeleteFailure(id.asString, DeleteFailure.Reason.ALREADY_DELETED))
      case GetSucceeded(u) =>
        Payload.GetSucceeded(
          Account(
            u.id.asString,
            encodeName(u.name),
            u.emailAddress.asString,
            Some(UserAccount.isDeleted(u)),
            timestamp(u.createdAt),
            timestamp(u.updatedAt)))
      case GetFailed(id, GetError.NotFound) =>
        Payload.GetFailed(GetFailure(id.asString, GetFailure.Reason.NOT_FOUND))
      case _ => invalid("message")
    }
    Protocol(payload).toByteArray
  }

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef = {
    if (manifest != version) invalid("manifest")
    checked("payload") {
      Protocol.parseFrom(bytes).payload match {
        case Payload.Create(c) =>
          Create(
            UserAccountId.from(c.id),
            decodeName(c.name),
            EmailAddress(c.email),
            reply[CreateReply](c.replyTo))
        case Payload.Rename(c) =>
          Rename(UserAccountId.from(c.id), decodeName(c.name), reply[RenameReply](c.replyTo))
        case Payload.Delete(c) => Delete(UserAccountId.from(c.id), reply[DeleteReply](c.replyTo))
        case Payload.Get(c) => Get(UserAccountId.from(c.id), reply[GetReply](c.replyTo))
        case Payload.Stop(id) => Stop(UserAccountId.from(id))
        case Payload.CreateSucceeded(id) => CreateSucceeded(UserAccountId.from(id))
        case Payload.RenameSucceeded(id) => RenameSucceeded(UserAccountId.from(id))
        case Payload.RenameFailed(f) if f.reason == RenameFailure.Reason.FAMILY_NAME_SAME =>
          RenameFailed(UserAccountId.from(f.id), RenameError.FamilyNameSame)
        case Payload.DeleteSucceeded(id) => DeleteSucceeded(UserAccountId.from(id))
        case Payload.DeleteFailed(f) if f.reason == DeleteFailure.Reason.ALREADY_DELETED =>
          DeleteFailed(UserAccountId.from(f.id), DeleteError.AlreadyDeleted)
        case Payload.GetSucceeded(u) =>
          GetSucceeded(
            UserAccount.restore(
              UserAccountId.from(u.id),
              u.deleted.getOrElse(invalid("deleted")),
              decodeName(u.name),
              EmailAddress(u.email),
              date(u.createdAt),
              date(u.updatedAt)))
        case Payload.GetFailed(f) if f.reason == GetFailure.Reason.NOT_FOUND =>
          GetFailed(UserAccountId.from(f.id), GetError.NotFound)
        case _ => invalid("payload")
      }
    }
  }
}
