#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

logs=target/invitation-verification
mkdir -p "$logs"
export PROTOC_PATH="${PROTOC_PATH:-$(command -v protoc)}"
fixture_prefix=local
export AWS_ACCESS_KEY_ID="${fixture_prefix}demo"
export AWS_SECRET_ACCESS_KEY="${fixture_prefix}only"
export J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ACCESS_KEY_ID="$AWS_ACCESS_KEY_ID"
export J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_SECRET_ACCESS_KEY="$AWS_SECRET_ACCESS_KEY"
export J5IK2O_DYNAMO_DB_SNAPSHOT_DYNAMO_DB_CLIENT_ACCESS_KEY_ID="$AWS_ACCESS_KEY_ID"
export J5IK2O_DYNAMO_DB_SNAPSHOT_DYNAMO_DB_CLIENT_SECRET_ACCESS_KEY="$AWS_SECRET_ACCESS_KEY"
export AWS_REGION=ap-northeast-1 AWS_DEFAULT_REGION=ap-northeast-1 AWS_PAGER='' AWS_EC2_METADATA_DISABLED=true
export PEKKO_CLUSTER_ENABLED=false PEKKO_ACTOR_PROVIDER=local INVITATION_PPD_IT=true
export J5IK2O_DYNAMO_DB_JOURNAL_TABLE_NAME=InvitationDemoJournal
export J5IK2O_DYNAMO_DB_JOURNAL_HEAD_TABLE_NAME=InvitationDemoHead
export J5IK2O_DYNAMO_DB_SNAPSHOT_TABLE_NAME=InvitationDemoSnapshot

container=$(docker run --rm -d -p 127.0.0.1::8000 amazon/dynamodb-local:2.6.1 \
    -jar DynamoDBLocal.jar -inMemory -sharedDb)
trap 'docker stop "$container" >/dev/null' EXIT
binding=$(docker port "$container" 8000/tcp)
endpoint="http://$binding"
export J5IK2O_DYNAMO_DB_JOURNAL_DYNAMO_DB_CLIENT_ENDPOINT="$endpoint"
export J5IK2O_DYNAMO_DB_SNAPSHOT_DYNAMO_DB_CLIENT_ENDPOINT="$endpoint"

ddb() {
  aws dynamodb --endpoint-url "$endpoint" --cli-connect-timeout 3 --cli-read-timeout 5 "$@"
}

for ((attempt = 0; attempt < 30; attempt++)); do
  if ddb list-tables >/dev/null 2>&1; then break; fi
  sleep 1
done
ddb list-tables >/dev/null

create_table() {
  local definition="$1" name="$2"
  ddb create-table --cli-input-json "$(jq --arg name "$name" '.TableName=$name' "tools/dynamodb-setup/$definition.json")" >/dev/null
}

create_table journal-table "$J5IK2O_DYNAMO_DB_JOURNAL_TABLE_NAME"
create_table journal-head-table "$J5IK2O_DYNAMO_DB_JOURNAL_HEAD_TABLE_NAME"
create_table snapshot-table "$J5IK2O_DYNAMO_DB_SNAPSHOT_TABLE_NAME"

sbt -batch 'commandApi/testOnly *InvitationPublishedDynamoDBSpec' 'commandApi/Universal/stage' \
  2>&1 | tee "$logs/published-dynamodb.log"
rg 'Tests: succeeded 4, failed 0, canceled 0' "$logs/published-dynamodb.log"

lib=apps/command-api/target/universal/stage/lib
for artifact in "$lib"/*pekko-actor_3-2.0.0.jar "$lib"/*pekko-persistence-effector_3-0.9.0.jar \
    "$lib"/*pekko-persistence-dynamodb-{journal,snapshot}-v2_3-2.0.0.jar; do
  shasum -a 256 "$artifact"
done | tee "$logs/artifacts.log"

demo() {
  java -cp "$lib/*" io.github.j5ik2o.pcqrses.commandApi.InvitationDemoMain "$@"
}

printf -v conversation '%026d' 401
printf -v owner '%026d' 402
printf -v member '%026d' 403
printf -v invitation_prefix '%024d' 404
invitation="${invitation_prefix}AB"
{
  demo create "$conversation" "$owner"
  demo start "$invitation" "$conversation" "$member"
  demo resume "${invitation_prefix}aB"
  demo start "$invitation" "$conversation" "$member"
} 2>&1 | tee "$logs/demo.log"

test "$(rg -c "^invitation-notification $invitation:send-notification" "$logs/demo.log")" = 1
test "$(rg -c "^invitation-status $invitation Completed" "$logs/demo.log")" = 3
if demo resume "${invitation_prefix}AO" > "$logs/invalid-ulid.log" 2>&1; then
  echo '曖昧な文字 O を含む ULID を拒否できませんでした。' >&2
  exit 1
fi
rg -q 'Expected a canonical ULID' "$logs/invalid-ulid.log"
echo '招待の起動、別プロセスでの復旧、重複開始を確認しました。'
