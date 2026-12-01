// pcee #15 の決まった筋書き。版ごとに module を分け、quint test --main=<module> で流す。
// 筋書きの名前の R15a〜R15c は、docs/design/pcee-13-16.md の red のテストに当たる。

// ---- 直す前（main） ----
module passivationMainTest {
  import passivationTypes.* from "./passivation"
  import passivation(IMPL = Main).* from "./passivation"

  // R15a・R15b に当たる：アイドルでパッシベーションした後、次のコマンドが Shard に溜まったまま返らない
  run mainWedgesAfterIdleTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(persistDone(1))
      .expect(stats.replied == 1 and noWedge)
      .then(passivate)
      .then(deliverStop)
      .expect(not(noWedge) and shard.st == Passivating and entity.phase == Ready)
      .then(clientSend)
      .expect(shard.buffered == 1 and stats.replied == 1)
      // 溜まったコマンドを動かす遷移が無い：復元・persist・停止の配達・パッシベーションのガードがどれも偽
      // （wrapper の Passivate の送り直しは、Shard が already in progress で捨てる）
      .expect(entity.phase != Recovering and inflight == Set() and not(entity.stopInMailbox)
              and shard.st != Active)

  // R15c に当たる：persist の途中に停止が来ても返信は届く（main でも緑）。その後に詰まる
  run mainRepliesThenWedgesTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .expect(entity.stopStashed and noWedge)
      .then(persistDone(1))
      .expect(stats.replied == 1 and noLostReply and not(noWedge))
}

// ---- 案 A（wrapper が止まる。案 E も同じ挙動） ----
module passivationATest {
  import passivationTypes.* from "./passivation"
  import passivation(IMPL = WrapperStops).* from "./passivation"

  // R15b に当たる：アイドルの後は応答する
  run aIdleRecoversTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(persistDone(1))
      .then(passivate)
      .then(deliverStop)
      .expect(shard.st == NoEntity and noWedge)
      .then(clientSend)
      .then(recoveryDone)
      .then(persistDone(2))
      .expect(stats.replied == 2 and noWedge and noLostReply and singleWriter)

  // R15c に当たる：persist の途中に停止が来ると、そのコマンドの返信が失われる
  run aLosesReplyTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .expect(stats.lost == 1 and not(noLostReply) and inflight == Set(1))

  // 書き込みが出たまま止まり、次のコマンドで起きた新しい incarnation が書き始める
  run aDualWriterTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .then(clientSend)
      .then(recoveryDone)
      .expect(inflight == Set(1, 2) and not(singleWriter))
      // 止まった incarnation の書き込みが後から終わる（persistDone の「書き込みだけが終わる」枝）
      .then(persistDone(1))
      .expect(inflight == Set(2) and entity.phase == Persisting and stats.replied == 0)
}

// ---- 案 B（子が Stop を処理する） ----
module passivationBTest {
  import passivationTypes.* from "./passivation"
  import passivation(IMPL = ChildStops).* from "./passivation"

  val allSafe = noWedge and noLostReply and singleWriter and bookkeeping

  // R15a・R15b に当たる：アイドルの後は応答する
  run bIdleRecoversTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(persistDone(1))
      .then(passivate)
      .expect(allSafe)
      .then(deliverStop)
      .expect(shard.st == NoEntity and entity.phase == Dead and allSafe)
      .then(clientSend)
      .then(recoveryDone)
      .then(persistDone(2))
      .expect(stats.replied == 2 and allSafe)

  // R15c に当たる：persist の途中の停止は stash され、返信の後で止まる
  run bStopDuringPersistTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .expect(entity.stopStashed and entity.phase == Persisting and allSafe)
      .then(persistDone(1))
      .expect(stats.replied == 1 and shard.st == NoEntity and inflight == Set() and allSafe)

  // aDualWriterTest と同じ入り方：停止の後のコマンドは Shard が溜め、前の書き込みが終わってから新しい incarnation が起きる
  run bNoDualWriterTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .then(clientSend)
      .expect(shard.buffered == 1 and allSafe)
      // 子は persist の途中なので、新しい incarnation の復元は始まらない（recoveryDone のガードが偽）
      .expect(entity.phase == Persisting and entity.incarnation == 1)
      .then(persistDone(1))
      .expect(entity.incarnation == 2 and entity.phase == Recovering and inflight == Set() and allSafe)
      .then(recoveryDone)
      .expect(inflight == Set(2) and allSafe)
      .then(persistDone(2))
      .expect(stats.replied == 2 and allSafe)

