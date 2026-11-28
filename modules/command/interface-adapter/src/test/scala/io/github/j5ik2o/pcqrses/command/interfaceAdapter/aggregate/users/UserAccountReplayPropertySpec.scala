package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.*
import org.scalacheck.Gen
import org.scalatest.Assertion
import org.scalatest.exceptions.TestFailedException
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import java.time.{LocalDateTime, ZoneOffset}
import scala.collection.mutable

/**
 * #33 の性質 P1〜P4。`whenever`・`suchThat` は使わず、不正な値も組み立てて作る（除外を付けない）。
 *
 * 時刻はゾーンを通さず `LocalDateTime` の全域から作り、端の値と、前に出した時刻の選び直し（重複）を混ぜる。端と重複が実際に出たかを数え、少なければ落とす。
 */
class UserAccountReplayPropertySpec
  extends AnyFreeSpec
  with Matchers
  with ScalaCheckPropertyChecks {
  import UserAccountAggregateState.*
  import UserAccountReplayPropertySpec.*

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 2000)

  /**
   * 性質の失敗を文面だけの失敗に包み直す。性質の失敗の例外は生成した値を抱えていて直列化できず、sbt の fork とのやりとりが壊れるため
   * （`UserAccountPassivationPropertySpec` と同じ）。文面には生成した値と Init Seed が入っている。
   */
  private def reportPlainly(body: => Assertion): Assertion =
    try body
    catch {
      case e: TestFailedException => fail(e.getMessage)
    }

  private def replay(id: UserAccountId, events: Seq[UserAccountEvent]): UserAccountAggregateState =
    events.foldLeft[UserAccountAggregateState](NotCreated(id))(_.applyEvent(_))

  private def userOf(state: UserAccountAggregateState): (UserAccount, Boolean) = state match {
    case Created(user) => (user, false)
    case Deleted(user) => (user, true)
    case NotCreated(id) => fail(s"稼働中の経路が NotCreated で終わった: $id")
  }

  /** 稼働中の経路：振る舞いを順に呼び、受理されたイベントだけを積む。`Deleted` の状態は操作を読み飛ばす */
  private def live(scenario: Scenario): Live = {
    val (created, event) =
      UserAccount(scenario.id, scenario.name, scenario.emailAddress, scenario.createdAt)
    scenario.ops.foldLeft(
      Live(Created(created), Vector(event), rejectedRenames = 0, afterDelete = 0)) {
      case (acc @ Live(Created(user), events, rejected, _), Op.Rename(newName, at)) =>
        user.rename(newName, at) match {
          case Right((renamed, e)) => acc.copy(state = Created(renamed), events = events :+ e)
          case Left(_) => acc.copy(rejectedRenames = rejected + 1)
        }
      case (acc @ Live(Created(user), events, _, _), Op.Delete(at)) =>
        user.delete(at) match {
          case Right((deleted, e)) => acc.copy(state = Deleted(deleted), events = events :+ e)
          case Left(error) => fail(s"Created の利用者の delete が拒否された: $error")
        }
      case (acc, _) => acc.copy(afterDelete = acc.afterDelete + 1)
    }
  }

  private final class Coverage(property: String) {
    private val counts = mutable.LinkedHashMap.empty[String, Int]
    private var cases = 0

    def observe(labels: (String, Boolean)*): Unit = {
      cases += 1
      labels.foreach { (label, hit) =>
        counts.update(label, counts.getOrElse(label, 0) + (if (hit) 1 else 0))
      }
    }

    /** `required` は (ラベル, 最低の割合, 最低の回数)。割合と回数の大きいほうを閾値にする */
    def assertAtLeast(required: (String, Double, Int)*): Unit = {
      info(s"$property: ケース $cases 件 " + counts.map((l, c) => s"$l=$c").mkString(", "))
      val short = required.flatMap { (label, ratio, minimum) =>
        val threshold = math.max(math.ceil(cases * ratio).toInt, minimum)
        val actual = counts.getOrElse(label, 0)
        Option.when(actual < threshold)(s"$label: $actual < $threshold")
      }
      withClue(s"$property の生成器が設計の入力を出していない（ケース $cases 件）: ") {
        short shouldBe empty
      }
    }
  }

  private def observeScenario(coverage: Coverage, result: Live): Unit = {
    val times = result.events.map(_.occurredAt.asLocalDateTime)
    val seconds = times.map(_.toEpochSecond(ZoneOffset.UTC))
    val (user, _) = userOf(result.state)
    coverage.observe(
      "秒の下端" -> seconds.contains(MinSecond),
      "秒の上端" -> seconds.contains(MaxSecond),
      "ナノ秒の0" -> times.exists(_.getNano == 0),
      "ナノ秒の999999999" -> times.exists(_.getNano == MaxNano),
      "ちょうどLocalDateTime.MIN" -> times.contains(LocalDateTime.MIN),
      "ちょうどLocalDateTime.MAX" -> times.contains(LocalDateTime.MAX),
      "同じ時刻" -> (times.distinct.size < times.size),
      "同じ名前への変更の拒否" -> (result.rejectedRenames > 0),
      "削除の後の操作" -> (result.afterDelete > 0),
      "updatedAt<createdAt" -> user.updatedAt.asLocalDateTime.isBefore(
        user.createdAt.asLocalDateTime),
      "長さ256の名前" -> Seq(
        user.name.breachEncapsulationOfFirstName.asString,
        user.name.breachEncapsulationOfLastName.asString).exists(_.length == 256),
      "100文字のメール" -> (user.emailAddress.asString.length == 100),
      "最後がCreated" -> result.state.isInstanceOf[Created],
      "最後がDeleted" -> result.state.isInstanceOf[Deleted]
    )
  }

  private val scenarioRequirements: Seq[(String, Double, Int)] = Seq(
    ("秒の下端", 0.05, 1),
    ("秒の上端", 0.05, 1),
    ("ナノ秒の0", 0.05, 1),
    ("ナノ秒の999999999", 0.05, 1),
    ("ちょうどLocalDateTime.MIN", 0.0, 1),
    ("ちょうどLocalDateTime.MAX", 0.0, 1),
    ("同じ時刻", 0.10, 1),
    ("同じ名前への変更の拒否", 0.05, 1),
    ("削除の後の操作", 0.05, 1),
    ("updatedAt<createdAt", 0.05, 1),
    ("長さ256の名前", 0.0, 1),
    ("100文字のメール", 0.0, 1)
  )

  "UserAccount のリプレイ（#33）" - {

    "P1: 稼働中の状態と、そのイベント列をリプレイした状態が一致し、時刻はイベントの occurredAt" in {
      val coverage = new Coverage("P1")
      reportPlainly {
        forAll(scenario) { s =>
          val result = live(s)
          observeScenario(coverage, result)
          val replayed = replay(s.id, result.events)
          replayed shouldBe result.state
          val (user, _) = userOf(replayed)
          user.createdAt shouldBe result.events.head.occurredAt
          user.updatedAt shouldBe result.events.last.occurredAt
        }
      }
      coverage.assertAtLeast(scenarioRequirements*)
    }

    "P2: 同じイベント列を2回リプレイすると、2つの状態が等しい" in
      reportPlainly {
        forAll(scenario) { s =>
          val events = live(s).events
          replay(s.id, events) shouldBe replay(s.id, events)
        }
      }

    "P3: 稼働中にたどり着いた状態は、その値で reconstitute すると等しい状態に戻り、落ちない" in {
      val coverage = new Coverage("P3")
      reportPlainly {
        forAll(scenario) { s =>
          val result = live(s)
          observeScenario(coverage, result)
          val (user, deleted) = userOf(result.state)
          val stored = Stored.of(user, deleted)
          UserAccount.reconstitute(
            stored.id,
            stored.firstName,
            stored.lastName,
            stored.emailAddress,
            stored.deleted,
            stored.createdAt,
            stored.updatedAt) shouldBe user
        }
      }
      coverage.assertAtLeast(
        (scenarioRequirements ++ Seq(("最後がCreated", 0.10, 1), ("最後がDeleted", 0.10, 1)))*)
    }

    "P4: 届く状態の値から1つの欄だけを規則から外すと、reconstitute は IllegalStateException で落ちる" in {
      val coverage = new Coverage("P4")
      val breached = for {
        s <- scenario
        deleted <- Gen.oneOf(true, false)
        kind <- Gen.oneOf(Breach.values.toSeq)
        stored <- breach(kind, Stored.of(userOf(live(s).state)._1, deleted))
      } yield (kind, stored)
      reportPlainly {
        forAll(breached) { (kind, stored) =>
          coverage.observe(
            (Breach.values.map(b => b.toString -> (b == kind)).toSeq ++
              Seq("deleted=true" -> stored.deleted, "deleted=false" -> !stored.deleted))*)
          intercept[IllegalStateException] {
            UserAccount.reconstitute(
              stored.id,
              stored.firstName,
              stored.lastName,
              stored.emailAddress,
              stored.deleted,
              stored.createdAt,
              stored.updatedAt)
          }
          succeed
        }
      }
      coverage.assertAtLeast(
        (Breach.values.map(b => (b.toString, 0.03, 1)).toSeq ++
          Seq(("deleted=true", 0.10, 1), ("deleted=false", 0.10, 1)))*)
    }
  }
}

