# `specs/passivation/` — UserAccountAggregate パッシベーション Quint 仕様

`j5ik2o/pekko-cqrs-es-example`（pcee #15）の Cluster Sharding パッシベーション経路をモデル化した Quint 仕様（Quint `0.32.0`）。
本番コードの基点は `6f10ebd6`（`origin/main`）。背景と設計経緯は [`docs/design/pcee-13-16.md`](../../docs/design/pcee-13-16.md)、CI 組込設計は [`docs/design/pcee-quint-passivation-ci.md`](../../docs/design/pcee-quint-passivation-ci.md) を参照。

## ファイル構成

| ファイル | 役割 |
| :-- | :-- |
| `passivation.qnt` | 本体モデル（`passivationTypes`、`passivation(IMPL)`）と 5 版のインスタンスモジュール（`passivationB`、`passivationMain`、`passivationA`、`passivationBNoStash`、`passivationBStopFirst`） |
| `passivation_test.qnt` | 5 モジュール計 13 本の決定的シナリオ・witness 到達性・ミュータント検証テスト |
| `ci-runs.txt` | CI 検査スクリプト（`tools/quint-check-specs.sh`）が実行する `quint run` 一覧（通常仕様 1 本 + ミュータント 6 本） |

---

## (a) 不変条件とミュータント `[violation]` 実証

### 不変条件

| 名前 | 種別 | 定義 | 意味 |
| :-- | :-- | :-- | :-- |
| `noWedge` | 安全性（主要） | `shard.st != Passivating or entity.stopInMailbox or entity.stopStashed` | Shard が `Passivating` のあいだ、停止メッセージが処理経路に残っている（詰まらない） |
| `noLostReply` | 安全性（主要） | `stats.lost == 0` | 子へ渡したコマンドは子が止まる前にすべて返信される |
| `singleWriter` | 安全性（主要） | `inflight.size() <= 1` | journal への書き込みが未完了のまま残る incarnation は常に 1 つまで |
| `bookkeeping` | モデル自己検査 | `stats.sent == stats.replied + stats.lost + shard.buffered + (if (entity.phase == Dead) 0 else unrepliedInChild(entity))` | コマンド件数の保存則（モデルの書き損じ検出用であり、本番の業務不変条件ではない） |

### ミュータントによる恒真でないことの実証（`quint run` / `quint test`）

主要 3 不変条件（`noWedge`、`noLostReply`、`singleWriter`）は、意図的に壊したミュータントで `quint run` が `[violation]`（`Invariant violated`、反例に `[State 1]` を含む）を捉えることを実証済み。`ci-runs.txt` に `violation` 行として固定し、CI でも回帰検証する。

| 対象不変条件 | ミュータント（`--main`） | 壊した点 | `quint run` 実測（`--seed 0x7 --max-samples 20000 --max-steps 20`） | `quint test` 実測 |
| :-- | :-- | :-- | :-- | :-- |
| `noWedge` | `passivationMain`（`IMPL = Main`） | 子が `Stop` を処理しない（#15 修正前） | `[violation]`（21ms, `[State 1]` あり, exit 1） | `passivationMainTest`: `mainWedgesAfterIdleTest`, `mainRepliesThenWedgesTest`（2 passing） |
| `noLostReply` | `passivationA`（`IMPL = WrapperStops`） | wrapper が停止で即 `Behaviors.stopped` になる（案 A/E） | `[violation]`（31ms, `[State 1]` あり, exit 1） | `passivationATest`: `aLosesReplyTest`（3 passing） |
| `singleWriter` | `passivationA`（`IMPL = WrapperStops`） | 同上（書き込み未完了のまま新 incarnation が起動） | `[violation]`（16ms, `[State 1]` あり, exit 1） | `passivationATest`: `aDualWriterTest`（3 passing） |
| `noLostReply` | `passivationBNoStash`（`IMPL = ChildNoStash`） | persist・復元中の停止 stash ガードを外す | `[violation]`（15ms, `[State 1]` あり, exit 1） | `passivationBNoStashTest`: `noStashBreaksReplyAndWriterTest`（1 passing） |
| `singleWriter` | `passivationBNoStash`（`IMPL = ChildNoStash`） | 同上 | `[violation]`（31ms, `[State 1]` あり, exit 1） | `passivationBNoStashTest`: `noStashBreaksReplyAndWriterTest`（1 passing） |
| `noLostReply` | `passivationBStopFirst`（`IMPL = ChildStopFirst`） | `unstash` でコマンドより先に停止を処理する | `[violation]`（20ms, `[State 1]` あり, exit 1） | `passivationBStopFirstTest`: `stopFirstLosesReplyTest`（1 passing） |

