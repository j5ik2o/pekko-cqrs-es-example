// Read Model Updater (RMU) の決定的シナリオ・witness 到達性・ミュータント検証テスト。
// 版ごとに module を分け、tools/quint-check-specs.sh（quint test --main=<module>）で全件流す。

// ---- 本番仕様（Prod） ----
module rmuProdTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = Prod).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val ev2Rename = { seq: 2, kind: EvRenamed, name: 2 }
  pure val ev3Delete = { seq: 3, kind: EvDeleted, name: 0 }
  pure val rec1 = { head: 1, events: Set(ev1) }
  pure val rec2Rename = { head: 2, events: Set(ev2Rename) }
  pure val rec12Rename = { head: 2, events: Set(ev1, ev2Rename) }
  pure val rec3Delete = { head: 3, events: Set(ev3Delete) }
  pure val mig2 = { head: 2, events: Set() }
  pure val trunc2 = { head: 2, events: Set(ev1) }

  // 正常系：Created -> Renamed -> Deleted の投影とコミット後 SNS 通知、最終状態収束
  run prodHappyPathCreateRenameDeleteTest =
    init
      .then(writeEvent(EvCreated))
      .expect(journal.length() == 1 and wWriteEvent and not(wNeverJournalOverMax))
      .then(processApplyOk(rec1))
      .expect(checkpoint == 1 and readModel == { exists: true, name: 1 } and pipeline.pending)
      .then(notifyOk)
      .expect(1.in(notified) and 1.in(acked) and wNotifyOk)
      .then(writeEvent(EvRenamed))
      .then(processApplyOk(rec2Rename))
      .then(notifyOk)
      .expect(checkpoint == 2 and readModel == { exists: true, name: 2 } and 2.in(notified))
      .then(writeEvent(EvDeleted))
      .then(processApplyOk(rec3Delete))
      .then(notifyOk)
      .expect(
        checkpoint == 3
          and not(readModel.exists)
          and wDeletedProjected
          and wFullConvergence
          and checkpointMonotonic
          and projectionMatchesJournal
          and notifyImpliesCommitted
          and ackedImpliesNotified
          and bookkeeping
      )

  // 重複配信・古いレコードの順序逆転リプレイに対する冪等投影
  run prodDuplicateAndStaleReplayIdempotentTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      .then(processApplyOk(rec1))
      .then(notifyOk)
      .then(processApplyOk(rec2Rename))
      .then(notifyOk)
      .expect(checkpoint == 2 and readModel == { exists: true, name: 2 })
      // 古い rec1（Created）を再配信しても checkpoint と readModel は後退せず NothingToApply
      .then(processApplyOk(rec1))
      .expect(
        checkpoint == 2
          and readModel == { exists: true, name: 2 }
          and wDuplicateReplay
          and pipeline.pending
          and pipeline.head == 1
      )
      .then(notifyOk)
      .expect(
        checkpoint == 2
          and readModel == { exists: true, name: 2 }
          and checkpointMonotonic
          and projectionMatchesJournal
          and notifyImpliesCommitted
          and ackedImpliesNotified
          and bookkeeping
      )

  // 順序逆転（Created より先に Renamed が到着）は validateRenamedRows でロールバックし通知を出さない
  run prodOutOfOrderRenamedRollsBackThenConvergesTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      .expect(checkpoint == 0 and not(readModel.exists))
      // rec2Rename を先に処理すると失敗し、DB ロールバック・SNS 未通知
      .then(processApplyFail(rec2Rename))
      .expect(
        checkpoint == 0
          and not(readModel.exists)
          and notified == Set()
          and not(pipeline.pending)
          and wOutOfOrderRenamedFail
          and notifyImpliesCommitted
      )
      // その後 rec1 -> rec2Rename の順に再実行すれば最終状態へ収束する
      .then(processApplyOk(rec1))
      .then(notifyOk)
      .then(processApplyOk(rec2Rename))
      .then(notifyOk)
      .expect(
        checkpoint == 2
          and readModel == { exists: true, name: 2 }
          and notified == Set(1, 2)
          and projectionMatchesJournal
          and checkpointMonotonic
          and notifyImpliesCommitted
          and ackedImpliesNotified
      )

  // DB コミット後に SNS 通知が失敗した場合、再試行（NothingToApply）で通知が回復する
  run prodNotifyFailureAndRetryRecoversTest =
    init
      .then(writeEvent(EvCreated))
      .then(processApplyOk(rec1))
      .expect(checkpoint == 1 and pipeline.pending and notified == Set())
      .then(notifyFail)
      .expect(
        checkpoint == 1
          and notified == Set()
          and acked == Set()
          and not(pipeline.pending)
          and wNotifyFail
      )
      // 再試行：checkpoint == 1 なので NothingToApply だが通知待ちへ進み、publish 成功で回復する
      .then(processApplyOk(rec1))
      .expect(checkpoint == 1 and wDuplicateReplay and pipeline.pending)
      .then(notifyOk)
      .expect(
        1.in(notified)
          and 1.in(acked)
          and wRetriedNotifyRecovered
          and checkpointMonotonic
          and projectionMatchesJournal
          and notifyImpliesCommitted
          and ackedImpliesNotified
      )

  // 複数イベントレコード・移行レコード・欠損レコードのハンドリングと全 action witness の到達性
  run prodAllWitnessesReachableTest =
    init
      .expect(not(wNeverJournalOverMax))
      .then(writeEvent(EvCreated))
      .expect(wWriteEvent)
      .then(writeEvent(EvRenamed))
      .then(emitMigration)
      .expect(wEmitMigration)
      .then(emitTruncated)
      .expect(wEmitTruncated)
      // 欠損レコード（lastEvent=1 < head=2）と未到達移行レコード（cp=0 < head=2）は失敗し通知を出さない
      .then(processApplyFail(trunc2))
      .expect(wProcessApplyFail and checkpoint == 0 and notified == Set())
      .then(processApplyFail(mig2))
      .expect(checkpoint == 0 and notified == Set())
      // 複数イベントレコード（{ev1, ev2Rename}）を昇順適用し checkpoint=2 へ進む
      .then(processApplyOk(rec12Rename))
      .expect(
        wProcessApplyOk
          and wMultiEventApplied
          and checkpoint == 2
          and readModel == { exists: true, name: 2 }
          and pipeline.pending
      )
      .then(notifyFail)
      .expect(wNotifyFail and notified == Set())
      // 再試行で通知回復
      .then(processApplyOk(rec12Rename))
      .expect(wDuplicateReplay and pipeline.pending)
      .then(notifyOk)
      .expect(wNotifyOk and wRetriedNotifyRecovered and 2.in(notified))
      // checkpoint == 2 に達した後の移行レコード（head=2）は SkipMigrationRecord で通知なし
      .then(processApplyOk(mig2))
      .expect(
        wMigrationSkipped
          and not(pipeline.pending)
          and not(migrationNotified)
          and not(wNeverJournalOverMax)
          and checkpointMonotonic
          and projectionMatchesJournal
          and notifyImpliesCommitted
          and ackedImpliesNotified
          and bookkeeping
      )
}

