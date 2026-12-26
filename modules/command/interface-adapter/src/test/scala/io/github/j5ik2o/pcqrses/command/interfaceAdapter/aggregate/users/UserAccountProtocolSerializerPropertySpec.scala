package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.ByteString
import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.wire.users.*
import io.github.j5ik2o.pcqrses.command.test.TimestampCases
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorRefResolver
import org.apache.pekko.serialization.SerializationExtension
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import java.io.NotSerializableException
import java.time.Instant
import scala.util.Random

class UserAccountProtocolSerializerPropertySpec extends AnyFunSuite with BeforeAndAfterAll {
  private val kit = ActorTestKit(com.typesafe.config.ConfigFactory.load())
  override def afterAll(): Unit = kit.shutdownTestKit()
  private val id = UserAccountId.from("0" * 26)
  private val name = UserAccountName(FirstName("DummyFirst"), LastName("DummyLast"))
  private val email = EmailAddress("dummy-private@example.org")
  private val create = Create(id, name, email, kit.createTestProbe[CreateReply]().ref)
  private val serializer = SerializationExtension(kit.system)
    .findSerializerFor(create)
    .asInstanceOf[UserAccountProtocolSerializer]
  private val version = serializer.manifest(create)
  private val template = Protocol.parseFrom(serializer.toBinary(create)).getCreate
  private val epoch = TimestampCases.dateTime(Instant.EPOCH)
  private val user = UserAccount(id, name, email, epoch)._1
  private val account = Protocol.parseFrom(serializer.toBinary(GetSucceeded(user))).getGetSucceeded

  private def roundTrip(message: AnyRef): AnyRef = {
    val bytes = serializer.toBinary(message)
    val result = serializer.fromBinary(bytes, serializer.manifest(message))
    assert(result == message)
    assert(serializer.toBinary(result).sameElements(bytes))
    result
  }

  private def reject(op: => Any): Unit = {
    val error = intercept[NotSerializableException](op)
    assert(Option(error.getCause).isEmpty)
    assert(
      !List("DummyFirst", "DummyLast", "dummy-private", "PrivateRef").exists(
        error.getMessage.contains))
  }

  private def decode(c: CreateRequest): AnyRef =
    serializer.fromBinary(Protocol().withCreate(c).toByteArray, version)

  private def decodeAccount(u: Account): AnyRef =
    serializer.fromBinary(Protocol().withGetSucceeded(u).toByteArray, version)

  test("全分岐で値と返信先を保ち、削除後の再削除も失敗する") {
    val random = new Random(TimestampCases.seed)
    val renameRef = kit.createTestProbe[RenameReply]().ref
    val deleteRef = kit.createTestProbe[DeleteReply]().ref
    val getRef = kit.createTestProbe[GetReply]().ref
    def unicode(): String = List
      .fill(random.nextInt(129)) {
        val point = random.nextInt(0x110000 - 0x800)
        Character.toString(if (point < 0xd800) point else point + 0x800)
      }
      .mkString
    for (i <- 0 until 128) {
      val key = UserAccountId.from("0" * 25 + "0123456789ABCDEFGHJKMNPQRSTVWXYZ" (i % 32))
      val n = UserAccountName(FirstName(unicode()), LastName(unicode()))
      val e = EmailAddress("a" * (1 + random.nextInt(95)) + "@b.co")
      val at = TimestampCases.dateTime(
        Instant.ofEpochSecond(random.nextInt().toLong, random.nextInt(1000000000).toLong))
      val original = UserAccount(key, n, e, at)._1
      val u = if (i % 2 == 0) original else original.delete(epoch).toOption.get._1
      List[AnyRef](
        create.copy(id = key, name = n, emailAddress = e),
        Rename(key, n, renameRef),
        Delete(key, deleteRef),
        Get(key, getRef),
        Stop(key),
        CreateSucceeded(key),
        RenameSucceeded(key),
        RenameFailed(key, RenameError.FamilyNameSame),
        DeleteSucceeded(key),
        DeleteFailed(key, DeleteError.AlreadyDeleted),
        GetFailed(key, GetError.NotFound)
      ).foreach(roundTrip)
      val result = roundTrip(GetSucceeded(u)).asInstanceOf[GetSucceeded].value
      assert(result.delete(epoch).isLeft == (i % 2 != 0))
    }
  }

