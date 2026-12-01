# `specs/read-model-updater/` — Read Model Updater (RMU) Quint 仕様

`j5ik2o/pekko-cqrs-es-example` の Read Model Updater（RMU）における「チェックポイント／冪等投影・順序逆転リプレイ・DB コミット後 SNS 通知・通知失敗時の再試行」の状態機械をモデル化した Quint 仕様（Quint `0.32.0`）。
本番コードの基点は `f811a982`（`origin/main`）。

## ファイル構成

| ファイル | 役割 |
| :-- | :-- |
| `read_model_updater.qnt` | 本体モデル（`readModelUpdaterTypes`、`readModelUpdater(IMPL)`）と 8 版のインスタンスモジュール（`rmuProd` + ミュータント 7 版） |
| `read_model_updater_test.qnt` | 8 モジュール計 12 本の決定的シナリオ・witness 到達性・ミュータント検証テスト |
| `ci-runs.txt` | CI 検査スクリプト（`tools/quint-check-specs.sh`）が実行する `quint run` 一覧（通常仕様 1 本 + ミュータント 7 本） |

---

## (a) 不変条件とミュータント `[violation]` 実証

### 不変条件

| 名前 | 種別 | 定義 | 意味 |
| :-- | :-- | :-- | :-- |
| `checkpointMonotonic` | 安全性（主要） | `checkpoint >= prevCheckpoint and checkpoint >= 0 and checkpoint <= journal.length()` | チェックポイントは後退せず、ジャーナル末尾も超えない |
| `projectionMatchesJournal` | 安全性（主要） | `readModel == expectedProjection(journal, checkpoint)` | 確定済み Read Model は重複配信・順序逆転・ロールバックを経ても常に `journal[1..checkpoint]` の順次適用と一致する |
| `notifyImpliesCommitted` | 安全性（主要） | `notified.forall(s => s >= 1 and s <= checkpoint) and not(migrationNotified)` | SNS 通知された番号は DB コミット済み（`1..checkpoint`）であり、DB 失敗時や移行レコードでは通知が出ない |
| `ackedImpliesNotified` | 安全性（主要） | `acked.subseteq(notified)` | 非移行レコードで `pipeline.process` が成功（`Right(())`）したなら必ず SNS 通知が発行済みである（通知失敗後の再試行でロストしない） |
| `bookkeeping` | モデル自己検査 | `journal.length() <= MAX_SEQ and (journal.length() == 0 or 0.to(journal.length() - 1).forall(i => journal[i].seq == i + 1)) and stats.applyAttempts == stats.applyOk + stats.applyFail and stats.notifyAttempts == stats.notifyOk + stats.notifyFail` | ジャーナル連番整合および試行回数と成功・失敗件数の保存則（モデルの書き損じ検出用であり、本番の業務不変条件ではない） |

### ミュータントによる恒真でないことの実証（`quint run` / `quint test`）

主要 4 不変条件（`checkpointMonotonic`、`projectionMatchesJournal`、`notifyImpliesCommitted`、`ackedImpliesNotified`）は、本番コードの個別ガードを 1 つずつ外した 7 種のミュータントで `quint run` が `[violation]`（`Invariant violated`、反例に `[State 1]` を含む）を捉えることを実証済み。`ci-runs.txt` に `violation` 行として固定し、CI でも回帰検証する。

