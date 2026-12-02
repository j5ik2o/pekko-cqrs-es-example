# 第12章の招待フローの実装検証

項目1527。参照実装の基点は `dd2b2f5017eef040c3a5b24f552ee053e1c90ab3`、書籍の仕様は `fcf311e2aeb5081ed47e2a010baf2f4de0ffa937` の表12.5とリスト12.2。承認時の[設計](pcee-book-455-invitation.md)、[設計検証ログ](pcee-book-455-verification.md)、受信側の Quint 2ファイルはバイト単位で一致する。

## 招待を動かす

JDK 21、sbt、protoc、Docker、AWS CLI、jq、ripgrep を用意し、リポジトリのルートから実行する。

```bash
bash scripts/test-invitation-e2e.sh
```

スクリプトは Docker の DynamoDB Local 2.6.1 をループバックの空きポートで起動し、招待専用の3テーブルを作る。公開版プラグインで統合試験を実行した後、`InvitationDemoMain` を別々の JVM で `create`、`start`、`resume`、同IDでの `start` の順に呼ぶ。成功した実行では、通知が一行出力され、`Completed` が三回表示される。終了時に専用コンテナを停止する。生ログは `target/invitation-verification/` に出る。

手動起動時は環境にループバックの journal・snapshot 接続先と `InvitationDemo` で始まるテーブル名を指定する。同じテーブルを使うデモの多重起動は、ローカルのファイルロックで防ぐ。起動方法と利用する環境変数は [E2E スクリプト](../../scripts/test-invitation-e2e.sh) にある。

## 模型と実装の対応

受信側模型の `save` は、`ConversationAggregate` が `ConversationState.add` の結果を `persistEvent` に渡す一回の書込。成功では `MemberAdded_V1` が業務更新と最初の成功を復元し、拒否では `AddMemberRejectedRecorded_V1` が拒否を復元する。 `respond` は永続化成功後の返信と、復元済みレコード照合後の返信。ジャーナルが会話IDを、コマンド型がステップを持つため、会話の受信記録は招待IDとメンバーIDで照合できる。 `remove` は `InvitationCancelled_V1` が記録する取消印と、同じ招待が追加したメンバーの削除。

PM は `InvitationProcessManager.applyEvent` で進行を復元し、待機ステップのハンドラーでキーと試行番号を照合する。通知ポートは出力を重複排除しない。通知の明示的拒否は補償へ、成否不明のまま上限に達した場合は `NotificationUnconfirmed` へ進む。既存の UserAccount API と永続形式に変更はない。

## Fail-First と Scala 回帰

基点には招待受信側が存在しない。会話の現状態を再判定する第12章の従来の例を、最小のコンパイル可能な `ConversationState` として置いて、先に回帰を実行した。2026-12-02 21:16 JST に `commandInterfaceAdapter/testOnly *ConversationInvitationSpec` は2件とも狙った差で失敗した。実装後の同じ2件は成功した。生ログは `target/invitation-verification/red.log` と `green.log`。

| 失敗前の観測 | 期待する契約 |
|---|---|
| `(AlreadyMember,None) did not equal (Added,None)` | 初回の追加に成功したら、応答が失われても再送に成功を返す。 |
| `(Added,Some(MemberAdded_V1(...))) did not equal (ConversationNotCreated,None)` | 会話作成後も、同じキーに初回の未作成拒否を返す。 |

ScalaCheck は容量0〜100、既存メンバー、補償と追加の順序、期限を越えた複数再送を200ケース生成する。アクター試験では、同時到着の要求、会話・キーの分離、書込失敗と再送、待機中の復旧、遅い応答、古いタイマー、重複開始、通知未確認と補償不能を観測する。V1 の全15 manifest の往復で、ナノ秒までの期限も比較する。

2026-12-02 21:28 JST の全体 `sbt test` は180件成功、失敗0件。DynamoDB Local 専用の10件は通常実行では無効で、今回の招待4件は下記の E2E で別に実行した。既存の UserAccount 用専用6件はこの実行に含めていない。 `sbt lint`、シェル構文検査、ShellCheckも成功した。全体ログは `target/invitation-verification/scala.log`。

