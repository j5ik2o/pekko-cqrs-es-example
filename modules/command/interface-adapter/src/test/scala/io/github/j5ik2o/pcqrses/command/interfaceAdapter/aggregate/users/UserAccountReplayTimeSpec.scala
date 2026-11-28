package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.support.DomainEventId
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.test.ActorSpec
import org.scalatest.matchers.should.Matchers

/**
 * #33：リプレイした状態の時刻は、イベントの `occurredAt` から決まる。
 *
 * R1〜R3 は決まった値で落ちる（直す前の必ず落ちる証拠）。R4・R5 は、2回の `now()` のあいだに時計が進むことに頼る補助。G1 は main でも通る守りで、リプレイが
 * `rename` の決まりを通ることを縛る。
 */
class UserAccountReplayTimeSpec extends ActorSpec(UserAccountAggregateSpec.config) with Matchers {
  import UserAccountAggregateState.*

  private val name = UserAccountName(FirstName("太郎"), LastName("山田"))
  private val newName = UserAccountName(FirstName("次郎"), LastName("山田"))
  private val email = EmailAddress("taro@example.com")
  private val t1 = DateTime.fromSecondsAndNanos(1577934245L, 123456789)
  private val t2 = DateTime.fromSecondsAndNanos(1609556645L, 987654321)
  private val t3 = DateTime.fromSecondsAndNanos(1641092645L, 1)

  private def replay(id: UserAccountId, events: Seq[UserAccountEvent]): UserAccountAggregateState =
    events.foldLeft[UserAccountAggregateState](NotCreated(id))(_.applyEvent(_))

  private def times(u: UserAccount): (DateTime, DateTime) = (u.createdAt, u.updatedAt)

  private def created(id: UserAccountId, at: DateTime): UserAccountEvent =
    UserAccountEvent.Created_V1(DomainEventId.generate(), id, name, email, at)

  "リプレイした状態の時刻はイベントの時刻" - {
    "R1: Created_V1 のあと createdAt と updatedAt は occurredAt" in {
      val id = UserAccountId.generate()
      val Created(u) = replay(id, Seq(created(id, t1))): @unchecked
      times(u) shouldBe (t1, t1)
    }

    "R2: Renamed_V1 のあと updatedAt はその occurredAt、createdAt は Created_V1 の occurredAt" in {
      val id = UserAccountId.generate()
      val events = Seq(
        created(id, t1),
        UserAccountEvent.Renamed_V1(DomainEventId.generate(), id, name, newName, t2))
      val Created(u) = replay(id, events): @unchecked
      times(u) shouldBe (t1, t2)
    }

    "R3: Deleted_V1 のあと Deleted で updatedAt はその occurredAt" in {
      val id = UserAccountId.generate()
      val events =
        Seq(created(id, t1), UserAccountEvent.Deleted_V1(DomainEventId.generate(), id, t3))
      val Deleted(u) = replay(id, events): @unchecked
      times(u) shouldBe (t1, t3)
    }

    "R4（補助）: 同じイベント列を2回リプレイすると時刻が等しい" in {
      val id = UserAccountId.generate()
      val events = Seq(
        created(id, t1),
        UserAccountEvent.Renamed_V1(DomainEventId.generate(), id, name, newName, t2))
      val Created(a) = replay(id, events): @unchecked
      val Created(b) = replay(id, events): @unchecked
      times(a) shouldBe times(b)
    }
  }

  "R5（補助）: 集約アクターを止めて起こし直しても createdAt と updatedAt は変わらない" in {
    val id = UserAccountId.generate()
    val createReply = createTestProbe[CreateReply]()
    val first = spawn(UserAccountAggregate(id))
    first ! Create(id, name, email, createReply.ref)
    createReply.expectMessageType[CreateSucceeded]
    val got1 = createTestProbe[GetReply]()
    first ! Get(id, got1.ref)
    val before = got1.expectMessageType[GetSucceeded].value
    testKit.stop(first)

    val second = spawn(UserAccountAggregate(id))
    val got2 = createTestProbe[GetReply]()
    second ! Get(id, got2.ref)
    val after = got2.expectMessageType[GetSucceeded].value
    times(after) shouldBe times(before)
  }

  "G1（守り）: 同じ名前への Renamed_V1 をリプレイすると rename の決まりで拒否され IllegalStateException" in {
    val id = UserAccountId.generate()
    val events = Seq(
      created(id, t1),
      UserAccountEvent.Renamed_V1(DomainEventId.generate(), id, name, name, t2))
    intercept[IllegalStateException](replay(id, events))
  }
}