通常仕様（採用案 B：`passivationB`）の実測（全 4 不変条件を 1 回の `quint run` に集約）：
- `quint run specs/passivation/passivation.qnt --main passivationB --invariants noWedge noLostReply singleWriter bookkeeping --max-samples 20000 --max-steps 30 --seed 0x7`: `[ok] No violation found (2228ms)`、`Trace length statistics: max=16, min=10, average=12.64`、違反 0 件。
- `quint test` 全 5 モジュール（`passivationBTest` 6 件、`passivationMainTest` 2 件、`passivationATest` 3 件、`passivationBNoStashTest` 1 件、`passivationBStopFirstTest` 1 件）：計 13 件全 pass。

---

## (b) 全 action / witness 到達性

`step` の全 5 action および重要状態の witness について、`quint test`（`passivationBTest::bAllWitnessesReachableTest` および各シナリオテスト）と `quint run`（`passivationB`, `--seed 0x7 --max-samples 20000 --max-steps 30`）の双方で到達性を実証している。

| witness | 種別 | 到達条件 | `quint test` 実証箇所 | `quint run` 到達数（/ 20,000） |
| :-- | :-- | :-- | :-- | :-- |
| `wClientSend` | action | `lastAction == AClientSend` | `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wRecoveryDone` | action | `lastAction == ARecoveryDone` | `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wPersistDone` | action | `lastAction == APersistDone` | `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wPassivate` | action | `lastAction == APassivate` | `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wDeliverStop` | action | `lastAction == ADeliverStop` | `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wStopStashedWhilePersisting` | 重要状態 | `entity.stopStashed and entity.phase == Persisting` | `bStopDuringPersistTest`, `bAllWitnessesReachableTest` | 16,503（82.52%） |
| `wStopStashedWhileRecovering` | 重要状態 | `entity.stopStashed and entity.phase == Recovering` | `bStopDuringRecoveryTest`, `bAllWitnessesReachableTest` | 7,915（39.57%） |
| `wCommandAndStopStashed` | 重要状態 | `entity.stashed > 0 and entity.stopStashed` | `bCommandAndStopStashedTest`, `bAllWitnessesReachableTest` | 12,049（60.25%） |
| `wBuffered` | 重要状態 | `shard.buffered > 0` | `bNoDualWriterTest`, `bAllWitnessesReachableTest` | 12,384（61.92%） |
| `wStoppedByStop` | 重要状態 | `lastAction != AInit and shard.st == NoEntity and entity.incarnation > 0` | `bCommandAndStopStashedTest`, `bAllWitnessesReachableTest` | 20,000（100.00%） |
| `wRestarted` | 重要状態 | `entity.incarnation >= 2 and shard.st == Active` | `bNoDualWriterTest`, `bAllWitnessesReachableTest` | 15,011（75.06%） |
| `wNeverSentOverMax` | 較正用（到達不可） | `stats.sent > MAX_SENT` | `bAllWitnessesReachableTest` で `not(wNeverSentOverMax)` を検証 | 0（0.00%・`ci-runs.txt` には入れない） |

補足：
- `persistDone(w)` の `else` 枝（停止済み incarnation の書き込み完了）は、`passivationB` では `singleWriter` が成立するため到達しない。この枝自体は `passivationATest::aDualWriterTest` の末尾 2 ステップで到達を確認している。
- 集約の業務状態（`NotCreated` / `Created` / `Deleted`）および非永続化コマンド・失敗リプライ（`Get`, `GetFailed`, `RenameFailed`, `DeleteFailed`）は本モデルでは抽象化により除外している（下の (c)・(d) を参照）。これらの到達性とパッシベーションとの組合せは Scala の `UserAccountPassivationPropertySpec`（P1〜P5）で検証している。

---

## (c) 本番コードとの対応表（基点 `6f10ebd6`）

### 状態・アクション・不変条件と本番コードの対応

