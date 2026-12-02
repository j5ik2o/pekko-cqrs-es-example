# pekko-cqrs-es-example

Apache Pekkoを使用したCQRS（Command Query Responsibility Segregation）とEvent Sourcingの実践的なサンプル実装です。

## 特徴

- **完全なCQRS/ESアーキテクチャ**: コマンド側とクエリ側を完全に分離
- **イベント駆動**: JournalHead の DynamoDB Streams を使用した、集約単位で順序保証された非同期イベント処理
- **ローカル開発環境**: LocalStackを使用したAWSサービスのローカルエミュレーション
- **GraphQL API**: コマンド側・クエリ側の両方でGraphQL APIを提供
- **自動化テスト**: E2Eテストスクリプトによる完全なフロー検証

## アーキテクチャ概要

```mermaid
graph TB
    subgraph "Command Side"
        CommandAPI["Command API<br/>(GraphQL)<br/>Port: 50501"]
        PekkoActors["Pekko Actors<br/>(Event Sourced)"]
        DynamoDB["DynamoDB<br/>(Journal + JournalHead)<br/>(LocalStack)"]
    end

    subgraph "Query Side"
        QueryAPI["Query API<br/>(GraphQL)<br/>Port: 50502"]
        SlickDAOs["Slick DAOs<br/>(Read Model)"]
        PostgreSQL["PostgreSQL<br/>(Read Model)"]
    end

    subgraph "Event Processing"
        Lambda["Lambda<br/>(Read Model Updater)"]
        Streams["DynamoDB Streams"]
    end

    CommandAPI -->|Mutation| PekkoActors
    PekkoActors -->|"Events (same transaction)"| DynamoDB
    DynamoDB -->|JournalHead Stream| Streams
    Streams -->|Trigger| Lambda
    Lambda -->|Update| PostgreSQL
    Lambda -->|"Notify (after commit)"| SNS["SNS FIFO<br/>(Read Model 更新通知)"]
    QueryAPI -->|Query| SlickDAOs
    SlickDAOs -->|Read| PostgreSQL

    style CommandAPI fill:#e1f5ff
    style QueryAPI fill:#e1f5ff
    style DynamoDB fill:#fff4e1
    style PostgreSQL fill:#fff4e1
    style Lambda fill:#f0e1ff
```

### データフロー

1. **コマンド受付**: GraphQL Mutationでコマンドを受け取る（例: `createUserAccount`）
2. **イベント生成**: Pekkoアクターがドメインロジックを実行し、イベントを生成
3. **イベント永続化**: イベントを DynamoDB の `Journal` と `JournalHead` に同一トランザクションで保存
4. **イベント配信**: `JournalHead` テーブルの DynamoDB Streams が、集約ごとの書き込み順にイベントを検知
5. **Read Model更新**: Lambda関数がイベントを処理し、適用済みシーケンス番号と同一トランザクションでPostgreSQLを更新
6. **更新通知**: トランザクションが確定したあとに、Lambda が SNS トピックへ更新を通知
7. **クエリ実行**: GraphQL Queryでデータを取得（例: `getUserAccounts`）

`Journal` テーブルは集約の復元・リプレイ用です。Read Model の順序保証には、1集約1アイテムとなる `JournalHead` テーブルのストリームを使います。異なる集約間の順序は保証対象外です。

### JournalHead と Read Model Updater

コマンド側は `head.enabled = true` で、ジャーナル行と `JournalHead` の1アイテムを同一の `TransactWriteItems` で書き込みます。`JournalHead` アイテムは次の属性を持ちます。

| 属性 | 内容 |
|---|---|
| `persistence-id` | 集約の persistence id |
| `sequence-nr` | その書き込みで最後に永続化されたシーケンス番号 |
| `events` | その書き込みで発生したイベント（`sequence-nr` と `message` のリスト） |

`read-model-updater` Lambda は `JournalHead` のストリームを `TRIM_HORIZON` から消費します。レコードごとに次の処理を1トランザクションで行います。

1. `read_model_checkpoints` の行を `persistence_id` でロックする
2. checkpoint 以下のシーケンス番号のイベントをスキップする
3. 残りのイベントをシーケンス番号順に `user_accounts` へ適用する
4. 最後に適用したシーケンス番号で checkpoint を更新する

イベント適用と checkpoint 更新が同一トランザクションなので、Lambda が同じバッチを再試行しても二重適用されません。`events` が空のレコードはマイグレーション用のレコードとして扱い、checkpoint を進めずにスキップします。

### Read Model 更新後の通知