// ---- ミュータント 1：NoCheckpointFilter（checkpointMonotonic 違反） ----
module rmuNoCheckpointFilterTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NoCheckpointFilter).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val ev2 = { seq: 2, kind: EvRenamed, name: 2 }
  pure val rec1 = { head: 1, events: Set(ev1) }
  pure val rec2 = { head: 2, events: Set(ev2) }

  run noCheckpointFilterRegressesCheckpointTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      .then(processApplyOk(rec1))
      .then(notifyOk)
      .then(processApplyOk(rec2))
      .then(notifyOk)
      .expect(checkpoint == 2 and checkpointMonotonic)
      // 古い rec1 を再適用してしまい checkpoint が 2 -> 1 に後退する
      .then(processApplyOk(rec1))
      .expect(checkpoint == 1 and prevCheckpoint == 2 and not(checkpointMonotonic))
}

// ---- ミュータント 2：NoValidateRenamed（projectionMatchesJournal 違反） ----
module rmuNoValidateRenamedTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NoValidateRenamed).* from "./read_model_updater"

  pure val ev2 = { seq: 2, kind: EvRenamed, name: 2 }
  pure val rec2 = { head: 2, events: Set(ev2) }

  run noValidateRenamedSkipsMissingRowTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      // Created(1) 未適用のまま Renamed(2) が 0 行更新で成功し、checkpoint=2 なのに行が欠落する
      .then(processApplyOk(rec2))
      .expect(checkpoint == 2 and not(readModel.exists) and not(projectionMatchesJournal))
}

