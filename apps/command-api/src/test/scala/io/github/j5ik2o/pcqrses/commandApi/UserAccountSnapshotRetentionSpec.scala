package io.github.j5ik2o.pcqrses.commandApi

import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.domain.users.UserAccountEvent.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users.UserAccountAggregateState.{
  Created,
  Deleted,
  NotCreated
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.persistence.PersistentRepr
import org.apache.pekko.persistence.serialization.Snapshot
import org.apache.pekko.serialization.SerializationExtension
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  DeleteItemRequest,
  GetItemRequest,
  QueryRequest,
  ScanRequest
}

import java.net.URI
import java.time.Duration
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

object UserAccountSnapshotRetentionSpec {
  private[commandApi] case class Decoded(
    kind: String,
    id: UserAccountId,
    name: Option[UserAccountName])

  // 公開 Stop を確認し、基表と GSI を検査した後から、再起動後の最初の Get 応答までを記録する。
  // デコードされた行とその区間は分かるが、個々のイベントへの applyEvent 呼び出しは観測しない。
  private[commandApi] object RecoveryDecodes {
    private var target: Option[UserAccountId] = None
    private val decoded = ArrayBuffer.empty[Decoded]

    def record(value: Decoded): Unit = synchronized {
      if (target.contains(value.id)) decoded += value
    }

    def observe[A](id: UserAccountId)(recover: => A): (A, Vector[Decoded]) = {
      synchronized {
        require(target.isEmpty)
        decoded.clear()
        target = Some(id)
      }
      try {
        val reply = recover
        synchronized {
          target = None
          (reply, decoded.toVector)
        }
      } finally
        synchronized {
          target = None
        }
    }
  }
}

class RetentionObservedEventSerializer extends UserAccountEventSerializer {
  import UserAccountSnapshotRetentionSpec.{Decoded, RecoveryDecodes}

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef = {
    val event = super.fromBinary(bytes, manifest)
    val decoded = event.asInstanceOf[UserAccountEvent] match {
      case Created_V1(_, id, name, _, _) => Decoded("Created_V1", id, Some(name))
      case Renamed_V1(_, id, _, name, _) => Decoded("Renamed_V1", id, Some(name))
      case Deleted_V1(_, id, _) => Decoded("Deleted_V1", id, None)
    }
    RecoveryDecodes.record(decoded)
    event
  }
}

class RetentionObservedSnapshotSerializer extends UserAccountSnapshotSerializer {
  import UserAccountSnapshotRetentionSpec.{Decoded, RecoveryDecodes}

  override def fromBinary(bytes: Array[Byte], manifest: String): AnyRef = {
    val snapshot = super.fromBinary(bytes, manifest)
    val decoded = snapshot.asInstanceOf[UserAccountAggregateState] match {
      case NotCreated(id) => Decoded("NotCreated", id, None)
      case Created(user) => Decoded("Created", user.id, Some(user.name))
      case Deleted(user) => Decoded("Deleted", user.id, Some(user.name))
    }
    RecoveryDecodes.record(decoded)
    snapshot
  }
}

/**
 * PPD_SNAPSHOT_RETENTION_IT=true で実行する。 tools/dynamodb-setup の Journal、JournalHead、Snapshot 定義で、専用の
 * DynamoDB Local に空のテーブルを作る。 command-api の journal / snapshot の接続先を同じループバック URL に設定する。
 */
class UserAccountSnapshotRetentionSpec extends AnyFunSuite with Matchers with Eventually {
  import UserAccountSnapshotRetentionSpec.{Decoded, RecoveryDecodes}

  private val replyTimeout = 15.seconds
  private val journalPlugin = "j5ik2o.dynamo-db-journal"
  private val snapshotPlugin = "j5ik2o.dynamo-db-snapshot"
  private val email = EmailAddress("retention@example.com")

  private def name(sequenceNr: Int): UserAccountName =
    UserAccountName(FirstName(s"U$sequenceNr"), LastName("Retention"))

  private def fields(user: UserAccount) =
    (user.id, user.name, user.emailAddress, user.createdAt, user.updatedAt)