Read Model の更新を確定したあとに、Lambda は SNS トピックへ次の JSON を送ります。通知を受けたクライアントがリードAPIを叩いたとき、Read Model はすでに更新されています。通知を RMU と並行に置くと、この順序が崩れます。

```json
{"type":"ReadModelUpdated","persistenceId":"UserAccount-<ULID>","sequenceNr":1}
```

- 通知先は `READ_MODEL_UPDATER_NOTIFICATION_TOPIC_ARN` で指定します。空なら通知しません。LocalStack では `READ_MODEL_UPDATER_NOTIFICATION_ENDPOINT` も指定します。`scripts/deploy-lambda-localstack.sh` は FIFO トピック `pcqrses-read-model-updated.fifo` を作って両方を設定します。
- FIFO トピックでは persistence id をメッセージグループにし、集約ごとの順序を保ちます。重複排除 ID は `persistenceId:sequenceNr` です。
- 通知は少なくとも1回届きます。送信に失敗したレコードは失敗として Lambda に返し、再試行します。再試行では checkpoint が進んでいるので Read Model は変わらず、通知だけを送り直します。受け手は `(persistenceId, sequenceNr)` で重複を除いてください。
- 通知はトピックの ARN のリージョンへ送ります。Lambda と別のリージョンのトピックも指定できます。ARN の形が正しくなければ、Lambda は起動時に失敗します。
- 処理できないデータや送信の失敗で、レコードを読み飛ばしたり退避したりはしません。`events` の最後の番号が `sequence-nr` と合わないレコードも失敗にします。
- 失敗したレコードは `batchItemFailures` で返すため、Lambda の `Errors` メトリクスには出ません。進まない状態は、イベントソースマッピング（`ReportBatchItemFailures` を有効にしたもの）の `FailedInvokeEventCount` で検知します。この指標は既定では出ないので、`aws lambda update-event-source-mapping --uuid <UUID> --metrics-config Metrics=EventCount` で有効にし、`FailedInvokeEventCount` と `IteratorAge` にアラームを付けてください。このリポジトリにアラームの定義はありません。
- `scripts/test-rmu-notification.py` は、SQS FIFO キューをトピックに購読させてユーザーを作成し、通知を受けた直後に Query API から読めることを確認します。

DynamoDB Streams の保持期間は24時間です。それを超えて停止した場合は `Journal` から Read Model を再構築し、checkpoint を最後にリプレイしたシーケンス番号に合わせてください。

### 既存環境の JournalHead マイグレーション

既に `Journal` と Read Model がある環境で `head.enabled` を有効にする手順です。`JournalHeadMigration` は `Journal` と `Snapshot` を走査し、集約ごとに `JournalHead` アイテムを作成します。作成されるアイテムの `events` は空です。Read Model は移行時点で最新である前提なので、移行後に checkpoint を初期化するか、`Journal` から Read Model を再構築してください。

ヘッドモードでは `Journal` テーブルの DynamoDB Streams を無効にし、`JournalHead` テーブルのストリームだけを使います。`Journal` テーブルのストリームが残っていると preflight が失敗します。

1. `JournalHead` テーブルと `read_model_checkpoints` テーブルを作成する。ローカルでは `./scripts/run-single.sh up`、既存環境では `tools/dynamodb-setup` と Flyway を使う
2. すべての書き込みノードと Read Model Updater を停止する
3. dry-run で移行対象を確認する

   ```bash
   ./scripts/migrate-journal-head.sh
   ```

4. 問題がなければ移行を実行する

   ```bash
   ./scripts/migrate-journal-head.sh --execute
   ```

5. Read Model が `JournalHead` の `sequence-nr` まで追いついている場合だけ、checkpoint を初期化する

   ```bash
   ./scripts/init-read-model-checkpoints.sh
   ./scripts/init-read-model-checkpoints.sh --execute
   ```

6. ストリーム設定を確認する

   ```bash
   ./scripts/migrate-journal-head.sh --preflight
   ```

7. `head.enabled = true` でコマンド側を起動し、Read Model Updater のイベントソースマッピングを有効化する
8. 移行中に書き込みがあった場合は、もう一度移行を実行する

   ```bash
   ./scripts/migrate-journal-head.sh --execute
   ```

`migrate-journal-head.sh` は `commandApi` の設定を使って移行ツールを実行します。接続先は次の環境変数で上書きできます。

```bash
J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ENDPOINT=https://dynamodb.ap-northeast-1.amazonaws.com
J5IK2O_DYNAMO_DB_SNAPSHOT_DYNAMO_DB_CLIENT_ENDPOINT=https://dynamodb.ap-northeast-1.amazonaws.com
```

