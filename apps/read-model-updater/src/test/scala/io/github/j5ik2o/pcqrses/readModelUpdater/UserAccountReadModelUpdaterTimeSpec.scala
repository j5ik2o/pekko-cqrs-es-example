package io.github.j5ik2o.pcqrses.readModelUpdater

import io.github.j5ik2o.pcqrses.command.test.TimestampCases.*
import java.time.{Instant, LocalDateTime, ZoneOffset}
import org.scalatest.funsuite.AnyFunSuite
import scala.util.{Failure, Success, Try}

class UserAccountReadModelUpdaterTimeSpec extends AnyFunSuite {
  private def checkTimestamp(i: Instant): Unit =
    events(dateTime(i)).foreach { event =>
      val timestamp: java.sql.Timestamp = UserAccountReadModelUpdater.occurredAtTimestamp(event)
      assert(BigInt(timestamp.getTime) == millis(i), (event, i))
      assert(timestamp.toInstant == i, (event, i))
    }

  private def checkOverflow(i: Instant): Unit =
    events(dateTime(i)).foreach { event =>
      Try(UserAccountReadModelUpdater.occurredAtTimestamp(event)) match {
        case Failure(e: IllegalArgumentException) =>
          val message = Option(e.getMessage).getOrElse("")
          assert(message.contains("occurredAt") && message.contains("out of range"), e)
        case Failure(e) => throw e
        case Success(ts) =>
          fail(s"Expected overflow for $i, got getTime=${ts.getTime}, toInstant=${ts.toInstant}")
      }
    }

  test("R7 the second New York 01:30 keeps the later instant and all nanoseconds") {
    checkTimestamp(Instant.parse("2026-11-01T06:30:00.123456789Z"))
  }

  test("R7 timestamps beyond the SQL timestamp range fail explicitly") {
    checkOverflow(LocalDateTime.MAX.toInstant(ZoneOffset.UTC))
  }

  test("R7 nanos cannot rescue a timestamp whose whole seconds already underflow") {
    checkOverflow(Instant.ofEpochMilli(Long.MinValue))
  }

  private val lastSecond = Long.MaxValue / 1000L
  test("R7 the last representable millisecond preserves sub-millisecond precision") {
    Seq(807999998, 807999999).foreach(n => checkTimestamp(Instant.ofEpochSecond(lastSecond, n)))
  }

  for (nanos <- Seq(808000000, 808000001, 999999999))
    test(s"R7 the last whole second overflows JDBC milliseconds with $nanos nanos") {
      checkOverflow(Instant.ofEpochSecond(lastSecond, nanos))
    }

  test("P6 SQL timestamp conversion preserves every representable instant and rejects overflow") {
    // Timestamp stores whole-second milliseconds separately; JDBC also reads the sum via getTime.
    val (fits, overflow) = instants.partition { i =>
      (BigInt(i.getEpochSecond) * 1000).isValidLong && millis(i).isValidLong
    }
    assert(fits.size >= 8 && overflow.size >= 8)
    fits.foreach(checkTimestamp)
    overflow.foreach(checkOverflow)
  }
}
