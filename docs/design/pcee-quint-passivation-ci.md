# 設計：pcee CI への Quint パッシベーション仕様（`specs/passivation/`）組込

- 基点：`origin/main` `6f10ebd6`
- 目的：`specs/passivation/` の Quint 仕様を `.github/workflows/ci.yml` で毎回検査し、既存の集約チェック **`CI required`** 配下に収める（新規必須チェック名をブランチ保護へ追加しない）。
- 参考実装：`j5ik2o/pekko-persistence-dynamodb`（PPD）の `tools/quint-check-specs.sh` および `.github/workflows/ci.yml`（`quint` ジョブ）。
- 本設計の対象読者：独立レビュー担当および次段の CI 実装担当（OpenCode `ollama/deepseek-v4.1-flash:1017-cloud`）。

---

## 1. 主な設計決定

| 項目 | 決定 | 根拠 |
| :-- | :-- | :-- |
| Quint の版固定 | `package.json` の `devDependencies` に `"@informalsystems/quint": "0.32.0"` を追加し、`package-lock.json` を更新（既存の `"aislop": "0.22.2"` は変更しない） | `npx` による非決定的な取得を防ぎ、`npm ci` で lockfile の integrity 検証を通す |
| Rust 評価器の固定 | `v0.6.0` の `quint_evaluator-x86_64-unknown-linux-gnu.tar.gz` と展開後バイナリの sha256 を `ci.yml` に固定し、`actions/cache@v4` + `gh release download`（最大 3 回リトライ）で取得 | Quint 初回起動時の無認証 GitHub API 呼び出し（レート制限・1 ページ目落ち）を防ぐ |
| 検査スクリプト | `tools/quint-check-specs.sh` を新設し、CI とローカルの両方から同一手順を実行 | 再現性と保守性の統一。単体テスト `tools/tests/test_quint_check_specs.py` を併設 |
| 複数モジュール `*_test.qnt` 対応 | `check_test` は `quint parse` の IR から、import で混入する非テストモジュール（`run` 0 件）を除外し、ファイル内のテスト対象モジュール（`.name == $base` または末尾 `Test` または `run` 定義を持つモジュール）だけを抽出して全 `run`（`*Test` 末尾必須）を実行し `N passing` 一致を検証 | `specs/passivation/passivation_test.qnt` は 5 モジュール（`passivationBTest` 等）を 1 ファイルに持ち、かつ `quint parse` IR に import 元モジュール（`passivationTypes`, `passivation` 等、`run` 0 件）も含まれるため |
| 週次シード探索モード | 初期導入では実装対象外（通常モード・固定シード `0x7` のみ実装） | `pcee` には `quint-scheduled.yml` がなく、初期導入の差分と複雑さを最小化するため |
| `ci.yml` への組込 | `quint` ジョブ（`timeout-minutes: 15`）を追加し、既存 `required`（`name: CI required`）の `needs` を `[aislop, build, quint]` に更新 | `pcee` の既存 CI は全 PR / push で全ジョブを走らせる単純構成。`CI required` の名前を変えずブランチ保護を壊さない |
| 変更してはいけない範囲 | `src/main/**`、`modules/**`、`apps/**`、`aislop` ジョブ、`build` ジョブの既存ステップ | 本タスクは Quint CI 組込のみにスコープを限定 |

---

## 2. 変更対象ファイル一覧（次段 CI 実装で編集するもの）

| ファイル | 変更種別 | 内容 |
| :-- | :-- | :-- |
| `package.json` | 変更 | `devDependencies` に `"@informalsystems/quint": "0.32.0"` を追加 |
| `package-lock.json` | 変更 | `npm install` で `@informalsystems/quint@0.32.0` をロック（`aislop` は変更しない） |
| `tools/quint-check-specs.sh` | 新規 | Quint 仕様一括検査スクリプト（`chmod +x`） |
| `tools/tests/test_quint_check_specs.py` | 新規 | `tools/quint-check-specs.sh` の単体テスト（偽 `quint` を使用、Python 標準ライブラリ `unittest` のみ） |
| `.github/workflows/ci.yml` | 変更 | `quint` ジョブ追加、`required`（`CI required`）の `needs` と判定ステップへ `quint` を組み込み |

---

## 3. `tools/quint-check-specs.sh` の仕様

PPD の `tools/quint-check-specs.sh`（通常モード）をベースに、以下の契約を満たすこと。

### 3.1 実行前提・環境変数
- `set -uo pipefail` および `shopt -s nullglob`。
- 環境変数による差し替え（単体テスト用）：
  - `QUINT`（既定: `./node_modules/.bin/quint`）
  - `QUINT_SPECS_DIR`（既定: `specs`）
  - `QUINT_LOCKFILE`（既定: `package-lock.json`）
