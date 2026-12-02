package io.github.j5ik2o.pcqrses.command.domain.support

import wvlet.airframe.ulid.{CrockfordBase32, ULID}

trait DomainEventId {
  def asString: String
}

object DomainEventId {
  def apply(value: ULID): DomainEventId = AggregateEventIdImpl(value)

  def from(value: String): DomainEventId = parseFromString(value) match {
    case Right(v) => v
    case Left(e) => throw new IllegalArgumentException(e.message)
  }

  def generate(): DomainEventId = AggregateEventIdImpl(ULID.newULID)

  def parseFromString(value: String): Either[DomainEventIdError, DomainEventId] =
    if (value.isEmpty) {
      Left(DomainEventIdError.Empty)
    } else if (value.length != 26) {
      Left(DomainEventIdError.InvalidLength)
    } else {
      try
        if (!CrockfordBase32.isValidBase32(value)) {
          Left(DomainEventIdError.InvalidFormat)
        } else {
          Right(apply(ULID.fromString(value)))
        }
      catch {
        case _: ArrayIndexOutOfBoundsException => Left(DomainEventIdError.InvalidFormat)
        case _: IllegalArgumentException => Left(DomainEventIdError.InvalidFormat)
      }
    }

  private final case class AggregateEventIdImpl(ulid: ULID) extends DomainEventId {
    override def asString: String = ulid.toString
  }

}
