package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.typesafe.config.ConfigFactory
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.cluster.sharding.typed.ShardingEnvelope
import org.apache.pekko.serialization.{SerializationExtension, Serializers}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

class UserAccountProtocolSerializerSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val kit = ActorTestKit(ConfigFactory.parseString("""
    pekko.actor {
      allow-java-serialization = off
      serialize-messages = on
      serialize-creators = off
    }
  """).withFallback(ConfigFactory.load()))
  override def afterAll(): Unit = kit.shutdownTestKit()
  private val serialization = SerializationExtension(kit.system)
  private val id = UserAccountId.generate()
  private val name = UserAccountName(FirstName("花子"), LastName("山田"))
  private val email = EmailAddress("user@example.org")
  private val user = UserAccount(id, name, email, DateTime.now())._1
  private val create = Create(id, name, email, kit.createTestProbe[CreateReply]().ref)
  private val messages = List[AnyRef](
    create, Rename(id,name,kit.createTestProbe[RenameReply]().ref),
    Delete(id,kit.createTestProbe[DeleteReply]().ref), Get(id,kit.createTestProbe[GetReply]().ref), Stop(id),
    CreateSucceeded(id), RenameSucceeded(id), RenameFailed(id,RenameError.FamilyNameSame),
    DeleteSucceeded(id), DeleteFailed(id,DeleteError.AlreadyDeleted),
    GetSucceeded(user), GetFailed(id,GetError.NotFound)
  )

  for (message <- messages :+ ShardingEnvelope(id.asString,create)) {
    test(s"${message.getClass.getSimpleName} を設定済みのシリアライザで往復できる") {
      val serializer = serialization.findSerializerFor(message)
      val bytes = serialization.serialize(message).get
      if (!message.isInstanceOf[ShardingEnvelope[?]]) assert(serializer.identifier == 20003)
      val manifest = Serializers.manifestFor(serializer,message)
      assert(serialization.deserialize(bytes,serializer.identifier,manifest).get == message)
    }
  }
}
