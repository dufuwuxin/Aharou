# Aharou CI and release signing

[`ci.yml`](ci.yml) builds the ARM64 debug APK. [`android-release.yml`](android-release.yml) builds, signs and publishes releases. See [release signing](../../docs/release-signing.md) for artifact verification.

## Existing repository secrets

Only the signing job references the four `AICODE_*` repository secrets. No new GitHub environment is required.

| Secret 名称 | 取值 |
|---|---|
| `AICODE_KEYSTORE_BASE64` | `app/aicode.jks` 文件的 base64 编码（见下） |
| `AICODE_KEYSTORE_PASSWORD` | keystore 的 `storePassword` |
| `AICODE_KEY_ALIAS` | 签名 key 的 `keyAlias` |
| `AICODE_KEY_PASSWORD` | key 的 `keyPassword`（通常与 keystore 口令相同） |

`GITHUB_TOKEN` 由 Actions 自动注入，无需手动配置。

## 生成 keystore 的 base64

仓库根目录用 PowerShell 复制到剪贴板：

```powershell
[System.Convert]::ToBase64String([System.IO.File]::ReadAllBytes("app\aicode.jks")) | Set-Clipboard
```

粘贴到 `AICODE_KEYSTORE_BASE64`。

若还没有 keystore，先用 keytool 生成（别名/口令自定，回填到对应 Secret）：

```powershell
keytool -genkeypair -v -keystore app\aicode.jks -alias aicode -keyalg RSA -keysize 2048 -validity 10000
```

> `aicode.jks` 与 `keystore.properties` 都在 `.gitignore` 里，不会入仓库，本地签名不受影响。

## Repository bots and source analysis

These are repository workflows, not installed GitHub Apps or MCP servers. The listed bot and source-analysis jobs use `GITHUB_TOKEN`; Android Release signing uses the existing repository secrets. New integrations run in parallel on their scoped events, not as one broad release gate.


| Workflow | Trigger and result | Scope and limits |
| --- | --- | --- |
| `ci.yml` | Main pushes, PRs and manual runs execute layered tests and upload the ARM64 debug APK with SHA-256 | Full Android build gates remain here; bot-only workflow changes use `workflow-lint.yml`. |
| `android-release.yml` | `v*` tags or a manual run from `main` build an unsigned ARM64 APK, then sign, verify and publish it | Only the publish job gets `contents: write`; CNB mirroring is best effort. |
| `workflow-lint.yml` | Checks the CI, release and integrated tool workflows plus changed workflow YAML files on main pushes and pull requests | Runs Actionlint and offline contracts without Gradle. Select `all_workflows` on manual runs to include legacy templates. Both NowSecure templates still contain invalid `group_id` placeholders. |
| `doto-bot.yml` | Main push or manual TODO synchronization; closing a completed, bot-managed issue opens a removal PR. GitHub Issues must be enabled to sync TODO items; the workflow reports a skip while Issues are disabled. Doto-created removal PRs do not start CI automatically because GitHub's default token does not trigger workflows. PRs that change guard files run the offline regression tests | Resolution is limited to unchanged standalone TODO comments in a validated commit. Stale locations, edited issues and mismatched or closed resolution PRs are rejected. An exact matching branch and unique open PR can be reused after an interrupted run. Enable issue writes and `Allow GitHub Actions to create and approve pull requests` in repository Actions settings. |
| Existing `semgrep.yml` | Push, PR and scheduled source scans | Semgrep officially supports Kotlin and Rust, but this repo fetches Semgrep.dev-managed rules and has no checked-in rule configuration; actual Rust rule coverage is unverified. No `.rs` or `Cargo.toml` files are tracked in this source snapshot. See [Semgrep supported languages](https://semgrep.dev/docs/supported-languages). |
| `bikeshed-bot.yml` | A newly opened or ready same-repository PR receives random discussion comments | The displayed bot name identifies random discussion, not a real review. Calendar invitations and severity labels are disabled. Fork PRs are not given write tokens. |
| `codebase-summary.yml` | Relevant pushes, PRs or a manual run upload `codebase-summary` | The pinned summarizer runs under Node 20 against `docs-site` JS/TS. It does not summarize Kotlin or Rust. |
| `astdiff-bot.yml` | Relevant PRs upload an AST diff | RefactoringMiner is built from a fixed official Git commit, without Docker. This is not the Marketplace wrapper that logs its OAuth token. Rust AST support is not asserted. |
| `source-security.yml` | Relevant pushes, PRs or a manual run produce Bearer and Precaution SARIF reports | Bearer OSS scans Java/Python/JS/TS. Precaution covers supported source languages, not Kotlin/Rust. Fork PRs skip Precaution because SARIF upload needs `security-events: write`. Findings and scan failures remain failed jobs. It runs independently; do not treat it as a verified release gate until findings receive severity triage. |
| `nuclei-docs.yml` | Relevant pushes, PRs or a manual run scan the built documentation preview | Only this repository's loopback preview and one pinned header-check template are used. No public host is scanned. Preview headers do not represent production or CDN headers. |

Action entry points and tool Git sources are pinned. Some upstream actions still
fetch installation scripts or Python packages dynamically; a pinned Action alone
does not make those downloads immutable. Reports do not establish complete
Kotlin/Rust coverage. The Rust toolchain remains part of language-extension CI;
this source snapshot contains no tracked `.rs` or `Cargo.toml` files.

`json-to-file` adds no required behavior beyond the existing JSON writers.
Assignmenty sends coursework PDFs by email and is not an issue-assignment bot;
it is not enabled for this application repository.
