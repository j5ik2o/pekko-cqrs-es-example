package io.github.j5ik2o.pcqrses.commandApi

import com.typesafe.config.ConfigFactory
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.scalatest.funsuite.AnyFunSuite

class UserAccountProtocolBindingSpec extends AnyFunSuite {
  test("本番設定で Java を無効にし、全コマンドと応答に通信専用シリアライザを割り当てる") {
    val actor = ConfigFactory.load().getConfig("pekko.actor")
    assert(!actor.getBoolean("allow-java-serialization"))
    assert(actor.getValue("allow-java-serialization").origin().description().contains("pekko.conf"))
    val types = List(
      classOf[Command],
      classOf[CreateReply],
      classOf[RenameReply],
      classOf[DeleteReply],
      classOf[GetReply])
    types.foreach { t =>
      assert(
        actor.getString(s"""serialization-bindings."${t.getName}"""") == "user-account-protocol")
    }
    val serializer = actor.getString("serializers.user-account-protocol")
    assert(
      serializer == "io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users.UserAccountProtocolSerializer")
    assert(actor.getInt(s"""serialization-identifiers."$serializer"""") == 20003)
  }
}
