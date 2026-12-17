# Release 签名与打包（Aharou）

> 2026-09-26 建立，2026-11-04 按现状重写。本节只讲签名与打包，不含任何口令。
> 发版节奏与 tag 流程见 `rules.d/40-git-release.md`。

## 正式包参数

- applicationId：`com.aharou.agent.fork`（debug / beta 使用 `.debug` / `.beta` 后缀，与 Release 同机共存）
- 应用名（标签）：**代码工坊**
- R8 混淆 + 资源压缩：开（release 与 beta 同款配置）
- **正式发布只出 ARM64 单架构包，不发 universal 或 x86**：
  - `armsolo`：仅 arm64-v8a
- Release workflow 构建 unsigned APK `app/build/outputs/apk/armsolo/release/app-armsolo-release-unsigned.apk`，随后由独立签名 job 签名。
- 发布资产：`Codebench-arm64-<版本>.apk`、`Codebench-arm64-<版本>-mapping.txt.gz`、签名信息、构建信息与 `SHA256SUMS.txt`。

## 签名密钥（一律不入库）

`.gitignore` 已挡 `*.jks` / `*.keystore` / `keystore.properties`，仓库里不应出现任何签名文件。

CI 从四个 Repository Secrets 还原：

| Secret | 用途 |
| --- | --- |
| `AICODE_KEYSTORE_BASE64` | jks 的 base64 全文，签名任务解码到 `$RUNNER_TEMP/aicode.jks` |
| `AICODE_KEYSTORE_PASSWORD` | storePassword |
| `AICODE_KEY_ALIAS` | keyAlias（取自 secret，不在代码里写死） |
| `AICODE_KEY_PASSWORD` | keyPassword |

构建任务只生成未签名 APK。签名任务在 runner 临时目录还原密钥，完成签名后立即清理。发布任务单独持有 `contents: write`。原有四个仓库密钥名称不变。

⚠️ 密钥丢失 = 已安装用户永远无法覆盖升级；口令与 jks 备份由主人保管，不写进仓库与文档。

## 本地打包

`gradlew` 有编译闸门：没有 `.aharou/build-allowed` 时拒绝执行任何 Gradle 任务（包括单测）。
先取得主人明确同意，再写授权文件（`quote` 必须含「编 / build / 打包 / APK / 出包」之一）：

```
authorized_by: 主人
quote: "编译出正式包"
at: 2026-11-04T21:00
```

`at` 超过 30 分钟作废，令牌消费一次即删，所以要连着单测一起写进同一条命令：

```sh
./gradlew :app:assembleArmsoloRelease
```

本地要自己出 release 包时，还需把 jks 与 `app/keystore.properties` 从备份还原到上述路径。

## 产物校验

```sh
apksigner verify --print-certs <apk>    # 验签，顺带打印证书指纹
aapt dump badging <apk> | head          # 包名 / 标签 / 版本
```

## 备注

- `android-release.yml` 仅接受 `main` 历史中的版本标签。正式版使用 `vX.Y.Z`，预发布支持 `rc`、`dev`、`beta`、`alpha` 后缀。手动预览只允许从 `main` 发起。
- 下载所有发布文件后，在同一目录运行 `sha256sum --check SHA256SUMS.txt`，再核验证书指纹。