| 対象不変条件 | ミュータント（`--main`） | 壊した点（本番対応箇所） | `quint run` 実測（`--seed 0x7 --max-samples 20000 --max-steps 25`） | `quint test` 実測 |
| :-- | :-- | :-- | :-- | :-- |
| `checkpointMonotonic` | `rmuNoCheckpointFilter`（`IMPL = NoCheckpointFilter`） | `JournalHeadRecord.eventsAfter` の `sequenceNumber > checkpoint` フィルタを外す | `[violation]`（22ms, `[State 1]` あり, exit 1） | `rmuNoCheckpointFilterTest`: `noCheckpointFilterRegressesCheckpointTest`（1 passing） |
| `projectionMatchesJournal` | `rmuNoValidateRenamed`（`IMPL = NoValidateRenamed`） | `UserAccountReadModelUpdater.validateRenamedRows` の 0 行更新失敗を外す | `[violation]`（28ms, `[State 1]` あり, exit 1） | `rmuNoValidateRenamedTest`: `noValidateRenamedSkipsMissingRowTest`（1 passing） |
| `notifyImpliesCommitted` | `rmuUnsortedApply`（`IMPL = UnsortedApply`） | `JournalHeadRecord.eventsAfter` の `sortBy(_.sequenceNumber)` を外す（降順適用） | `[violation]`（26ms, `[State 1]` あり, exit 1） | `rmuUnsortedApplyTest`: `unsortedApplyNotifiesAheadOfCheckpointTest`（1 passing） |
| `notifyImpliesCommitted` | `rmuNoEventsEndBeforeHead`（`IMPL = NoEventsEndBeforeHead`） | `UserAccountReadModelUpdater.decide` の `lastEvent != record.sequenceNumber` 検証を外す | `[violation]`（22ms, `[State 1]` あり, exit 1） | `rmuNoEventsEndBeforeHeadTest`: `noEventsEndBeforeHeadNotifiesUncommittedHeadTest`（1 passing） |
| `notifyImpliesCommitted` | `rmuNotifyBeforeCommit`（`IMPL = NotifyBeforeCommit`） | DB トランザクション失敗時にも SNS 通知を送る | `[violation]`（22ms, `[State 1]` あり, exit 1） | `rmuNotifyBeforeCommitTest`: `notifyBeforeCommitLeaksOnDbFailureTest`（1 passing） |
| `notifyImpliesCommitted` | `rmuNotifyOnMigration`（`IMPL = NotifyOnMigration`） | `ReadModelUpdatePipeline.notificationFor` で `SkipMigrationRecord` も通知する | `[violation]`（23ms, `[State 1]` あり, exit 1） | `rmuNotifyOnMigrationTest`: `notifyOnMigrationPublishesForSkippedMigrationTest`（1 passing） |
| `ackedImpliesNotified` | `rmuNoNotifyOnNothingToApply`（`IMPL = NoNotifyOnNothingToApply`） | `ReadModelUpdatePipeline.notificationFor` で `NothingToApply` を `None` にする | `[violation]`（20ms, `[State 1]` あり, exit 1） | `rmuNoNotifyOnNothingToApplyTest`: `noNotifyOnNothingToApplyDropsNotificationOnRetryTest`（1 passing） |

通常仕様（`rmuProd`）の実測（全 5 不変条件を 1 回の `quint run` に集約）：
- `quint run specs/read-model-updater/read_model_updater.qnt --main rmuProd --invariants checkpointMonotonic projectionMatchesJournal notifyImpliesCommitted ackedImpliesNotified bookkeeping --max-samples 20000 --max-steps 30 --seed 0x7`: `[ok] No violation found (12909ms)`、`Trace length statistics: max=31, min=31, average=31.00`、違反 0 件。
- `quint test` 全 8 モジュール（`rmuProdTest` 5 件 + ミュータント 7 モジュール各 1 件）：計 12 件全 pass。

---

## (b) 全 action / witness 到達性

`step` の全 7 action および重要状態の witness について、`quint test`（`rmuProdTest` の各シナリオテスト）と `quint run`（`rmuProd`, `--seed 0x7 --max-samples 20000 --max-steps 30`）の双方で到達性を実証している。

