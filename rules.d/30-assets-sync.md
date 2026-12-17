# 资产同步（硬规则）

`app/android/src/main/assets/context-library/builtin.json`（原生条目默认清单）与 `.github/docs-site/docs/`（用户文档）必须与代码同步；实际注入正文只从原生记忆库读取。

- **AI 工作流改动 → 核对原生条目契约**：工具增删改名、参数签名变化、agent 行为或提示词逻辑调整时，核对默认清单及对应测试。默认清单只用于首次创建条目，不覆盖用户已编辑、停用或删除的内容。不得重建旧 `assets/prompts/` 目录或恢复其运行时兜底。低频规则仍放 `assets/rules/`，通过 `loadRule` 按需读取。
- **功能或工具变化 → 检查 `.github/docs-site/docs/`** 是否有使用文档要更新。
- **UI 变化（新增页面、改交互、调布局、改文案）→ 必须更新 `.github/docs-site/docs/`**；新增文档页同步加进 `.github/docs-site/.vitepress/config.ts` 侧栏与 `.github/docs-site/docs/guide/overview.md` 索引。
- **新增或改动用户可配置项 → 必须接入 config 通道（硬规则）**：新功能带出任何用户可设置的项（开关、数值、路径、渠道凭证、行为偏好等），**当轮就自己接**——在 `feature/*/data/Config*Fields.kt` 里注册字段并接好读写，不要等用户提醒、不要留「以后再说」；敏感项标 `SENSITIVE` 走确认与审计，集合型设置走 add/remove。做法与既有风格参照项目记忆 `config_field_registration_pattern` 与 `aharou_config_channel_field_style`。
- **用户可见文案 → 必须进单中文 strings.xml**：只写入 `values/strings.xml`（中文），不创建非中文 UI 资源，代码用 `stringResource(R.string.xxx)` 引用。**禁止在 `.kt` 中硬编码中文 UI 文案。** 命名用语义化英文小写下划线，跨页面复用的加 `common_` 前缀。
- **用户可见功能变了 → 回填能力台账**：`.github/docs/agent-user-parity.md` 对齐「用户在界面上能做的事」与「agent 有没有对应工具」，新增设置分区或增删工具时同步更新，免得缺口清单过期。

**文档目录约定**：`.github/docs-site/docs/` 是文档唯一事实源，`guide/` 放功能说明、`advanced/` 放环境搭建与进阶教程。构建时由 `syncAiDocs` task（已挂 `preBuild`）生成进 APK 的 `assets/docs/`，AI 在容器内看到的是 `~/.aharou/docs/{guide,advanced}/*.md`（`~/.aicode/docs` 是同一份的兼容旧路径）。**面向用户书写**：讲清怎么做、会看到什么、出错怎么办；变量名、错误码、内部实现路径属于 `prompts/`，别写进用户文档。

**容器镜像清单由脚本生成，禁止手改**：`app/android/src/main/assets/container-images.json` 与 `resources/data/container-images.json` 都由 `.github/scripts/sync-container-images.py` 生成（拉上游版本 → 校验和 → 上传 cnb → 改写两份清单），手改会被下次同步覆盖，且校验和与产物会对不上。

**固定外观**：App 只支持中文和霞橙配色；旧配置和备份不得恢复其他语言、皮肤或莫奈取色，config 通道不得提供切换入口。深浅色默认跟随系统，终端/编辑器语法主题与依赖许可证不在清理范围。