  // 復元の途中に停止が来る：stash したコマンドを先に処理し、その後で止まる
  run bStopDuringRecoveryTest =
    init
      .then(clientSend)
      .then(passivate)
      .then(deliverStop)
      .expect(entity.stopStashed and entity.phase == Recovering and allSafe)
      .then(recoveryDone)
      .expect(entity.phase == Persisting and entity.stopStashed and allSafe)
      .then(persistDone(1))
      .expect(stats.replied == 1 and shard.st == NoEntity and allSafe)

  // 1回の persist のあいだに、コマンドと停止の両方が stash に入る。停止は次の persist の後で処理される
  run bCommandAndStopStashedTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(clientSend)
      .then(passivate)
      .then(deliverStop)
      .expect(entity.stashed == 1 and entity.stopStashed and wCommandAndStopStashed and allSafe)
      .then(persistDone(1))
      .expect(stats.replied == 1 and entity.phase == Persisting and entity.stopStashed and allSafe)
      .then(persistDone(1))
      .expect(stats.replied == 2 and shard.st == NoEntity and wStoppedByStop and allSafe)

  // 全 action witness（wClientSend・wRecoveryDone・wPersistDone・wPassivate・wDeliverStop）および
  // 重要状態 witness（wStopStashedWhileRecovering・wStopStashedWhilePersisting・wCommandAndStopStashed・
  // wBuffered・wStoppedByStop・wRestarted）への到達性と、較正用 wNeverSentOverMax が偽であることを実証する
  run bAllWitnessesReachableTest =
    init
      .expect(not(wNeverSentOverMax) and allSafe)
      // 1) clientSend → passivate → deliverStop（Recovering 中に停止が stash される）
      .then(clientSend)
      .expect(wClientSend and allSafe)
      .then(passivate)
      .expect(wPassivate and allSafe)
      .then(deliverStop)
      .expect(wDeliverStop and wStopStashedWhileRecovering and allSafe)
      // 2) Passivating 中に追加コマンドが Shard に溜まる
      .then(clientSend)
      .expect(wClientSend and wBuffered and allSafe)
      // 3) recoveryDone → Persisting（停止は引き続き stash に残る）
      .then(recoveryDone)
      .expect(wRecoveryDone and wStopStashedWhilePersisting and allSafe)
      // 4) persistDone(1) → 子が止まり、Shard の溜めにより incarnation 2 が起動する
      .then(persistDone(1))
      .expect(wPersistDone and wRestarted and allSafe)
      // 5) incarnation 2 の復元後、コマンドと停止を同時に stash してから停止・NoEntity に到達する
      .then(recoveryDone)
      .expect(wRecoveryDone and allSafe)
      .then(clientSend)
      .expect(wClientSend and allSafe)
      .then(passivate)
      .expect(wPassivate and allSafe)
      .then(deliverStop)
      .expect(wDeliverStop and wCommandAndStopStashed and wStopStashedWhilePersisting and allSafe)
      .then(persistDone(2))
      .expect(wPersistDone and allSafe)
      .then(persistDone(2))
      .expect(wPersistDone and wStoppedByStop and not(wNeverSentOverMax) and allSafe)
}

// ---- 壊した版（不変条件が恒真でないことの確かめ） ----
module passivationBNoStashTest {
  import passivationTypes.* from "./passivation"
  import passivation(IMPL = ChildNoStash).* from "./passivation"

  // persist の途中の停止を stash しないと、返信を失い、書き手が2つになる
  run noStashBreaksReplyAndWriterTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(passivate)
      .then(deliverStop)
      .expect(not(noLostReply))
      .then(clientSend)
      .then(recoveryDone)
      .expect(not(singleWriter))
}

module passivationBStopFirstTest {
  import passivationTypes.* from "./passivation"
  import passivation(IMPL = ChildStopFirst).* from "./passivation"

  // stash のコマンドより先に停止を処理すると、stash のコマンドの返信を失う
  run stopFirstLosesReplyTest =
    init
      .then(clientSend)
      .then(recoveryDone)
      .then(clientSend)
      .then(passivate)
      .then(deliverStop)
      .then(persistDone(1))
      .expect(stats.replied == 1 and not(noLostReply) and noWedge and singleWriter)
}
