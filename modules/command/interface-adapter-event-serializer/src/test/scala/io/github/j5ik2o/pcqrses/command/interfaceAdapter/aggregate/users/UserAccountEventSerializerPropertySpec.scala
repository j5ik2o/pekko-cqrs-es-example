package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import com.google.protobuf.ByteString
import com.google.protobuf.timestamp.Timestamp
import io.github.j5ik2o.pcqrses.command.test.TimestampCases.*
import io.github.j5ik2o.pcqrses.command.domain.users.UserAccountEvent
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.persistence.users.*
import org.scalatest.funsuite.AnyFunSuite
import java.time.Instant
import java.util.Locale

class UserAccountEventSerializerPropertySpec extends AnyFunSuite {
  private val serializer = new UserAccountEventSerializer
  private val templates = events(dateTime(Instant.EPOCH)).map(e =>
    UserAccountEvent_Envelope.parseFrom(serializer.toBinary(e)))

  private def withTimes(
    template: UserAccountEvent_Envelope,
    inner: Option[Pair],
    outer: Option[Pair]): Array[Byte] = {
    val t = inner.map((s, n) => Timestamp(s, n))
    val p = template.payload.toByteArray
    val payload = template.eventTypeName match {
      case "UserAccountEvent.Created" =>
        UserAccountEvent_Created_V1.parseFrom(p).copy(occurredAt = t).toByteArray
      case "UserAccountEvent.Renamed" =>
        UserAccountEvent_Renamed_V1.parseFrom(p).copy(occurredAt = t).toByteArray
      case "UserAccountEvent.Deleted" =>
        UserAccountEvent_Deleted_V1.parseFrom(p).copy(occurredAt = t).toByteArray
    }
    template
      .copy(
        payload = ByteString.copyFrom(payload),
        occurredAt = outer.map((s, n) => Timestamp(s, n)))
      .toByteArray
  }

  private def read(bytes: Array[Byte]) =
    serializer.fromBinary(bytes, "Envelope").asInstanceOf[UserAccountEvent]
  private val (accepted, rejected) = wireTimes.partition(_.exists(valid))

  for (template <- templates) {
    val kind = template.eventTypeName
    test(s"P1 $kind preserves valid payload timestamps and their bytes") {
      assert(accepted.size >= 256)
      accepted.foreach { time =>
        val bytes = withTimes(template, time, time)
        val event = read(bytes)
        assert(time.contains(event.occurredAt.toSecondsAndNanos), time)
        assert(serializer.toBinary(event).sameElements(bytes), time)
      }
    }

    val (missing, present) = rejected.partition(_.isEmpty)
    val (invalidSeconds, invalidNanos) =
      present.partition(_.exists((s, _) => s < minSecond || s > maxSecond))
    for ((label, cases, minimum) <- Seq(
        ("missing", missing, 1),
        ("out-of-range seconds", invalidSeconds, 128),
        ("out-of-range nanos", invalidNanos, 4)))
      test(s"P1 $kind rejects $label payload timestamps and identifies the field") {
        assert(cases.size >= minimum)
        cases.foreach { time =>
          val error =
            intercept[IllegalArgumentException](read(withTimes(template, time, Some((0L, 0)))))
          assert(
            error.getMessage.toLowerCase(Locale.ROOT).replace("_", "").contains("occurredat"),
            error)
        }
      }

    test(s"P1' $kind ignores even missing and invalid envelope timestamps") {
      wireTimes.zipWithIndex.foreach { case (outer, index) =>
        // Vary the payload independently of the envelope, including when the envelope is absent.
        val inner = Some((index.toLong, maxNano - index))
        assert(
          inner.contains(read(withTimes(template, inner, outer)).occurredAt.toSecondsAndNanos),
          (inner, outer))
      }
    }
  }

  test("P3 all three event variants round trip across the full Instant range") {
    instants.foreach { i =>
      events(dateTime(i)).foreach { e =>
        val restored = read(serializer.toBinary(e))
        assert(restored == e && restored.occurredAt.toSecondsAndNanos == pair(i), i)
      }
    }
  }
}