object UserAccountReplayPropertySpec {

  val MinSecond: Long = LocalDateTime.MIN.toEpochSecond(ZoneOffset.UTC)
  val MaxSecond: Long = LocalDateTime.MAX.toEpochSecond(ZoneOffset.UTC)
  val MaxNano: Int = 999999999

  private val Crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

  enum Op {
    case Rename(newName: UserAccountName, at: DateTime)
    case Delete(at: DateTime)
  }

  final case class Scenario(
    id: UserAccountId,
    name: UserAccountName,
    emailAddress: EmailAddress,
    createdAt: DateTime,
    ops: List[Op])

  final case class Live(
    state: UserAccountAggregateState,
    events: Vector[UserAccountEvent],
    rejectedRenames: Int,
    afterDelete: Int)

  /** スナップショットに保存される素の値 */
  final case class Stored(
    id: String,
    firstName: String,
    lastName: String,
    emailAddress: String,
    deleted: Boolean,
    createdAt: DateTime,
    updatedAt: DateTime)

  object Stored {
    def of(user: UserAccount, deleted: Boolean): Stored =
      Stored(
        user.id.asString,
        user.name.breachEncapsulationOfFirstName.asString,
        user.name.breachEncapsulationOfLastName.asString,
        user.emailAddress.asString,
        deleted,
        user.createdAt,
        user.updatedAt
      )
  }