- 依存ツールチェック：
  - `bash` 4.4 以上（`BASH_VERSINFO` で確認）
  - `jq`、`node` が `PATH` に存在すること
- バージョン一致チェック（`check_version`）：
  - `jq -r '.packages["node_modules/@informalsystems/quint"].version // empty' "$lockfile"` と `"$quint" --version | tail -n 1` が一致すること。不一致または欠落なら `::error file=...::` を出して非 0 終了。

### 3.2 ファイル配置チェック
- `find "$specs" -name '*.qnt' -type f -print0` で全 `.qnt` を走査し、`^$specs/[^/.][^/]*/[^/.][^/]*\.qnt$` に一致しないファイル（直下・3 階層以上・ドット始まり）が 1 つでもあれば失敗とする。
- `$specs/*/` のうち `.qnt` を 1 つ以上含むディレクトリが 0 件なら失敗とする。

### 3.3 ディレクトリ単位の検査（`check_dir`）
各 `specs/<dir>` に対し、途中で失敗しても残りの検査を最後まで実行し、最後に失敗一覧を `::error::` で報告して非 0 終了する。

1. **型検査 (`quint typecheck`)**:
   - `$dir/*.qnt` すべてに `"$quint" typecheck "$spec" </dev/null` を実行。
2. **テスト検査 (`check_test`)**:
   - `$dir/*_test.qnt` が 0 件なら失敗。
   - 各 `*_test.qnt` に対し `"$quint" parse --out="$ir" "$spec" </dev/null >/dev/null` を実行。
   - `quint parse` の IR には `import ... from "./passivation"` 等で読み込んだ非テストモジュール（`passivationTypes`, `passivation`, `passivationMain`, `passivationB` 等、`run` 0 件）も `.modules[]` に混入する。これらで「`run` 0 件なら失敗」が誤発火しないよう、テスト対象モジュールを次の `jq` 条件で絞る（`$base` は `basename "$spec" .qnt`）：
     ```jq
     .modules[]
       | select((.name == $base) or (.name | endswith("Test")) or any(.declarations[]; .qualifier == "run"))
       | .name
     ```
   - 抽出されたテスト対象モジュールが 0 件なら失敗。
   - 抽出された各モジュール `$mod` について：
     - `.modules[] | select(.name == $m) | .declarations[] | select(.qualifier == "run") | .name` で全 `run` 名を取得。
     - `run` が 0 件なら失敗（空の `*_test` / `*Test` モジュールを検出）。
     - `*Test` で終わらない `run` 名が 1 つでもあれば失敗（`quint test` が黙ってスキップするのを防ぐ）。
     - `"$quint" test "$spec" --main "$mod" --seed 0x7 --max-samples 10000 </dev/null 2>&1` を実行し、終了コード 0 かつ出力の `N passing` の `N` がモジュール内の `run` 数と一致することを検証。
3. **シミュレーション・ミュータント検査 (`check_runs` / `check_run`)**:
   - `$dir/ci-runs.txt` が無ければ失敗。
   - `eval` 禁止。`set -f` で空行と `#` 行をスキップし、`read -r -a words` で分割。
   - 1 語目は `pass` または `violation` のみ許可。2 語目は `^[A-Za-z0-9_.-]+\.qnt$` かつ `$dir/<file>` が実在すること。
   - 引数検証（`--flag v` と `--flag=v` の両方を受け付ける）：
     - `--seed`、`--max-samples`（2 以上の整数）、`--max-steps`（1 以上の整数）が必須。
     - `--invariant` または `--invariants` が必須、かつ値に `true` を含まないこと。
     - `--verbosity` は記述禁止（スクリプトが常に `--verbosity=2` を付与する）。
   - 実行：`"$quint" run "$spec" "${args[@]}" --verbosity=2 >"$out" 2>&1 </dev/null`。ログには要約行（`[ok]` / `[violation]` / `Trace length statistics:` / `was witnessed in` / `Use --seed=` / `error:`）のみ出力し、失敗時のみ `tail -n 40 "$out"` を出力。
   - 結果判定：
     - `pass`: 終了コード 0、`[ok] No violation found` を含む、`Trace length statistics: max=N` の `N > 1`（1 手以上進んだこと）。
     - `violation`: 終了コード非 0、`[violation]` と `Invariant violated` の両方を含む、かつ `^\[State 1\]$` を含む（初期状態だけでなく 1 手以上進んだ反例であること）。
   - `--witnesses` に指定された全 witness について、出力に `<w> was witnessed in <count>` があり `<count> >= 1` であること（固定文字列一致、`awk index()` 使用）。
   - `$dir/*.qnt` のうち `*_test.qnt` 以外のすべてのファイルが `ci-runs.txt` に 1 回以上登場すること（未登録 `.qnt` があれば失敗）。