| witness | 種別 | 到達条件 | `quint test` 実証箇所 | `quint run` 到達数（/ 20,000） |
| :-- | :-- | :-- | :-- | :-- |
| `wWriteEvent` | action | `lastAction == AWriteEvent` | `prodAllWitnessesReachableTest` | 20,000（100.00%） |
| `wEmitMigration` | action | `lastAction == AEmitMigration` | `prodAllWitnessesReachableTest` | 19,985（99.92%） |
| `wEmitTruncated` | action | `lastAction == AEmitTruncated` | `prodAllWitnessesReachableTest` | 19,929（99.64%） |
| `wProcessApplyOk` | action | `lastAction == AProcessApplyOk` | `prodAllWitnessesReachableTest` | 20,000（100.00%） |
| `wProcessApplyFail` | action | `lastAction == AProcessApplyFail` | `prodAllWitnessesReachableTest` | 20,000（100.00%） |
| `wNotifyOk` | action | `lastAction == ANotifyOk` | `prodAllWitnessesReachableTest` | 19,539（97.69%） |
| `wNotifyFail` | action | `lastAction == ANotifyFail` | `prodAllWitnessesReachableTest` | 19,517（97.58%） |
| `wDuplicateReplay` | 重要状態 | `stats.duplicateReplays > 0` | `prodDuplicateAndStaleReplayIdempotentTest`, `prodNotifyFailureAndRetryRecoversTest` | 19,936（99.68%） |
| `wMigrationSkipped` | 重要状態 | `stats.migrationSkipped > 0` | `prodAllWitnessesReachableTest` | 17,282（86.41%） |
| `wOutOfOrderRenamedFail` | 重要状態 | `stats.outOfOrderRenamedFails > 0` | `prodOutOfOrderRenamedRollsBackThenConvergesTest` | 1,171（5.85%） |
| `wMultiEventApplied` | 重要状態 | `stats.multiEventApplies > 0` | `prodAllWitnessesReachableTest` | 6,449（32.25%） |
| `wRetriedNotifyRecovered` | 重要状態 | `stats.retriedNotifyRecovered > 0` | `prodNotifyFailureAndRetryRecoversTest`, `prodAllWitnessesReachableTest` | 14,488（72.44%） |
| `wDeletedProjected` | 重要状態 | `checkpoint > 0 and not(readModel.exists) and isDeleted(journal)` | `prodHappyPathCreateRenameDeleteTest` | 14,258（71.29%） |
| `wFullConvergence` | 重要状態 | `journal.length() == MAX_SEQ and checkpoint == MAX_SEQ and MAX_SEQ.in(notified)` | `prodHappyPathCreateRenameDeleteTest` | 6,443（32.21%） |
| `wNeverJournalOverMax` | 較正用（到達不可） | `journal.length() > MAX_SEQ` | `prodHappyPathCreateRenameDeleteTest`, `prodAllWitnessesReachableTest` で `not(wNeverJournalOverMax)` を検証 | 0（0.00%・`ci-runs.txt` には入れない） |

---

## (c) 本番コードとの対応表（基点 `f811a982`）

### 状態・アクション・不変条件と本番コードの対応