  /** 1つの欄だけを規則から外す8種類 */
  enum Breach {
    case IdEmpty, IdLength, IdChar, FirstNameTooLong, LastNameTooLong, EmailEmpty, EmailTooLong,
      EmailMalformed
  }

  // 秒は LocalDateTime の全域（UTC で数えた秒）、ナノ秒は 0〜999,999,999。どちらも下端・上端・範囲の中を 1:1:18 で混ぜる
  val second: Gen[Long] = Gen.frequency(
    1 -> Gen.const(MinSecond),
    1 -> Gen.const(MaxSecond),
    18 -> Gen.choose(MinSecond, MaxSecond))

  val nano: Gen[Int] =
    Gen.frequency(1 -> Gen.const(0), 1 -> Gen.const(MaxNano), 18 -> Gen.choose(0, MaxNano))

  val freshTime: Gen[DateTime] =
    for {
      s <- second
      n <- nano
    } yield DateTime(LocalDateTime.ofEpochSecond(s, n, ZoneOffset.UTC))

  // 4×2 の小さな集合（同じ名前への変更を頻繁に起こす）と、広い値（長さ 0・1・256 の端と 0〜256 の任意）を 4:1 で混ぜる
  private val smallName: Gen[UserAccountName] =
    for {
      first <- Gen.oneOf("太郎", "次郎", "花子", "a")
      last <- Gen.oneOf("山田", "鈴木")
    } yield UserAccountName(FirstName(first), LastName(last))

