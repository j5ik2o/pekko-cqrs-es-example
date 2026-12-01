// pcee #15：Sharding のパッシベーションで UserAccountAggregate を止める経路の模型
//
// 1つのエンティティについて、Shard（Pekko の classic Shard）、wrapper（GenericClusterAggregateRegistry
// の aggregateWrapper）、子（UserAccountAggregate と Effector の stash）、journal への書き込みを表す。
// 本番のコードとの対応、模型の範囲、検査の手順は specs/passivation/README.md および docs/design/pcee-13-16.md にある。
//
// 実装の違いは IMPL で選ぶ。版ごとにインスタンスの module をこのファイルの末尾に置き、run は版ごとに流す。
//   Main          ：直す前（main df74d96）。子は Stop を処理しない（receiveMessagePartial で落ちる）
//   WrapperStops  ：案 A。wrapper が停止メッセージで Behaviors.stopped になり、子も一緒に止まる。案 E も同じ挙動
//   ChildStops    ：案 B。子の各状態のハンドラーが Stop で止まる。persist・復元の途中は Effector が stash する
//   ChildNoStash  ：壊した版1。案 B から「persist・復元の途中は停止を stash する」ガードを外す
//   ChildStopFirst：壊した版2。案 B の unstash の順を変え、stash のコマンドより先に停止を処理する

module passivationTypes {
  type Impl = Main | WrapperStops | ChildStops | ChildNoStash | ChildStopFirst

  // Shard から見たエンティティの状態（Shard.scala の Active / Passivating、エンティティが無い）
  type ShardState = NoEntity | Active | Passivating

  // 子の相。Recovering は Effector の awaitRecovery、Persisting は waitForMessage（persist の完了待ち）
  type ChildPhase = Dead | Recovering | Ready | Persisting

  type Act = AInit | AClientSend | ARecoveryDone | APersistDone | APassivate | ADeliverStop

  type ShardRec = { st: ShardState, buffered: int }
  type EntityRec = { phase: ChildPhase, stopInMailbox: bool, stopStashed: bool, stashed: int, incarnation: int }
  type Stats = { sent: int, replied: int, lost: int }
}

module passivation {
  import passivationTypes.*

  const IMPL: Impl

  // 送るコマンドの数の上限（どのコマンドも persist するものとして数える）
  pure val MAX_SENT = 3

  // Shard の状態と、Passivating のあいだに Shard が溜めたコマンドの数
  var shard: ShardRec

  // wrapper と子。
  //   stopInMailbox：Shard が送った停止メッセージが wrapper の受信箱にある（まだ処理していない）
  //   stopStashed  ：子（Effector）の stash に停止メッセージがある
  //   stashed      ：子の stash にあるコマンドの数（停止メッセージより前に着いたもの）
  //   incarnation  ：今の子の番号（Shard が起こし直すたびに増える）
  var entity: EntityRec

  // journal への書き込みが出たまま終わっていない incarnation の番号。子が止まっても書き込みは続く
  var inflight: Set[int]

  // 送った数・返信した数・返信されないまま子と一緒に消えた数
  var stats: Stats

  // 直前の action（witness 用）
  var lastAction: Act

  // ---- 純粋な関数 ----

  // 子が止まる瞬間に、返信されずに消えるコマンドの数。persist 中の1件と stash の数から導く
  pure def unrepliedInChild(e: EntityRec): int =
    e.stashed + (if (e.phase == Persisting) 1 else 0)

  // 子が停止メッセージで止まる版か（Main は止まらない。WrapperStops は wrapper が先に止まる）
  pure def childHandlesStop(impl: Impl): bool =
    impl == ChildStops or impl == ChildNoStash or impl == ChildStopFirst

  // 子が今の相で停止メッセージを stash するか（Effector の awaitRecovery と waitForMessage）
  pure def stashesStop(impl: Impl, phase: ChildPhase): bool =
    impl != ChildNoStash and (phase == Recovering or phase == Persisting)

  // ---- 状態の書き換えの部品 ----

