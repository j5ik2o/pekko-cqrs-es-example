// Read Model Updater (RMU) の状態機械モデル
//
// 1つの persistenceId（UserAccount）について、Write 側のイベント書き込み（journal）、
// DynamoDB Streams 経由の JournalHeadRecord 配信（重複・順序逆転・移行・欠損を含む）、
// UserAccountReadModelUpdater（トランザクション内チェックポイント更新と冪等投影）、
// ReadModelUpdatePipeline（DB コミット後の SNS 通知と失敗時再試行）を表す。
// 本番コードとの対応、抽象化の範囲、検査手順は specs/read-model-updater/README.md を参照。
//
// 実装の違いは IMPL で選ぶ。版ごとのインスタンス module をファイル末尾に置く。
//   Prod                    : 本番実装（UserAccountReadModelUpdater + ReadModelUpdatePipeline）
//   NoCheckpointFilter      : ミュータント1。eventsAfter の checkpoint フィルタを外す
//   NoValidateRenamed       : ミュータント2。Renamed_V1 の 0 行更新検証（validateRenamedRows）を外す
//   UnsortedApply           : ミュータント3。eventsAfter のシーケンス番号昇順ソートを外す（降順適用）
//   NoEventsEndBeforeHead   : ミュータント4。decide の lastEvent != head 検証を外す
//   NotifyBeforeCommit      : ミュータント5。DB トランザクション失敗時にも SNS 通知を送る
//   NotifyOnMigration       : ミュータント6。SkipMigrationRecord でも SNS 通知を送る
//   NoNotifyOnNothingToApply: ミュータント7。NothingToApply で SNS 通知を省く（再試行で通知ロスト）

module readModelUpdaterTypes {
  type Impl =
    | Prod
    | NoCheckpointFilter
    | NoValidateRenamed
    | UnsortedApply
    | NoEventsEndBeforeHead
    | NotifyBeforeCommit
    | NotifyOnMigration
    | NoNotifyOnNothingToApply

  // UserAccountEvent の種別（Created_V1 / Renamed_V1 / Deleted_V1）
  type EventKind = EvCreated | EvRenamed | EvDeleted

  // ジャーナル上の1イベント（seq は 1 始まりの連番、name はアカウント名の抽象値）
  type DomainEvent = { seq: int, kind: EventKind, name: int }

  // Read Model（user_accounts テーブルの1行）
  type ReadModelRow = { exists: bool, name: int }

  // DynamoDB Streams から届く JournalHeadRecord
  type HeadRecord = { head: int, events: Set[DomainEvent] }

  // UserAccountReadModelUpdater.ApplyDecision
  type Decision =
    | DApply
    | DNothingToApply
    | DSkipMigration
    | DMigrationAhead
    | DEventsEndBeforeHead

  // ReadModelUpdatePipeline の DB コミット済み・SNS 通知待ち状態
  type PipelineRec = { pending: bool, head: int, isMigration: bool }

  // 直前の action（witness 用）
  type Act =
    | AInit
    | AWriteEvent
    | AEmitMigration
    | AEmitTruncated
    | AProcessApplyOk
    | AProcessApplyFail
    | ANotifyOk
    | ANotifyFail

  // 実行結果と重要経路の観測カウンタ
  type Stats = {
    applyAttempts: int,
    applyOk: int,
    applyFail: int,
    notifyAttempts: int,
    notifyOk: int,
    notifyFail: int,
    migrationSkipped: int,
    duplicateReplays: int,
    outOfOrderRenamedFails: int,
    multiEventApplies: int,
    retriedNotifyRecovered: int,
  }

  type ApplyStepResult = { ok: bool, row: ReadModelRow }
}

module readModelUpdater {
  import readModelUpdaterTypes.*

  const IMPL: Impl

  // 1エンティティあたりの最大イベント数（Created + Renamed/Deleted の最大3件）
  pure val MAX_SEQ = 3

  // Write 側が確定したイベント列（seq = 1..journal.length()）
  var journal: List[DomainEvent]

  // DynamoDB Streams に流れた JournalHeadRecord の集合（重複配信・順序逆転リプレイを許す）
  var stream: Set[HeadRecord]

  // Read Model（user_accounts テーブル）と read_model_checkpoints テーブルの現在値
  var readModel: ReadModelRow
  var checkpoint: int
  var prevCheckpoint: int

