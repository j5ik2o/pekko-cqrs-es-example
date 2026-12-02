# 招待フローの検証計画と実行ログ

[設計](pcee-book-455-invitation.md)の検査記録。参照実装 `dd2b2f5017eef040c3a5b24f552ee053e1c90ab3`、書籍 `fcf311e2aeb5081ed47e2a010baf2f4de0ffa937` を使った。2026-12-02 に固定版の読取と模型を検査した。Scala の回帰と DynamoDB Local 統合は実装時の計画。

## 実装前に失敗を確認する回帰

テスト名は予定。実装指示後にテストの入口と必要最小限の型を置き、成功する製品ロジックを入れる前に失敗を確認する。機能の欠如によるコンパイル失敗と、契約違反を検出した失敗は別に記録する。フェンスは書込みの開始、コミット、応答の直前に置く。固定時計、手動時刻、応答プローブと actor 停止の観測で進め、実時間の sleep に依存しない。

| 試験 | 操作と観測 | 失敗を確認する対照 |
|---|---|---|
| `ConversationInvitationSpec` 成功 | 追加をコミットし、応答を落とす。同じ会話 actor を停止・復旧し、同キーを異なる replyTo から送る。初回成功と等しい応答と `MemberAdded` 一件を観測する。PM 接続試験でも `Rejected` に落ちず通知へ進む。 | 現状態を再判定して `AlreadyMember` を返す。 |
| 同 拒否 | 上限または既存メンバーで拒否を保存し、応答を落とす。補償で別の招待によるメンバーを外して空き枠を作るなどして業務条件を変える。同キーは元の型付き拒否、空き枠で未使用キーは業務判定に従う。 | 拒否の受信記録を省略する。 |
| 同 原子性 | コミット前に書込みを失敗させ、応答、メンバー、初回結果のすべてが未確定であることを確認する。回復後に同キーで再送し一件だけ確定させる。成功・拒否それぞれのコミット後・応答前も停止させ、復旧後に記録済み結果を返すことを確認する。 | 成功時だけ業務更新と結果保存を分け、その途中で停止させる。 |
| 同 並行・衝突 | 先行の書込を保留し、別の送信者から同入力、異入力、別キーを送る。同入力はコミットまで応答せず、全件が正しい返信先で初回結果を得る。異入力は衝突。別キーは独立して判定する。別会話の同キーも交差させる。 | 退避せず同じ状態で二回判断・永続化する。または入力照合を外す。 |
| 同 補償・保持 | 追加→補償と補償→遅延追加のそれぞれを、再起動と再送を挟んで実行する。追加元が別のメンバーを保つ。先行する成功は補償後も再送に成功を返し、現状態を増やさない。異なるメンバーを指す補償は衝突。時計を期限の数倍先へ進めても旧キーは元の結果を返す。 | 取消印なし、無条件削除、期限切れキーの再利用をそれぞれ試す。 |
| `InvitationProcessManagerSpec` | 表12.5の九つの遷移を駆動する。待機各状態でコミット後・送信前に停止、対応する状態で復旧。同キーの再送を観測する。誤キー、古い試行番号、古い再開、進行中と全終端の重複開始で、応答・送信・記録・タイマー変更がない。 `GetInvitationStatus` は別コマンドとして照会する。 | 進行中または終端で重複開始を受理する。応答ガードまたはタイマーの試行番号照合を外す。 |
| 同 通知 | 通知を二度受けるアダプタで二度とも配信可能とし、応答だけ落とす。上限で `InvitationNotificationUnconfirmed` 一件、メンバー残存、補償ゼロ。遅延成功と再起動後も同終端。通知の明示的拒否では補償を観測する。 | 通知の期限切れから補償する。または受信側に重複排除を強制する。 |
| `InvitationPublishedDynamoDBSpec` | 既存スモークの隔離テーブルで、本番と同じシリアライザ、公開版 Effector/PPD、ローカル入口と通知アダプタを使う。作成、招待、通知、別プロセスでの復元を通し、ジャーナルと JournalHead の整合、異常書込後の復元、PM と会話のプレフィックス、型・manifest 往復を確認する。 | イベントシリアライザ設定を外す。誤った persistence ID 区切り文字と、業務更新のみ保存する形を別々に試す。 |

