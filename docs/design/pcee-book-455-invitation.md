# 第12章の招待フローを動かす参照実装

項目1527の設計案。会話の作成、メンバー追加、最終通知までを、実際の永続化を使ってローカルで実行できるようにする。メンバー追加の初回結果は会話集約に保存し、Process Manager は招待ごとの進行だけを保存する。通知はローカルで実際に出力し、試験では応答の消失や遅延を制御できる送り先に差し替える。

## 根拠と固定版

- 参照実装の基点は `dd2b2f5017eef040c3a5b24f552ee053e1c90ab3`。作業ツリーの HEAD と GitHub REST の `main` は同じ SHA。固定版の Scala、protobuf、設定を検索すると既存の業務集約は `UserAccount` のみ。コマンドは `Create`、`Rename`、`Delete`、`Get`、`Stop`。既存集約は Effector の成功コールバックから成功を返し、業務拒否は保存せず返す。招待の追加受信側では拒否も記録する。既存の成功コールバック、イベント適用、ローカルレジストリの形を設計の根拠にする。 [基点](https://github.com/j5ik2o/pekko-cqrs-es-example/tree/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3) · [UserAccountAggregate.scala](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/modules/command/interface-adapter/src/main/scala/io/github/j5ik2o/pcqrses/command/interfaceAdapter/aggregate/users/UserAccountAggregate.scala#L26-L119) · [UserAccountProtocol.scala](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/modules/command/interface-adapter-contract/src/main/scala/io/github/j5ik2o/pcqrses/command/interfaceAdapter/contract/users/UserAccountProtocol.scala#L7-L30)
- 固定版は Scala 3.7.4、sbt 1.11.6、Pekko 2.0.0、Pekko HTTP 2.0.1、PersistenceEffector 0.9.0、PPD journal/snapshot v2 2.0.0。PPD のシステムプロパティによる版上書きは参照実装の基準試験では使わない。ScalaTest 3.2.12、ScalaTestPlus ScalaCheck 3.2.12.0、Quint 0.32.0 を使う。 [依存定義](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/project/Dependencies.scala) · [build.sbt](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/build.sbt) · [Effector v0.9.0](https://github.com/j5ik2o/pekko-persistence-effector/tree/v0.9.0)
- 書籍は `fcf311e2aeb5081ed47e2a010baf2f4de0ffa937` の表12.5とリスト12.2。添付 `ch12.patch` の SHA-256 は `755e3d536d1e2aaceb1a22d2efdeacb96bb7421bdf5aa0a4b907f3ba35f0a2e8`。固定版の章ファイルは添付の適用後 blob。通知・補償の状態別ハンドラーはリストでは応答と期限切れの処理を省略しているため、実装では表12.5から補う。第3章の `Members.canAdd` は上限100人を重複より先に判定する。招待の同一キー照合はその業務判定より先。 [第12章](https://github.com/j5ik2o/modern-ddd-book/blob/fcf311e2aeb5081ed47e2a010baf2f4de0ffa937/articles/ch12.md#L736) · [Members.scala](https://github.com/j5ik2o/modern-ddd-book/blob/fcf311e2aeb5081ed47e2a010baf2f4de0ffa937/sample/src/main/scala/ch03/Members.scala)
- P12 は実質一度の処理が必要なステップにだけ受信側の重複排除を求める。テストスタブだけを送り先とする旧決定は、項目1527の差配元ハンドオフ `msg_546a9e2c5605` で更新された。M8 は実行可能な参照コードと試験までを含む。 [書籍 #455](https://github.com/j5ik2o/modern-ddd-book/issues/455) · [P12 補足](https://github.com/j5ik2o/modern-ddd-book/issues/228#issuecomment-6809899998) · [旧決定](https://github.com/j5ik2o/modern-ddd-book/issues/455#issuecomment-6815705559)

## 実行経路とモジュール

入口は `commandApi` の明示起動する `InvitationDemoMain` を提案する。会話と招待はローカルモードで、同じ DynamoDB Local の専用テーブルを同時に使うデモプロセスを一つに限定する。初回は `create <conversationId> <ownerId>`、次に `start <invitationId> <conversationId> <memberId>`。利用者は再送・復旧で同じ招待IDを渡す。各IDは型を分け、固有の ULID を受け取る。再起動後は `resume <invitationId>` で同じ招待を起動し、復元状態から処理を再開する。状態確認は副作用のない `GetInvitationStatus` を使う。入口は `StartInvitation` への返信を待たず、別の状態問い合わせで終端を観測して終了コードを返す。既存の command-api の起動、GraphQL 契約、UserAccount の保存形式はそのまま使用する。未処理招待の全件起動や複数ノード対応は後続範囲とする。

| 配置 | 型と責務 |
|---|---|
| `commandDomain` の `conversations` | `ConversationId`、`MemberId`、`InvitationId`、`Members`、`Conversation`。作成、上限、既存メンバー拒否、追加元の所有関係を定義する。 |
| `commandInterfaceAdapterContract` | `ConversationCommand` の `CreateConversation(id, owner, replyTo)`、`GetConversation(id, replyTo)`、`AddMember(id, payload, key, replyTo)`、`RemoveMember(id, payload, key, replyTo)`。招待への開始・照会は招待IDでルーティングし、`StartInvitation(id, conversationId, memberId)` に replyTo は置かない。 |
| `commandInterfaceAdapter` | `ConversationAggregate` と `InvitationProcessManager` を Effector の別アクターとして実装する。既存 `GenericLocalAggregateRegistry` を各ID型の入口に再利用する。 `InvitationOutbound` は集約または通知ポートへ送り、型付き応答を現在の PM 宛てのコマンドに変換する。応答とタイマーの ActorRef は揮発状態。 |
| `commandInterfaceAdapterEventSerializer` と `commandApi` | 会話と PM の記録の protobuf、固有の V1 manifest、シリアライザを登録する。 `ConversationRecord` と `ProcessEvent` は `commandInterfaceAdapterContract` に置く。シリアライザと actor 実装はどちらもこのモジュールを参照する。 `InvitationDemoMain` がレジストリ・アダプタ・通知を配線する。 |

通知ポート `send(Notification): DeliveryOutcome` はローカルでは招待ID・会話ID・メンバーIDを使ってコンソールに通知を出力する。各呼び出しに対応するため、同じキーで二度出力できる。出力が確認できたときに成功応答を返す。出力された可能性がある I/O 障害は成否不明とし、業務拒否に変換せず再送に委ねる。明示的拒否は、送信前に拒否を確定できる送り先とのポート契約として型を持たせ、制御可能なアダプタを用いた試験で通す。実メール・SNS 連携は後続範囲。運用アラートの接続点は、`NotificationUnconfirmed` と `Failed` の永続状態を監視するデモの状態出力とする。プロセスをまたぐアラート配送は別の仕事。

## 会話集約に初回結果を保存する

`RequestKey = (InvitationId, Step)`。受信側のレコード範囲は `(ConversationId, RequestKey)`。型付きタプルを正とし、文字列化する箇所では書籍の `<invitationId>:add-member` などの固定ステップ名を使う。送信経路は永続状態の会話IDとメンバーIDを再利用する。照合する `Payload` は少なくとも会話ID、メンバーID、招待ID、固定の追加時ロールを持つ。タイマー期限・試行番号・返信先は含めない。将来要求の意味を変えるフィールドを足す場合は照合と保存形式を同時に改める。

| 入力 | 会話集約で確定する結果 |
|---|---|
| 初回の追加 | 取り消し済み、会話未作成、上限、既存メンバーの順に業務判定する。成功は `MemberAdded_V1(key, payload, result, occurredAt)` 一件を保存し、イベント適用でメンバーと初回結果を同時に更新する。拒否は `AddMemberRejectedRecorded_V1(key, payload, reason, occurredAt)` 一件で結果だけを更新する。これは受信記録であり外部向け業務イベントとして配信しない。未作成時の拒否も初回として残し、後日の `ConversationCreated_V1` 適用で消さない。 |
| 同じキー・同じ入力 | 現在の業務状態に関係なく保存済みの型付き成功または拒否を、その要求の返信先へ返す。追加イベントを書かない。補償後に初回成功を返す場合も再追加しない。 |
| 同じキー・別の入力 | `KeyConflict`。先の記録と業務状態を保つ。PM へ `AddMemberFailed` として渡さず、アダプタの契約違反として観測し、本来の要求の状態遷移は実応答または通常の期限処理に委ねる。構文不正や永続化失敗も業務拒否に変換しない。 |
| 補償 | `InvitationCancelled_V1(invitationId, memberId, removed)` 一件で取消印と必要な削除を確定する。追加元が同じ招待の場合だけ外す。先に補償が届けば、遅れた初回追加は `Cancelled` を保存して返す。既存メンバーと別の招待の追加を保つ。取消印の同一入力再送は成功し、別入力との衝突は契約違反とする。 |

同じ会話IDは一つの書き手にルーティングする。並行に来た同一キーは最初にコミットした一件だけが業務判定を確定し、Effector が永続化中に退避した後続は更新済み状態で照合する。衝突の勝者は送信時刻で決めない。呼出側が時間切れになっても有効な再送は同じキーを使う。

取消印と追加の受信記録は、共通の `(InvitationId, MemberId)` の対応も照合する。先に届いた補償が別のメンバーを指していた場合、後続の追加を正常な `Cancelled` として処理せず衝突とする。先に記録された追加と異なるメンバーへの補償も、削除や取消印を確定させず衝突とする。未作成の会話でも取消印は作成後に引き継ぐ。

推奨案はジャーナルに一イベントで記録する。業務状態だけが見え、初回結果が消えているコミット状態は存在しない。書込前の停止では両方が未確定。書込成否が不明で停止した場合はジャーナルを再生してから照合する。コミット後・応答前の停止では、応答だけが失われ、再送で記録を返す。拒否にも同じ手順を使う。受信側障害で応答できなければ、PM は業務拒否として扱わず期限で再送する。

独立した記録ストア案では、結果と入力をキーに持つ `ReceiptStore` が保存を担い、会話集約と分けて容量・保持を調整できる。一意制約や条件付き書込みだけでは、集約イベントのコミットから結果記録までに停止する窓を閉じられない。先に記録すると、成功結果だけが見えてメンバーが増えない窓が開く。採用するならジャーナルとレコードを同じ永続トランザクションに含め、リビジョンと一意キーを同時に検査するか、結果をジャーナル自体に記録して外部表は派生キャッシュとする。固定版 Effector/PPD の既存呼び出しに独立書込みを足す形ではこの条件を満たせない。

M8 では初回結果、取消印、終端 PM の記録に TTL を設定せず、ID も再利用しない。送信の30秒はタイマー期限で、キーの有効期限ではない。期限を越えて届いた再送にも保存済み結果を返す。最初はスナップショットを使わず、履歴削除も行わない。ジャーナル容量・再生時間が運用上の制約になったら、全記録を含むスナップショットを導入し、再生と上限を別途検証する。将来削除するなら、期限の合意と、期限切れの旧キーを新規として実行させない永続的な世代・失効境界が要る。初回結果の返却を有限期間に変える場合は契約変更として扱う。

## Process Manager の状態別ハンドラー

`Idle`、`Waiting` の3状態、`Finished` の5状態を持つ。 `PendingStep` はキー・期限・試行番号。初回は1、上限3、待ち時間30秒を既定値とし、テストでは時計とタイマーを制御する。以下の各遷移は、状態変化を表す `ProcessEvent` 一件を先に保存し、成功コールバックで次のコマンドをアダプタに手渡す。集約の業務イベントを PM の入力にせず、型付き返信を変換して扱う。

| 状態 | 受信 | 記録と動作 |
|---|---|---|
| `Idle` | 開始 | `MemberAddingStarted`。追加を送信。 |
| `MemberAdding` | 追加成功 | `NotificationSendingStarted`。通知を送信。 |
| 同上 | 追加業務拒否 | `InvitationRejected`。補償を発行せず終端。 |
| 同上 | 上限の期限切れ | `CompensationStarted`。追加の成否不明として補償を送信。 |
| `NotificationSending` | 通知成功 | `InvitationCompleted`。終端。 |
| 同上 | 通知の明示的拒否 | `CompensationStarted`。追加を取り消す。 |
| 同上 | 上限の期限切れ | `InvitationNotificationUnconfirmed`。通知未確認で終端。メンバーを保つ。 |
| `Compensating` | 補償成功 | `InvitationCompensated`。終端。 |
| 同上 | 補償の明示的失敗または上限の期限切れ | `CompensationExhausted`。終端。 |

待機中の上限未満の期限切れは対応する `AddMemberRetried`、`SendNotificationRetried`、`RemoveMemberRetried` を記録し、期限と試行番号を更新して同じキーで送る。応答は現在のステップとキー、タイマーはキーと試行番号の両方で照合する。待機・終端での重複開始、遅延応答、古いタイマーは返信、記録、送信、タイマー再設定を生じない。終端到達時はタイマーを止め、終端から `Idle` へ戻さない。状態照会だけは全状態で応答する。

`applyEvent` は記録だけで状態を復元する。 `fromConfig` の回復完了時に待機なら `ResumePending(key)` を self に送り、現在のステップと照合して残り時間でタイマーを張り、再送する。期限超過なら即時の期限処理が続く。回復時の再送は同一試行の再開なので永続化や試行番号更新を伴わない。回復を繰り返せば通知が試行上限を超える実送信回数になる場合がある。試行上限は記録上のタイムアウト再試行を制限する。送信後・次の状態保存前の停止も同じ手順で回復する。障害時は公開版 Effector の失敗例外をバックオフ再起動に結び付け、シリアライズ拒否・不正な保存値は停止させる。待機中にプロセス丸ごと停止した場合は、既知の招待IDで起動し直す。

通知成功の応答が失われても、通知自体は届いていることがある。通知未確認から遅延成功を受けても、終端は変化しない。通知が届いた試行とは別の試行で明示的拒否を受け、先に PM に届いた場合は表に従って補償する。通知の取り消しは扱わない。 [書籍モデルの所見 B2・B4](https://github.com/j5ik2o/modern-ddd-book/blob/fcf311e2aeb5081ed47e2a010baf2f4de0ffa937/specs/quint/ch12-process-manager/FINDINGS.md)

## 永続化と既存処理への影響

`Conversation-<ULID>` と `InvitationProcessManager-<ULID>` を使用する。既存 `UserAccountAggregate.persistenceId` と同じ `-` を明示し、PPD のキー分割に合わせる。会話のジャーナルと PM のジャーナルは別IDとし、それぞれの状態に必要な記録一件を永続化する。会話側レコードを PM のジャーナルで代用しない。新規シリアライザの binding と manifest を明示し、既存の serializer ID と衝突しないことをテストする。既定の `UserAccount-` プレフィックスでは、RMU はチェックポイント更新や業務イベント復号より前に新規レコードをスキップする。デモは隔離テーブルを使い、RMU のプレフィックス設定を変更しない。既存スモークと同じ DynamoDB Local 2.6.1 と本番相当のシリアライズを利用する。 [PPD 設定](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/apps/command-api/src/main/resources/pekko.conf#L65) · [RMU の判定](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/apps/read-model-updater/src/main/scala/io/github/j5ik2o/pcqrses/readModelUpdater/LambdaHandler.scala#L99) · [スモークの入口](https://github.com/j5ik2o/pekko-cqrs-es-example/blob/dd2b2f5017eef040c3a5b24f552ee053e1c90ab3/scripts/test-ppd-smoke.py)

## 実装順と承認

1. 設計の独立確認で、ローカル CLI を章の参照入口とすること、保持、保存形式、通知ポートの契約を確認する。指摘は対応・別件・見送りを証拠とともに記録し、変更部分を差配元が再確認する。PR 上で確認できない場合も別の会話で設計を独立再読し、同じ版の指摘と対応を保持する。この設計ワーカーの自己点検は独立確認の証拠に含めない。
2. 実装指示後、観測可能な失敗を再現する回帰を先に固定する。会話の判断と永続化、PM と三つの待機ハンドラー、実行入口と通知、公開成果物を使う統合試験の順に進める。基点に機能がないため、回帰の失敗確認には最小のコンパイル可能な配線と負の対照を用いる。 [検証計画と実行ログ](pcee-book-455-verification.md)
3. 書籍 #416 は完了。#226 の書籍側公開版 E2E は進行中。設計・模型・回帰の準備を先行できる。書籍側で引用する版と実プラグインの組合せは #226 の実行証拠と照合し、書籍側の完了を参照実装だけで判断しない。参照実装の既定版が書籍 #226 の当初の前提版と異なる点も照合する。設計承認後に差配元が実装を指示し、PR・push は別途許可された段階で実施する。 [#416](https://github.com/j5ik2o/modern-ddd-book/issues/416) · [#226](https://github.com/j5ik2o/modern-ddd-book/issues/226)
4. 他章のチャット例は、このPRで作る会話と識別子を土台にする。会話のライフサイクル全体、メッセージ送信、参加・退出の一般API、検索と投影、認可、多ノードの配線、配送保証付き通知の順序は各章の契約と運用基盤に依存する。先に本設計の招待を一つ通し、必要な機能を後続の変更で足す。書籍側の抜粋は設計と実装の固定版がそろってから更新する。