---

## 4. `.github/workflows/ci.yml` への組込設計

### 4.1 新規ジョブ `quint`
既存の `aislop`・`build` と並列で実行する。

- `runs-on: ubuntu-latest`
- `timeout-minutes: 15`
- ステップ構成：
  1. `actions/checkout@v4`（`persist-credentials: false`、`fetch-depth: ${{ github.event.action == 'edited' && '0' || '1' }}`）
  2. `*merge_edited_pr`（既存アンカーをそのまま再利用）
  3. `actions/setup-node@v4`（`node-version: "20"`, `cache: npm` — 既存 `aislop` ジョブと Node 版を揃えキャッシュを共有）
  4. `npm ci --no-audit --no-fund --fetch-retries=3 --fetch-retry-mintimeout=10000 --fetch-retry-maxtimeout=60000`
  5. **Rust evaluator version**:
     - `RUNNER_OS == Linux && RUNNER_ARCH == X64` を検証
     - `node -p "require('@informalsystems/quint/dist/src/rust/binaryManager.js').QUINT_EVALUATOR_VERSION"` で版を取得
     - `v0.6.0` の固定 sha256：
       - `archive_sha256=61755a09d5052d93a4e75e840059edfd0d3674aeda164b9d2464be3d6e21b1c2`
       - `executable_sha256=b2efdeac5713d153e41bf2143b94ed75d888fdd5637f4a5d61a04c695313510a`
     - 未知の版は `::error::` で即失敗
  6. `actions/cache@v4`（`path: ${{ steps.evaluator.outputs.dir }}`, `key: quint-evaluator-${{ runner.os }}-${{ runner.arch }}-${{ steps.evaluator.outputs.version }}-${{ steps.evaluator.outputs.executable_sha256 }}`）
  7. **Fetch the Rust evaluator**（`if: steps.evaluator_cache.outputs.cache-hit != 'true'`）:
     - `GH_TOKEN: ${{ github.token }}` で `gh release download "evaluator/$VERSION" --repo informalsystems/quint --pattern quint_evaluator-x86_64-unknown-linux-gnu.tar.gz --output "$archive" --clobber` を最大 3 回（30s, 60s バックオフ）再試行（各試行前に `rm -f "$archive"`）
     - `sha256sum -c` でアーカイブ検証（不一致時はリトライせず即失敗）→ `tar -xzf`
  8. **Check the Rust evaluator**:
     - `test -x "$DIR/quint_evaluator"` かつ `sha256sum -c` で実行ファイルを毎回検証
  9. **Test Quint check script**:
     - `python3 -m unittest discover -s tools/tests -p 'test_quint_*.py' -v`
  10. **Check Quint specs**:
      - `bash tools/quint-check-specs.sh`

### 4.2 既存集約ジョブ `required`（`name: CI required`）の更新

```yaml
  required:
    name: CI required
    needs: [aislop, build, quint]
    if: ${{ always() }}
    runs-on: ubuntu-latest
    timeout-minutes: 5
    permissions: {}

    steps:
      - name: Require all CI jobs to succeed
        env:
          AISLOP_RESULT: ${{ needs.aislop.result }}
          BUILD_RESULT: ${{ needs.build.result }}
          QUINT_RESULT: ${{ needs.quint.result }}
        run: |
          printf 'aislop=%s build=%s quint=%s\n' "$AISLOP_RESULT" "$BUILD_RESULT" "$QUINT_RESULT"
          test "$AISLOP_RESULT" = success && test "$BUILD_RESULT" = success && test "$QUINT_RESULT" = success
```

- **ブランチ保護への影響**：必須チェック名 `CI required` は不変。新規必須チェック名の追加不要。
- **所要時間見込み**：`quint` ジョブ全体で 1〜2 分（`build` の 10〜15 分と並列実行されるためクリティカルパスは伸びない）。

---

## 5. OpenCode 向け受け入れ条件と検証コマンド

次段の実装担当（OpenCode `ollama/deepseek-v4.1-flash:1017-cloud`）は以下をすべて満たすこと。

