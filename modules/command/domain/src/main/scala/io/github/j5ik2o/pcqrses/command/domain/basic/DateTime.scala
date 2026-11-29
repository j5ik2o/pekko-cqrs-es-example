package io.github.j5ik2o.pcqrses.command.domain.basic

import java.time.{Clock, DateTimeException, Instant, OffsetDateTime, ZoneId, ZonedDateTime}

trait DateTime {
  def asInstant: Instant
  def atZone(zoneId: ZoneId): ZonedDateTime = asInstant.atZone(zoneId)
  def toEpochMilli: Long = asInstant.toEpochMilli
  def toSecondsAndNanos: (Long, Int) = (asInstant.getEpochSecond, asInstant.getNano)
}

object DateTime {
  def apply(value: Instant): DateTime = DateTimeImpl(value)
  def unapply(dateTime: DateTime): Option[Instant] = Some(dateTime.asInstant)

  def now(clock: Clock = Clock.systemUTC()): DateTime = DateTimeImpl(clock.instant())

  def from(value: String): DateTime = parseFromString(value) match {
    case Right(v) => v
    case Left(e) => throw new IllegalArgumentException(e.message)
  }

  def fromSecondsAndNanos(seconds: Long, nanos: Int): DateTime =
    parseFromSecondsAndNanos(seconds, nanos) match {
      case Right(v) => v
      case Left(e) => throw new IllegalArgumentException(e.message)
    }

  def parseFromString(value: String): Either[DateTimeError, DateTime] =
    try
      Right(DateTimeImpl(OffsetDateTime.parse(value).toInstant))
    catch {
      case e: DateTimeException => Left(DateTimeError.InvalidFormat(e.getMessage))
    }

  def parseFromSecondsAndNanos(seconds: Long, nanos: Int): Either[DateTimeError, DateTime] =
    if (nanos < 0 || nanos > 999999999) {
      Left(DateTimeError.OutOfRange(seconds, nanos))
    } else if (seconds < Instant.MIN.getEpochSecond || seconds > Instant.MAX.getEpochSecond) {
      Left(DateTimeError.OutOfRange(seconds, nanos))
    } else {
      try
        Right(DateTimeImpl(Instant.ofEpochSecond(seconds, nanos.toLong)))
      catch {
        case _: DateTimeException => Left(DateTimeError.OutOfRange(seconds, nanos))
      }
    }

  private case class DateTimeImpl(value: Instant) extends DateTime {
    override def asInstant: Instant = value
  }
}
