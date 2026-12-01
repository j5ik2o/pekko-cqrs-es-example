package io.github.j5ik2o.pcqrses.commandApi

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ChildFailed, Terminated}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{ServerSocket, URI}
import scala.concurrent.duration.*
import scala.util.Try

/**
 * R13（#13）：クラスタ構成の `MainActor` が、load-balancer の設定を読み違えずに起動する。
 *
 * main では `initializeCluster` が `pcqrses.command-api` の直下から `detach-wait-duration` を読み、
 * `No configuration setting found for key 'detach-wait-duration'` で `MainActor` の生成が落ちる。 seed-nodes
 * を自分に向け、remote・management・HTTP は空きポートにする。
 */
class ClusterModeStartupSpec extends AnyFreeSpec with Matchers {

  private def freePort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  "クラスタ構成の MainActor が起動して /api/health に healthy を返す" in {
    val systemName = "ClusterModeStartupSpec"
    val remotePort = freePort()
    val managementPort = freePort()
    val httpPort = freePort()
    val config = ConfigFactory
      .parseString(s"""
        |pekko.actor.provider = cluster
        |pekko.cluster.enabled = true
        |pekko.remote.artery.canonical { hostname = "127.0.0.1", port = $remotePort }
        |pekko.cluster.seed-nodes = ["pekko://$systemName@127.0.0.1:$remotePort"]
        |pekko.management.http { hostname = "127.0.0.1", port = $managementPort }
        |pcqrses.command-api.server { host = "127.0.0.1", port = $httpPort }
        |""".stripMargin)
      .withFallback(ConfigFactory.load())
      .resolve()
    val testKit = ActorTestKit(systemName, config)
    try {
      val failures = testKit.createTestProbe[String]()
      testKit.spawn(Behaviors.setup[Nothing] { context =>
        val main = context.spawn(MainActor(), "main")
        context.watch(main)
        main ! MainActor.Start
        Behaviors.receiveSignal[Nothing] {
          case (_, ChildFailed(_, cause)) =>
            failures.ref ! s"MainActor failed: ${cause.getClass.getName}: ${cause.getMessage}"
            Behaviors.same
          case (_, Terminated(_)) =>
            failures.ref ! "MainActor terminated"
            Behaviors.same
        }
      })
      val client = HttpClient.newHttpClient()
      // 要求ごとの期限。省くと無期限に待ち、接続だけ受けて応えない相手で下の 30 秒の期限が効かない
      val request =
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:$httpPort/api/health"))
          .timeout(java.time.Duration.ofSeconds(5))
          .build()
      val deadline = 30.seconds.fromNow
      var healthy = false
      var failure: Option[String] = None
      while (!healthy && failure.isEmpty && deadline.hasTimeLeft()) {
        healthy = Try(client.send(request, HttpResponse.BodyHandlers.ofString()).body()).toOption
          .exists(_.contains("healthy"))
        failure = Try(failures.receiveMessage(500.millis)).toOption
      }
      failure shouldBe None
      healthy shouldBe true

      // pekko-management-cluster-http と HealthCheckRoutes の実行時互換性を確認する
      // /api/health はクラスタ参加完了前でも応答するため、/ready (200) と /cluster/members (Up) を期限付きで待つ
      val readyRequest =
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:$managementPort/ready"))
          .timeout(java.time.Duration.ofSeconds(5))
          .build()
      val membersRequest =
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:$managementPort/cluster/members"))
          .timeout(java.time.Duration.ofSeconds(5))
          .build()
      val managementDeadline = 30.seconds.fromNow
      var ready = false
      var membersUp = false
      while (!(ready && membersUp) && failure.isEmpty && managementDeadline.hasTimeLeft()) {
        ready =
          Try(client.send(readyRequest, HttpResponse.BodyHandlers.ofString()).statusCode()).toOption
            .contains(200)
        membersUp =
          ready && Try(client.send(membersRequest, HttpResponse.BodyHandlers.ofString())).toOption
            .exists(r => r.statusCode() == 200 && r.body().contains("Up"))
        if (!(ready && membersUp)) {
          failure = Try(failures.receiveMessage(500.millis)).toOption
        }
      }
      failure shouldBe None
      ready shouldBe true
      membersUp shouldBe true
    } finally testKit.shutdownTestKit()
  }
}
