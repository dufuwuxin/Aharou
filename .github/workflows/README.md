# Aharou CI and release signing

[`ci.yml`](ci.yml) builds the ARM64 debug APK. [`android-release.yml`](android-release.yml) builds, signs and publishes releases. See [release signing](../../docs/release-signing.md) for artifact verification.

## Shared build toolchain

| Tool | CI version | Scope |
| --- | --- | --- |
| Android SDK | [Platform API 37.2](https://developer.android.com/studio/releases/platforms), [Build Tools 37.0.0](https://developer.android.com/tools/releases/build-tools) | All five Android modules use API 37.2; `targetSdk` remains 35. The local plugin SDK helper retains Build Tools 35.0.0 for its documented D8 compatibility path. |
| Java | Temurin 27.0.1.1+4 | The Gradle wrapper 9.8.1 supports this latest stable runtime; app bytecode targets remain JVM 17. Local Android containers may use compatible JDK 21. Xanitizer's scanner process remains on JDK 11. |
| Gradle | [Wrapper 9.8.1](https://gradle.org/releases/), SHA-256 verified | Latest version fully supported by Kotlin Gradle Plugin 2.5.0. |
| Android build plugins | AGP 9.4.1, Kotlin 2.5.0, Baseline Profile 1.5.0, Hilt 2.61, KSP 2.3.15, R8 9.6.1 | Selected for API 37.2. `core-storage` uses `com.android.kotlin.multiplatform.library`. |
| General CI runtimes | Node 26, Python 3.15, Go 1.27.5, Ruby 4.0, Rust 1.100.1 | Pyre and MobSF pin Python 3.14 to their latest declared support. The optional bundled extension targets stay Node 24.22.2, Python 3.12 and Rust 1.98.0. |

Kotlin 2.5.0 lists Gradle 9.8.1 and AGP 9.4.1 as its fully supported upper bounds. CI uses these limits when selecting stable releases. Android builds share `setup-android-build`, desktop builds share `setup-jdk-gradle`, and test jobs add `setup-verification` for Robolectric. Signing runs separately without checking out the application. See [AGP 9.4](https://developer.android.com/build/releases/agp-9-4-0-release-notes), [Android KMP plugin](https://developer.android.com/kotlin/multiplatform/plugin), [Kotlin Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html), [Android SDK Platform](https://developer.android.com/studio/releases/platforms) and [Build Tools](https://developer.android.com/tools/releases/build-tools).

## Existing repository secrets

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
| `language-extensions.yml` | Manual ARM64 extension build and offline artifact verification | The app catalog is verified against `extensions/language-servers/release-recipe.json`. All seven artifacts must match the current build recipe before CI writes their manifest. Update the app catalog and saved recipe together with `--render` only for a matching release. |
| `workflow-lint.yml` | Checks the CI, release and integrated tool workflows plus changed workflow and composite-action YAML files on main pushes and pull requests | Runs Actionlint with ShellCheck, Ruby 4.0 parses every composite-action manifest, and offline contracts run without Gradle. `all_workflows` adds legacy templates on manual runs. NowSecure requires `NS_TOKEN` and `NOWSECURE_GROUP_ID`. |
| `doto-bot.yml` | Main push or manual TODO synchronization; closing a completed, bot-managed issue opens a removal PR. GitHub Issues must be enabled to sync TODO items; the workflow reports a skip while Issues are disabled. Doto-created removal PRs do not start CI automatically because GitHub's default token does not trigger workflows. PRs that change guard files run the offline regression tests | Resolution is limited to unchanged standalone TODO comments in a validated commit. Stale locations, edited issues and mismatched or closed resolution PRs are rejected. An exact matching branch and unique open PR can be reused after an interrupted run. Enable issue writes and `Allow GitHub Actions to create and approve pull requests` in repository Actions settings. |
| Existing `semgrep.yml` | Push, PR and scheduled source scans | Semgrep officially supports Kotlin and Rust, but this repo fetches Semgrep.dev-managed rules and has no checked-in rule configuration; actual Rust rule coverage is unverified. No `.rs` or `Cargo.toml` files are tracked in this source snapshot. See [Semgrep supported languages](https://semgrep.dev/docs/supported-languages). |
| `bikeshed-bot.yml` | A newly opened or ready same-repository PR receives random discussion comments | The displayed bot name identifies random discussion, not a real review. Calendar invitations and severity labels are disabled. Fork PRs are not given write tokens. |
| `codebase-summary.yml` | Relevant pushes, PRs or a manual run upload `codebase-summary` | The pinned summarizer runs under Node 26 against `docs-site` JS/TS. It does not summarize Kotlin or Rust. |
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