  // DB コミット後・SNS 通知前のパイプライン状態
  var pipeline: PipelineRec

  // 外部 SNS トピックに発行された sequenceNr の集合
  var notified: Set[int]

  // 移行レコードに対して誤って通知が発行されたか
  var migrationNotified: bool

  // 非移行レコードで ReadModelUpdatePipeline.process が Right(()) を返した head の集合
  var acked: Set[int]

  // 直前に通知失敗した head の集合（再試行回復の witness 用）
  var notifyFailedHeads: Set[int]

  // 帳簿・観測用カウンタと直前 action
  var stats: Stats
  var lastAction: Act

  // ---- 純粋関数 ----

  pure def isDeleted(j: List[DomainEvent]): bool =
    j.length() > 0 and j[j.length() - 1].kind == EvDeleted

  pure def maxEventSeq(evs: Set[DomainEvent]): int =
    evs.fold(0, (acc, e) => if (e.seq > acc) e.seq else acc)

  pure def sortedEventsAsc(evs: Set[DomainEvent]): List[DomainEvent] =
    range(1, MAX_SEQ + 1).foldl([], (acc, s) =>
      val matching = evs.filter(e => e.seq == s)
      if (matching.size() == 0) acc
      else matching.fold(acc, (a, e) => a.append(e))
    )

  pure def sortedEventsDesc(evs: Set[DomainEvent]): List[DomainEvent] =
    range(1, MAX_SEQ + 1).foldr([], (s, acc) =>
      val matching = evs.filter(e => e.seq == s)
      if (matching.size() == 0) acc
      else matching.fold(acc, (a, e) => a.append(e))
    )

  // JournalHeadRecord.eventsAfter(checkpoint) に対応
  pure def eventsAfter(impl: Impl, rec: HeadRecord, cp: int): List[DomainEvent] = {
    val filtered =
      if (impl == NoCheckpointFilter) rec.events
      else rec.events.filter(e => e.seq > cp)
    if (impl == UnsortedApply) sortedEventsDesc(filtered)
    else sortedEventsAsc(filtered)
  }

  // UserAccountReadModelUpdater.decide に対応
  pure def decide(impl: Impl, rec: HeadRecord, cp: int): Decision =
    if (rec.events.size() == 0) {
      if (cp < rec.head) DMigrationAhead else DSkipMigration
    } else {
      val lastEv = maxEventSeq(rec.events)
      val pending = eventsAfter(impl, rec, cp)
      if (impl != NoEventsEndBeforeHead and lastEv != rec.head) {
        DEventsEndBeforeHead
      } else if (pending.length() == 0) {
        DNothingToApply
      } else {
        DApply
      }
    }

  // UserAccountReadModelUpdater.applyEvent + validateRenamedRows に対応
  pure def applySingleEvent(impl: Impl, row: ReadModelRow, ev: DomainEvent): ApplyStepResult =
    if (ev.kind == EvCreated) {
      { ok: true, row: { exists: true, name: ev.name } }
    } else if (ev.kind == EvRenamed) {
      if (not(row.exists) and impl != NoValidateRenamed) {
        { ok: false, row: row }
      } else if (row.exists) {
        { ok: true, row: { exists: true, name: ev.name } }
      } else {
        // NoValidateRenamed: 0 行更新でも失敗させず行は存在しないまま
        { ok: true, row: row }
      }
    } else {
      { ok: true, row: { exists: false, name: 0 } }
    }

  pure def applyEventList(impl: Impl, initRow: ReadModelRow, evs: List[DomainEvent]): ApplyStepResult =
    evs.foldl({ ok: true, row: initRow }, (acc, ev) =>
      if (not(acc.ok)) acc else applySingleEvent(impl, acc.row, ev)
    )

  // ReadModelUpdatePipeline.notificationFor に対応
  pure def shouldNotify(impl: Impl, d: Decision): bool =
    if (d == DApply) true
    else if (d == DNothingToApply) impl != NoNotifyOnNothingToApply
    else if (d == DSkipMigration) impl == NotifyOnMigration
    else false

  // 参照仕様：journal の 1..cp を順に畳み込んだ期待 Read Model 状態
  pure def expectedProjection(j: List[DomainEvent], cp: int): ReadModelRow =
    j.foldl({ exists: false, name: 0 }, (row, ev) =>
      if (ev.seq <= cp) applySingleEvent(Prod, row, ev).row else row
    )

