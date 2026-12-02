package io.github.j5ik2o.pcqrses.command.domain.support

enum DomainEventIdError extends DomainError {
  case Empty
  case InvalidLength
  case InvalidFormat

  override def message: String = this match {
    case Empty => "Domain event ID cannot be empty"
    case InvalidLength => "Domain event ID must be exactly 26 characters"
    case InvalidFormat => "Invalid domain event ID format"
  }
}