  // 子と wrapper が止まった後の Shard の後始末（Shard.entityTerminated の Passivating の枝）。
  // 溜めたコマンドがあれば新しい incarnation を起こし、溜めたものを配る（復元中なので子の stash に入る）。
  // 書き込み（inflight）は止めない。lostNow は呼び出し側が止まる瞬間の状態から導く。
  action entityStopped(fl: Set[int], lostNow: int, repliedNow: int): bool = {
    val restart = shard.buffered > 0
    all {
      shard' = { st: if (restart) Active else NoEntity, buffered: 0 },
      entity' = {
        phase: if (restart) Recovering else Dead,
        stopInMailbox: false,
        stopStashed: false,
        stashed: if (restart) shard.buffered else 0,
        incarnation: if (restart) entity.incarnation + 1 else entity.incarnation,
      },
      stats' = stats.with("replied", stats.replied + repliedNow).with("lost", stats.lost + lostNow),
      inflight' = fl,
    }
  }

  // 子が stash を吐き出す（Effector の stashBuffer.unstashAll）。fl は書き込みの集合（終わった分を除いたもの）、
  // repliedNow は直前に返信した数（0 か 1）。
  // 正しい順：stash のコマンドを先に処理し（最初の1件が persist を始めると、残りは stash に戻る）、停止はその後。
  action unstash(fl: Set[int], repliedNow: int): bool = {
    val e = entity
    val stopFirst = IMPL == ChildStopFirst and e.stopStashed
    if (e.stashed > 0 and not(stopFirst)) all {
      // 次のコマンドで persist を始める。停止メッセージは stash に残る
      entity' = e.with("phase", Persisting).with("stashed", e.stashed - 1),
      inflight' = fl.union(Set(e.incarnation)),
      shard' = shard,
      stats' = stats.with("replied", stats.replied + repliedNow),
    } else if (e.stopStashed and childHandlesStop(IMPL)) {
      // 停止メッセージを処理して止まる。stash に残ったコマンドは返信されない（正しい順なら 0）
      entityStopped(fl, e.stashed, repliedNow)
    } else all {
      // Main：停止メッセージは処理されずに落ちる（stopStashed が消える）。ほかの版：何も残っていない
      entity' = e.with("phase", Ready).with("stopStashed", false),
      inflight' = fl,
      shard' = shard,
      stats' = stats.with("replied", stats.replied + repliedNow),
    }
  }

  // ---- action ----

  action init = all {
    shard' = { st: NoEntity, buffered: 0 },
    entity' = { phase: Dead, stopInMailbox: false, stopStashed: false, stashed: 0, incarnation: 0 },
    inflight' = Set(),
    stats' = { sent: 0, replied: 0, lost: 0 },
    lastAction' = AInit,
  }

  // 呼び出し元がコマンドを1つ送る（ShardRegion → Shard.deliverMessage）
  action clientSend = all {
    stats.sent < MAX_SENT,
    lastAction' = AClientSend,
    stats' = stats.with("sent", stats.sent + 1),
    match shard.st {
      | NoEntity => all {
          // Shard がエンティティを起こし、wrapper が子を spawn する。子は復元中なのでコマンドを stash する
          shard' = shard.with("st", Active),
          entity' = { phase: Recovering, stopInMailbox: false, stopStashed: false, stashed: 1,
                      incarnation: entity.incarnation + 1 },
          inflight' = inflight,
        }
      | Active =>
          // wrapper が子へ転送する
          if (entity.phase == Ready) all {
            entity' = entity.with("phase", Persisting),
            inflight' = inflight.union(Set(entity.incarnation)),
            shard' = shard,
          } else all {
            // 復元中か persist の途中：Effector が stash する
            entity' = entity.with("stashed", entity.stashed + 1),
            inflight' = inflight,
            shard' = shard,
          }
      | Passivating => all {
          // Shard が溜める（appendToMessageBuffer）
          shard' = shard.with("buffered", shard.buffered + 1),
          entity' = entity,
          inflight' = inflight,
        }
    },
  }

  // 子の復元が終わる（Effector の RecoveryCompletedInternal → unstashAll）
  action recoveryDone = all {
    entity.phase == Recovering,
    lastAction' = ARecoveryDone,
    unstash(inflight, 0),
  }

  // incarnation w の journal への書き込みが終わる
  action persistDone(w: int): bool = all {
    inflight.contains(w),
    lastAction' = APersistDone,
    val rest = inflight.exclude(Set(w))
    if (w == entity.incarnation and entity.phase == Persisting)
      // 今の子の書き込み：Effector が PersistedEvents を受け、返信して stash を吐き出す
      unstash(rest, 1)
    else all {
      // 止まった incarnation の書き込み：書き込みだけが終わる
      inflight' = rest,
      shard' = shard,
      entity' = entity,
      stats' = stats,
    },
  }

  // パッシベーションが始まる。きっかけは wrapper の Passivate（受信のタイムアウト）か、Shard の
  // default-idle-strategy のどちらでもよい。Shard は Passivating になり、停止メッセージを送る
  // （Shard.passivate）。時刻は持たないので、Active ならいつでも起きうる。
  // hand-off はこの模型の対象外。hand-off では Shard が entity を unwatch して HandOffStopper に止めさせ、
  // entityStopped（Shard.entityTerminated の Passivating の枝）を通らないので、同じ Shard で entity を
  // 起こし直さない。HandOff の後に来たコマンドは ShardRegion が溜めて新しい home へ配る（BeginHandOff から
  // HandOff までに溜めたものは捨てる）。Pekko v1.1.3 の Shard.handOff と ShardRegion の BeginHandOff・HandOff
  action passivate = all {
    shard.st == Active,
    not(entity.stopInMailbox),
    lastAction' = APassivate,
    shard' = shard.with("st", Passivating),
    entity' = entity.with("stopInMailbox", true),
    inflight' = inflight,
    stats' = stats,
  }

  // wrapper が停止メッセージを受信箱から取り出す。
  // 前提：entity の ID はゼロ値でない。ID がゼロ値で wrapper の受信のタイムアウトが有効なとき
  // （idleTimeout > 0 かつ enablePassivation）、停止メッセージは wrapper のアイドルのメッセージと等しく、
  // wrapper は子へ転送せず Passivate に変える。Shard は Passivating なので捨て、案 B でも詰まると読める（実物では
  // 確かめていない）。
  // この模型はその経路を扱わない（ID は ULID.newULID で作るので、公開 API からは届かない）
  action deliverStop = all {
    entity.stopInMailbox,
    lastAction' = ADeliverStop,
    val e = entity.with("stopInMailbox", false)
    if (IMPL == WrapperStops)
      // 案 A：wrapper がその場で止まり、子も止まる。persist 中と stash のコマンドは返信されない
      entityStopped(inflight, unrepliedInChild(e), 0)
    else if (stashesStop(IMPL, e.phase)) all {
      // 子が persist・復元の途中：Effector が停止メッセージを stash する
      entity' = e.with("stopStashed", true),
      shard' = shard,
      inflight' = inflight,
      stats' = stats,
    } else if (childHandlesStop(IMPL))
      // 子が停止メッセージを処理して止まる（ChildNoStash では persist・復元の途中でも止まる）
      entityStopped(inflight, unrepliedInChild(e), 0)
    else all {
      // Main：子は Stop を処理しない。停止メッセージは落ちる。Shard は Passivating のまま
      entity' = e,
      shard' = shard,
      inflight' = inflight,
      stats' = stats,
    },
  }

  action step = any {
    clientSend,
    recoveryDone,
    all { inflight != Set(), nondet w = inflight.oneOf() persistDone(w) },
    passivate,
    deliverStop,
  }

  // ---- 不変条件 ----

  // 詰まらない：Shard が Passivating のあいだ、停止メッセージはまだ処理の途中にある
  // （wrapper の受信箱か、子の stash）。どちらにも無ければ、子はもう止まらず、Shard は溜め続ける
  val noWedge = shard.st != Passivating or entity.stopInMailbox or entity.stopStashed

  // 返信を失わない：子へ渡したコマンドは、子が止まる前にすべて返信される
  val noLostReply = stats.lost == 0

  // 書き手は1つ：journal への書き込みが出たままの incarnation は、いつも1つまで
  val singleWriter = inflight.size() <= 1

  // 帳簿（模型の自己検査）：送ったコマンドは、返信済み・消えた・子の stash・persist 中・Shard の溜め、のどれか1つにある
  val bookkeeping =
    stats.sent == stats.replied + stats.lost + shard.buffered
      + (if (entity.phase == Dead) 0 else unrepliedInChild(entity))

  // ---- witness（到達の確かめ。--witnesses で、真になった trace の数を数える） ----

  val wClientSend = lastAction == AClientSend
  val wRecoveryDone = lastAction == ARecoveryDone
  val wPersistDone = lastAction == APersistDone
  val wPassivate = lastAction == APassivate
  val wDeliverStop = lastAction == ADeliverStop
  // persist の途中に停止メッセージが stash される
  val wStopStashedWhilePersisting = entity.stopStashed and entity.phase == Persisting
  // 復元の途中に停止メッセージが stash される
  val wStopStashedWhileRecovering = entity.stopStashed and entity.phase == Recovering
  // 停止の処理で子が止まり、エンティティが無くなる
  val wStoppedByStop = lastAction != AInit and shard.st == NoEntity and entity.incarnation > 0
  // Shard が溜めたコマンドのために、新しい incarnation が起きる
  val wRestarted = entity.incarnation >= 2 and shard.st == Active
  // Passivating のあいだに Shard がコマンドを溜める
  val wBuffered = shard.buffered > 0
  // Effector の stash にコマンドと停止メッセージの両方がある（unstash の順序を検証する重要状態）
  val wCommandAndStopStashed = entity.stashed > 0 and entity.stopStashed
  // 届かないはずの状態（--witnesses の読み方の較正用。0 trace になるはず）
  val wNeverSentOverMax = stats.sent > MAX_SENT
}

// ---- 版ごとのインスタンス（quint run の --main に渡す） ----
module passivationMain {
  import passivationTypes.*
  import passivation(IMPL = Main).*
}

module passivationA {
  import passivationTypes.*
  import passivation(IMPL = WrapperStops).*
}

module passivationB {
  import passivationTypes.*
  import passivation(IMPL = ChildStops).*
}

module passivationBNoStash {
  import passivationTypes.*
  import passivation(IMPL = ChildNoStash).*
}

module passivationBStopFirst {
  import passivationTypes.*
  import passivation(IMPL = ChildStopFirst).*
}
