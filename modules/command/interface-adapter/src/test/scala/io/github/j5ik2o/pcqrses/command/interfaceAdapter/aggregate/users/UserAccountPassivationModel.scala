package io.github.j5ik2o.pcqrses.command.interfaceAdapter.aggregate.users

import io.github.j5ik2o.pcqrses.command.domain.users.{
  EmailAddress,
  GetError,
  RenameError,
  UserAccountId,
  UserAccountName
}
import io.github.j5ik2o.pcqrses.command.interfaceAdapter.contract.users.UserAccountProtocol.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.{ActorRef, Behavior}

/**
 * #15 の性質テストの部品：送るメッセージの記述、純粋なモデル、Shard の代わりをする親。
 *
 * 入力の全体 U は「状態 {NotCreated, Created, Deleted} × メッセージ {Create, Rename, Delete, Get, Stop} × ID
 * {集約と同じ, 違う}」。モデルは U の各要素を、受理する A（返信あり）・受理しない N（返信なし）・停止 S のどれかに分ける （設計 docs/design/pcee-13-16.md
 * の「PBT の性質（#15）」）。
 */
object UserAccountPassivationModel {

  /** 停止メッセージの ID は本番と同じゼロ値（`UserAccountAggregateRegistry.StopMessageId`） */
  val StopMessageId: UserAccountId = UserAccountId.from("00000000000000000000000000")

  /** 送るメッセージの記述。返信先は送るときに埋める */
  sealed trait Msg {
    def id: UserAccountId
  }
  object Msg {
    final case class Create(id: UserAccountId, name: UserAccountName, email: EmailAddress)
      extends Msg
    final case class Rename(id: UserAccountId, name: UserAccountName) extends Msg
    final case class Delete(id: UserAccountId) extends Msg
    final case class Get(id: UserAccountId) extends Msg
    final case class Stop(id: UserAccountId) extends Msg
  }

  /**
   * 失敗の出力用の短い表記。名・姓は長さ（UTF-16 の単位）とハッシュだけを出す。sbt の fork とのやりとりは1件の 文字列に上限があり、256
   * 文字の名を並べた出力をそのまま出すと、テストの実行そのものが切れるため。
   */
  def show(name: UserAccountName): String = {
    def one(s: String) = f"${s.length}%d字#${s.hashCode}%08x"
    s"${one(name.breachEncapsulationOfFirstName.asString)}/${one(name.breachEncapsulationOfLastName.asString)}"
  }

  def show(id: UserAccountId): String = id.asString

  def show(msg: Msg): String = msg match {
    case Msg.Create(id, name, email) => s"Create(${show(id)}, ${show(name)}, ${email.asString})"
    case Msg.Rename(id, name) => s"Rename(${show(id)}, ${show(name)})"
    case Msg.Delete(id) => s"Delete(${show(id)})"
    case Msg.Get(id) => s"Get(${show(id)})"
    case Msg.Stop(id) => s"Stop(${show(id)})"
  }

  def showObserved(observed: Any): String = observed match {
    case UserView(id, name, email) => s"GetSucceeded(${show(id)}, ${show(name)}, ${email.asString})"
    case other => other.toString
  }

  def toCommand(msg: Msg, replyTo: ActorRef[Any]): Command = msg match {
    case Msg.Create(id, name, email) => Create(id, name, email, replyTo)
    case Msg.Rename(id, name) => Rename(id, name, replyTo)
    case Msg.Delete(id) => Delete(id, replyTo)
    case Msg.Get(id) => Get(id, replyTo)
    case Msg.Stop(id) => Stop(id)
  }

  /** `GetSucceeded` の比較用。`createdAt`・`updatedAt` はイベントの発生時刻としてリプレイで検査する */
  final case class UserView(id: UserAccountId, name: UserAccountName, email: EmailAddress)

  def observe(reply: Any): Any = reply match {
    case GetSucceeded(user) => UserView(user.id, user.name, user.emailAddress)
    case other => other
  }

  enum State {
    case NotCreated
    case Created(name: UserAccountName, email: EmailAddress)
    case Deleted
  }

  enum Outcome {
    case Reply(observed: Any)
    case NoReply
    case Stopped

    override def toString: String = this match {
      case Reply(observed) => s"返信 ${showObserved(observed)}"
      case NoReply => "返信なし"
      case Stopped => "停止"
    }
  }

