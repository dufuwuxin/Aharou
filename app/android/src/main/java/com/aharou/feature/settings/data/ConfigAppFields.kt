package com.aharou.feature.settings.data

import android.content.Context
import com.aharou.R
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.core.config.fields.DataStoreBoolField
import com.aharou.core.config.fields.DataStoreEnumField
import com.aharou.core.config.fields.DataStoreIntField
import com.aharou.feature.agent.domain.skill.PromptLanguageSettings
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ContextPreset
import com.aharou.feature.settings.data.repository.ContextPreferences
import com.aharou.feature.settings.data.repository.StartupSessionMode
import com.aharou.feature.settings.data.repository.ToolSafetySettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import javax.inject.Inject
import javax.inject.Singleton

private const val MAX_CONFIG_PERCENT = 100

/**
 * 应用设置 → 配置通道（Minis 式：Agent 改自己的设置，不需要无障碍 / Shizuku 等任何系统权限）。
 *
 * 与 [com.aharou.core.config.ConfigBuiltins]（soul/memory 等文件型字段）互补：这里接
 * DataStore 支撑的应用设置。注册在 Application.onCreate 完成（ConfigRegistry.init 之后）。
 *
 * 本文件只管 `app.*`；界面外观、编辑器、终端、网络等主题见 [ConfigAppearanceFields] 与
 * [ConfigNetworkFields]。
 */
