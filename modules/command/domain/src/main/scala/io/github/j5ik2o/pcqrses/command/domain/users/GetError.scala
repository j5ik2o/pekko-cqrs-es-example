package io.github.j5ik2o.pcqrses.command.domain.users

import io.github.j5ik2o.pcqrses.command.domain.support.DomainError

enum GetError extends DomainError {

  case NotFound

  override def message: String = this match {
    case NotFound => "The user account was not found"
  }
}