  /** 集約 `id` に `msg` を渡したときの、次の状態と結果 */
  def step(id: UserAccountId, state: State, msg: Msg): (State, Outcome) = (state, msg) match {
    case (_, Msg.Stop(_)) => (state, Outcome.Stopped)

    case (State.NotCreated, Msg.Create(`id`, name, email)) =>
      (State.Created(name, email), Outcome.Reply(CreateSucceeded(id)))
    case (State.NotCreated, Msg.Get(`id`)) =>
      (state, Outcome.Reply(GetFailed(id, GetError.NotFound)))

    case (State.Created(name, _), Msg.Rename(`id`, newName)) if name == newName =>
      (state, Outcome.Reply(RenameFailed(id, RenameError.FamilyNameSame)))
    case (State.Created(_, email), Msg.Rename(`id`, newName)) =>
      (State.Created(newName, email), Outcome.Reply(RenameSucceeded(id)))
    // Created の Delete はいつも成功する（DeleteFailed は Created の集約からは出ない）
    case (State.Created(_, _), Msg.Delete(`id`)) =>
      (State.Deleted, Outcome.Reply(DeleteSucceeded(id)))
    case (State.Created(name, email), Msg.Get(`id`)) =>
      (state, Outcome.Reply(UserView(id, name, email)))

    // Deleted の Get は ID を確かめない（UserAccountAggregate.handleDeleted）
    case (State.Deleted, Msg.Get(other)) =>
      (state, Outcome.Reply(GetFailed(other, GetError.NotFound)))

    case _ => (state, Outcome.NoReply)
  }

  /** 列を流したときの、各メッセージの結果 */
  def run(id: UserAccountId, msgs: Seq[Msg]): (State, Vector[Outcome]) =
    msgs.foldLeft((State.NotCreated: State, Vector.empty[Outcome])) { case ((s, acc), m) =>
      val (next, outcome) = step(id, s, m)
      (next, acc :+ outcome)
    }

  def expectedReplies(id: UserAccountId, msgs: Seq[Msg]): Vector[Any] =
    run(id, msgs)._2.collect { case Outcome.Reply(observed) => observed }

  /** モデル上で永続化が発生する成功コマンド数（CreateSucceeded + RenameSucceeded + DeleteSucceeded） */
  def expectedPersistedCount(id: UserAccountId, msgs: Seq[Msg]): Long =
    run(id, msgs)._2.count {
      case Outcome.Reply(_: CreateSucceeded | _: RenameSucceeded | _: DeleteSucceeded) => true
      case _ => false
    }.toLong

  /**
   * Shard の代わりをする親（Pekko v1.1.3 `Shard` の、1エンティティの停止の経路だけを写す）。
   *
   *   - Active：コマンドを子へ渡す。`Stop` が来たら子へ渡し（Shard が停止メッセージを送る `Shard.scala` L988 に当たる）、 Passivating
   *     に入る。
   *   - Passivating：コマンドを溜める（L1075–1076）。重ねて来た `Stop` は捨てる（L977–981）。子の `Terminated` を
   *     受けたら、溜めがあれば新しい子を起こして配る（L952–953）。
   *   - NoEntity：コマンドが来たら子を起こす。`Stop` は捨てる。
   *
   * Quint の模型（specs/passivation/passivation.qnt）では、Active・Passivating・NoEntity が `shard.st`、溜めが
   * `shard.buffered`、子の世代が `entity.incarnation`、`Stop` を受けて子へ渡すのが `passivate`＋`deliverStop` に当たる。
   */
  object ShardStandIn {
    sealed trait Protocol
    final case class Deliver(command: Command) extends Protocol
    private final case class ChildTerminated(child: ActorRef[Command]) extends Protocol

    def apply(id: UserAccountId): Behavior[Protocol] = Behaviors.setup { context =>
      var incarnation = 0

      def spawnChild(): ActorRef[Command] = {
        incarnation += 1
        val child = context.spawn(UserAccountAggregate(id), s"aggregate-$incarnation")
        context.watchWith(child, ChildTerminated(child))
        child
      }

      def noEntity: Behavior[Protocol] = Behaviors.receiveMessagePartial {
        case Deliver(_: Stop) => Behaviors.same
        case Deliver(command) =>
          val child = spawnChild()
          child ! command
          active(child)
      }

      def active(child: ActorRef[Command]): Behavior[Protocol] = Behaviors.receiveMessage {
        case Deliver(stop: Stop) =>
          child ! stop
          passivating(child, Vector.empty)
        case Deliver(command) =>
          child ! command
          Behaviors.same
        case ChildTerminated(_) => noEntity
      }

      def passivating(child: ActorRef[Command], buffered: Vector[Command]): Behavior[Protocol] =
        Behaviors.receiveMessage {
          case Deliver(_: Stop) => Behaviors.same
          case Deliver(command) => passivating(child, buffered :+ command)
          case ChildTerminated(_) if buffered.isEmpty => noEntity
          case ChildTerminated(_) =>
            val next = spawnChild()
            buffered.foreach(next ! _)
            active(next)
        }

      noEntity
    }
  }
}