  private class Store(db: DynamoDbClient, kit: ActorTestKit) {
    private type Row = java.util.Map[String, AttributeValue]

    private val config = kit.system.settings.config
    private val journal = config.getConfig(journalPlugin)
    private val snapshots = config.getConfig(snapshotPlugin)
    private val journalTable = journal.getString("table-name")
    private val headTable = journal.getString("head.table-name")
    private val snapshotTable = snapshots.getString("table-name")
    private val serialization = SerializationExtension(kit.system.classicSystem)

    def assertIsolated(): Unit = {
      config.getString("pekko.persistence.journal.plugin") shouldBe journalPlugin
      config.getString("pekko.persistence.snapshot-store.plugin") shouldBe snapshotPlugin
      journal.getBoolean("head.enabled") shouldBe true
      val tables = Set(journalTable, headTable, snapshotTable)
      tables.size shouldBe 3
      tables.foreach { table =>
        withClue(s"試験専用の空テーブル $table: ") {
          db.scan(ScanRequest.builder().tableName(table).limit(1).consistentRead(true).build())
            .items()
            .asScala shouldBe empty
        }
      }
    }

    private def sequenceNr(row: Row): Int = row.get("sequence-nr").n().toInt

    private def baseRows(table: String, pid: String): Vector[Row] =
      db.scanPaginator(
        ScanRequest
          .builder()
          .tableName(table)
          .consistentRead(true)
          .filterExpression("#pid = :pid")
          .expressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
          .expressionAttributeValues(Map(":pid" -> AttributeValue.fromS(pid)).asJava)
          .build()
      ).items()
        .iterator()
        .asScala
        .toVector
        .sortBy(sequenceNr)

    def assertJournal(pid: String, last: Int): Unit =
      withClue(s"$pid Journal/JournalHead at $last: ") {
        baseRows(journalTable, pid).map(sequenceNr) shouldBe (1 to last).toVector
        val head = db
          .getItem(
            GetItemRequest
              .builder()
              .tableName(headTable)
              .consistentRead(true)
              .key(Map("persistence-id" -> AttributeValue.fromS(pid)).asJava)
              .build())
          .item()
        head.asScala should not be empty
        sequenceNr(head) shouldBe last
      }

    def assertSnapshots(pid: String, at: Int, expected: Vector[Int]): Unit = {
      val actual = baseRows(snapshotTable, pid).map(sequenceNr)
      withClue(s"$pid Snapshot 基表 seq=$at expected=$expected actual=$actual: ") {
        actual shouldBe expected
      }
    }

    def event(pid: String, at: Int): UserAccountEvent = {
      val row = baseRows(journalTable, pid)
        .find(sequenceNr(_) == at)
        .getOrElse(fail(s"$pid Journal 行 $at がない"))
      serialization
        .deserialize(row.get("message").b().asByteArray(), classOf[PersistentRepr])
        .get
        .payload
        .asInstanceOf[UserAccountEvent]
    }

    private def snapshotRow(pid: String, at: Int): Row =
      baseRows(snapshotTable, pid)
        .find(sequenceNr(_) == at)
        .getOrElse(fail(s"$pid Snapshot 行 $at がない"))

    def snapshot(pid: String, at: Int): UserAccountAggregateState =
      serialization
        .deserialize(snapshotRow(pid, at).get("snapshot").b().asByteArray(), classOf[Snapshot])
        .get
        .data
        .asInstanceOf[UserAccountAggregateState]

    def removeLatestAt4000(pid: String): Unit = {
      val row = snapshotRow(pid, 4000)
      row.get("persistence-id").s() shouldBe pid
      sequenceNr(row) shouldBe 4000
      // ID と番号を確かめたスナップショット1行だけを取り除く。
      db.deleteItem(
        DeleteItemRequest
          .builder()
          .tableName(snapshotTable)
          .key(Map("pkey" -> row.get("pkey"), "skey" -> row.get("skey")).asJava)
          .build())
    }

    private def indexQuery(table: String, index: String, pid: String): QueryRequest.Builder =
      QueryRequest
        .builder()
        .tableName(table)
        .indexName(index)
        .keyConditionExpression("#pid = :pid")
        .expressionAttributeNames(Map("#pid" -> "persistence-id").asJava)
        .expressionAttributeValues(Map(":pid" -> AttributeValue.fromS(pid)).asJava)