@Singleton
class ConfigAppFields @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val generalSettings: GeneralSettingsRepository,
    private val toolSafetySettings: ToolSafetySettingsRepository,
    private val promptLanguageSettings: PromptLanguageSettings,
    private val pluginFields: com.aharou.feature.plugin.data.ConfigPluginFields,
) {

    fun registerInto(registry: ConfigRegistry) {
        pluginFields.registerInto(registry)


        registry.register(
            ClosureField(
                path = "app.prompt_language",
                displayName = context.getString(R.string.settings_prompt_language),
                description = context.getString(R.string.settings_prompt_language_desc),
                valueSchema = ConfigSchema.StrEnum(PromptLanguageSettings.VALUES),
                revertable = true,
                reader = { ConfigValue.Str(promptLanguageSettings.get()) },
                writer = { v ->
                    val tag = (v as? ConfigValue.Str)?.value
                        ?: throw ConfigError.TypeMismatch("string")
                    promptLanguageSettings.set(tag)
                },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.auto_remove_stale_models",
                displayName = "自动清理失效模型",
                description = "拉取模型列表后，自动移除远端已不存在的本地模型。默认开启。",
                flow = generalSettings.autoRemoveStaleModelsFlow,
                setter = { generalSettings.setAutoRemoveStaleModels(it) },
            ),
        )

        registry.register(
            ClosureField(
                path = "app.context_preset",
                displayName = context.getString(R.string.settings_context_preset),
                description = context.getString(R.string.settings_context_preset_desc),
                valueSchema = ConfigSchema.Json,
                revertable = true,
                reader = {
                    val current = runBlocking { generalSettings.contextPreferences() }
                    ConfigValue.Obj(mapOf(
                        "preset" to ConfigValue.Str(current.preset.id),
                        "rounds" to ConfigValue.Int(current.rounds),
                        "soft" to ConfigValue.Int(current.soft),
                        "hard" to ConfigValue.Int(current.hard),
                        "preserveSummary" to ConfigValue.Bool(current.preserveSummary),
                        "keepTools" to ConfigValue.Int(current.keepTools),
                    ))
                },
                writer = { value ->
                    when (value) {
                        is ConfigValue.Str -> {
                            val preset = ContextPreset.entries.firstOrNull { it.id == value.value }
                                ?: throw ConfigError.InvalidValue("Unknown context preset")
                            runBlocking { generalSettings.applyContextPreset(preset) }
                        }
                        is ConfigValue.Obj -> {
                            val fields = value.value
                            val required = setOf("rounds", "soft", "hard", "preserveSummary", "keepTools")
                            if (!fields.keys.containsAll(required) || (fields.keys - required - "preset").isNotEmpty())
                                throw ConfigError.InvalidValue("A complete context parameter snapshot is required")
                            fun number(key: String, min: Int): Int {
                                val number = (fields[key] as? ConfigValue.Int)?.value ?:
                                    throw ConfigError.TypeMismatch("int: $key")
                                if (number !in min..MAX_CONFIG_PERCENT) throw ConfigError.OutOfRange(min.toDouble(), MAX_CONFIG_PERCENT.toDouble())
                                return number
                            }
                            val snapshot = ContextPreferences(number("rounds", 0), number("soft", 1), number("hard", 1),
                                (fields["preserveSummary"] as? ConfigValue.Bool)?.value
                                    ?: throw ConfigError.TypeMismatch("bool: preserveSummary"), number("keepTools", 0))
                            if (fields.containsKey("preset") && fields["preset"] != ConfigValue.Str(snapshot.preset.id))
                                throw ConfigError.InvalidValue("Preset label does not match the context parameters")
                            runBlocking { generalSettings.setContextPreferences(snapshot) }
                        }
                        else -> throw ConfigError.TypeMismatch("preset name or context parameter snapshot")
                    }
                },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.context_preserve_summary",
                displayName = context.getString(R.string.settings_context_preserve_summary),
                description = context.getString(R.string.settings_context_preserve_summary_desc),
                flow = generalSettings.contextPreserveSummaryFlow,
                setter = { generalSettings.setContextPreserveSummary(it) },
            ),
        )
        registry.register(
            DataStoreIntField(
                path = "app.context_tool_result_keep_recent",
                displayName = context.getString(R.string.settings_context_keep_tools),
                description = context.getString(R.string.settings_context_keep_tools_desc),
                flow = generalSettings.contextToolResultKeepRecentFlow,
                setter = { generalSettings.setContextToolResultKeepRecent(it) },
                minValue = 0, maxValue = 100,
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.context_trim_rounds",
                displayName = "上下文保留轮数",
                description =
                    "只把最近 N 轮对话（一问一答算一轮）发给模型，更早的消息不再参与请求，但历史仍完整保存在本地。0 表示不裁剪（默认）。适合「一个项目一个会话」又想省" +
                    " token 的场景；工具调用与结果不会被拆开。",
                flow = generalSettings.contextTrimRoundsFlow,
                setter = { generalSettings.setContextTrimRounds(it) },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.privacy_masking_enabled",
                displayName = "出站脱敏",
                description = "请求发往供应商前，把 API Key、私钥、令牌、邮箱、身份证/银行卡号换成占位符，回复里再换回真值。占位符只存内存、不落盘。默认关闭（开启后模型看不到这些真值）。",
                flow = generalSettings.privacyMaskingEnabledFlow,
                setter = { generalSettings.setPrivacyMaskingEnabled(it) },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.ocr_for_text_only_models",
                displayName = "为无视觉模型识别图片",
                description = "当前模型不支持图片输入时，用本机 OCR 把图片与影子屏截图转成文字再发给模型。全在本机识别、不上传。默认开启。",
                flow = generalSettings.ocrForTextOnlyModelsFlow,
                setter = { generalSettings.setOcrForTextOnlyModels(it) },
            ),
        )

        registry.register(
            DataStoreEnumField(
                path = "app.startup_session_mode",
                displayName = "启动进入的会话",
                description = "App 启动（含切换工作区）时进入哪个会话：new_session=复用当前工作区里未发过消息的空会话，否则新建；recent_session=直接打开最近更新的会话。",
                flow = generalSettings.startupSessionModeFlow.map { it.name.lowercase() },
                setter = { generalSettings.setStartupSessionMode(StartupSessionMode.valueOf(it.uppercase())) },
                cases = listOf("new_session", "recent_session"),
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.first_byte_timeout_sec",
                displayName = "首字超时（秒）",
                description = "发出请求后等待模型返回第一个字的时间上限，超过即判失败。默认 120 秒。",
                flow = generalSettings.firstByteTimeoutSecFlow,
                setter = { generalSettings.setFirstByteTimeoutSec(it) },
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.stream_idle_timeout_sec",
                displayName = "数据块间隔超时（秒）",
                description = "流式输出期间，两个数据块之间的最长等待时间，超过即判失败。默认 120 秒。",
                flow = generalSettings.streamIdleTimeoutSecFlow,
                setter = { generalSettings.setStreamIdleTimeoutSec(it) },
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.max_network_retries",
                displayName = "网络请求最大重试次数",
                description = "网络请求失败后的重试次数。默认 6。",
                flow = generalSettings.maxNetworkRetriesFlow,
                setter = { generalSettings.setMaxNetworkRetries(it) },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.enter_to_send",
                displayName = "回车发送",
                description = "输入框里按回车即发送消息（关闭则回车换行）。",
                flow = generalSettings.enterToSendFlow,
                setter = { generalSettings.setEnterToSend(it) },
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.compaction_threshold_percent",
                displayName = "MAX 硬上限（%）",
                description = "达到该比例时压缩历史；压缩后仍达到 MAX 的请求不发送。默认 90。",
                flow = generalSettings.compactionThresholdPercentFlow,
                setter = { generalSettings.setCompactionThresholdPercent(it) },
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.sendfile_max_size_mb",
                displayName = "sendFile 单文件上限（MB）",
                description = "sendFile 工具一次能发送的文件大小上限，超过会被拒绝。默认 100。",
                flow = generalSettings.sendFileMaxSizeMbFlow,
                setter = { generalSettings.setSendFileMaxSizeMb(it) },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.delete_external_workspace_sessions",
                displayName = "移除外部工作区时删聊天记录",
                description = "移除外部本地工作区时，是否一并删除它的聊天记录。默认关闭（保留记录）。",
                flow = generalSettings.deleteExternalWorkspaceSessionsFlow,
                setter = { generalSettings.setDeleteExternalWorkspaceSessions(it) },
            ),
        )

        registry.register(
            DataStoreIntField(
                path = "app.soft_compaction_threshold_percent",
                displayName = "WARN 预警线（%）",
                description = "达到该比例时先精简历史工具输出，不调用摘要模型；实际预警线不高于 MAX。",
                flow = generalSettings.softCompactionThresholdPercentFlow,
                setter = { generalSettings.setSoftCompactionThresholdPercent(it) },
            ),
        )

        registry.register(
            DataStoreBoolField(
                path = "app.disable_safety_interception",
                displayName = "禁用安全拦截",
                description = "开启后 AUTO 模式下灾难性删除不再拦截、Shizuku 也不再逐次弹窗确认；仅作用于 AUTO 模式。默认关闭。",
                flow = toolSafetySettings.disableSafetyInterceptionFlow,
                setter = { toolSafetySettings.setDisableSafetyInterception(it) },
                risk = ConfigRisk.SENSITIVE,
            ),
        )
    }
}