実装後はリポジトリのルートで次を実行する。DynamoDB Local の回帰は既存の `scripts/test-ppd-smoke.py` と同じ方式で専用テーブルを準備し、追加したスイートが実際に走った件数と公開 JAR の解決版をログで確認する。SBT・Docker の実行は load average 50 以下で開始し、重い検査の同時実行は4本まで。偽の試験用認証情報は実行時に短い低エントロピー片を連結して作り、値をログに書かない。

```bash
sbt -batch 'commandInterfaceAdapter/testOnly *ConversationInvitationSpec *InvitationProcessManagerSpec'
sbt -batch 'commandApi/testOnly *InvitationPublishedDynamoDBSpec'
sbt -batch 'commandApi/runMain io.github.j5ik2o.pcqrses.commandApi.InvitationDemoMain create <conversationId> <ownerId>'
sbt -batch 'commandApi/runMain io.github.j5ik2o.pcqrses.commandApi.InvitationDemoMain start <invitationId> <conversationId> <memberId>'
sbt -batch 'commandApi/runMain io.github.j5ik2o.pcqrses.commandApi.InvitationDemoMain resume <invitationId>'
```

`<...>` は生成した ULID に置き換える。統合テストの有効化と接続先は既存スモークに合わせ、手動実行でもループバックと隔離テーブルを指定する。新規招待イベントの RMU スキップと既存 UserAccount 経路は既存のスモーク・回帰と合わせて確認する。

## 性質ベースの試験

ScalaCheck の生成対象は、メンバー数0〜100、その境界、既存メンバー、同じキーと異なるキー、同じ入力と異なる入力、配送順、再起動、応答の消失、通常の期限切れ、期限を大きく越えた再送。参照モデルは最初のコミット時点の会話状態から期待値を求め、以後はそれを記録して照合する。回帰を検出した seed と最小化した操作列を保持する。

- 同キーでコミットした結果と業務追加は一度だけ確定し、同入力の全応答が最初の結果と等しい。メンバー数の上限や重複の業務条件が途中で変わる場合も含む。ジャーナル再生後も同じ観測を得る。
- 異入力のキー衝突は最初の記録とメンバーを保つ。構文不正、ジャーナル失敗、応答喪失は業務拒否に分類しない。異なる会話・キーの応答は交差しない。
- 補償は同じ招待のメンバーだけを消す。追加と補償の順序が逆でも対象招待が追加したメンバーは残らない。取消後の成功再送がメンバーを再追加するケースも禁止する。
- PM の終端は吸収状態。進行中と終端の重複開始は無応答・副作用なし。通知未確認は補償を起動せず、通知回数は0回以上。通知成功と通知の配送回数を同一視しない。
- 無効な識別子は入口で拒否し、永続化と送信がゼロであることを別性質で確かめる。任意のクラッシュ列では完了を要求せず、書込と連絡が再開し、時計が進み、必要な応答が届く条件で各終端へ到達することを確認する。

## Quint の範囲と結果

ローカルの [受信側模型](../../specs/invitation-add/invitation_add.qnt) は一会話・一招待キー、入力2種、既存メンバーの有無、容量の変化を扱う。単一の会話受信側を検査するため plain Quint とした。 `receive` は退避後に処理する追加要求、`save` は一つのコミット、`respond` は現在の返信先への応答、`crash` は未応答コマンドだけの消失、`remove` は補償に対応する。 `firstDecision`、`initiallyOther`、`seen` は検査用の観測値。補償入力は正規の対象に固定し、追加と補償の対象不一致や複数キー・会話の隔離は Scala の回帰と PBT で検証する。永続プラグイン、バイト列の互換性、書き手の排他、実時間、通知配送は統合試験と書籍模型で扱う。