### 受け入れ条件（AC）
- **AC-1（依存固定）**: `package.json` の `devDependencies` に `"@informalsystems/quint": "0.32.0"` が追加され、`package-lock.json` が整合していること。既存の `aislop` (`0.22.2`) および `npm run check:aislop` / `npm run test:aislop` が壊れていないこと。
- **AC-2（スクリプト通過）**: `bash tools/quint-check-specs.sh` がリポジトリ直下で終了コード 0 で成功し、次をすべて通過すること：
  - `quint typecheck` 2 ファイル（`passivation.qnt`, `passivation_test.qnt`）
  - `quint test` 5 モジュール計 13 テスト（`passivationBTest` 6, `passivationMainTest` 2, `passivationATest` 3, `passivationBNoStashTest` 1, `passivationBStopFirstTest` 1）
  - `quint run` 7 行（`pass` 1 行 + `violation` 6 行、witness 11 種すべて >= 1 回）
- **AC-3（スクリプト単体テスト）**: `tools/tests/test_quint_check_specs.py` が以下をすべて検証し、全件 pass すること：
  1. 正常系（import 由来で `run` 0 件の非テストモジュールが IR に混入した複数モジュール `*_test.qnt`、`pass` 行 + witness、`violation` 行 + `[State 1]`）が exit 0
  2. `package-lock.json` との Quint バージョン不一致で exit != 0
  3. `specs/` 直下や 3 階層目、ドット始まりの `.qnt` で exit != 0
  4. `*_test.qnt` の `run` 名が `Test` で終わらない場合、`run` が 0 件の場合、または複数モジュールのうち 1 モジュールだけ失敗した場合に exit != 0
  5. `ci-runs.txt` で `--seed` / `--max-samples` / `--max-steps` / `--invariant(s)` 欠落、`--max-samples 1`、`--invariant true`、`--verbosity` 指定のいずれでも exit != 0
  6. `pass` 行で `[violation]` が出た場合、または `Trace length statistics: max=1` の場合に exit != 0
  7. `violation` 行で違反が出なかった場合、または `[State 1]` が無い（初期状態のみ違反）場合に exit != 0
  8. `--witnesses` に指定した witness が 0 回だった場合に exit != 0
  9. `ci-runs.txt` に登場しない `.qnt` ファイルがある場合に exit != 0
- **AC-4（ワークフロー構造検証）**: `.github/workflows/ci.yml` が有効な YAML であり、`jobs.quint` が定義され、`jobs.required.name == "CI required"`、`jobs.required.needs` に `aislop`, `build`, `quint` が含まれ、`QUINT_RESULT` が `success` であることを検証していること。
- **AC-5（スコープ厳守）**: `src/main/**`、`modules/**`、`apps/**`、`specs/passivation/*.qnt` への意図しない変更が 0 件であること。
- **AC-6（macOS / Linux 互換）**: `tools/quint-check-specs.sh` は `ubuntu-latest` の bash 5.x で動作し、ローカル macOS では bash 4.4+（例: `/opt/homebrew/bin/bash`）で動作確認できること。

### 検証コマンド（実装担当が実行し出力を記録すること）

```sh
# 1. 依存インストールと aislop 回帰確認
npm ci
npm run check:aislop
npm run test:aislop

# 2. スクリプト単体テスト（偽 quint）
python3 -m unittest discover -s tools/tests -p 'test_quint_*.py' -v

# 3. 実 Quint 仕様の一括検査（macOS で /bin/bash が 3.2 の場合は Homebrew の bash を使用）
bash tools/quint-check-specs.sh

# 4. ci.yml 構文・配線チェック
python3 -c '
import yaml
with open(".github/workflows/ci.yml") as f:
    doc = yaml.safe_load(f)
assert "quint" in doc["jobs"], "missing quint job"
req = doc["jobs"]["required"]
assert req["name"] == "CI required", req["name"]
assert set(req["needs"]) == {"aislop", "build", "quint"}, req["needs"]
print("ci.yml OK:", req["name"], req["needs"])
'

# 5. 差分確認（対象外ファイルへの変更がないこと）
git status -sb
git diff --stat
```

---

## 6. 影響とロールバック手順

- **影響**：CI に `quint` ジョブが 1 つ追加され、`aislop` ジョブの `npm ci` が `@informalsystems/quint` もインストールするようになる（`aislop` のチェック・テスト挙動には影響しない）。公開 API、永続化データ、ブランチ保護設定への影響はなし。
- **ロールバック**：`.github/workflows/ci.yml` から `quint` ジョブと `required` の `quint` 参照を削除し、`tools/quint-check-specs.sh`・`tools/tests/test_quint_check_specs.py` を削除、`package.json` から `@informalsystems/quint` を外して `npm install` で `package-lock.json` を再生成すれば完全に元に戻る。