| モデル要素（`passivation.qnt`） | 本番コード（ファイル・行番号・メソッド） | 備考 |
| :-- | :-- | :-- |
| `shard.st`（`NoEntity` / `Active` / `Passivating`） | Pekko v1.1.3 `Shard.scala` の `entities.entityState`（`Passivating` 遷移は `Shard.passivate` L987） | Shard 側のエンティティ状態 |
| `shard.buffered` | Pekko v1.1.3 `Shard.scala` の `messageBuffers`（`appendToMessageBuffer` L1075–1076） | `Passivating` 中のバッファ件数 |
| `entity.phase = Recovering` | Effector v0.8.16 `PersistenceEffector.scala` `awaitRecovery`（L345–374、stash は L369） | イベント復元中の相 |
| `entity.phase = Persisting` | Effector v0.8.16 `DefaultPersistenceEffector.scala` `waitForMessage`（L83–104、stash は L100） | `persistEventWithSnapshot` 完了待ちの相 |
| `entity.phase = Ready` | `UserAccountAggregate.scala` `handleNotCreated`（L26–43）・`handleCreated`（L45–79）・`handleDeleted`（L81–90） | コマンド受理可能状態 |
| `entity.stopInMailbox` | `UserAccountAggregateRegistry.scala` `StopMessageId`（L16）・`create`（L35–36）、`GenericClusterAggregateRegistry.scala` `withStopMessage`（L207–216）、Pekko `Shard.scala` `entity ! stopMessage`（L988） | Shard が送った停止メッセージが wrapper の受信箱にある状態 |
| `entity.stopStashed`, `entity.stashed` | Effector `stashBuffer`（`PersistenceEffector.scala` L369、`DefaultPersistenceEffector.scala` L100） | 復元・永続化中に stash された停止・コマンド |
| `entity.incarnation` | Pekko `Shard.getOrCreateEntity` と `GenericClusterAggregateRegistry.scala` `aggregateWrapper`（L144–200）で生成される世代 | 再起動のたびに単調増加 |
| `inflight` | journal（PPD / inmem）への未完了書き込み集合 | 子アクター終了後も完了まで残る書き込みを抽象化 |
| `clientSend`（`NoEntity`） | `GenericClusterAggregateRegistry.scala` `ofProxy`（L235–249）、`aggregateWrapper` の `context.spawn`（L159–162）、`UserAccountAggregate.apply`（L102–125） | エンティティ起動と初回コマンドの stash |
| `clientSend`（`Active`） | `GenericClusterAggregateRegistry.scala` `childRef ! msg`（L184, L196）、`UserAccountAggregate.scala` `persistEventWithSnapshot`（L33–37, L57–60, L69–72） | `Ready` なら永続化開始、それ以外は stash |
| `clientSend`（`Passivating`） | Pekko `Shard.scala` `appendToMessageBuffer`（L1075–1076） | `Passivating` 中のバッファリング |
| `recoveryDone` | Effector `PersistenceEffector.scala` `RecoveryCompletedInternal` → `unstashAll`（L350–366） | 復元完了と stash 排出 |
| `persistDone(w)` | Effector `DefaultPersistenceEffector.scala` `PersistedEvents` → `unstashAll`（L94–97）と `UserAccountAggregate.scala` の返信コールバック（L35, L58, L70） | 永続化完了・返信・stash 排出 |
| `passivate` | `GenericClusterAggregateRegistry.scala` `setReceiveTimeout`（L175）→ `ClusterSharding.Passivate`（L181）、または Pekko `default-idle-strategy` → `Shard.passivate`（L974–994） | 時刻を抽象化し `Active` ならいつでも発生可能とする |
| `deliverStop`（`ChildStops`） | `GenericClusterAggregateRegistry.scala` `childRef ! msg`（L184, L196）→ `UserAccountAggregate.scala` `case Stop(_) => Behaviors.stopped`（L41–42, L77–78, L88–89） | 復元・永続化中は Effector が stash、Ready 時に停止 |
| `entityStopped` | `GenericClusterAggregateRegistry.scala` `context.watch(childRef)`（L164）・`stopWithChild`（L166–170）→ Pekko `Shard.entityTerminated`（L930, L945–958） | 子停止に伴う wrapper 停止と Shard 後始末・再起動 |

### 対応しない抽象化とその理由

| 要素 | 方向 | 理由 |
| :-- | :-- | :-- |
| `Main`, `WrapperStops`, `ChildNoStash`, `ChildStopFirst` | モデルのみ（本番にない） | 修正前（`Main`）・不採用案（`WrapperStops`）・ミュータント（`ChildNoStash`, `ChildStopFirst`）。不変条件が恒真でないことを実証するために保持 |
| `stats`, `bookkeeping`, `lastAction`, `w*` | モデルのみ（本番にない） | 不変条件（`noLostReply`）・モデル自己検査（`bookkeeping`）・到達性計測（witness）のための観測用状態 |
| 集約ドメイン状態（`NotCreated` / `Created` / `Deleted`）と `Get` / `RenameFailed` / `DeleteFailed` / `Delete` | 本番のみ（モデルにない） | 3 ハンドラーとも `case Stop(_) => Behaviors.stopped` が同一であり、`Get` や失敗リプライは永続化を伴わず即座に `Behaviors.same` を返すため停止経路を変えない。実物の状態×相・失敗リプライ・削除の網羅は `UserAccountPassivationPropertySpec`（P1〜P5）で検証 |
| `SnapshotCriteria.every(1000)` / `RetentionCriteria.snapshotEvery(1000, keepNSnapshots = 2)` | 本番のみ（モデルにない） | `UserAccountAggregate.scala` L24, L110–111。Effector の `waitForMessage` で stash する点はイベント永続化と同一であり、`MAX_SENT = 3` の範囲では発火しない |

