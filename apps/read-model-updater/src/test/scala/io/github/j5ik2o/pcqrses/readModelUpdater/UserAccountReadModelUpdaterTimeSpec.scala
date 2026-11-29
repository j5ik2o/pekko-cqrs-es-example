package io.github.j5ik2o.pcqrses.readModelUpdater

import io.github.j5ik2o.pcqrses.command.test.TimestampCases.*
import java.time.{Instant, LocalDateTime, ZoneOffset}
import org.scalatest.funsuite.AnyFunSuite

class UserAccountReadModelUpdaterTimeSpec extends AnyFunSuite {
  private def checkTimestamp(i: Instant): Unit =
    events(dateTime(i)).foreach { event =>
      val timestamp: java.sql.Timestamp = UserAccountReadModelUpdater.occurredAtTimestamp(event)
      assert(timestamp.toInstant == i, (event, i))
    }

  private def checkOverflow(i: Instant): Unit =
    events(dateTime(i)).foreach { event =>
      val error =
        intercept[IllegalArgumentException](UserAccountReadModelUpdater.occurredAtTimestamp(event))
      assert(error.getMessage.contains(i.toString), (event, error))
    }

  test("R7 the second New York 01:30 keeps the later instant and all nanoseconds") {
    checkTimestamp(Instant.parse("2026-11-01T06:30:00.123456789Z"))
  }

  test("R7 timestamps beyond the SQL timestamp range fail explicitly") {
    checkOverflow(LocalDateTime.MAX.toInstant(ZoneOffset.UTC))
  }

  test("P6 SQL timestamp conversion preserves every representable instant and rejects overflow") {
    val (fits, overflow) = instants.partition(i => (BigInt(i.getEpochSecond) * 1000).isValidLong)
    assert(fits.size >= 8 && overflow.size >= 8)
    fits.foreach(checkTimestamp)
    overflow.foreach(checkOverflow)
  }
}