  test("氏名は空、補助文字128個、制御文字、結合文字を保ち、上限超過と欠落を拒否する") {
    for (s <- List("", "𠮷" * 128, "あ" * 256, "e\u0301\n\u0000�"))
      roundTrip(create.copy(name = UserAccountName(FirstName(s), LastName(s))))
    for (s <- List("𠮷" * 129, "a" * 257)) {
      assert(FirstName.parseFromString(s).isLeft && LastName.parseFromString(s).isLeft)
      val bytes = ByteString.copyFromUtf8(s)
      reject(decode(template.withName(template.getName.withFirst(bytes))))
      reject(decode(template.withName(template.getName.withLast(bytes))))
    }
    reject(decode(template.clearName))
    reject(decode(template.withName(template.getName.clearFirst)))
    reject(decode(template.withName(template.getName.clearLast)))
  }

  test("姓名それぞれの全位置で上位・下位の孤立サロゲートを送信時に拒否する") {
    val random = new Random(TimestampCases.seed)
    for (start <- List(0xd800, 0xdc00); offset <- 0 until 1024) {
      val index = offset % 256
      val bad = ("a" * 256).updated(index, (start + offset).toChar)
      def check(s: String): Unit = {
        reject(
          serializer.toBinary(
            create.copy(name = UserAccountName(FirstName(s), LastName("DummyLast")))))
        reject(
          serializer.toBinary(
            create.copy(name = UserAccountName(FirstName("DummyFirst"), LastName(s)))))
      }
      check(bad)
      check(bad.take(index + 1 + random.nextInt(256 - index)))
    }
  }

  test("不正な UTF-8 は置換も入力の漏洩もせず受信時に拒否する") {
    for (bad <- List(List(0x80), List(0xc0, 0xaf), List(0xed, 0xa0, 0x80), List(0xf0, 0x90))) {
      val bytes =
        ByteString.copyFromUtf8("DummyFirst").concat(ByteString.copyFrom(bad.map(_.toByte).toArray))
      reject(decode(template.withName(template.getName.withFirst(bytes))))
      reject(decode(template.withName(template.getName.withLast(bytes))))
    }
  }

  test("両時刻をナノ秒まで保ち、欠落・範囲外・削除フラグ欠落を拒否する") {
    reject(decodeAccount(account.clearDeleted))
    for (value <- TimestampCases.wireTimes) {
      val ts = value.map((s, n) => Timestamp(s, n))
      for (u <- List(account.copy(createdAt = ts), account.copy(updatedAt = ts)))
        if (value.exists(TimestampCases.valid)) {
          val result = decodeAccount(u)
          assert(
            serializer.toBinary(result).sameElements(Protocol().withGetSucceeded(u).toByteArray))
        } else reject(decodeAccount(u))
    }
  }

  test("未対応型、欠損、無効な値、破損した通信データを生値を含めず拒否する") {
    reject(serializer.manifest(None.orNull))
    reject(serializer.manifest("DummyFirst"))
    reject(serializer.toBinary(None.orNull))
    reject(serializer.toBinary("DummyFirst"))
    reject(serializer.toBinary(create.copy(replyTo = None.orNull)))
    reject(serializer.toBinary(create.copy(name = None.orNull)))
    reject(serializer.toBinary(create.copy(id = None.orNull)))
    reject(serializer.toBinary(create.copy(emailAddress = None.orNull)))
    reject(serializer.fromBinary(None.orNull, version))
    reject(serializer.fromBinary(serializer.toBinary(create), "PrivateRef"))
    reject(serializer.fromBinary(serializer.toBinary(create).dropRight(1), version))
    reject(serializer.fromBinary(Array.emptyByteArray, version))
    reject(decode(template.withId("~" * 26)))
    reject(decode(template.withEmail("dummy-private@")))
    reject(decode(template.withEmail("a" * 96 + "@b.co")))
    roundTrip(create.copy(emailAddress = EmailAddress("a" * 95 + "@b.co")))
    val unknown = RenameFailure(id.asString, RenameFailure.Reason.Unrecognized(42))
    reject(serializer.fromBinary(Protocol().withRenameFailed(unknown).toByteArray, version))
    val extended = serializer.toBinary(create) ++ Array[Byte](120, 1)
    assert(serializer.fromBinary(extended, version) == create)
  }

  test("不正な返信先と送受信時の deadLetters を拒否する") {
    val dead = kit.system.deadLetters[CreateReply]
    reject(serializer.toBinary(create.copy(replyTo = dead)))
    reject(decode(template.withReplyTo(ActorRefResolver(kit.system).toSerializationFormat(dead))))
    reject(decode(template.withReplyTo("pekko://other@127.0.0.1:2551/deadLetters")))
    reject(decode(template.withReplyTo("PrivateRef://invalid")))
    reject(decode(template.withReplyTo("")))
  }
}