`init-read-model-checkpoints.sh` は、`PSQL_URL` が未設定の場合は Docker Compose の `postgres` サービスに接続します。本番環境では `PSQL_URL` を設定してください。DynamoDB の接続先は `J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ENDPOINT` からも解決されます。

```bash
J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ENDPOINT=https://dynamodb.ap-northeast-1.amazonaws.com \
PSQL_URL='postgresql://user:password@db.example.com:5432/p-cqrs-es_development' \
  ./scripts/init-read-model-checkpoints.sh --execute
```

`j5ik2o.conf` の `access-key-id` / `secret-access-key` はローカル用の固定値です。本番環境では `J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ACCESS_KEY_ID` と `..._SECRET_ACCESS_KEY` を設定するか、設定ファイルから削除して IAM ロールを使ってください。

checkpoint 初期化の前に、旧 Read Model Updater が Journal の全レコードを処理し終えたことを確認してください。Lambda のイベントソースマッピングが `No records processed` に戻り、エラーログがない状態が目安です。このサンプルの Read Model は集約ごとの適用済みシーケンス番号を持たないため、追いつきを自動で証明できません。確認できない場合は `--execute` を実行せず、`Journal` から Read Model を再構築してください。

checkpoint を初期化するのは、Read Model が移行時点の `sequence-nr` まで正しく反映されている場合だけです。移行結果に `raised` と表示された集約や、Read Model が遅れている集約は、checkpoint を初期化せず `Journal` から Read Model を再構築してください。

#### ローカルで移行を試す

ヘッドモード有効の状態で作ったデータから `JournalHead` アイテムと checkpoint を削除すると、既存環境を模擬できます。

```bash
export AWS_ACCESS_KEY_ID=dummy
export AWS_SECRET_ACCESS_KEY=dummy
export AWS_DEFAULT_REGION=ap-northeast-1

# 1. ユーザーを作成し、JournalHead と checkpoint ができることを確認する
./scripts/test-e2e.sh

# 2. 書き込みと Read Model Updater を停止する
docker compose -f docker-compose-common.yml -f docker-compose-local.yml stop command-api-1
MAPPING_UUID=$(aws lambda list-event-source-mappings \
  --endpoint-url http://localhost:50503 \
  --function-name pcqrses-read-model-updater \
  --query 'EventSourceMappings[0].UUID' --output text)
aws lambda update-event-source-mapping \
  --endpoint-url http://localhost:50503 \
  --uuid "$MAPPING_UUID" --no-enabled

# 3. JournalHead アイテムと checkpoint を削除する
aws dynamodb delete-item --endpoint-url http://localhost:50503 \
  --table-name JournalHead \
  --key '{"persistence-id":{"S":"UserAccount-<作成したID>"}}'
docker compose -f docker-compose-common.yml -f docker-compose-local.yml \
  exec -T postgres psql -U postgres -d p-cqrs-es_development \
  -c "delete from read_model_checkpoints where persistence_id = 'UserAccount-<作成したID>';"

# 4. 移行と checkpoint 初期化
./scripts/migrate-journal-head.sh
./scripts/migrate-journal-head.sh --execute
./scripts/init-read-model-checkpoints.sh
./scripts/init-read-model-checkpoints.sh --execute

# 5. preflight と再起動
./scripts/migrate-journal-head.sh --preflight
docker compose -f docker-compose-common.yml -f docker-compose-local.yml up -d --no-deps command-api-1
aws lambda update-event-source-mapping \
  --endpoint-url http://localhost:50503 \
  --uuid "$MAPPING_UUID" --enabled
```

再起動後に新しいユーザーを作成し、Read Model に反映されることを確認します。

ローカル開発でデータを作り直す場合は、ボリュームを削除してから起動します。

```bash
docker compose -f docker-compose-common.yml -f docker-compose-local.yml down -v
./scripts/run-single.sh up
```

### PPD 2.0.0 と Effector 0.9.0 の検証

標準ビルドは Maven Central の公開版 PPD 2.0.0 と `pekko-persistence-effector` 0.9.0 を使用します。Effector 0.9.0 は Scala 3.7.4 でビルドされているため、このリポジトリも Scala 3.7.4 を使います。
Java 21、sbt、protoc、Docker、AWS CLI、Python 3 が必要です。

```bash
sbt -batch compile test lint
python3 scripts/test-ppd-smoke.py
```

スモークは専用の DynamoDB Local を `-sharedDb -inMemory` で起動します。
実 command-api でユーザーを作成し、Journal 行と JournalHead の属性を検証します。
書き込みプロセスを停止してから専用テーブルの Head を削除し、移行の dry-run が
書き込まないこと、execute が Head を復元すること、再実行で変化しないことを確認します。
実行ログは `target/ppd-smoke/` に保存します。専用コンテナだけを終了時に削除します。