    private def snapshotQuery(pid: String): QueryRequest.Builder =
      indexQuery(snapshotTable, snapshots.getString("get-snapshot-rows-index-name"), pid)

    private def visible(rows: java.util.List[Row]): Vector[(String, Int)] =
      rows.asScala.toVector.map(row => (row.get("persistence-id").s(), sequenceNr(row)))

    def awaitDeletionCandidate(pid: String, candidate: Int): Unit =
      eventually(timeout(Span(20, Seconds)), interval(Span(100, Millis))) {
        val page = db.query(snapshotQuery(pid).build())
        val seen = visible(page.items())
        withClue(s"Snapshot GSI 削除の前提 $pid seq=$candidate、最後の可視行 $seen: ") {
          page.lastEvaluatedKey().asScala shouldBe empty
          seen should contain(pid -> candidate)
        }
      }

    def awaitLatestSnapshot(pid: String, expected: Int): Unit =
      eventually(timeout(Span(20, Seconds)), interval(Span(100, Millis))) {
        val page = db.query(snapshotQuery(pid).scanIndexForward(false).limit(1).build())
        val seen = visible(page.items())
        withClue(s"Snapshot GSI 復元の前提 $pid latest=$expected、最後の可視行 $seen: ") {
          seen shouldBe Vector(pid -> expected)
        }
      }

    def awaitJournalRange(pid: String, first: Int, last: Int): Unit = {
      val request = indexQuery(journalTable, journal.getString("get-journal-rows-index-name"), pid)
        .keyConditionExpression("#pid = :pid AND #seq BETWEEN :first AND :last")
        .expressionAttributeNames(Map("#pid" -> "persistence-id", "#seq" -> "sequence-nr").asJava)
        .expressionAttributeValues(
          Map(
            ":pid" -> AttributeValue.fromS(pid),
            ":first" -> AttributeValue.fromN(first.toString),
            ":last" -> AttributeValue.fromN(last.toString)).asJava)
        .build()
      val expected = (first to last).toVector
      eventually(timeout(Span(20, Seconds)), interval(Span(100, Millis))) {
        val rows = db.queryPaginator(request).items().iterator().asScala.toVector
        val numbers = rows.map(sequenceNr)
        val seenIds = rows.map(_.get("persistence-id").s()).distinct
        val missing = expected.diff(numbers)
        val extra = numbers.diff(expected)
        withClue(s"Journal GSI 復元の前提 $pid seq=$first..$last、" +
          s"最後の可視 ID=$seenIds 範囲=${numbers.headOption}..${numbers.lastOption} 件数=${numbers.size} " +
          s"欠落(先頭10件)=${missing.take(10)} 余分・重複(先頭10件)=${extra.take(10)}: ") {
          seenIds shouldBe Vector(pid)
          (missing, extra) shouldBe (Vector.empty, Vector.empty)
        }
      }
    }
  }

  private class Account(kit: ActorTestKit) {
    val id: UserAccountId = UserAccountId.generate()
    val pid: String = UserAccountAggregate.persistenceId(id).asString
    private var actor: ActorRef[Command] = kit.spawn(UserAccountAggregate(id))
    private val created = kit.createTestProbe[CreateReply]()
    private val renamed = kit.createTestProbe[RenameReply]()
    private val deleted = kit.createTestProbe[DeleteReply]()
    private val got = kit.createTestProbe[GetReply]()

    def create(): Unit = {
      actor ! Create(id, name(1), email, created.ref)
      created.expectMessage(replyTimeout, CreateSucceeded(id))
    }

    def rename(at: Int): Unit = {
      actor ! Rename(id, name(at), renamed.ref)
      renamed.expectMessage(replyTimeout, RenameSucceeded(id))
    }

    def rejectSameName(at: Int): Unit = {
      actor ! Rename(id, name(at), renamed.ref)
      renamed.expectMessage(replyTimeout, RenameFailed(id, RenameError.FamilyNameSame))
    }