  private val wideLength: Gen[Int] =
    Gen.frequency(
      1 -> Gen.const(0),
      1 -> Gen.const(1),
      1 -> Gen.const(256),
      3 -> Gen.choose(0, 256))

  private val wideName: Gen[UserAccountName] =
    for {
      first <- wideLength.flatMap(UserAccountGenerators.unicodeStringOfLength)
      last <- wideLength.flatMap(UserAccountGenerators.unicodeStringOfLength)
    } yield UserAccountName(FirstName(first), LastName(last))

  val userAccountName: Gen[UserAccountName] = Gen.frequency(4 -> smallName, 1 -> wideName)

  val userAccountId: Gen[UserAccountId] =
    Gen.oneOf(Gen.delay(Gen.const(UserAccountId.generate())), UserAccountGenerators.userAccountId)

  val emailAddress: Gen[EmailAddress] = Gen.frequency(
    1 -> Gen
      .oneOf("taro@example.com", "a.b+c@sub.example.co.jp", "x_y%z@example.org")
      .map(EmailAddress(_)),
    1 -> UserAccountGenerators.emailAddressOfLength(100)
  )

  /** 操作の時刻は、およそ5回に1回、それまでに出した時刻を選び直す（単調でなくてよい） */
  private def opsAfter(count: Int, seen: Vector[DateTime]): Gen[List[Op]] =
    if (count == 0) Gen.const(Nil)
    else
      for {
        at <- Gen.frequency(4 -> freshTime, 1 -> Gen.oneOf(seen))
        op <- Gen.frequency(
          4 -> userAccountName.map(Op.Rename(_, at)),
          1 -> Gen.const(Op.Delete(at)))
        rest <- opsAfter(count - 1, seen :+ at)
      } yield op :: rest

  val scenario: Gen[Scenario] =
    for {
      id <- userAccountId
      name <- userAccountName
      email <- emailAddress
      createdAt <- freshTime
      count <- Gen.sized(size => Gen.choose(0, size))
      ops <- opsAfter(count, Vector(createdAt))
    } yield Scenario(id, name, email, createdAt, ops)

  private def crockfordOfLength(length: Int): Gen[String] =
    Gen.listOfN(length, Gen.oneOf(Crockford)).map(_.mkString)

  private def tooLongName: Gen[String] =
    Gen
      .frequency(1 -> Gen.const(257), 3 -> Gen.choose(258, 512))
      .flatMap(UserAccountGenerators.unicodeStringOfLength)

  def breach(kind: Breach, stored: Stored): Gen[Stored] = kind match {
    case Breach.IdEmpty => Gen.const(stored.copy(id = ""))
    case Breach.IdLength =>
      Gen
        .oneOf(Gen.choose(1, 25), Gen.choose(27, 40))
        .flatMap(crockfordOfLength)
        .map(v => stored.copy(id = v))
    case Breach.IdChar =>
      for {
        index <- Gen.choose(0, 25)
        c <- Gen.oneOf("!#$%&*?@~")
      } yield stored.copy(id = stored.id.updated(index, c))
    case Breach.FirstNameTooLong => tooLongName.map(v => stored.copy(firstName = v))
    case Breach.LastNameTooLong => tooLongName.map(v => stored.copy(lastName = v))
    case Breach.EmailEmpty => Gen.const(stored.copy(emailAddress = ""))
    case Breach.EmailTooLong =>
      Gen
        .frequency(1 -> Gen.const(101), 3 -> Gen.choose(102, 200))
        .map(length => stored.copy(emailAddress = "a" * (length - 12) + "@example.com"))
    case Breach.EmailMalformed =>
      Gen
        .oneOf(
          "taro.example.com",
          "taro@example.c",
          "taro@example",
          "@example.com",
          "taro@@example.com")
        .map(v => stored.copy(emailAddress = v))
  }
}
