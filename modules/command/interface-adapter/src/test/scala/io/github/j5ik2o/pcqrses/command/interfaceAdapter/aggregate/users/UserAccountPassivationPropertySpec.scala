package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.typesafe.config.{Config, ConfigFactory}
import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress,
  FirstName,
  GetError,
  LastName,
  UserAccountId,
  UserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users.UserAccountPassivationModel.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.{
  Command,
  CreateSucceeded,
  DeleteSucceeded,
  GetFailed,
  RenameFailed,
  RenameSucceeded
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.test.{ActorSpec, JournalControl}
import org.apache.pekko.actor.testkit.typed.scaladsl.{FishingOutcomes, TestProbe}
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.scalacheck.Gen
import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.util.UUID
import scala.concurrent.duration.*
import scala.util.Try

object UserAccountPassivationPropertySpec {

  val config: Config = ConfigFactory
    .parseString(s"""
      |${JournalControl.PluginConfig}
      |pekko.persistence.snapshot-store {
      |  plugin = "pekko.persistence.snapshot-store.local"
      |  local.dir = "target/snapshot/${UUID.randomUUID()}"
      |}
      |""".stripMargin)
    .withFallback(ConfigFactory.load())

  /**
   * 1回の試行の入力。`msgs` は U から作った任意の列（A・N・S を混ぜ、S は0個から何個でも、任意の位置）。 書き込みと復元の遅れも入力に含め、persist
   * や復元の途中に停止やコマンドが stash に入る形を作る。
   */
  final case class Scenario(
    id: UserAccountId,
    msgs: Vector[Msg],
    writeDelay: FiniteDuration,
    replayDelay: FiniteDuration) {
    override def toString: String =
      s"Scenario(id=${show(id)}, write-delay=$writeDelay, replay-delay=$replayDelay, msgs=[${msgs.map(show).mkString(", ")}])"
  }

  /** P5 の1回の試行の入力：Deleted にする Create と、その後に流す列 */
  final case class DeletedScenario(create: Msg.Create, msgs: Vector[Msg]) {
    override def toString: String =
      s"DeletedScenario(create=${show(create)}, msgs=[${msgs.map(show).mkString(", ")}])"
  }

  /** 生成の範囲は UserAccountGenerators の説明のとおり。列の長さは 1〜20、遅れは 0・20・100 ms と 0・50 ms */
  def scenarioGen(names: Gen[UserAccountName], maxLength: Int): Gen[Scenario] =
    for {
      id <- UserAccountGenerators.userAccountId
      other = UserAccountGenerators.otherIdOf(id)
      namePool <- Gen.listOfN(3, names)
      emailPool <- Gen.listOfN(2, UserAccountGenerators.emailAddress)
      targetId = Gen.frequency(4 -> Gen.const(id), 1 -> Gen.const(other))
      stopId = Gen.oneOf(id, other, StopMessageId)
      msg = Gen.frequency(
        3 -> (for {
          i <- targetId; n <- Gen.oneOf(namePool); e <- Gen.oneOf(emailPool)
        } yield Msg.Create(i, n, e)),
        3 -> (for { i <- targetId; n <- Gen.oneOf(namePool) } yield Msg.Rename(i, n)),
        1 -> targetId.map(Msg.Delete(_)),
        2 -> targetId.map(Msg.Get(_)),
        2 -> stopId.map(Msg.Stop(_))
      )
      length <- Gen.choose(1, maxLength)
      msgs <- Gen.listOfN(length, msg)
      writeDelay <- Gen.oneOf(0.millis, 20.millis, 100.millis)
      replayDelay <- Gen.oneOf(0.millis, 50.millis)
    } yield Scenario(id, msgs.toVector, writeDelay, replayDelay)

  def pid(id: UserAccountId): String = UserAccountAggregate.persistenceId(id).asString

  /** 子が止まったことを、返信と同じ probe に知らせる印 */
  final case class ChildStopped(child: ActorRef[Command])

  def watcher(child: ActorRef[Command], target: ActorRef[Any]): Behavior[Nothing] =
    Behaviors
      .setup[ChildStopped] { context =>
        context.watchWith(child, ChildStopped(child))
        Behaviors.receiveMessage { stopped =>
          target ! stopped
          Behaviors.stopped
        }
      }
      .narrow
}

/**
 * #15 の性質テスト P1〜P5（設計 docs/design/pcee-13-16.md の「PBT の性質（#15）」）。
 *
 * 対象は実物の `UserAccountAggregate`。クラスタは立てず、P1・P4 は Shard の代わりの親（`ShardStandIn`）の下で、 P2・P3・P5 は集約を直に
 * spawn して動かす。journal は `ControlledInmemJournal`（イベントを直列化して復元した ものを保存するので、復元はバイト列を通る）。
 *
 * 縮小：`Scenario` には `Shrink` を用意していない（ScalaCheck の既定 `shrinkAny` で縮小しない）。main では
 * 縮小の1回ごとに「返信が来ない」待ちがかかるため。失敗の出力に試行の入力と seed（Init Seed）が出る。
 */
class UserAccountPassivationPropertySpec
  extends ActorSpec(UserAccountPassivationPropertySpec.config)
  with Matchers
  with ScalaCheckPropertyChecks {
  import UserAccountPassivationPropertySpec.*

  private val replyTimeout = 3.seconds

  private val name = UserAccountName(FirstName("花子"), LastName("鈴木"))
  private val newName = UserAccountName(FirstName("太郎"), LastName("鈴木"))
  private val email = EmailAddress("hanako@example.com")

  /** 期待の件数が揃った後に、余分な返信（重複など）が来ないかを待つ時間 */
  private val extraReplyWait = 200.millis

  /**
   * 列を ShardStandIn に流し、届いた返信を送った順に集める。返信が来なくなったところで止める。
   *
   * 期待の件数が揃ったら、余分な返信（末尾の Get への重複など）が来ないかも `extraReplyWait` だけ待ち、来たものは返信に足す。 足したものは
   * `assertSameReplies` が件数の食い違いとして落とす
   */
  private def runThroughStandIn(scenario: Scenario): (Vector[Msg], Vector[Any], Vector[Any]) = {
    JournalControl.setWriteDelay(pid(scenario.id), scenario.writeDelay)
    JournalControl.setReplayDelay(pid(scenario.id), scenario.replayDelay)
    val probe = createTestProbe[Any]()
    val shard = spawn(ShardStandIn(scenario.id))
    // 最後に同じ ID の Get を足す。どの状態でも A なので、それより前のメッセージがすべて処理されたことの印になる
    val all = scenario.msgs :+ Msg.Get(scenario.id)
    all.foreach(m => shard ! ShardStandIn.Deliver(toCommand(m, probe.ref)))
    val expected = expectedReplies(scenario.id, all)
    val replies = Iterator
      .continually(Try(probe.receiveMessage(replyTimeout)).toOption)
      .take(expected.size)
      .takeWhile(_.isDefined)
      .flatten
      .map(observe)
      .toVector
    val extra =
      if (replies.size < expected.size) Vector.empty
      else
        Iterator
          .continually(Try(probe.receiveMessage(extraReplyWait)).toOption)
          .take(expected.size)
          .takeWhile(_.isDefined)
          .flatten
          .map(observe)
          .toVector
    testKit.stop(shard)
    (all, expected, replies ++ extra)
  }

  /** 送った列と、モデルの答え（返信・返信なし・停止） */
  private def describe(id: UserAccountId, all: Vector[Msg]): String = {
    val outcomes = UserAccountPassivationModel.run(id, all)._2
    all
      .zip(outcomes)
      .zipWithIndex
      .map { case ((m, o), i) => s"  $i: ${show(m)} => $o" }
      .mkString("\n")
  }

  /** 実物の返信とモデルの返信を、送った順で比べる。食い違ったら、最初に食い違った位置と列を短い表記で出す */
  private def assertSameReplies(
    label: String,
    id: UserAccountId,
    all: Vector[Msg],
    expected: Vector[Any],
    actual: Vector[Any]): Assertion =
    if (actual == expected) succeed
    else {
      val firstDiff =
        expected.indices.find(i => actual.lift(i) != Some(expected(i))).getOrElse(expected.size)
      val missing =
        if (actual.size < expected.size)
          s"返信は ${actual.size}/${expected.size} 件で止まった（${actual.size} 件目より後の返信が来ない）"
        else if (actual.size > expected.size)
          s"返信は ${actual.size}/${expected.size} 件（期待より ${actual.size - expected.size} 件多い）"
        else s"返信は ${actual.size}/${expected.size} 件"
      fail(s"""$label: $missing。最初の食い違いは返信の $firstDiff 件目
         |  期待: ${expected.lift(firstDiff).map(showObserved).getOrElse("（なし）")}
         |  実物: ${actual.lift(firstDiff).map(showObserved).getOrElse("（来ない）")}
         |送った列とモデルの答え:
         |${describe(id, all)}""".stripMargin)
    }

  /** 生成した列が、どの形に届いたかの数（性質が空振りしていないことの確かめ。テストの出力に info で出す） */
  private final class Coverage {
    private val counts = scala.collection.mutable.LinkedHashMap.empty[String, Int]
    def count(label: String, hit: Boolean): Unit =
      counts.update(label, counts.getOrElse(label, 0) + (if (hit) 1 else 0))
    def report(): String = counts.map { case (k, v) => s"$k=$v" }.mkString(", ")
  }

  private def classify(coverage: Coverage, id: UserAccountId, all: Vector[Msg]): Unit = {
    val (_, outcomes) = UserAccountPassivationModel.run(id, all)
    val states = all.scanLeft(State.NotCreated: State)((s, m) => step(id, s, m)._1)
    val replies = outcomes.collect { case Outcome.Reply(r) => r }
    val persisted = all.zip(outcomes).map {
      case (_: Msg.Get, _) => false
      case (_, Outcome.Reply(_: RenameFailed)) => false
      case (_, Outcome.Reply(_)) => true
      case _ => false
    }
    coverage.count("試行", hit = true)
    coverage.count("S を含む", outcomes.contains(Outcome.Stopped))
    coverage.count(
      "S の後に返信がある",
      outcomes.dropWhile(_ != Outcome.Stopped).exists(_.isInstanceOf[Outcome.Reply]))
    coverage.count(
      "persist する A の直後に S",
      persisted.zip(outcomes.drop(1)).exists { case (p, o) => p && o == Outcome.Stopped })
    coverage.count(
      "persist する A の直後に N",
      persisted.zip(outcomes.drop(1)).exists { case (p, o) => p && o == Outcome.NoReply })
    coverage.count("N を含む", outcomes.contains(Outcome.NoReply))
    coverage.count("RenameFailed", replies.exists(_.isInstanceOf[RenameFailed]))
    coverage.count("GetFailed", replies.exists(_.isInstanceOf[GetFailed]))
    coverage.count("Deleted に届く", states.contains(State.Deleted))
    coverage.count(
      "Deleted の違う ID の Get",
      all.zip(states).exists {
        case (Msg.Get(i), State.Deleted) => i != id
        case _ => false
      })
  }

  private def assertReplies(scenario: Scenario): Assertion = {
    val (all, expected, actual) = runThroughStandIn(scenario)
    assertSameReplies(
      s"write-delay=${scenario.writeDelay} replay-delay=${scenario.replayDelay}",
      scenario.id,
      all,
      expected,
      actual)
    val expectedSeqNr = expectedPersistedCount(scenario.id, all)
    val actualSeqNr = JournalControl.highestWrittenSequenceNr(pid(scenario.id))
    withClue(
      s"write-delay=${scenario.writeDelay} replay-delay=${scenario.replayDelay}: " +
        s"Journal 最大シーケンス番号がモデルの永続化件数と一致しない\n" +
        s"送った列とモデルの答え:\n${describe(scenario.id, all)}\n"
    ) {
      actualSeqNr shouldBe expectedSeqNr
    }
  }

  /**
   * 性質テストの失敗を、文面だけの失敗に包み直す。ScalaTest の性質の失敗の例外は、生成した値や表の行（関数を含む）を 抱えていて直列化できず、sbt の fork（`Test /
   * fork := true`）とのやりとりが壊れてテストの実行が止まるため。 文面には生成した値と Init Seed が入っている。
   */
  private def reportPlainly(body: => Assertion): Assertion =
    try body
    catch {
      case e: org.scalatest.exceptions.TestFailedException => fail(e.getMessage)
    }

  /** probe から1件受ける。来なければ、何を待っていたかを書いて落とす */
  private def receiveOrFail(probe: TestProbe[Any], waitingFor: => String): Any =
    Try(probe.receiveMessage(replyTimeout)).getOrElse(fail(s"$waitingFor（${replyTimeout} 待って来ない）"))

  "UserAccountAggregate の停止（#15）" - {

    // P1（main で赤）：U の任意の列で、返信は送った順に、モデルが返信と答えたものにちょうど1つずつ届く。
    // S より後のメッセージは、新しい incarnation が応える。
    // Quint：passivationBTest の bIdleRecoversTest・bNoDualWriterTest・bCommandAndStopStashedTest の形を含む。
    // 押さえる不変条件は noWedge（停止の後に溜めたコマンドが詰まらない）と noLostReply（子が止まる前に返信する）。
    // main では子が Stop を処理しないので、ShardStandIn が Passivating のまま溜め続け、最初の S より後に返信が来ない
    // （passivationMainTest の mainWedgesAfterIdleTest・mainRepliesThenWedgesTest と同じ詰まり）。
    "P1: 列の応答と順序がモデルと一致する" in {
      val coverage = new Coverage
      reportPlainly {
        forAll(
          scenarioGen(UserAccountGenerators.userAccountName, maxLength = 20),
          minSuccessful(50)) { scenario =>
          classify(coverage, scenario.id, scenario.msgs :+ Msg.Get(scenario.id))
          assertReplies(scenario)
        }
      }
      info(coverage.report())
    }

    // P4（main で赤）：Unicode の名・姓（上限 256 ちょうどを含む）と上限 100 ちょうどのメールアドレスで作り、
    // 停止して起こし直した後の Get が、停止の前のモデルの状態と一致する。復元するイベントは直列化を通る。
    // Quint：bIdleRecoversTest（停止の後に起こし直して応答する）。不変条件 noWedge。
    "P4: 停止して起こし直した後の Get が、停止の前の状態と一致する" in {
      val gen = for {
        id <- UserAccountGenerators.userAccountId
        name <- UserAccountGenerators.userAccountName
        email <- UserAccountGenerators.emailAddress
        renames <- Gen.listOf(UserAccountGenerators.userAccountName).map(_.take(4))
        delete <- Gen.oneOf(true, false)
        writeDelay <- Gen.oneOf(0.millis, 20.millis)
      } yield {
        val history = Msg.Create(id, name, email) +: renames.map(Msg.Rename(id, _)).toVector
        Scenario(
          id,
          (if (delete) history :+ Msg.Delete(id) else history) :+ Msg.Stop(StopMessageId),
          writeDelay,
          0.millis)
      }
      reportPlainly {
        forAll(gen, minSuccessful(30))(scenario => assertReplies(scenario))
      }
    }

    // P2（守り、main で緑）：N の各コマンドを1つだけ流す固定例。返信が来ず、状態は変わらず、集約は生きている。
    // ID の違うコマンドは Sharding の経路では届かないが、集約の単体の性質として確かめる。
    // Quint：対応する筋書きは無い。模型は N のコマンドと集約の状態を外している（設計の「模型の範囲」）。
    "P2: 受理しないコマンドには返信せず、状態を変えず、集約は生き続ける" in {
      type Mk = (UserAccountId, UserAccountId) => Msg
      val notCreated = Vector.empty[Msg]
      val created: UserAccountId => Vector[Msg] = id => Vector(Msg.Create(id, name, email))
      val deleted: UserAccountId => Vector[Msg] = id => created(id) :+ Msg.Delete(id)
      val cases = Table[String, UserAccountId => Vector[Msg], Mk](
        ("状態とコマンド", "下ごしらえ", "N のコマンド"),
        ("NotCreated × Rename（同じ ID）", _ => notCreated, (id, _) => Msg.Rename(id, newName)),
        ("NotCreated × Delete（同じ ID）", _ => notCreated, (id, _) => Msg.Delete(id)),
        ("NotCreated × Create（違う ID）", _ => notCreated, (_, o) => Msg.Create(o, name, email)),
        ("NotCreated × Rename（違う ID）", _ => notCreated, (_, o) => Msg.Rename(o, newName)),
        ("NotCreated × Delete（違う ID）", _ => notCreated, (_, o) => Msg.Delete(o)),
        ("NotCreated × Get（違う ID）", _ => notCreated, (_, o) => Msg.Get(o)),
        ("Created × Create（同じ ID）", created, (id, _) => Msg.Create(id, newName, email)),
        ("Created × Create（違う ID）", created, (_, o) => Msg.Create(o, newName, email)),
        ("Created × Rename（違う ID）", created, (_, o) => Msg.Rename(o, newName)),
        ("Created × Delete（違う ID）", created, (_, o) => Msg.Delete(o)),
        ("Created × Get（違う ID）", created, (_, o) => Msg.Get(o)),
        ("Deleted × Create（同じ ID）", deleted, (id, _) => Msg.Create(id, newName, email)),
        ("Deleted × Rename（同じ ID）", deleted, (id, _) => Msg.Rename(id, newName)),
        ("Deleted × Delete（同じ ID）", deleted, (id, _) => Msg.Delete(id)),
        ("Deleted × Create（違う ID）", deleted, (_, o) => Msg.Create(o, newName, email)),
        ("Deleted × Rename（違う ID）", deleted, (_, o) => Msg.Rename(o, newName)),
        ("Deleted × Delete（違う ID）", deleted, (_, o) => Msg.Delete(o))
      )
      reportPlainly(forAll(cases) { (label, setup, mk) =>
        val id = UserAccountId.generate()
        val other = UserAccountGenerators.otherIdOf(id)
        val n = mk(id, other)
        val (stateBefore, outcomes) = UserAccountPassivationModel.run(id, setup(id) :+ n)
        withClue(s"$label: モデルが N と分けていない: ")(outcomes.last shouldBe Outcome.NoReply)
        // 状態ごとに必ず A になるコマンド：生きていることの確かめ
        val alive = stateBefore match {
          case State.NotCreated => Msg.Create(id, name, email)
          case State.Created(_, _) => Msg.Rename(id, newName)
          case State.Deleted => Msg.Get(other)
        }
        val all = setup(id) :+ n :+ Msg.Get(id) :+ alive
        val expected = expectedReplies(id, all)
        val probe = createTestProbe[Any]()
        val aggregate = spawn(UserAccountAggregate(id))
        all.foreach(m => aggregate ! toCommand(m, probe.ref))
        // 1つの probe に送った順で届くので、N の返信があれば続く Get の返信より前に現れて一致しない
        val actual = Iterator
          .continually(Try(probe.receiveMessage(replyTimeout)).toOption)
          .take(expected.size)
          .takeWhile(_.isDefined)
          .flatten
          .map(observe)
          .toVector
        assertSameReplies(label, id, all, expected, actual)
        probe.expectNoMessage(200.millis)
        testKit.stop(aggregate)
        succeed
      })
    }

    // P3（main で赤）：起こりうる「状態 × 相」のすべてで、停止メッセージを送ると子は止まる。
    // persist の途中なら、そのコマンドの返信も届く（返信を失わない）。
    // Quint：待ち＝bIdleRecoversTest、復元の途中＝bStopDuringRecoveryTest、persist の途中＝bStopDuringPersistTest。
    // 押さえる不変条件は noWedge（停止が処理されずに消えない）と noLostReply（persist 中の1件の返信を失わない）。
    // main では子が Stop を処理しないので、どの組でも Terminated が来ない。
    "P3: どの状態・相でも、停止メッセージで子が止まる" in {
      enum Phase {
        case Idle
        case Recovering
        case Persisting(command: UserAccountId => Msg, reply: UserAccountId => Any)
      }
      val created: UserAccountId => Vector[Msg] = id => Vector(Msg.Create(id, name, email))
      val deleted: UserAccountId => Vector[Msg] = id => created(id) :+ Msg.Delete(id)
      val cases = Table[String, UserAccountId => Vector[Msg], Phase](
        ("状態 × 相", "下ごしらえ", "相"),
        ("NotCreated × 待ち", _ => Vector.empty, Phase.Idle),
        ("NotCreated × 復元の途中", _ => Vector.empty, Phase.Recovering),
        (
          "NotCreated × Create の persist の途中",
          _ => Vector.empty,
          Phase.Persisting(Msg.Create(_, name, email), CreateSucceeded(_))),
        ("Created × 待ち", created, Phase.Idle),
        ("Created × 復元の途中", created, Phase.Recovering),
        (
          "Created × Rename の persist の途中",
          created,
          Phase.Persisting(Msg.Rename(_, newName), RenameSucceeded(_))),
        (
          "Created × Delete の persist の途中",
          created,
          Phase.Persisting(Msg.Delete(_), DeleteSucceeded(_))),
        ("Deleted × 待ち", deleted, Phase.Idle),
        ("Deleted × 復元の途中", deleted, Phase.Recovering)
      )
      reportPlainly(forAll(cases) { (label, setup, phase) =>
        val id = UserAccountId.generate()
        val probe = createTestProbe[Any]()
        // 下ごしらえ：1つ目の世代で状態を作り、testKit.stop で止める（Stop は検査の1回だけに使う）
        val first = spawn(UserAccountAggregate(id))
        val prepared = setup(id)
        prepared.foreach(m => first ! toCommand(m, probe.ref))
        expectedReplies(id, prepared).foreach { r =>
          observe(receiveOrFail(probe, s"$label: 下ごしらえの返信 ${showObserved(r)}")) shouldBe r
        }
        testKit.stop(first)

        phase match {
          case Phase.Recovering => JournalControl.setReplayDelay(pid(id), 1.second)
          case Phase.Persisting(_, _) => JournalControl.setWriteDelay(pid(id), 500.millis)
          case Phase.Idle => ()
        }
        val aggregate = spawn(UserAccountAggregate(id))
        spawn(watcher(aggregate, probe.ref))
        phase match {
          case Phase.Idle =>
            // 復元が済んで待ちに入ったことを、Get の返信で確かめてから止める
            aggregate ! toCommand(Msg.Get(id), probe.ref)
            receiveOrFail(probe, s"$label: 下ごしらえの Get の返信")
            aggregate ! toCommand(Msg.Stop(StopMessageId), probe.ref)
            receiveOrFail(probe, s"$label: Stop の後に子が止まらない") shouldBe ChildStopped(aggregate)
          case Phase.Recovering =>
            aggregate ! toCommand(Msg.Stop(StopMessageId), probe.ref)
            receiveOrFail(probe, s"$label: 復元の途中の Stop の後に子が止まらない") shouldBe
              ChildStopped(aggregate)
          case Phase.Persisting(command, reply) =>
            aggregate ! toCommand(command(id), probe.ref)
            aggregate ! toCommand(Msg.Stop(StopMessageId), probe.ref)
            receiveOrFail(probe, s"$label: persist の途中の Stop の前に受けたコマンドの返信が来ない") shouldBe
              reply(id)
            receiveOrFail(probe, s"$label: persist の途中の Stop の後に子が止まらない") shouldBe
              ChildStopped(aggregate)
        }
        testKit.stop(aggregate)
        succeed
      })
    }

    // P5（守り、main で緑）：Deleted で U のどのメッセージを流しても、journal の最大のシーケンス番号は増えない。
    // P3 の組に「Deleted × persist の途中」が無いことの裏付け。
    // Quint：対応する筋書きは無い（模型は集約の状態を外している）。P3 の網羅の前提を、ここで実物に対して確かめる。
    "P5: Deleted ではどのメッセージでも journal に書かない" in {
      val gen = for {
        id <- UserAccountGenerators.userAccountId
        other = UserAccountGenerators.otherIdOf(id)
        targetId = Gen.oneOf(id, other)
        msg = Gen.oneOf(
          for {
            i <- targetId; n <- UserAccountGenerators.userAccountName
            e <- UserAccountGenerators.emailAddress
          } yield Msg.Create(i, n, e),
          for { i <- targetId; n <- UserAccountGenerators.userAccountName } yield Msg.Rename(i, n),
          targetId.map(Msg.Delete(_)),
          targetId.map(Msg.Get(_)),
          Gen.oneOf(id, other, StopMessageId).map(Msg.Stop(_))
        )
        length <- Gen.choose(1, 10)
        msgs <- Gen.listOfN(length, msg)
        created <- UserAccountGenerators.userAccountName
        createdEmail <- UserAccountGenerators.emailAddress
      } yield DeletedScenario(Msg.Create(id, created, createdEmail), msgs.toVector)

      reportPlainly(forAll(gen, minSuccessful(30)) { case DeletedScenario(create, msgs) =>
        val id = create.id
        val probe = createTestProbe[Any]()
        val aggregate = spawn(UserAccountAggregate(id))
        aggregate ! toCommand(create, probe.ref)
        receiveOrFail(probe, "下ごしらえの CreateSucceeded") shouldBe CreateSucceeded(id)
        aggregate ! toCommand(Msg.Delete(id), probe.ref)
        receiveOrFail(probe, "下ごしらえの DeleteSucceeded") shouldBe DeleteSucceeded(id)
        val before = JournalControl.highestWrittenSequenceNr(pid(id))
        // 記録が空振りしていないこと：Create と Delete の2件を書いている
        before shouldBe 2L
        spawn(watcher(aggregate, probe.ref))
        // 印の Get：Deleted の Get は ID を問わず返信する。Stop で止まったときは ChildStopped が印になる
        val marker = UserAccountGenerators.otherIdOf(UserAccountGenerators.otherIdOf(id))
        (msgs :+ Msg.Get(marker)).foreach(m => aggregate ! toCommand(m, probe.ref))
        probe.fishForMessage(replyTimeout) {
          case GetFailed(`marker`, GetError.NotFound) | ChildStopped(_) => FishingOutcomes.complete
          case _ => FishingOutcomes.continueAndIgnore
        }
        withClue(s"${msgs.map(show).mkString(", ")}: ") {
          JournalControl.highestWrittenSequenceNr(pid(id)) shouldBe before
        }
        testKit.stop(aggregate)
        succeed
      })
    }
  }
}