    def delete(): Unit = {
      actor ! Delete(id, deleted.ref)
      deleted.expectMessage(replyTimeout, DeleteSucceeded(id))
    }

    def get(): GetReply = {
      actor ! Get(id, got.ref)
      got.receiveMessage(replyTimeout)
    }

    def user(): UserAccount = get() match {
      case GetSucceeded(user) => user
      case other => fail(s"$pid Get: $other")
    }

    def stop(): Unit = {
      val stopped = kit.createTestProbe[Command]()
      actor ! Stop(id)
      stopped.expectTerminated(actor, replyTimeout)
    }

    def recover(): (GetReply, Vector[Decoded]) = RecoveryDecodes.observe(id) {
      actor = kit.spawn(UserAccountAggregate(id))
      get()
    }
  }

  private def checkDeleteBoundary(kit: ActorTestKit, store: Store): String = {
    val account = new Account(kit)
    account.create()
    (2 to 999).foreach(account.rename)
    val before = account.user()
    account.delete()
    store.assertJournal(account.pid, 1000)
    store.assertSnapshots(account.pid, 1000, Vector(1000))
    val deletedAt = store.event(account.pid, 1000) match {
      case Deleted_V1(_, id, occurredAt) =>
        id shouldBe account.id
        occurredAt
      case other => fail(s"Delete 境界の Journal 1000番: $other")
    }
    store.snapshot(account.pid, 1000) match {
      case Deleted(user) =>
        fields(user) shouldBe (
          before.id,
          name(999),
          before.emailAddress,
          before.createdAt,
          deletedAt)
      case other => fail(s"Delete 境界の Snapshot 1000番: $other")
    }
    account.get() shouldBe GetFailed(account.id, GetError.NotFound)
    account.stop()
    store.awaitLatestSnapshot(account.pid, 1000)
    store.awaitJournalRange(account.pid, 1, 1000)
    account.recover() shouldBe (
      GetFailed(account.id, GetError.NotFound),
      Vector(Decoded("Deleted", account.id, Some(name(999)))))
    account.stop()
    info("Delete 境界 1000: Deleted_V1、Deleted Snapshot、再起動時のイベントデコード0件")
    account.pid
  }

  private def checkRecovery(
    account: Account,
    store: Store,
    before: UserAccount,
    snapshots: Vector[Int]
  ): Unit = {
    val latest = snapshots.last
    store.assertJournal(account.pid, 4001)
    store.assertSnapshots(account.pid, 4001, snapshots)
    store.awaitLatestSnapshot(account.pid, latest)
    store.awaitJournalRange(account.pid, latest + 1, 4001)
    val (reply, decoded) = account.recover()
    reply match {
      case GetSucceeded(user) =>
        user.name shouldBe name(4001)
        fields(user) shouldBe fields(before)
      case other => fail(s"${account.pid} 復元後の Get: $other")
    }
    val expected = Decoded("Created", account.id, Some(name(latest))) +:
      ((latest + 1) to 4001).map(n => Decoded("Renamed_V1", account.id, Some(name(n)))).toVector
    withClue(s"${account.pid} Snapshot $latest・イベント ${latest + 1}..4001 のデコード: ") {
      decoded shouldBe expected
    }
    info(s"Snapshot $latest から再起動。デコードしたイベントは ${latest + 1}..4001")
  }