| モデル要素（`read_model_updater.qnt`） | 本番コード（ファイル・行番号・メソッド） | 備考 |
| :-- | :-- | :-- |
| `HeadRecord`（`head`, `events`） | `JournalHeadRecord.scala` `JournalHeadRecord`（L7–11）, `JournalHeadEvent`（L4） | DynamoDB Streams `NewImage` 復号後の 1 レコード |
| `eventsAfter(impl, rec, cp)` | `JournalHeadRecord.scala` `eventsAfter`（L14–15） | `sequenceNumber > checkpoint` の抽出と `sortBy(_.sequenceNumber)` |
| `decide(impl, rec, cp)` | `UserAccountReadModelUpdater.scala` `decide`（L30–48） | 5 分岐（`Apply`, `NothingToApply`, `SkipMigrationRecord`, `MigrationRecordAhead`, `EventsEndBeforeHead`）をそのまま対応 |
| `applySingleEvent` / `EvCreated` | `UserAccountReadModelUpdater.scala` `applyEvent` `Created_V1` 枝（L191–203） | `UserAccountsDao.insertOrUpdate`（UPSERT） |
| `applySingleEvent` / `EvRenamed` | `UserAccountReadModelUpdater.scala` `applyEvent` `Renamed_V1` 枝（L205–221）, `validateRenamedRows`（L51–60） | 0 行更新時は `DBIO.failed` でロールバック |
| `applySingleEvent` / `EvDeleted` | `UserAccountReadModelUpdater.scala` `applyEvent` `Deleted_V1` 枝（L223–224） | `filter(_.id === ...).delete`（0 行でも成功） |
| `checkpoint` / `ReadModelCheckpoints` | `ReadModelCheckpointsComponent.scala` `ensureExists`（L33–34）, `lockByPersistenceId`（L37–38）, `save`（L40–41） | 行ロック（`FOR UPDATE`）による単一 `persistenceId` の直列化と同一トランザクション内保存 |
| `processApplyOk(rec)` | `UserAccountReadModelUpdater.scala` `apply`（L95–131）, `applyEvents`（L133–163） | `action.transactionally` のコミット成功と `pending.lastOption` の `sequenceNumber` 保存 |
| `processApplyFail(rec)` | `UserAccountReadModelUpdater.scala` `apply`（L113–131）, `ReadModelUpdatePipeline.scala` `Failure.Apply`（L19, L30） | 決定失敗・`validateRenamedRows` 失敗・一時 DB 障害によるトランザクションロールバック（SNS 未呼び出し） |
| `shouldNotify(impl, d)` | `ReadModelUpdatePipeline.scala` `notificationFor`（L40–49） | `Apply` と `NothingToApply` で `Some(ReadModelUpdated)`、移行・失敗系は `None` |
| `pipeline`（`pending`, `head`） | `ReadModelUpdatePipeline.scala` `process`（L17–24） | `applyRecord` コミット確定後にのみ `notifier.publish` を呼ぶ 2 段階境界 |
| `notifyOk` / `notifyFail` | `ReadModelUpdateNotifier.scala` `SnsReadModelUpdateNotifier.publish`（L68–79）, `ReadModelUpdatePipeline.scala` `Failure.Notify`（L22, L31） | 通知成功で `Right(())`、失敗時は `Left(Failure.Notify)` を返し Lambda 再試行へ戻す |
| `stream`（重複・再試行・順序逆転） | `LambdaHandler.scala` `handleRequest`（L45–80）, `processRecord`（L82–120） | 失敗レコードを `batchItemFailures` で戻し再試行する配信経路を `Set[HeadRecord]` で過大近似 |

### 対応しない抽象化とその理由

| 要素 | 方向 | 理由 |
| :-- | :-- | :-- |
| `NoCheckpointFilter` ほかミュータント 7 種 | モデルのみ（本番にない） | 各不変条件が恒真でないことを実証するための負の対照群 |
| `prevCheckpoint`, `acked`, `notifyFailedHeads`, `migrationNotified`, `stats`, `bookkeeping`, `lastAction`, `w*` | モデルのみ（本番にない） | 不変条件検証・モデル自己検査・witness 到達性計測のための観測用状態 |
| DynamoDB Stream 属性復号・テーブル ARN フィルタ・prefix フィルタ | 本番のみ（モデルにない） | `JournalHeadRecordDecoder.scala`（L13–93）、`LambdaHandler.scala` `isHeadTable`（L122–126）・`persistenceIdPrefix`（L98–101）。純粋な入力フィルタ／復号であり状態遷移を変えない（`JournalHeadRecordDecoderSpec` で検証） |
| `PersistentRepr` デシリアライズ・`occurredAtTimestamp` の時刻範囲変換 | 本番のみ（モデルにない） | `UserAccountReadModelUpdater.scala` `decodeEvents`（L165–174）, `deserialize`（L176–187）, `occurredAtTimestamp`（L62–74）。デシリアライズ失敗は `processApplyFail` の DB ロールバック経路に包含され、時刻境界は `UserAccountReadModelUpdaterTimeSpec` で検証 |
| `ReadModelUpdateNotifier.Disabled`・SNS FIFO 重複排除 ID（`persistenceId:sequenceNr`） | 本番のみ（モデルにない） | `ReadModelUpdateNotifier.scala`（L39–41, L72–76）。通知先無効時は通知仕様の対象外であり、FIFO 重複排除は `notified: Set[int]` の集合表現と整合する |
| `LambdaHandler` のバッチ内 fail-fast 打ち切り（L60–78） | 本番のみ（モデルにない） | 本モデルの `stream: Set[HeadRecord]` は任意順序の配信・再試行を許すため、同一バッチ内での順序保持より厳しい条件で安全性を検査している |

---

## (d) 検査範囲の上限と限界・除外範囲

### 検査範囲の上限