---

## (d) 検査範囲の上限と限界・除外範囲

### 検査範囲の上限

| パラメータ | 値（`ci-runs.txt`） | 備考 |
| :-- | :-- | :-- |
| エンティティ数 | 1 | 単一エンティティのライフサイクルのみ対象 |
| コマンド送信上限（`MAX_SENT`） | 3 | 全コマンドを永続化ありとして数える |
| `passivationB`（通常仕様） | `--max-samples 20000 --max-steps 30 --seed 0x7` | 実測トレース長 `max=16, min=10, average=12.64` |
| ミュータント 6 本 | `--max-samples 20000 --max-steps 20 --seed 0x7` | いずれも 15〜31ms で `[violation]` 到達 |
| `quint test` | `--seed 0x7 --max-samples 10000` | 全 5 モジュール 13 テスト（決定的トレース） |

### 限界と除外範囲

- **乱択検査であり網羅証明ではない**: `quint run` は固定シードによる乱択探索であり、`quint verify`（Apalache による網羅検証）は実行していない。違反 0 は「検査した範囲で反例が見つからなかった」ことを意味する。
- **除外した事象と担保先**:
  1. **時刻・タイムアウト値（`idleTimeout`, `handoff-timeout`）**: `Active` なら任意タイミングで `passivate` 可能と過大近似。`handoff-timeout`（既定 60s）超過による強制停止は対象外。
  2. **hand-off（リバランス・ノード退出）**: `Shard.handOff` → `HandOffStopper` 経路は `entityTerminated` の `Passivating` 枝を通らないため対象外。
  3. **ゼロ値 ULID エンティティ（`00000000000000000000000000`）**: `idleTimeout > 0 && enablePassivation` のとき `timeoutMessage == Stop(StopMessageId)` となり `wrapper` が `Passivate` に変換する前提破壊経路。公開 API は `ULID.newULID` で生成するため到達しない前提としモデル外（`passivation.qnt` `deliverStop` コメントに明記）。
  4. **journal 永続化失敗**: Effector の `failStore` で子アクターが例外終了し wrapper も `Terminated` で止まるため詰まりは起きない。
  5. **複数エンティティ・複数ノード・`buffer-size` 上限**: 同一シャード内バッファ上限やネットワーク分断時の二重書き手（SBR の責務）は対象外。
  6. **実装と仕様の自動照合**: Quint CI は仕様の内部整合性のみを検査する。本番 Scala コードが性質を満たすことは `UserAccountClusterPassivationSpec`（R15a–R15c）と `UserAccountPassivationPropertySpec`（P1–P5）で検証する。

---

## 手元での検証コマンド

```sh
# 1. 型検査
quint typecheck specs/passivation/passivation.qnt
quint typecheck specs/passivation/passivation_test.qnt

# 2. テスト（全 5 モジュール・13 テスト）
for m in passivationBTest passivationMainTest passivationATest passivationBNoStashTest passivationBStopFirstTest; do
  quint test specs/passivation/passivation_test.qnt --main "$m" --seed 0x7 --max-samples 10000
done

# 3. 通常仕様 run（全不変条件 + 全到達 witness）
quint run specs/passivation/passivation.qnt --main passivationB \
  --invariants noWedge noLostReply singleWriter bookkeeping \
  --witnesses wClientSend wRecoveryDone wPersistDone wPassivate wDeliverStop \
    wStopStashedWhilePersisting wStopStashedWhileRecovering wStoppedByStop \
    wRestarted wBuffered wCommandAndStopStashed \
  --max-samples 20000 --max-steps 30 --seed 0x7 --verbosity=2

# 4. ミュータント [violation] 確認（例: noWedge / noLostReply / singleWriter）
quint run specs/passivation/passivation.qnt --main passivationMain --invariant noWedge --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
quint run specs/passivation/passivation.qnt --main passivationA --invariant noLostReply --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
quint run specs/passivation/passivation.qnt --main passivationA --invariant singleWriter --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
quint run specs/passivation/passivation.qnt --main passivationBNoStash --invariant noLostReply --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
quint run specs/passivation/passivation.qnt --main passivationBNoStash --invariant singleWriter --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
quint run specs/passivation/passivation.qnt --main passivationBStopFirst --invariant noLostReply --max-samples 20000 --max-steps 20 --seed 0x7 --verbosity=2
```

CI 組込後（`tools/quint-check-specs.sh` 実装後）はリポジトリ直下で以下 1 コマンドで全項目を検査する：

```sh
bash tools/quint-check-specs.sh
```