続けて同じ DynamoDB Local に専用テーブルを作り、`PersistenceFailureDynamoDBSpec` を流します。
実 `UserAccountAggregate` に、ドメインの検証を通らない 420,000 文字の名前を試験側から入れ、
JournalHead 項目の上限超えを起こします。次を確認します。

- 上限超えで Effector が `PersistEventFailedException`（原因 `JournalHeadItemTooLargeException`）を投げ、集約が停止する。待機中に届いたコマンドには応答しない
- 失敗の前後で Journal と JournalHead の項目が変わらない
- 作り直した集約は失敗した番号から保存を続ける（番号は `1` または `1, 2`。欠番なし）
- 保存する persistence id は `UserAccount-<ULID>`、PPD の `pkey` は `UserAccount-<shard>`、`skey` は `<ULID>-<sequence-nr>`

この spec は `PPD_EFFECTOR_IT=true` のときだけ動き、通常の `sbt test` ではキャンセルされます。

既存単体テストは inmem journal を使うため、PPD 互換性の確認にはこのスモークも必要です。
DynamoDB Local の項目検証は RMU のストリーム消費を検証しません。
CI では Local スモークに加えて、LocalStack / PostgreSQL の E2E も実行します。
手元で RMU を確認する場合は既存の LocalStack / PostgreSQL 環境を起動し、Lambda をデプロイしたうえで
`./scripts/test-e2e.sh` により Command API から Query API への反映を確認します。

1.2.0 では Journal 行 400 KB、Head 項目 400 KB、1 回 99 イベント、
トランザクション 4 MB の上限超えは `asyncWriteMessages` 全体の失敗になります。
`onPersistFailure` の後にアクターが停止し、欠番は残りません。
Effector 0.8.16 では、保存を担う子アクターの停止に合わせて集約（親）も例外で停止します。
0.8.15 以前では親が応答を待ち続けます。
`onPersistRejected` による継続を前提にしないでください。

Effector 0.8.16 の persistence id は型付きの `PersistenceId` で、既定の区切り文字は `|` です。
このサンプルは `PersistenceId.of("UserAccount", ulid, "-")` で区切り文字 `-` を明示し、
保存する id を従来どおり `UserAccount-<ULID>` に保ちます。`|` のままだと id が `UserAccount|<ULID>` に変わり、
既存のジャーナルと RMU の接頭辞 `UserAccount-` に合いません。entity id が区切り文字を含むと、
Effector は保存の前に `IllegalArgumentException` で拒否します。
PPD は id を `-` で分け、1番目の要素とシャード番号から `pkey` を、2番目の要素とシーケンス番号から `skey` を作ります。
`-` を2つ以上含む id では3番目以降が捨てられ、別の集約と `pkey`/`skey` が重なることがあります。
重なると、後から書く側は `DuplicateJournalEventsException` で保存できません。ULID の id では起きません。
`JournalHead.events` は配列で、`persistAll` 1 回分も Head の 400 KB 以内に収めます。
このサンプルは 1 コマンド 1 イベントを保存し、上限超えの継続処理は実装していません。
件数（99件）とトランザクション 4 MB の上限は、1コマンド1イベントのこの集約からは起こせないため対象外です。

## 技術スタック

### コア技術
- **言語**: Scala 3.7.4
- **ビルドツール**: SBT 1.11.6
- **アクターフレームワーク**: Apache Pekko 2.0.0 (型付きアクター、永続化、クラスター)

### データストア
- **イベントストア**: DynamoDB (`pekko-persistence-dynamodb` 2.0.0 + LocalStack)
- **Read Model**: PostgreSQL 16 + Slick 3.6.1

### API & シリアライゼーション
- **API**: GraphQL (Sangria 4.2.4)
- **シリアライゼーション**: Protocol Buffers (ScalaPB + pekko-protobuf-v3)

### イベント処理
- **イベント処理基盤**: AWS Lambda (LocalStack)
- **非同期処理**: DynamoDB Streams (`JournalHead` テーブル)
- **順序保証**: 集約 (`persistenceId`) 単位。`ParallelizationFactor=1` と checkpoint で重複・順序を制御

### 開発環境
- **ローカルAWS環境**: LocalStack 4.7
- **コンテナ**: Docker & Docker Compose
- **Java**: OpenJDK 17以降

## セットアップ

### 前提条件