| パラメータ | 値（`ci-runs.txt`） | 備考 |
| :-- | :-- | :-- |
| エンティティ数（`persistenceId`） | 1 | 単一集約のライフサイクルのみ対象（`lockByPersistenceId` により集約間は独立） |
| イベント数上限（`MAX_SEQ`） | 3 | `Created`（seq 1）+ `Renamed` / `Deleted`（seq 2..3） |
| `rmuProd`（通常仕様） | `--max-samples 20000 --max-steps 30 --seed 0x7` | 実測トレース長 `max=31, min=31, average=31.00` |
| ミュータント 7 本 | `--max-samples 20000 --max-steps 25 --seed 0x7` | いずれも 20〜28ms で `[violation]` 到達 |
| `quint test` | `--seed 0x7 --max-samples 10000` | 全 8 モジュール 12 テスト（決定的トレース） |

### 限界と除外範囲

- **乱択検査であり網羅証明ではない**: `quint run` は固定シードによる乱択探索であり、`quint verify`（Apalache による網羅検証）は実行していない。違反 0 は「検査した範囲で反例が見つからなかった」ことを意味する。
- **除外した事象と担保先**:
  1. **同時実行トランザクション間のロック競合・デッドロック**: 本番は `ReadModelCheckpointsDao.ensureExists`（`ON CONFLICT DO NOTHING`）と `lockByPersistenceId`（`SELECT ... FOR UPDATE`）により同一 `persistenceId` の更新を DB 側で直列化する前提。本モデルではトランザクションを原子的ステップとして抽象化している。
  2. **DB コミット後のタイムアウト誤認（ネットワーク分断で DB は確定したが Lambda 側が例外を受ける事象）**: 本番では Lambda 再試行時に `checkpoint` が進んでいるため `NothingToApply` 経路へ入り、通知のみ再発行される。本モデルの `notifyFail` → 再試行経路と同じ状態へ合流するため個別分岐としては分けていない。
  3. **Write 側が不正なイベント列（`Deleted` 後の `Renamed` や `seq` 欠番）を書く事象**: 集約（`UserAccountAggregate`）の正当性を前提としモデル外としている。
  4. **複数 `persistenceId` にまたがるバッチ処理や DB コネクションプール枯渇**: 集約ごとに `user_accounts` 行と `read_model_checkpoints` 行が独立しているため対象外。
  5. **実装と仕様の自動照合**: Quint CI は仕様の内部整合性のみを検査する。本番 Scala コードの振る舞いは `UserAccountReadModelUpdaterDecisionSpec`・`ReadModelUpdatePipelineSpec`・`JournalHeadRecordDecoderSpec`・`UserAccountReadModelUpdaterTimeSpec` で検証する。

---

## 手元での検証コマンド

```sh
# 1. 型検査
quint typecheck specs/read-model-updater/read_model_updater.qnt
quint typecheck specs/read-model-updater/read_model_updater_test.qnt

# 2. テスト（全 8 モジュール・12 テスト）
for m in rmuProdTest rmuNoCheckpointFilterTest rmuNoValidateRenamedTest rmuUnsortedApplyTest rmuNoEventsEndBeforeHeadTest rmuNotifyBeforeCommitTest rmuNotifyOnMigrationTest rmuNoNotifyOnNothingToApplyTest; do
  quint test specs/read-model-updater/read_model_updater_test.qnt --main "$m" --seed 0x7 --max-samples 10000
done

# 3. 通常仕様 run（全 5 不変条件 + 全 14 到達 witness）
quint run specs/read-model-updater/read_model_updater.qnt --main rmuProd \
  --invariants checkpointMonotonic projectionMatchesJournal notifyImpliesCommitted ackedImpliesNotified bookkeeping \
  --witnesses wWriteEvent wEmitMigration wEmitTruncated wProcessApplyOk wProcessApplyFail wNotifyOk wNotifyFail \
    wDuplicateReplay wMigrationSkipped wOutOfOrderRenamedFail wMultiEventApplied wRetriedNotifyRecovered \
    wDeletedProjected wFullConvergence \
  --max-samples 20000 --max-steps 30 --seed 0x7 --verbosity=2

# 4. CI 集約チェック（specs/passivation/ を含む全仕様）
bash tools/quint-check-specs.sh
```