// ---- ミュータント 3：UnsortedApply（notifyImpliesCommitted 違反） ----
module rmuUnsortedApplyTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = UnsortedApply).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val ev2 = { seq: 2, kind: EvRenamed, name: 2 }
  pure val ev3 = { seq: 3, kind: EvRenamed, name: 3 }
  pure val rec1 = { head: 1, events: Set(ev1) }
  pure val rec23 = { head: 3, events: Set(ev2, ev3) }

  run unsortedApplyNotifiesAheadOfCheckpointTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      .then(writeEvent(EvRenamed))
      .then(processApplyOk(rec1))
      .then(notifyOk)
      // 降順適用により pending.last が seq=2 となり checkpoint=2 のまま head=3 を通知してしまう
      .then(processApplyOk(rec23))
      .then(notifyOk)
      .expect(checkpoint == 2 and 3.in(notified) and not(notifyImpliesCommitted))
}

// ---- ミュータント 4：NoEventsEndBeforeHead（notifyImpliesCommitted 違反） ----
module rmuNoEventsEndBeforeHeadTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NoEventsEndBeforeHead).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val trunc2 = { head: 2, events: Set(ev1) }

  run noEventsEndBeforeHeadNotifiesUncommittedHeadTest =
    init
      .then(writeEvent(EvCreated))
      .then(writeEvent(EvRenamed))
      .then(emitTruncated)
      // lastEvent=1 != head=2 を弾かず checkpoint=1 のまま head=2 を通知してしまう
      .then(processApplyOk(trunc2))
      .then(notifyOk)
      .expect(checkpoint == 1 and 2.in(notified) and not(notifyImpliesCommitted))
}

// ---- ミュータント 5：NotifyBeforeCommit（notifyImpliesCommitted 違反） ----
module rmuNotifyBeforeCommitTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NotifyBeforeCommit).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val rec1 = { head: 1, events: Set(ev1) }

  run notifyBeforeCommitLeaksOnDbFailureTest =
    init
      .then(writeEvent(EvCreated))
      // DB トランザクション失敗（ロールバック）時に SNS 通知が漏れる
      .then(processApplyFail(rec1))
      .expect(checkpoint == 0 and 1.in(notified) and not(notifyImpliesCommitted))
}

// ---- ミュータント 6：NotifyOnMigration（notifyImpliesCommitted 違反） ----
module rmuNotifyOnMigrationTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NotifyOnMigration).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val rec1 = { head: 1, events: Set(ev1) }
  pure val mig1 = { head: 1, events: Set() }

  run notifyOnMigrationPublishesForSkippedMigrationTest =
    init
      .then(writeEvent(EvCreated))
      .then(emitMigration)
      .then(processApplyOk(rec1))
      .then(notifyOk)
      // SkipMigrationRecord で誤って SNS 通知を送ってしまう
      .then(processApplyOk(mig1))
      .then(notifyOk)
      .expect(migrationNotified and not(notifyImpliesCommitted))
}

// ---- ミュータント 7：NoNotifyOnNothingToApply（ackedImpliesNotified 違反） ----
module rmuNoNotifyOnNothingToApplyTest {
  import readModelUpdaterTypes.* from "./read_model_updater"
  import readModelUpdater(IMPL = NoNotifyOnNothingToApply).* from "./read_model_updater"

  pure val ev1 = { seq: 1, kind: EvCreated, name: 1 }
  pure val rec1 = { head: 1, events: Set(ev1) }

  run noNotifyOnNothingToApplyDropsNotificationOnRetryTest =
    init
      .then(writeEvent(EvCreated))
      .then(processApplyOk(rec1))
      .then(notifyFail)
      .expect(checkpoint == 1 and notified == Set() and acked == Set())
      // 再試行時に NothingToApply で通知を省き、未通知のまま成功（acked）にしてしまう
      .then(processApplyOk(rec1))
      .expect(1.in(acked) and not(1.in(notified)) and not(ackedImpliesNotified))
}
