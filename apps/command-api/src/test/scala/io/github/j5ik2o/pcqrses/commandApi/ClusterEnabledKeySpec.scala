package io.github.j5ik2o.pcqrses.commandApi

import com.typesafe.config.{Config, ConfigFactory, ConfigResolveOptions}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

/**
 * #14：`pekko.conf` の `cluster.enabled` と `actor.provider` を、環境変数だけで切り替えられるか。
 *
 * 環境変数の代わりに、同じ名前の最上位のキーを `parseString` で渡す。`resolve` は実行環境の環境変数を見ない形にして、 手元や CI の環境に左右されないようにする。
 */
object ClusterEnabledKeySpec {

  private val noSystemEnvironment = ConfigResolveOptions.defaults().setUseSystemEnvironment(false)

  def pekkoConfWith(overrides: String): Config =
    ConfigFactory
      .parseString(overrides)
      .withFallback(ConfigFactory.parseResources("pekko.conf"))
      .resolve(noSystemEnvironment)

  /** `MainActor.scala` の `isClusterEnabled` と同じ式 */
  def isClusterEnabled(config: Config): Boolean =
    config.hasPath("pekko.cluster.enabled") && config.getBoolean("pekko.cluster.enabled")
}

class ClusterEnabledKeySpec extends AnyFreeSpec with Matchers {
  import ClusterEnabledKeySpec.*

  "pekko.conf" - {
    // R14a（red）：main では enabled が pekko.actor.cluster の下にあり、pekko.cluster.enabled が無い
    "PEKKO_CLUSTER_ENABLED = true が pekko.cluster.enabled に届く" in {
      val config = pekkoConfWith("PEKKO_CLUSTER_ENABLED = true")
      withClue(
        s"pekko.actor.cluster.enabled hasPath=${config.hasPath("pekko.actor.cluster.enabled")}: ") {
        config.hasPath("pekko.cluster.enabled") shouldBe true
      }
      isClusterEnabled(config) shouldBe true
    }

    // R14b-1（red）：main の pekko.conf は provider = local だけで、環境変数を読まない
    "PEKKO_ACTOR_PROVIDER = cluster が pekko.actor.provider に届く" in {
      val config = pekkoConfWith("PEKKO_ACTOR_PROVIDER = cluster")
      config.getString("pekko.actor.provider") shouldBe "cluster"
    }

    // R14b-2（守り）：何も渡さなければ LocalMode・provider = local のまま
    "何も渡さなければ LocalMode で provider = local" in {
      val config = pekkoConfWith("")
      isClusterEnabled(config) shouldBe false
      config.getString("pekko.actor.provider") shouldBe "local"
    }
  }
}
