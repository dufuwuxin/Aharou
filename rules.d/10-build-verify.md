# 构建与验证

**按授权构建**：用户已经明确授权本次任务的构建时，不重复询问。按授权范围和次数执行；每次本地 Gradle 调用仍须使用本机一次性令牌。常规执行偏好不能代替无法追溯到当前任务的构建授权。

**`gradlew` 有硬闸门**（`gradlew` 开头的脚本段）：没有 `.aharou/build-allowed` 就拒绝执行任何 Gradle 任务，包括单测和 `checkMigrations`。主人明确同意后写入：

```
authorized_by: 主人
quote: "<主人原话>"
at: 2026-10-29T21:00
```

- `quote` 必须含「编 / build / 打包 / APK / 出包」之一，`at` 超过 30 分钟作废；可选 `commit: <HEAD>`，HEAD 变了就作废。若用户回复「已授权」明确引用紧邻的构建请求，审计记录同时保留请求的操作与用户原话，不冒充逐字授权。
- 令牌一次性：每调一次 `gradlew` 就被删掉并记进 `.aharou/build-audit.log`，所以一次授权只够一条 gradlew 命令，需要多个任务就写进同一条命令。
- CI 靠 job 级 `AHAROU_CI_BUILD=1` 放行，本地不许设这个变量绕过。

Aharou 特有的部分是：子代理交付后只做只读核实（读文件、抽查它自报的 file:line、跑 `python3 scripts/check_architecture.py`），不要顺手起构建；同一任务里的多处改动攒齐一次再编，不要做一个功能编一个功能。

**经用户同意后**，改完编译型代码（`.kt` / `.gradle.kts` / `AndroidManifest.xml`）→ 提交前跑冒烟编译；并跑 `check_migrations.py` 迁移对账。 改了 `skills/` 下官方技能或 `evals/` 时，跑 `check_skills.py` 技能自检。只改文档 / 资源文案 / 纯 `.md` 时这些都跳过。

单元测试（`:app:testArmsoloDebugUnitTest`——保留 armsolo 变体名，**没有** `testDebugUnitTest`）在容器里可能根本跑不动：项目用 Robolectric，首次要下对应 SDK 的 `android-all-instrumented`（约 190 MB，**不走 Gradle 镜像**，流量网络下会永久 hang：worker `wchan=futex_wait`、CPU 近 0、daemon 日志停写）。**跑不动就跳过交给 CI** —— `.github/workflows/android-release.yml` 在构建前会跑同一套单测，失败会拦住发版。

| 用途 | 命令 |
| --- | --- |
| 冒烟编译（日常默认） | `./gradlew :app:assembleArmsoloDebug` |
| 推送前单测 | `./gradlew :app:testArmsoloDebugUnitTest` |
| 推送前迁移对账 | `python3 scripts/check_migrations.py`（或 `./gradlew checkMigrations`） |
| 推送前技能自检 | `python3 scripts/check_skills.py`（frontmatter/命名、description、验收用例齐全、市场配置与文档同步） |
| 推送前架构门禁 | `python3 scripts/check_architecture.py`（或 `./gradlew checkArchitecture`；已挂 `preBuild`，禁用组件 import、单文件行数棘轮、单中文资源或引用不合规会直接编不过） |
| proot 资产校验 | `python3 scripts/check_proot_assets.py`（或 `./gradlew checkProotAssets`；已挂 `preBuild`，换了 .so 却没同步 `assets/proot-runtime.json` 时拦下） |
| 发版构建 APK | `./gradlew :app:assembleArmsoloRelease`（CI 的 release workflow 只出 APK，不发 AAB） |

- 只跑单个测试类：`./gradlew :app:testArmsoloDebugUnitTest --tests "com.aharou.<包>.<类>Test"`；结果读 `app/build/test-results/testArmsoloDebugUnitTest/TEST-*.xml`——**看用例数，别只看 BUILD SUCCESSFUL**（`--tests` 过滤成 0 个也是成功）。

