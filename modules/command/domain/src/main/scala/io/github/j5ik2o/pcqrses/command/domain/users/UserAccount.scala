package io.github.j5ik2o.pcqrses.command.domain.users

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.support.{DomainEventId, Entity}

trait UserAccount extends Entity {
  override type IdType = UserAccountId
  def id: UserAccountId
  def name: UserAccountName
  def emailAddress: EmailAddress
  def createdAt: DateTime
  def updatedAt: DateTime

  def rename(newName: UserAccountName): Either[RenameError, (UserAccount, UserAccountEvent)]
  def delete: Either[DeleteError, (UserAccount, UserAccountEvent)]

  def rename(
    newName: UserAccountName,
    occurredAt: DateTime): Either[RenameError, (UserAccount, UserAccountEvent)]
  def delete(occurredAt: DateTime): Either[DeleteError, (UserAccount, UserAccountEvent)]
}

object UserAccount {
  def apply(
    id: UserAccountId,
    name: UserAccountName,
    emailAddress: EmailAddress,
    occurredAt: DateTime
  ): (UserAccount, UserAccountEvent) =
    (
      UserAccountImpl(id, false, name, emailAddress, occurredAt, occurredAt),
      UserAccountEvent.Created_V1(
        id = DomainEventId.generate(),
        entityId = id,
        name = name,
        emailAddress = emailAddress,
        occurredAt = occurredAt
      ))

  // 互換用に残す2つの時刻を取る形。生成直後の状態は rename で届くため任意の組が届きうる。
  // イベントの occurredAt は createdAt にそろえ、now() は呼ばない。
  def apply(
    id: UserAccountId,
    name: UserAccountName,
    emailAddress: EmailAddress,
    createdAt: DateTime,
    updatedAt: DateTime
  ): (UserAccount, UserAccountEvent) =
    (
      UserAccountImpl(id, false, name, emailAddress, createdAt, updatedAt),
      UserAccountEvent.Created_V1(
        id = DomainEventId.generate(),
        entityId = id,
        name = name,
        emailAddress = emailAddress,
        occurredAt = createdAt
      ))

  /**
   * スナップショットからの復元専用。イベントの適用には使わない（applyEvent は振る舞いを呼ぶ）。 保存された値を値オブジェクトの規則で確かめ、外れたら
   * IllegalStateException で落とす。
   */
  def reconstitute(
    id: String,
    firstName: String,
    lastName: String,
    emailAddress: String,
    deleted: Boolean,
    createdAt: DateTime,
    updatedAt: DateTime
  ): UserAccount = {
    val parsedId = UserAccountId.parseFromString(id) match {
      case Right(v) => v
      case Left(e) => throw new IllegalStateException(s"Invalid id in snapshot: ${e.message}")
    }
    val parsedFirstName = FirstName.parseFromString(firstName) match {
      case Right(v) => v
      case Left(e) =>
        throw new IllegalStateException(s"Invalid firstName in snapshot: ${e.message}")
    }
    val parsedLastName = LastName.parseFromString(lastName) match {
      case Right(v) => v
      case Left(e) => throw new IllegalStateException(s"Invalid lastName in snapshot: ${e.message}")
    }
    val parsedEmail = EmailAddress.parseFromString(emailAddress) match {
      case Right(v) => v
      case Left(e) =>
        throw new IllegalStateException(s"Invalid emailAddress in snapshot: ${e.message}")
    }
    UserAccountImpl(
      parsedId,
      deleted,
      UserAccountName(parsedFirstName, parsedLastName),
      parsedEmail,
      createdAt,
      updatedAt)
  }

  def unapply(
    self: UserAccount): Option[(UserAccountId, UserAccountName, EmailAddress, DateTime, DateTime)] =
    Some((self.id, self.name, self.emailAddress, self.createdAt, self.updatedAt))

  private final case class UserAccountImpl(
    id: UserAccountId,
    deleted: Boolean,
    name: UserAccountName,
    emailAddress: EmailAddress,
    createdAt: DateTime,
    updatedAt: DateTime
  ) extends UserAccount {
    override def rename(
      newName: UserAccountName): Either[RenameError, (UserAccount, UserAccountEvent)] =
      rename(newName, DateTime.now())

    override def rename(
      newName: UserAccountName,
      occurredAt: DateTime): Either[RenameError, (UserAccount, UserAccountEvent)] =
      if (name == newName) {
        Left(RenameError.FamilyNameSame)
      } else {
        val updated = this.copy(name = newName, updatedAt = occurredAt)
        val event = UserAccountEvent.Renamed_V1(
          id = DomainEventId.generate(),
          entityId = id,
          oldName = name,
          newName = newName,
          occurredAt = occurredAt
        )
        Right((updated, event))
      }

    override def delete: Either[DeleteError, (UserAccount, UserAccountEvent)] =
      delete(DateTime.now())

    override def delete(
      occurredAt: DateTime): Either[DeleteError, (UserAccount, UserAccountEvent)] =
      if (deleted) {
        Left(DeleteError.AlreadyDeleted)
      } else {
        val updated = copy(deleted = true, updatedAt = occurredAt)
        val event = UserAccountEvent.Deleted_V1(
          id = DomainEventId.generate(),
          entityId = id,
          occurredAt = occurredAt
        )
        Right((updated, event))
      }
  }
}