- **Docker & Docker Compose**: LocalStack、PostgreSQL、DynamoDBの実行に必要
- **Java**: OpenJDK 17以降（推奨: OpenJDK 21）
- **SBT**: 1.11.6（`project/build.properties`）
- **awslocal CLI**: LocalStackとの対話に使用（オプション）

```bash
# awslocal のインストール（オプション）
pip install awscli-local
```

### クイックスタート

#### 1. リポジトリのクローン

```bash
git clone https://github.com/j5ik2o/pekko-cqrs-es-example.git
cd pekko-cqrs-es-example
```

#### 2. 依存関係のインストールとビルド

```bash
# SBTでプロジェクトをビルド
sbt compile

# Dockerイメージをビルド（Command API、Query API、Read Model Updater）
sbt dockerBuildAll
```

#### 3. インフラストラクチャの起動

```bash
# LocalStack、PostgreSQL、DynamoDBを起動し、初期設定を実行
./scripts/run-single.sh up

# 内部で以下が実行されます：
# - docker-compose でインフラ起動
# - DynamoDBテーブル作成
# - PostgreSQLマイグレーション実行
# - Lambda関数のデプロイ
# - Command API、Query APIの起動
```

起動完了後、以下のサービスが利用可能になります：

- **Command API (GraphQL)**: http://localhost:50501/api/graphql
- **Command API Playground**: http://localhost:50501/api/playground
- **Query API (GraphQL)**: http://localhost:50502/api/graphql
- **Query API Playground**: http://localhost:50502/api/playground
- **LocalStack**: http://localhost:4566
- **PostgreSQL**: localhost:5432

#### 4. E2Eテストの実行

```bash
# 完全なCQRS/ESフローをテスト
./scripts/test-e2e.sh

# 出力例:
# === Health Check ===
# ✓ Command API is healthy
# ✓ Query API is healthy
# === Step 1: Create UserAccount via GraphQL Mutation ===
# ✓ UserAccount created successfully!
# === Step 2: Wait for Event Processing ===
# ✓ Event processing time elapsed
# === Step 3: Query UserAccount via GraphQL ===
# ✓ UserAccount found via GraphQL!
# ✓ End-to-End test completed successfully!
```

### 環境の停止とクリーンアップ

```bash
# アプリケーションとインフラを停止
./scripts/run-single.sh down

# 全てのデータを削除（ボリューム含む）
./scripts/run-single.sh down --volumes
```

## 使い方

### 第12章の招待フロー

JDK 21、sbt、protoc、Docker、AWS CLI、jq、ripgrep がある環境で、`bash scripts/test-invitation-e2e.sh` を実行します。専用の DynamoDB Local を起動し、会話の作成、招待、通知、別プロセスでの復旧を確認します。