- **别用聚合任务做日常验证**：`assembleDebug` / `assembleRelease` / `test` / `build` 可能包含多个 buildType；日常验证应明确选用 ArmsoloDebug。
- **别用 `--rerun-tasks` 强制全量重编**：它与 dex 增量缓存冲突，会在 `dexBuilderArmsoloDebug` 上报 `NoSuchFileException` 并让后续编译停在 `UP-TO-DATE`（日志照样写 SUCCESSFUL，但 APK 不更新）。真要强制重编就删中间产物。
- 产物：冒烟编译出 `app/build/outputs/apk/armsolo/debug/app-armsolo-debug.apk`；发版出 `app/build/outputs/apk/armsolo/release/app-armsolo-release.apk`（不发 AAB）。
- 唯一 flavor 为 `armsolo`（ARMv8 / `arm64-v8a`）；不再构建或发布 x86、x86-64 或 32 位 ARM 变体。
- buildType 三个：`debug`（applicationId 后缀 `.debug`）、`beta`（后缀 `.beta`，与 release 同配置同签名，CI 用它出测试包）、`release`。三者可与正式版同机共存，日常验证用 `.debug` 即可。
- release 签名凭据读 `app/keystore.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）；本地通常不存放签名文件，CI 从 GitHub secret 还原到 `app/aicode.jks`。
- **`targetSdk = 35`**（`minSdk = 26`）：早年锁 28 是为了绕开 PRoot 的 W^X / SELinux 限制（App 可写目录不许 execve），后来 proot 全套改由 jniLibs 装进 `nativeLibraryDir`（`apk_data_file`，允许 execve），这条理由已消失。34 起前台服务必须声明类型并申请对应权限，35 起 dataSync 前台服务有「24 小时内累计 6 小时」上限——故两个前台服务统一用 `specialUse`。共享存储直读依赖「所有文件访问」（`MANAGE_EXTERNAL_STORAGE`），代码改动前先看 `app/build.gradle.kts` 的 `defaultConfig` 注释。

## 产物交付（硬规则）

**编译产物交付按全局规则**（复制到跨工作区共享区 `~/shared`，汇报「文件名 + 字节数 + sha256」）。Aharou 特有的部分：

- 复制时文件名带上版本与短 hash，例如 `Aharou-2.14.0-dirty-1152-<sha8>.apk`；不要再问放哪，也不要自定输出路径。
- 装完核对：用 `Shizuku` 读设备上 `/data/app/**/base.apk` 的字节数与 sha256，与共享区那份对比。同 versionCode 的覆盖安装可能被 ROM 跳过，字节数和哈希是唯一可靠判据。
- 正式版发版包不用交付，主人自己在「软件更新下载」里取。

## 源码副本与构建收尾

- 禁止创建或保留基线源码树、目录或压缩备份、回滚副本；临时 worktree 只供在途任务使用，合入或任务结束立即移除。
- 每次编译成功或失败后，先按上节完成所需产物交付、提取必要诊断，再立即删除编译中间产物、项目级 `build/`、`.gradle/`、`.kotlin/` 和临时构建源码树。异常中断时，恢复任务先清理遗留产物；交付完成后删除构建树内的 APK 副本，保留 `~/shared` 交付件供用户取用。
- 清理前核验精确路径、Git 跟踪与忽略内容、活动构建和独有改动；不得移除忽略文件、用户数据、活动目录或尚未交付的独有源码。只清理已确认可删的目录。

## CI 全景（`.github/workflows/`）

- `ci.yml`：push 与 PR 门禁，依次跑迁移对账、技能自检、架构门禁（含 `--check-ratchet` 基线只许缩的比对）、`:app:assembleArmsoloDebug`、`:app:testArmsoloDebugUnitTest`。
- `android-release.yml`：由 push `v*` tag 触发，先校验 tag 位于 main 历史中（血缘校验），再跑迁移对账、技能自检与单测，然后构建 armsolo Release APK 并发布 GitHub Release（不发 AAB）；失败会拦住发版，手动触发只允许 main 且强制标 pre-release。
- 不再运行或发布 Beta；`ci.yml` 验证主分支，`android-release.yml` 仅通过正式版本 Tag 发 Release。
- `sync-container-images.yml`：每周一 cron 从上游拉容器 rootfs（两个 ABI）→ 校验和 → 传 cnb → 改写两份镜像清单，代码里手改清单会被下次同步覆盖。
- `sync-maven-index.yml`：每周一 cron 把高频 Maven 坐标的版本元数据抓成离线索引发到 cnb，App 的依赖检查在网络仓库全部挂掉时用它兜底。
- `docs-deploy.yml`：**只在 push `v*` tag 时部署**文档站到 GitHub Pages（https://520huxiangli.github.io/Aharou/）——改完 `docs-site/` 推 `main` 不会上线，要等下一次发版才生效。
- `sync-models.yml`：每日 cron 将 models.dev 全量模型快照增量提交到 main 的 data/models.json，不用手动跑；发版前另需手动跑 `scripts/update-models-dev-assets.py` 只保留内置 12 个官方 provider（见 `40-git-release.md` 的发版步骤 0）。
