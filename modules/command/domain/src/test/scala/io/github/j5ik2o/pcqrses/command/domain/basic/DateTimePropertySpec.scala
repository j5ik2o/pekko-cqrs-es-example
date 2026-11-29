package io.github.j5ik2o.pcqrses.command.domain.basic

import io.github.j5ik2o.pcqrses.command.test.TimestampCases.*
import java.time.*
import scala.util.Try
import org.scalatest.funsuite.AnyFunSuite

class DateTimePropertySpec extends AnyFunSuite {
  test("P4 atZone preserves the instant, or throws outside the local date range") {
    val low = LocalDateTime.MIN.toEpochSecond(ZoneOffset.UTC)
    val high = LocalDateTime.MAX.toEpochSecond(ZoneOffset.UTC)
    var accepted = 0
    var rejected = 0
    for (i <- instants; zone <- zones ++ Seq(ZoneOffset.UTC, ZoneOffset.ofHours(14))) {
      val d = DateTime(i)
      val localSecond = i.getEpochSecond + zone.getRules.getOffset(i).getTotalSeconds
      withClue((i, zone)) {
        if (localSecond >= low && localSecond <= high) {
          accepted += 1
          val view = d.atZone(zone)
          assert(view.toInstant == i)
        } else {
          rejected += 1
          intercept[DateTimeException](d.atZone(zone))
        }
      }
    }
    assert(accepted >= zones.size && rejected >= zones.size)
  }

  test("P4 toEpochMilli returns the exact milliseconds or throws on overflow") {
    val (fits, overflow) = instants.partition(i => millis(i).isValidLong)
    assert(fits.size >= 8 && overflow.size >= 8)
    fits.foreach(i => assert(DateTime(i).toEpochMilli == millis(i).toLong, i))
    overflow.foreach(i => withClue(i)(intercept[ArithmeticException](DateTime(i).toEpochMilli)))
  }

  test("P5 now uses the fixed clock's instant in every zone") {
    for (i <- instants; zone <- zones) {
      val clock = Clock.fixed(i, zone)
      assert(DateTime.now(clock).asInstant == clock.instant(), (i, zone))
    }
    val current: DateTime = DateTime.now()
    val extracted: Option[Instant] = DateTime.unapply(current)
    assert(extracted.contains(current.asInstant))
  }

  test("R6 parseFromSecondsAndNanos and the throwing constructor agree across the wire range") {
    val candidates = wireTimes.flatten
    val (good, bad) = candidates.partition(valid)
    assert(good.size >= 256 && bad.size >= 256)
    good.foreach { case (s, n) =>
      val expected = DateTime(Instant.ofEpochSecond(s, n))
      assert(DateTime.parseFromSecondsAndNanos(s, n) == Right(expected))
      assert(DateTime.fromSecondsAndNanos(s, n) == expected)
    }
    bad.foreach { case (s, n) =>
      assert(DateTime.parseFromSecondsAndNanos(s, n).isLeft, (s, n))
      intercept[IllegalArgumentException](DateTime.fromSecondsAndNanos(s, n))
    }
  }

  test("R6 parsing requires an offset and rejects leap seconds") {
    for (text <- Seq("2026-11-29T00:00", "2016-12-31T23:59:60Z")) {
      assert(DateTime.parseFromString(text).isLeft, text)
      intercept[IllegalArgumentException](DateTime.from(text))
    }
    val expected = DateTime(Instant.parse("2026-11-28T15:00:00Z"))
    assert(DateTime.parseFromString("2026-11-29T00:00:00+09:00") == Right(expected))
    assert(DateTime.from("2026-11-28T15:00:00Z") == expected)
  }

  test("P7 string parsing agrees with OffsetDateTime at calendar and offset boundaries") {
    val texts = for {
      date <- Seq("0001-01-01", "2024-02-29", "2026-02-29", "9999-12-31")
      hour <- Seq("00", "23", "24")
      minute <- Seq("00", "59", "60")
      second <- Seq("00", "59", "59.999999999", "60")
      offset <- Seq("Z", "+09:00", "+18:00", "-18:00", "+18:01", "-18:01", "")
    } yield (s"${date}T$hour:$minute:$second$offset", second == "60" || offset.isEmpty)
    val results = texts.map { case (text, mustReject) =>
      val expected = Try(OffsetDateTime.parse(text).toInstant).toOption
      val actual = DateTime.parseFromString(text)
      if (mustReject) {
        assert(expected.isEmpty, text)
        assert(actual.isLeft, text)
      }
      assert(actual.map(_.asInstant).toOption == expected, text)
      expected
    }
    val (good, bad) = results.partition(_.isDefined)
    assert(good.size >= 50 && bad.size >= 50)
  }
}