  pure def canCommitDecision(impl: Impl, rec: HeadRecord, cp: int, row: ReadModelRow): bool = {
    val d = decide(impl, rec, cp)
    if (d == DApply) {
      val pending = eventsAfter(impl, rec, cp)
      applyEventList(impl, row, pending).ok
    } else {
      d == DNothingToApply or d == DSkipMigration
    }
  }

  pure def hasMigrationFor(s: Set[HeadRecord], h: int): bool =
    s.exists(r => r.events.size() == 0 and r.head == h)

  pure def hasTruncated(s: Set[HeadRecord]): bool =
    s.exists(r => r.events.size() > 0 and maxEventSeq(r.events) < r.head)

  // ---- action ----

  action init = all {
    journal' = [],
    stream' = Set(),
    readModel' = { exists: false, name: 0 },
    checkpoint' = 0,
    prevCheckpoint' = 0,
    pipeline' = { pending: false, head: 0, isMigration: false },
    notified' = Set(),
    migrationNotified' = false,
    acked' = Set(),
    notifyFailedHeads' = Set(),
    stats' = {
      applyAttempts: 0,
      applyOk: 0,
      applyFail: 0,
      notifyAttempts: 0,
      notifyOk: 0,
      notifyFail: 0,
      migrationSkipped: 0,
      duplicateReplays: 0,
      outOfOrderRenamedFails: 0,
      multiEventApplies: 0,
      retriedNotifyRecovered: 0,
    },
    lastAction' = AInit,
  }

  // Write 側がイベントを1件永続化し、JournalHeadRecord（単一イベント版＋必要に応じ複数イベント版）をストリームへ出す
  action writeEvent(kind: EventKind): bool = {
    val nextSeq = journal.length() + 1
    val validKind =
      if (nextSeq == 1) kind == EvCreated
      else kind == EvRenamed or kind == EvDeleted
    val ev = { seq: nextSeq, kind: kind, name: if (kind == EvDeleted) 0 else nextSeq }
    val newJournal = journal.append(ev)
    val singleRec = { head: nextSeq, events: Set(ev) }
    val emitted =
      if (nextSeq >= 2) {
        val prevEv = journal[nextSeq - 2]
        Set(singleRec, { head: nextSeq, events: Set(prevEv, ev) })
      } else {
        Set(singleRec)
      }
    all {
      not(pipeline.pending),
      journal.length() < MAX_SEQ,
      not(isDeleted(journal)),
      validKind,
      journal' = newJournal,
      stream' = stream.union(emitted),
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = prevCheckpoint,
      pipeline' = pipeline,
      notified' = notified,
      migrationNotified' = migrationNotified,
      acked' = acked,
      notifyFailedHeads' = notifyFailedHeads,
      stats' = stats,
      lastAction' = AWriteEvent,
    }
  }

  // 移行レコード（events が空の JournalHeadRecord）がストリームへ届く
  action emitMigration = {
    val h = journal.length()
    all {
      not(pipeline.pending),
      journal.length() > 0,
      not(hasMigrationFor(stream, h)),
      journal' = journal,
      stream' = stream.union(Set({ head: h, events: Set() })),
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = prevCheckpoint,
      pipeline' = pipeline,
      notified' = notified,
      migrationNotified' = migrationNotified,
      acked' = acked,
      notifyFailedHeads' = notifyFailedHeads,
      stats' = stats,
      lastAction' = AEmitMigration,
    }
  }

  // 欠損レコード（events の最大番号が head より小さいレコード）がストリームへ届く
  action emitTruncated = {
    val h = journal.length()
    all {
      not(pipeline.pending),
      journal.length() >= 2,
      not(hasTruncated(stream)),
      journal' = journal,
      stream' = stream.union(Set({ head: h, events: Set(journal[0]) })),
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = prevCheckpoint,
      pipeline' = pipeline,
      notified' = notified,
      migrationNotified' = migrationNotified,
      acked' = acked,
      notifyFailedHeads' = notifyFailedHeads,
      stats' = stats,
      lastAction' = AEmitTruncated,
    }
  }

  // UserAccountReadModelUpdater.apply が DB トランザクションをコミット成功する
  action processApplyOk(rec: HeadRecord): bool = {
    val d = decide(IMPL, rec, checkpoint)
    val pending = eventsAfter(IMPL, rec, checkpoint)
    val applied = applyEventList(IMPL, readModel, pending)
    val newRow = if (d == DApply) applied.row else readModel
    val newCp = if (d == DApply) pending[pending.length() - 1].seq else checkpoint
    val notify = shouldNotify(IMPL, d)
    val immediateAck = (d == DApply or d == DNothingToApply) and not(notify)
    all {
      not(pipeline.pending),
      rec.in(stream),
      canCommitDecision(IMPL, rec, checkpoint, readModel),
      journal' = journal,
      stream' = stream,
      readModel' = newRow,
      checkpoint' = newCp,
      prevCheckpoint' = checkpoint,
      pipeline' = { pending: notify, head: rec.head, isMigration: d == DSkipMigration },
      notified' = notified,
      migrationNotified' = migrationNotified,
      acked' = if (immediateAck) acked.union(Set(rec.head)) else acked,
      notifyFailedHeads' = notifyFailedHeads,
      stats' = {
        ...stats,
        applyAttempts: stats.applyAttempts + 1,
        applyOk: stats.applyOk + 1,
        migrationSkipped: stats.migrationSkipped + (if (d == DSkipMigration) 1 else 0),
        duplicateReplays: stats.duplicateReplays + (if (d == DNothingToApply) 1 else 0),
        multiEventApplies: stats.multiEventApplies + (if (d == DApply and pending.length() >= 2) 1 else 0),
      },
      lastAction' = AProcessApplyOk,
    }
  }

  // UserAccountReadModelUpdater.apply が失敗し DB トランザクションがロールバックされる
  // （MigrationRecordAhead / EventsEndBeforeHead / validateRenamedRows 失敗 / 一時的な DB 障害を含む）
  action processApplyFail(rec: HeadRecord): bool = {
    val d = decide(IMPL, rec, checkpoint)
    val pending = eventsAfter(IMPL, rec, checkpoint)
    val renameFailed = d == DApply and not(applyEventList(IMPL, readModel, pending).ok)
    val leakNotify = IMPL == NotifyBeforeCommit and rec.events.size() > 0
    all {
      not(pipeline.pending),
      rec.in(stream),
      journal' = journal,
      stream' = stream,
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = checkpoint,
      pipeline' = pipeline,
      notified' = if (leakNotify) notified.union(Set(rec.head)) else notified,
      migrationNotified' = migrationNotified,
      acked' = acked,
      notifyFailedHeads' = notifyFailedHeads,
      stats' = {
        ...stats,
        applyAttempts: stats.applyAttempts + 1,
        applyFail: stats.applyFail + 1,
        outOfOrderRenamedFails: stats.outOfOrderRenamedFails + (if (renameFailed) 1 else 0),
      },
      lastAction' = AProcessApplyFail,
    }
  }

  // ReadModelUpdateNotifier.publish が成功し、pipeline.process が Right(()) を返す
  action notifyOk = {
    val h = pipeline.head
    val isMig = pipeline.isMigration
    val recovered = h.in(notifyFailedHeads)
    all {
      pipeline.pending,
      journal' = journal,
      stream' = stream,
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = checkpoint,
      pipeline' = { pending: false, head: 0, isMigration: false },
      notified' = if (isMig) notified else notified.union(Set(h)),
      migrationNotified' = (migrationNotified or isMig),
      acked' = if (isMig) acked else acked.union(Set(h)),
      notifyFailedHeads' = notifyFailedHeads.exclude(Set(h)),
      stats' = {
        ...stats,
        notifyAttempts: stats.notifyAttempts + 1,
        notifyOk: stats.notifyOk + 1,
        retriedNotifyRecovered: stats.retriedNotifyRecovered + (if (recovered) 1 else 0),
      },
      lastAction' = ANotifyOk,
    }
  }

  // ReadModelUpdateNotifier.publish が失敗し、pipeline.process が Left(Failure.Notify) を返す
  // （LambdaHandler が再試行対象に戻すため、ストリーム上のレコードは残り再実行される）
  action notifyFail = {
    val h = pipeline.head
    all {
      pipeline.pending,
      journal' = journal,
      stream' = stream,
      readModel' = readModel,
      checkpoint' = checkpoint,
      prevCheckpoint' = checkpoint,
      pipeline' = { pending: false, head: 0, isMigration: false },
      notified' = notified,
      migrationNotified' = migrationNotified,
      acked' = acked,
      notifyFailedHeads' = if (pipeline.isMigration) notifyFailedHeads else notifyFailedHeads.union(Set(h)),
      stats' = {
        ...stats,
        notifyAttempts: stats.notifyAttempts + 1,
        notifyFail: stats.notifyFail + 1,
      },
      lastAction' = ANotifyFail,
    }
  }

  action step = any {
    all {
      nondet kind = (if (journal.length() == 0) Set(EvCreated) else Set(EvRenamed, EvDeleted)).oneOf()
      writeEvent(kind)
    },
    emitMigration,
    emitTruncated,
    all { stream != Set(), nondet rec = stream.oneOf() processApplyOk(rec) },
    all { stream != Set(), nondet rec = stream.oneOf() processApplyFail(rec) },
    notifyOk,
    notifyFail,
  }

  // ---- 不変条件 ----

  // 1. チェックポイント単調性：checkpoint は後退せず、journal の末尾も超えない
  val checkpointMonotonic: bool =
    checkpoint >= prevCheckpoint and checkpoint >= 0 and checkpoint <= journal.length()

  // 2. 冪等投影と順序逆転耐性：確定済み Read Model は常に journal[1..checkpoint] の順次適用と一致する
  val projectionMatchesJournal: bool =
    readModel == expectedProjection(journal, checkpoint)

  // 3. コミット後通知：SNS 通知された番号は必ず DB コミット済み（1..checkpoint）であり、移行レコードは通知しない
  val notifyImpliesCommitted: bool =
    notified.forall(s => s >= 1 and s <= checkpoint) and not(migrationNotified)

  // 4. 再試行時の通知非ロスト：非移行レコードで process が成功（acked）したなら必ず SNS 通知済み
  val ackedImpliesNotified: bool =
    acked.subseteq(notified)

  // 5. 帳簿（モデル自己検査）：試行回数と成功・失敗件数の保存則およびジャーナル連番整合
  val bookkeeping: bool =
    journal.length() <= MAX_SEQ
      and (journal.length() == 0 or 0.to(journal.length() - 1).forall(i => journal[i].seq == i + 1))
      and stats.applyAttempts == stats.applyOk + stats.applyFail
      and stats.notifyAttempts == stats.notifyOk + stats.notifyFail

  // ---- witness（到達性の確認） ----

  // 全 action 到達 witness
  val wWriteEvent = lastAction == AWriteEvent
  val wEmitMigration = lastAction == AEmitMigration
  val wEmitTruncated = lastAction == AEmitTruncated
  val wProcessApplyOk = lastAction == AProcessApplyOk
  val wProcessApplyFail = lastAction == AProcessApplyFail
  val wNotifyOk = lastAction == ANotifyOk
  val wNotifyFail = lastAction == ANotifyFail

  // 重要状態 witness
  val wDuplicateReplay = stats.duplicateReplays > 0
  val wMigrationSkipped = stats.migrationSkipped > 0
  val wOutOfOrderRenamedFail = stats.outOfOrderRenamedFails > 0
  val wMultiEventApplied = stats.multiEventApplies > 0
  val wRetriedNotifyRecovered = stats.retriedNotifyRecovered > 0
  val wDeletedProjected = checkpoint > 0 and not(readModel.exists) and isDeleted(journal)
  val wFullConvergence = journal.length() == MAX_SEQ and checkpoint == MAX_SEQ and MAX_SEQ.in(notified)

  // 較正用（到達不可）：0 trace になるはず（ci-runs.txt には入れず *_test.qnt で偽を検証）
  val wNeverJournalOverMax = journal.length() > MAX_SEQ
}

// ---- 版ごとのインスタンス（quint run の --main に渡す） ----

module rmuProd {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = Prod).*
}

module rmuNoCheckpointFilter {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NoCheckpointFilter).*
}

module rmuNoValidateRenamed {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NoValidateRenamed).*
}

module rmuUnsortedApply {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = UnsortedApply).*
}

module rmuNoEventsEndBeforeHead {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NoEventsEndBeforeHead).*
}

module rmuNotifyBeforeCommit {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NotifyBeforeCommit).*
}

module rmuNotifyOnMigration {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NotifyOnMigration).*
}

module rmuNoNotifyOnNothingToApply {
  import readModelUpdaterTypes.*
  import readModelUpdater(IMPL = NoNotifyOnNothingToApply).*
}
