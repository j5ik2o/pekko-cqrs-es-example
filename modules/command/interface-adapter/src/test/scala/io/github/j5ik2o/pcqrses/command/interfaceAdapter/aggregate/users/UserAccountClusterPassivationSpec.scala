package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.typesafe.config.{Config, ConfigFactory}
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.registry.GenericAggregateRegistry
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.test.{ActorSpec, JournalControl}
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.cluster.{Cluster, MemberStatus}
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers

import java.util.UUID
import scala.concurrent.duration.*

/**
 * #15：Cluster Sharding の停止メッセージ（`Stop(ゼロ値の ULID)`）で、実物の `UserAccountAggregate` が止まるか。
 *
 * 本番と同じ `UserAccountAggregateRegistry.create(ClusterMode)` を、1ノードのクラスタ（`port = 0`）で動かす。
 * パッシベーションの起こし方と journal の遅れだけを spec ごとに変える。
 */
object UserAccountClusterPassivationSpec {

  def config(passivation: String): Config = ConfigFactory
    .parseString(s"""
      |pekko {
      |  actor.provider = cluster
      |  remote.artery.canonical { hostname = "127.0.0.1", port = 0 }
      |  cluster.sharding.passivation { $passivation }
      |  # main では詰まったエンティティが hand-off で止まらず、ActorTestKit の終了（既定 10 秒）が
      |  # handoff-timeout（既定 60 秒）を待って失敗し、spec ごと ABORTED になる。落ちる理由を検査の本体だけにするため短くする
      |  cluster.sharding.handoff-timeout = 3s
      |  persistence.snapshot-store {
      |    plugin = "pekko.persistence.snapshot-store.local"
      |    local.dir = "target/snapshot/${UUID.randomUUID()}"
      |  }
      |}
      |${JournalControl.PluginConfig}
      |""".stripMargin)
    .withFallback(ConfigFactory.load())

  def create(id: UserAccountId, replyTo: ActorRef[CreateReply]): Command =
    Create(
      id,
      UserAccountName(FirstName("花子"), LastName("鈴木")),
      EmailAddress("hanako@example.com"),
      replyTo)
}

abstract class UserAccountClusterPassivationSpecBase(config: Config)
  extends ActorSpec(config)
  with Matchers
  with Eventually {

  /** wrapper の receive timeout。None なら既定（120 秒） */
  def wrapperIdleTimeout: Option[FiniteDuration]

  lazy val registry: ActorRef[Command] = {
    val cluster = Cluster(system)
    cluster.join(cluster.selfAddress)
    eventually(cluster.selfMember.status shouldBe MemberStatus.Up)
    spawn(
      UserAccountAggregateRegistry.create(
        GenericAggregateRegistry.Mode.ClusterMode,
        idleTimeout = wrapperIdleTimeout)(using system))
  }
}

/**
 * R15a（main で赤）：本番と同じ Shard の `default-idle-strategy`（時間だけ 1 秒）、wrapper は既定。
 *
 * Quint：passivationBTest の bIdleRecoversTest（アイドルの後は応答する）。押さえる不変条件は noWedge。 main では
 * passivationMainTest の mainWedgesAfterIdleTest と同じく、Shard が Passivating のまま子が Stop を落とし、 以後の Get を
 * Shard が溜め続けて返信が来ない。
 */
class ShardIdlePassivationSpec
  extends UserAccountClusterPassivationSpecBase(
    UserAccountClusterPassivationSpec.config("default-idle-strategy.idle-entity.timeout = 1s")) {
  import UserAccountClusterPassivationSpec.*
  override def wrapperIdleTimeout: Option[FiniteDuration] = None

  "Shard のアイドルでパッシベーションした後も、集約は応える" in {
    val id = UserAccountId.generate()
    val created = createTestProbe[CreateReply]()
    registry ! create(id, created.ref)
    created.expectMessage(5.seconds, CreateSucceeded(id))
    val got = createTestProbe[GetReply]()
    registry ! Get(id, got.ref)
    got.expectMessageType[GetSucceeded](5.seconds)
    // idle-entity.timeout（1 秒）を過ぎて、Shard がパッシベーションを始めるまで待つ
    Thread.sleep(4000)
    registry ! Get(id, got.ref)
    got.expectMessageType[GetSucceeded](10.seconds).value.id shouldBe id
  }
}

/**
 * R15b（main で赤）：Shard の自動のパッシベーションを止め、wrapper の receive timeout（500ms）だけで起こす。
 *
 * Quint：bIdleRecoversTest。不変条件 noWedge。wrapper の `Passivate` も Shard の `passivate` と同じ遷移になる。 main
 * では mainRepliesThenWedgesTest と同じく、Create の返信は届くが、その後の Get に返信が来ない。
 */
class WrapperIdlePassivationSpec
  extends UserAccountClusterPassivationSpecBase(
    UserAccountClusterPassivationSpec.config("strategy = none")) {
  import UserAccountClusterPassivationSpec.*
  override def wrapperIdleTimeout: Option[FiniteDuration] = Some(500.millis)

  "wrapper のアイドルでパッシベーションした後も、集約は応える" in {
    val id = UserAccountId.generate()
    val created = createTestProbe[CreateReply]()
    registry ! create(id, created.ref)
    created.expectMessage(5.seconds, CreateSucceeded(id))
    Thread.sleep(2000)
    val got = createTestProbe[GetReply]()
    registry ! Get(id, got.ref)
    got.expectMessageType[GetSucceeded](10.seconds).value.id shouldBe id
  }
}

/**
 * R15c（守り、main で緑）：書き込みを 2 秒遅らせ、wrapper の receive timeout（200ms）で persist の途中に停止を来させる。
 *
 * Quint：bStopDuringPersistTest（persist の途中の停止は stash され、返信の後で止まる）。不変条件 noLostReply。 wrapper
 * が停止メッセージで自分から止まる案（A）や `withStopMessage` をやめる案（E）では、passivationATest の aLosesReplyTest のとおり
 * persist 中の返信を失い、このテストが赤になる。
 */
class MidPersistPassivationSpec
  extends UserAccountClusterPassivationSpecBase(
    UserAccountClusterPassivationSpec.config("strategy = none")) {
  import UserAccountClusterPassivationSpec.*
  override def wrapperIdleTimeout: Option[FiniteDuration] = Some(200.millis)

  "persist の途中に停止が来ても、Create の返信は届く" in {
    val id = UserAccountId.generate()
    JournalControl.setWriteDelay(UserAccountAggregate.persistenceId(id).asString, 2.seconds)
    val created = createTestProbe[CreateReply]()
    registry ! create(id, created.ref)
    created.expectMessage(8.seconds, CreateSucceeded(id))
  }
}