  test(
    "UserAccountAggregate saves every 1000 events, retains two generations and recovers from both") {
    assume(
      sys.env.get("PPD_SNAPSHOT_RETENTION_IT").contains("true"),
      "set PPD_SNAPSHOT_RETENTION_IT=true with isolated DynamoDB Local tables")

    val appConfig = ConfigFactory.load()
    val endpointKey = "dynamo-db-client.endpoint"
    val endpoint = URI.create(appConfig.getString(s"$journalPlugin.$endpointKey"))
    assert(
      endpoint.getScheme == "http" && endpoint.getHost == "127.0.0.1" && endpoint.getPort > 0,
      "DynamoDB Local に 127.0.0.1 の専用ポートを指定する")
    require(
      URI.create(appConfig.getString(s"$snapshotPlugin.$endpointKey")) == endpoint,
      "Journal と Snapshot に同じ DynamoDB Local を指定する")
    val access = List("FAKE", "264").mkString
    val secret = List("FAKE", "Retention").mkString
    val overrides = Map(
      "pekko.actor.provider" -> "local",
      "pekko.cluster.enabled" -> "false",
      "pekko.actor.serializers.user-account-event" -> classOf[
        RetentionObservedEventSerializer].getName,
      "pekko.actor.serializers.user-account-snapshot" -> classOf[
        RetentionObservedSnapshotSerializer].getName
    ) ++ Vector(journalPlugin, snapshotPlugin).flatMap { plugin =>
      Vector(
        s"$plugin.dynamo-db-client.access-key-id" -> access,
        s"$plugin.dynamo-db-client.secret-access-key" -> secret)
    }
    val config = overrides.foldLeft(appConfig) { case (current, (key, value)) =>
      current.withValue(key, ConfigValueFactory.fromAnyRef(value))
    }
    val db = DynamoDbClient
      .builder()
      .endpointOverride(endpoint)
      .region(Region.AP_NORTHEAST_1)
      .credentialsProvider(
        StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
      .overrideConfiguration(_.apiCallTimeout(Duration.ofSeconds(5)))
      .build()
    try {
      val kit = ActorTestKit("SnapshotRetention", config)
      try {
        val store = new Store(db, kit)
        store.assertIsolated()
        val account = new Account(kit)
        account.create()
        store.assertJournal(account.pid, 1)
        store.assertSnapshots(account.pid, 1, Vector.empty)
        store.event(account.pid, 1) match {
          case Created_V1(_, id, storedName, storedEmail, occurredAt) =>
            (id, storedName, storedEmail) shouldBe (account.id, name(1), email)
            fields(account.user()) shouldBe (id, storedName, storedEmail, occurredAt, occurredAt)
          case other => fail(s"Create の Journal 1番: $other")
        }

        (2 to 999).foreach(account.rename)
        val beforeRejected = account.user()
        account.rejectSameName(999)
        fields(account.user()) shouldBe fields(beforeRejected)
        store.assertJournal(account.pid, 999)
        store.assertSnapshots(account.pid, 999, Vector.empty)
        account.rename(1000)
        store.assertJournal(account.pid, 1000)
        store.assertSnapshots(account.pid, 1000, Vector(1000))

        val otherPid = checkDeleteBoundary(kit, store)
        val checkpoints = Map(
          1001 -> Vector(1000),
          1999 -> Vector(1000),
          2000 -> Vector(1000, 2000),
          2001 -> Vector(1000, 2000),
          2999 -> Vector(1000, 2000),
          3000 -> Vector(2000, 3000),
          3001 -> Vector(2000, 3000),
          3999 -> Vector(2000, 3000),
          4000 -> Vector(3000, 4000),
          4001 -> Vector(3000, 4000)
        )
        for (at <- 1001 to 4001) {
          if (at == 3000 || at == 4000) {
            store.awaitDeletionCandidate(account.pid, at - 2000)
            store.awaitDeletionCandidate(otherPid, 1000)
          }
          account.rename(at)
          checkpoints.get(at).foreach { expected =>
            store.assertJournal(account.pid, at)
            store.assertSnapshots(account.pid, at, expected)
            info(s"seq=$at Snapshot 基表 $expected")
          }
          if (at == 3000 || at == 4000)
            store.assertSnapshots(otherPid, at, Vector(1000))
        }

        val beforeRestart = account.user()
        beforeRestart.name shouldBe name(4001)
        account.stop()
        checkRecovery(account, store, beforeRestart, Vector(3000, 4000))
        account.stop()
        store.removeLatestAt4000(account.pid)
        checkRecovery(account, store, beforeRestart, Vector(3000))

        account.rename(4002)
        store.assertJournal(account.pid, 4002)
        store.assertSnapshots(account.pid, 4002, Vector(3000))
        account.user().name shouldBe name(4002)
        account.stop()
        info("前世代からの回復後に 4002 番を追記")
      } finally kit.shutdownTestKit()
    } finally db.close()
  }
}
