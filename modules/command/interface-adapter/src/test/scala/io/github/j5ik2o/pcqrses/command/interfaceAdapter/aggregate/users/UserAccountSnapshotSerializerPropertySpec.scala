package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.test.TimestampCases.*
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.*
import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.UserAccount
import org.scalatest.funsuite.AnyFunSuite
import java.time.Instant
import scala.util.Random

class UserAccountSnapshotSerializerPropertySpec extends AnyFunSuite {
  import UserAccountAggregateState.{Created, Deleted}
  private val serializer = new UserAccountSnapshotSerializer
  private def states(created: DateTime, updated: DateTime) = {
    val user = UserAccount(id, name, email, created)._1
    Vector(
      Created(user.rename(newName, updated).toOption.get._1),
      Deleted(user.delete(updated).toOption.get._1))
  }
  private val epoch = dateTime(Instant.EPOCH)
  private val normal = Some(pair(Instant.EPOCH))
  private val pairs = wireTimes.zip(new Random(seed).shuffle(wireTimes)) ++
    wireTimes.flatMap(t => Vector((normal, t), (t, normal), (t, t)))
  private val (accepted, rejected) = pairs.partition((a, b) => a.exists(valid) && b.exists(valid))

  for (state <- states(epoch, epoch)) {
    val manifest = serializer.manifest(state)
    val template = UserAccountSnapshot.parseFrom(serializer.toBinary(state))
    def bytes(a: Option[Pair], b: Option[Pair]) = {
      val created = a.map((s, n) => Timestamp(s, n))
      val updated = b.map((s, n) => Timestamp(s, n))
      template.state match {
        case UserAccountSnapshot.State.Created(c) =>
          template.withCreated(c.copy(createdAt = created, updatedAt = updated)).toByteArray
        case UserAccountSnapshot.State.Deleted(d) =>
          template.withDeleted(d.copy(createdAt = created, updatedAt = updated)).toByteArray
        case other => fail(s"Unexpected template $other")
      }
    }
    test(s"P2 $manifest preserves both timestamps and their bytes") {
      assert(accepted.size >= 256)
      accepted.foreach { case (a, b) =>
        val input = bytes(a, b)
        val decoded = serializer.fromBinary(input, manifest)
        val user = decoded match {
          case Created(u) => u
          case Deleted(u) => u
          case other => fail(s"Unexpected snapshot $other")
        }
        assert(
          a.contains(user.createdAt.toSecondsAndNanos) && b.contains(
            user.updatedAt.toSecondsAndNanos),
          (a, b))
        assert(serializer.toBinary(decoded).sameElements(input), (a, b))
      }
    }
    test(s"P2 $manifest rejects missing or invalid timestamps in either field") {
      assert(rejected.size >= 256)
      rejected.foreach { case (a, b) =>
        val error = intercept[IllegalStateException](serializer.fromBinary(bytes(a, b), manifest))
        val message = error.getMessage
        assert(
          (!a.exists(valid) && message.contains("createdAt")) ||
            (!b.exists(valid) && message.contains("updatedAt")),
          error)
      }
    }
  }

  test("P3 Created and Deleted round trip with equal and independent timestamps") {
    for ((a, b) <- instants.zip(new Random(seed).shuffle(instants)); updated <- Seq(a, b))
      states(dateTime(a), dateTime(updated)).foreach { state =>
        val restored = serializer.fromBinary(serializer.toBinary(state), serializer.manifest(state))
        assert(restored == state)
        val user = restored match {
          case Created(u) => u
          case Deleted(u) => u
          case other => fail(s"Unexpected snapshot $other")
        }
        assert(
          user.createdAt.toSecondsAndNanos == pair(a) && user.updatedAt.toSecondsAndNanos == pair(
            updated),
          (a, updated))
      }
  }
}