```bash
quint typecheck specs/invitation-add/invitation_add_test.qnt
quint test specs/invitation-add/invitation_add_test.qnt --match 'Test$'
quint run specs/invitation-add/invitation_add.qnt \
  --seed 1527 --max-samples 2000 --max-steps 35 --n-threads 1 \
  --invariants atomicCommit firstResult collisionChecked compensationSafe preservesOther \
  --witnesses wReceived wAdded wRejected wCancelled wBefore wAfter wSuccessReply wRejectionReply wCollision wCapacity wRemove \
  --verbosity 1
```

Quint 0.32.0、Rust バックエンド。型検査と決定論シナリオ8件は成功。2,000本×最大35歩で5条件をまとめて検査し、反例は観測されなかった。到達本数は受信2,000、成功コミット125、拒否コミット334、取消済みコミット1,331、コミット前クラッシュ1,395、コミット後クラッシュ1,720、成功応答86、拒否応答988、衝突813、容量変更2,000、補償1,999。

負の対照は一時ディレクトリの模型コピーに下記の変更を一件ずつ適用した。同じコマンドから witness 指定を外し、`--verbosity 2` で5条件を一括検査した。全件で終了コード1と狙った条件の違反を確認した。反例の seed は Quint が表示した値。

| 変更 | 違反 | 反例 seed |
|---|---|---|
| `commit` の成功側で `receipt: s.saved.receipt` を指定し、メンバーだけ確定 | `atomicCommit` | `0x7e5` |
| `reply` の同一入力の分岐で `receipt.result` を `decide(s)` に置換 | `firstResult` | `0x7e5` |
| `reply` の異入力の分岐で `KeyConflict` を `receipt.result` に置換 | `collisionChecked` | `0x5f7` |
| `decide` の取消判定を `if (false)` に置換 | `compensationSafe` | `0xbc1` |
| `compensate` の `owner` を常に `Absent` にする | `preservesOther` | `0x5f7` |

書籍の [PM 模型](https://github.com/j5ik2o/modern-ddd-book/tree/fcf311e2aeb5081ed47e2a010baf2f4de0ffa937/specs/quint/ch12-process-manager) は、REST で取得して検査した `326ff0919c3e827b301aa634c4973f0229a1a3c6` 版と該当ディレクトリに差分がない。 `bash check.sh typecheck`、`bash check.sh test`、`RAYON_NUM_THREADS=1 bash check.sh base` を実行した。12シナリオが成功し、seed 736、20,000本×40歩で12条件の反例はなかった。表12.5の全遷移に到達し、未分類遷移は0本。重複開始は18,412本、回復後の再開15,857本、通知未確認に終わったが配送されたもの916本、完了して通知が二度届いたもの849本。書籍模型の12シナリオには、重複エラーで追加成功を誤分類する対照と、通知期限切れから誤って補償する対照も含まれる。有限サンプルの観測であり、永続ライブラリを通した検証は別途行う。

### 終了時点の照合

- 参照実装 HEAD と REST の main が固定 SHA と一致。書籍の固定版 HEAD に対し `git apply --reverse --check` が成功し、章ファイル blob は `3f4b066e7d5421ae058436d067890dc5b252433c`。添付差分の再適用は不要。
- REST で #455 open、#416 completed、#226 open を確認。着手判断時の GraphQL は1回で各状態が一致。#226 の公開版 E2E は差配元の進行中という指示に従い、完了扱いにしない。 [書籍側の実行手順](https://github.com/j5ik2o/modern-ddd-book/blob/fcf311e2aeb5081ed47e2a010baf2f4de0ffa937/docs/verification/published-persistence.md)
- 自己点検で、追加と補償の対象を招待IDだけで照合すると別メンバーの取消印を受理できると分かり、対象照合と回帰を設計に加えた。CLI 入口、保持、通知ポート、保存契約は独立確認に渡す。