## Quint

Quint 0.32.0 の型検査と決定論シナリオ8件が成功した。seed 1527、2,000本×最大35歩で5条件を一括検査し、反例はなかった。11個の到達条件はすべて観測した。再現コマンドは[設計検証ログ](pcee-book-455-verification.md#quint-の範囲と結果)、出力は `target/invitation-verification/quint.log` にある。書籍 PM 模型の実測と負の対照は同じ設計検証ログに記録済み。

## 公開版を使った E2E

macOS arm64、sbt 1.11.6、Scala 3.7.4、Java 21.0.13.1。sbt 起動は Azul、CLI の Java は Corretto。DynamoDB Local 2.6.1 のイメージ ID は `sha256:1856c05cc66a0e49dc1099e483ad2851477eeebe2135250ac11a1d1227db54b1`。journal と JournalHead の番号は強整合読取りで比較した。2026-12-02 21:27 JST の統合試験は成功4件、失敗・キャンセル各0件。CLI の通知は1回、`Completed` は3回。実行全体が終了コード0。

| 試験 | 実測 |
|---|---|
| メンバー追加コミット後に PM への応答を落とし、双方を再生成 | 会話の journal は `[1,2]`、head は `2`。追加は1件。PM は通知して完了し、再生成・重複開始後も通知を送り直さなかった。 |
| 会話作成前の業務拒否後に作成 | 同じキーで未作成の拒否を返した。会話の journal は `[1,2]`、head は `2`。 |
| 同じ通知を2回受け取り、確認応答を返さない | PM は `NotificationUnconfirmed`。メンバーを維持し、会話の追加・削除イベントは追加の1件だけ。 |
| 明示的な通知拒否から補償 | 追加したメンバーだけを削除し、会話の owner を維持。同キーへの初回成功の再応答後もメンバーを復活させなかった。 |

ステージ済みの JAR の SHA-256 は、書籍側の同じ公開成果物の記録と一致した。

| 実行に使用した JAR | SHA-256 |
|---|---|
| `pekko-actor_3-2.0.0.jar` | `51c1662c80c1318b3843e2687052725c1f13e3768787f8e4002c05cccdef960a` |
| `pekko-persistence-effector_3-0.9.0.jar` | `c15d872e97ec6cbe2509ae51edc4506e35505157ce3018e67ac359da2080a562` |
| `pekko-persistence-dynamodb-journal-v2_3-2.0.0.jar` | `48f4343c357acc01b6238232481dea46fe0d81c0c923b606096b95f6c9b611a8` |
| `pekko-persistence-dynamodb-snapshot-v2_3-2.0.0.jar` | `8eff7c4c142a19b74f2c8c9206c4822db4937a4794b22ad0a3d945e4fc4b5de6` |

項目1523の書籍公開版 E2E は完了済みで、#226 は open。書籍側の上限超過検査は招待全体を通していないため、今回の招待 E2E を追加した。招待のコミット前の障害は、Scala 回帰で PersistenceTestKit の書込失敗を注入した。複数 JVM をまたいで観測したのは終端からの復旧。待機中からの復旧は同じ DynamoDB Local に対するアクター再生成で検査した。実 AWS、配送サービス、多ノードへの展開は別工程。 [書籍 #226](https://github.com/j5ik2o/modern-ddd-book/issues/226)

## PR の準備

GitHub REST ではリポジトリの `push` と `admin` が true、判断前の1回の GraphQL は `ADMIN` と基点の `main` を返した。21:29 JST の REST でも `main` は基点 SHA と同じで保護されていた。公開・push・通常PRの作成とマージは差配元が既存の承認手順で扱う。対象はこの招待フローと試験。ほかの章のライフサイクル、一般API、投影、認可、複数ノード対応の実装順は承認済み設計を参照。