個別に操作する場合は、DynamoDB Local のループバック接続先と `InvitationDemo` で始まる専用テーブルを指定します。 `InvitationDemoMain` は `create`、`start`、`resume` を受け付けます。引数と実行例は[実装検証](docs/design/pcee-book-455-implementation.md#招待を動かす)を参照してください。

### GraphQL Playground を使用した対話的操作

ブラウザでGraphQL Playgroundを開きます：

- **コマンドAPI**: http://localhost:50501/api/playground
- **クエリAPI**: http://localhost:50502/api/playground

#### 1. ユーザーアカウントの作成（Command API）

Playgroundで以下のMutationを実行：

```graphql
mutation CreateUserAccount($input: CreateUserAccountInput!) {
  createUserAccount(input: $input) {
    id
  }
}
```

Variables:
```json
{
  "input": {
    "firstName": "太郎",
    "lastName": "山田",
    "emailAddress": "yamada@example.com"
  }
}
```

レスポンス例：
```json
{
  "data": {
    "createUserAccount": {
      "id": "01KAAM3Q5PVKKWW1ZSEH6A68FT"
    }
  }
}
```

#### 2. ユーザーアカウントの取得（Query API）

数秒待ってから、Query API Playgroundで実行：

```graphql
# 全ユーザーの取得
{
  getUserAccounts {
    id
    firstName
    lastName
    fullName
    createdAt
    updatedAt
  }
}

# 特定ユーザーの取得
query GetUserAccount($id: String!) {
  getUserAccount(userAccountId: $id) {
    id
    firstName
    lastName
    fullName
    createdAt
    updatedAt
  }
}

# ユーザー検索
query SearchUsers($term: String!) {
  searchUserAccounts(searchTerm: $term) {
    id
    firstName
    lastName
    fullName
  }
}
```

#### 公開されている操作

Command GraphQL の Mutation は `createUserAccount` のみです。
名前の変更と削除は集約内部のコマンドとして存在しますが、GraphQL には公開していません。
`RenameUserAccountInput` / `renameUserAccount` と
`DeleteUserAccountInput` / `deleteUserAccount` は利用できません。
作成は上記の Mutation、取得・検索は Query API を使用してください。

### curlを使用したコマンドライン操作

#### ユーザーアカウントの作成

```bash
curl -X POST http://localhost:50501/api/graphql \
  -H "Content-Type: application/json" \
  -d '{
    "query": "mutation CreateUserAccount($input: CreateUserAccountInput!) { createUserAccount(input: $input) { id } }",
    "variables": {
      "input": {
        "firstName": "太郎",
        "lastName": "山田",
        "emailAddress": "yamada@example.com"
      }
    }
  }'
```

#### 全ユーザーの取得

```bash
curl -X POST http://localhost:50502/api/graphql \
  -H "Content-Type: application/json" \
  -d '{
    "query": "{ getUserAccounts { id firstName lastName fullName createdAt updatedAt } }"
  }'
```

#### 特定ユーザーの取得

```bash
curl -X POST http://localhost:50502/api/graphql \
  -H "Content-Type: application/json" \
  -d '{
    "query": "query GetUserAccount($id: String!) { getUserAccount(userAccountId: $id) { id firstName lastName fullName } }",
    "variables": {
      "id": "01KAAM3Q5PVKKWW1ZSEH6A68FT"
    }
  }'
```

## プロジェクト構造

```
pekko-cqrs-es-example/
├── apps/
│   ├── command-api/              # コマンド側HTTP/GraphQLサーバー
│   │   └── src/main/
│   │       ├── resources/
│   │       │   └── application.conf    # Command API設定
│   │       └── scala/
│   │           └── CommandApiMain.scala
│   ├── query-api/                # クエリ側GraphQLサーバー
│   │   └── src/main/
│   │       ├── resources/
│   │       │   └── application.conf    # Query API設定
│   │       └── scala/
│   │           └── QueryApiMain.scala
│   └── read-model-updater/       # Lambda関数（JournalHeadストリーム→Read Model更新）
│       └── src/main/
│           ├── resources/
│           │   └── application.conf    # Lambda設定
│           └── scala/
│               └── LambdaHandler.scala
├── modules/
│   ├── command/                  # コマンド側モジュール
│   │   ├── domain/               # ドメインエンティティ、値オブジェクト、イベント
│   │   │   └── src/main/scala/
│   │   │       └── users/
│   │   │           ├── UserAccount.scala          # 集約ルート
│   │   │           ├── UserAccountEvent.scala     # ドメインイベント
│   │   │           └── UserAccountId.scala        # 値オブジェクト
│   │   ├── use-case/             # アプリケーションサービス
│   │   └── interface-adapter/    # Pekkoアクター、永続化、GraphQLエンドポイント
│   │       └── src/main/
│   │           ├── protobuf/     # Protocol Buffer定義
│   │           └── scala/
│   │               └── aggregate/
│   │                   └── UserAccountAggregateActor.scala
│   ├── query/                    # クエリ側モジュール
│   │   ├── interface-adapter/    # GraphQL API、Slick DAO
│   │   │   └── src/main/scala/
│   │   │       ├── dao/          # Slick DAOs（自動生成）
│   │   │       └── graphql/      # GraphQL Schema & Resolvers
│   │   └── flyway-migration/     # データベースマイグレーション
│   │       └── src/main/resources/db/migration/
│   └── infrastructure/           # 共有インフラコード
│       └── src/main/scala/
│           └── serialization/    # カスタムシリアライザ
├── scripts/
│   ├── run-single.sh             # シングルノードモード起動スクリプト
│   ├── migrate-journal-head.sh   # 既存環境の JournalHead マイグレーション
│   ├── init-read-model-checkpoints.sh # 移行後の checkpoint 初期化
│   ├── test-e2e.sh               # E2Eテストスクリプト
│   └── test-graphql.sh           # GraphQLテストスクリプト
├── tools/
│   └── dynamodb-setup/           # DynamoDBテーブル定義とセットアップ
│       ├── Makefile
│       └── tables.tf
├── docker-compose-common.yml     # 共通インフラ定義
├── docker-compose-single.yml     # シングルノードモード定義
├── build.sbt                     # SBTビルド定義
└── CLAUDE.md                     # Claude Code向けプロジェクトガイド
```

## 開発ワークフロー

### 1. 新機能の追加

#### ドメインイベントの追加

1. `modules/command/domain/src/main/scala/users/UserAccountEvent.scala` にイベントを追加
2. `modules/command/interface-adapter-contract/src/main/protobuf/` にProtobuf定義を追加
3. `sbt compile` でProtobufコードを生成
4. シリアライザを更新（必要に応じて）

#### GraphQL APIの追加

**コマンド側（Mutation）:**
1. `modules/command/interface-adapter/src/main/scala/graphql/` にスキーマとリゾルバを追加

**クエリ側（Query）:**
1. `modules/query/flyway-migration/src/main/resources/db/migration/` にマイグレーションを追加
2. `sbt migrateQuery` でマイグレーション実行
3. `sbt "queryInterfaceAdapter/generateAllWithDb"` でDAOを再生成
4. `modules/query/interface-adapter/src/main/scala/graphql/` にスキーマとリゾルバを追加

### 2. コード品質チェック

```bash
# コードフォーマット
sbt fmt

# フォーマットとリントのチェック
sbt lint

# コンパイル
sbt compile

# テスト実行
sbt test

# カバレッジ付きテスト
sbt testCoverage
```

### 3. データベース操作

```bash
# マイグレーション実行
sbt migrateQuery

# マイグレーション情報表示
sbt infoQuery

# マイグレーション検証
sbt validateQuery

# クリーン後マイグレーション
sbt cleanMigrateQuery

# DAO生成（テーブル定義から自動生成）
sbt "queryInterfaceAdapter/generateAllWithDb"
```

### 4. 特定モジュールのテスト

```bash
# コマンドドメインのテスト
sbt "commandDomain/test"

# クエリインターフェースアダプターのテスト
sbt "queryInterfaceAdapter/test"

# 特定のテストクラスのみ実行
sbt "testOnly io.github.j5ik2o.pcqrses.domain.users.UserAccountSpec"
```

## テスト

### 単体テスト

```bash
# 全テスト実行
sbt test

# カバレッジレポート生成
sbt testCoverage
```

### E2Eテスト

```bash
# 完全なCQRS/ESフローをテスト
./scripts/test-e2e.sh
```

E2Eテストスクリプトは以下を自動実行します：

1. **ヘルスチェック**: Command APIとQuery APIの稼働確認
2. **ユーザー作成**: GraphQL Mutationでユーザーアカウント作成
3. **イベント処理待機**: Lambda関数が JournalHead ストリームのイベントを処理するまで待機
4. **データ取得**: GraphQL Queryでデータ取得を試行（リトライ機能付き）
5. **整合性検証**: 作成したデータが正しく取得できることを確認

環境変数でテストの動作をカスタマイズできます：

```bash
# リトライ回数とタイムアウトのカスタマイズ
E2E_MAX_RETRIES=15 \
E2E_RETRY_DELAY=5 \
E2E_WAIT_AFTER_CREATE=10 \
./scripts/test-e2e.sh

# 別ホストでテスト
COMMAND_API_HOST=192.168.1.100 \
QUERY_API_HOST=192.168.1.100 \
./scripts/test-e2e.sh
```

### GraphQLテスト

```bash
# GraphQL APIの基本動作テスト
./scripts/test-graphql.sh
```

## トラブルシューティング

### LocalStackが起動しない

```bash
# LocalStackのログを確認
docker logs localstack

# LocalStackを再起動
docker-compose -f docker-compose-common.yml restart localstack

# ヘルスチェック
curl http://localhost:4566/_localstack/health
```

### Lambda関数がイベントを処理しない

```bash
# Lambda関数のログを確認（CloudWatch Logs）
awslocal logs tail /aws/lambda/read-model-updater --follow

# JournalHead の DynamoDB Streams の設定を確認
awslocal dynamodbstreams list-streams
awslocal dynamodb describe-table --table-name JournalHead

# Lambda関数のイベントソースマッピングを確認
awslocal lambda list-event-source-mappings
```

### PostgreSQLに接続できない

```bash
# PostgreSQLコンテナのログを確認
docker logs postgres

# 接続テスト
psql -h localhost -p 5432 -U postgres -d postgres

# マイグレーション状態を確認
sbt infoQuery
```

### DynamoDBにデータが保存されない

```bash
# テーブルの存在確認
awslocal dynamodb list-tables

# JournalHead の内容確認（events と sequence-nr が入っていること）
awslocal dynamodb scan --table-name JournalHead

# Journal と JournalHead のテーブル定義の確認
awslocal dynamodb describe-table --table-name Journal
awslocal dynamodb describe-table --table-name JournalHead

# Read Model の checkpoint 確認
psql -h localhost -p 50504 -U postgres -d p-cqrs-es_development \
  -c 'select * from read_model_checkpoints order by updated_at desc;'
```

### ビルドエラーが発生する

```bash
# クリーンビルド
sbt clean compile

# 依存関係の更新
sbt update

# Protobufコードの再生成
sbt clean compile

# Dockerイメージの再ビルド
sbt clean dockerBuildAll
```

### E2Eテストが失敗する

```bash
# 詳細ログでテストを実行
bash -x ./scripts/test-e2e.sh

# 待機時間を延長してテスト
E2E_WAIT_AFTER_CREATE=15 E2E_MAX_RETRIES=20 ./scripts/test-e2e.sh

# 各サービスの状態を確認
curl http://localhost:50501/api/graphql  # Command API
curl http://localhost:50502/api/graphql  # Query API
docker ps                                # 全コンテナの状態
```

### "ポートが既に使用されています" エラー

```bash
# ポートを使用しているプロセスを確認
lsof -i :50501  # Command API
lsof -i :50502  # Query API
lsof -i :4566   # LocalStack
lsof -i :5432   # PostgreSQL

# プロセスを終了
kill -9 <PID>

# または全て停止してクリーンスタート
./scripts/run-single.sh down
./scripts/run-single.sh up
```

## アーキテクチャの詳細

### イベントソーシング

このプロジェクトでは、全ての状態変更をイベントとして記録します：

1. **コマンド受信**: `CreateUserAccount`
2. **ドメインロジック実行**: `UserAccount` 集約でビジネスルールを検証
3. **イベント生成**: `UserAccountEvent.Created_V1`
4. **イベント永続化**: DynamoDBに保存（Pekko Persistenceが`PersistentRepr`でラップ）
5. **状態復元**: 過去のイベントを再生して現在の状態を復元可能

### CQRS（コマンドクエリ責任分離）

**コマンド側（書き込み）:**
- Pekko型付きアクターで集約を実装
- イベントソーシングで状態を管理
- DynamoDBをイベントストアとして使用
- GraphQL Mutationでコマンドを受け付け

**クエリ側（読み取り）:**
- PostgreSQLに非正規化されたRead Modelを構築
- Slick DAOで高速なクエリを実現
- GraphQL Queryでデータを提供
- Lambda関数でイベントからRead Modelを非同期更新

### Read Model更新の仕組み

1. **イベント検知**: DynamoDB StreamsがJournalテーブルの変更を検知
2. **Lambda起動**: read-model-updaterが起動
3. **デシリアライズ**:
   - `PersistentRepr`をデシリアライズ（Pekkoの内部構造）
   - ペイロードから実際のイベント（`UserAccountEvent`）を取り出し
4. **Read Model更新**: PostgreSQLのuser_accountsテーブルを更新
5. **クエリ可能**: 更新されたデータをQuery APIで取得可能

### Protocol Buffers シリアライゼーション

イベントとスナップショットはProtocol Buffersでシリアライズされます：

- **定義**: `modules/command/interface-adapter-contract/src/main/protobuf/`
- **生成**: `sbt compile` でScalaコードを自動生成
- **使用**: Pekko Persistenceのカスタムシリアライザで使用
- **バージョニング**: イベントスキーマの進化に対応（例: `Created_V1`）

## パフォーマンスとスケーラビリティ

### 水平スケーリング

- **Pekko Cluster**: 複数ノードでアクターを分散（`run-cluster.sh`で実行）
- **Cluster Sharding**: エンティティIDでアクターを自動分散
- **イベント処理**: Lambda関数は自動的にスケール

### 最適化ポイント

- **Read Model**: クエリ用に最適化されたスキーマ設計
- **イベントスナップショット**: 大量イベントからの状態復元を高速化
- **接続プール**: Slick/HikariCPで効率的なDB接続管理
- **非同期処理**: イベント処理は完全に非同期

## セキュリティ考慮事項

このサンプルプロジェクトには以下のセキュリティ機能は**含まれていません**：

- 認証・認可
- API レート制限
- 入力バリデーション（最小限のみ）
- 暗号化（転送時・保管時）

本番環境では、これらのセキュリティ対策を必ず実装してください。

## ライセンス

LICENSEファイルを参照してください。

## 参考資料

- [Apache Pekko](https://pekko.apache.org/)
- [CQRS Journey](https://docs.microsoft.com/en-us/previous-versions/msp-n-p/jj554200(v=pandp.10))
- [Event Sourcing](https://martinfowler.com/eaaDev/EventSourcing.html)
- [LocalStack](https://localstack.cloud/)
- [GraphQL](https://graphql.org/)
- [Protocol Buffers](https://protobuf.dev/)

## 貢献

プルリクエストを歓迎します。大きな変更の場合は、まずIssueを開いて変更内容を議論してください。

## サポート

問題が発生した場合は、GitHubのIssueを作成してください。
