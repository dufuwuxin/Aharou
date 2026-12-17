package com.aharou.feature.settings.domain.model

import kotlinx.serialization.Serializable

private const val HTTP_MIN = 100
private const val HTTP_MAX = 599
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_PAYMENT_REQUIRED = 402
private const val HTTP_FORBIDDEN = 403
private const val HTTP_TOO_MANY_REQUESTS = 429

const val PROVIDER_MAX_CONCURRENT_REQUESTS = 32

data class AIProviderConfig(
    val id: String,
    val name: String,
    val type: ProviderType,
    val apiKey: String,
    /** 多 Key 模式开关：开启后从 [apiKeys] 轮换取用，关闭时只用 [apiKey]。 */
    val multiKeyEnabled: Boolean = false,
    /** 多 Key 模式下的候选 Key（按列表顺序优先，各条自带调度权重）。 */
    val apiKeys: List<ProviderKey> = emptyList(),
    /** 多 Key 取用策略：顺序（失败才切）或轮询（新会话轮流起步）。 */
    val keyRotationStrategy: KeyRotationStrategy = KeyRotationStrategy.SEQUENTIAL,
    /** 已废弃：早期「连续失败达阈值才切」的阈值。现在命中 [keySwitchStatusCodes] 即立即切换，保留仅为兼容旧数据库列。 */
    val keyFailoverThreshold: Int = 2,
    /** 被切走的 Key 冷却多少分钟后重新纳入候选；0 表示不冷却。 */
    val keyCooldownMinutes: Int = 5,
    /** 命中即触发多 Key 自动切换的 HTTP 状态码；留空时回退 [DEFAULT_KEY_SWITCH_STATUS_CODES]。 */
    val keySwitchStatusCodes: List<Int> = emptyList(),
    val baseUrl: String,
    val defaultModel: String,
    /** 该提供商已添加的可用模型列表（拉取或手动添加）。 */
    val models: List<String> = emptyList(),
    /** 当前选中使用的模型；为空时回退到 defaultModel。 */
    val selectedModel: String = defaultModel,
    val isEnabled: Boolean = true,
    val useFullUrl: Boolean = false,
    val useResponseApi: Boolean = false,
    /** Anthropic 显式缓存断点（cache_control）。仅 ANTHROPIC 类型生效，默认开启。 */
    val anthropicCacheBreakpoints: Boolean = true,
    /** Chat Completion 路径发送 prompt_cache_key（shard 路由）。仅 OPENAI 类型生效，默认关闭。 */
    val openaiChatCacheKey: Boolean = false,
    /** 0 表示不限；正数限制同 provider id 在进程内跨会话共享的模型请求数。 */
    val maxConcurrentRequests: Int = 0,
    /** 自定义面板脚本路径（位于 ~/.aharou/scripts/，或绝对路径/自定义命令）。 */
    val dashboardScriptPath: String = "",
    /** 自定义面板自动刷新间隔（分钟），0 表示仅进入时/手动刷新，支持 1, 3, 5, 10 等。默认 5 分钟。 */
    val dashboardRefreshInterval: Int = 5,
    /**
     * 自定义请求头（Header 名 -> 值），完全覆盖该提供商所有请求的同名默认头。
     * 值支持占位符 `{{SESSION_ID}}`（会话 id）与 `{{API_KEY}}`（本次实际取用的 Key），
     * 发送请求前由 provider 适配器替换后写出。
     */
    val customHeaders: Map<String, String> = emptyMap(),
    /** 提供商列表排序序号，越小越靠前；-1 表示未分配（保存时取 max+1 排到末尾）。 */
    val sortOrder: Int = -1,
    /** 单独为该提供商配置代理（关闭时跟随全局代理设置）。 */
    val proxyEnabled: Boolean = false,
    val proxyType: ProxyType = ProxyType.HTTP,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    /**
     * 自定义面板 (DIY) 脚本参数（Key-Value）。
     * 执行面板脚本时注入为额外环境变量 `AICODE_KEY_<KEY>`，
     * 值支持引用提供商配置占位符，如 `{{PROVIDER_API_KEY}}`、`{{BASE_URL}}`。
     */
    val scriptParams: Map<String, String> = emptyMap(),
    /**
     * 自定义图标：本地文件绝对路径（如 `filesDir/aharou/provider-icons/<id>.png`）或 http(s) 链接。
     * 空表示按品牌名匹配内置图标。
     */
    val customIcon: String = "",
    /** 回退供应商 id：本供应商失败（额度/鉴权/限流）时自动切到它继续本轮请求；空=不回退。 */
    val fallbackProviderId: String = "",
    /** 回退时使用的模型；空=用回退供应商自己的有效模型。 */
    val fallbackModel: String = "",
    /**
     * 备用模型链（按列表顺序轮询）：本供应商失败时先切第 1 条，第 1 条也失败就切第 2 条，
     * 依此往下。空列表=不回退，与旧的单选字段共用一套语义（见 [effectiveFallbackChain]）。
     */
    val fallbackChain: List<FallbackTarget> = emptyList(),
    /** 声明式请求中间件配置（JSON）：模型映射、参数覆盖、系统提示注入。空串=不启用。 */
    val requestMiddleware: String = "",
    /** Stable `pluginId:providerId` reference for a user-selected PluginHost provider. */
    val pluginProviderRef: String? = null
) {
    /** 实际生效的备用链：新字段优先，旧单选字段（供应商 + 模型）兜底，老数据不用迁移也能用。 */
    val effectiveFallbackChain: List<FallbackTarget>
        get() = fallbackChain.ifEmpty {
            listOf(FallbackTarget(fallbackProviderId.trim(), fallbackModel.trim()))
                .filter { it.providerId.isNotEmpty() }
        }

    /** 旧 config 写入口更新链首项，保留后续项；清空供应商仍表示关闭回退。 */
    fun withLegacyFallback(
        providerId: String = effectiveFallbackChain.firstOrNull()?.providerId ?: fallbackProviderId,
        model: String = effectiveFallbackChain.firstOrNull()?.model ?: fallbackModel
    ): AIProviderConfig = if (providerId.isBlank()) {
        // 旧 config 可先写模型再写供应商；空供应商不生效，但不能丢掉已填模型。
        copy(fallbackProviderId = "", fallbackModel = model.trim(), fallbackChain = emptyList())
    } else {
        withFallbackChain(listOf(FallbackTarget(providerId.trim(), model.trim())) + effectiveFallbackChain.drop(1))
    }

    /** 显式链编辑同时镜像旧列，避免清空链后旧值复活。 */
    fun withFallbackChain(chain: List<FallbackTarget>): AIProviderConfig = copy(
        fallbackChain = chain,
        fallbackProviderId = chain.firstOrNull()?.providerId.orEmpty(),
        fallbackModel = chain.firstOrNull()?.model.orEmpty()
    )

    /** 实际生效的模型：优先 selectedModel，其次 defaultModel。 */
    val effectiveModel: String
        get() = selectedModel.ifBlank { defaultModel }

    /**
     * 实际可用的 Key 列表。多 Key 模式开启且列表非空时用 [apiKeys]，否则退回单 [apiKey]，
     * 使「开关关闭」与「开着但没填」都能落到既有单 Key 行为上。
     */
    val effectiveApiKeys: List<ProviderKey>
        get() = if (multiKeyEnabled && apiKeys.any { it.value.isNotBlank() }) {
            apiKeys.filter { it.value.isNotBlank() }
        } else {
            listOf(ProviderKey(apiKey)).filter { it.value.isNotBlank() }
        }

    /**
     * 是否可用于发起请求。除了配了 Key 的常规供应商，**空 Key 的免鉴权供应商**也算可用：
     * 这类供应商（本地网关、部分公益站等）本就不需要 Key，请求会不带鉴权头发出去。
     */
    val hasUsableApiKey: Boolean
        get() = pluginProviderRef != null || type == ProviderType.LOCAL || effectiveApiKeys.isNotEmpty() ||
            baseUrl.isNotBlank()

    /** 实际生效的切换状态码：留空回退默认集合。 */
    val effectiveKeySwitchStatusCodes: Set<Int>
        get() = keySwitchStatusCodes.filter { it in HTTP_MIN..HTTP_MAX }.toSet()
            .ifEmpty { DEFAULT_KEY_SWITCH_STATUS_CODES }

    /** 拉取模型列表 / 连通性测试等无会话上下文的请求用第一个可用 Key。 */
    val firstUsableApiKey: String get() = effectiveApiKeys.firstOrNull()?.value ?: ""
}

/**
 * 备用链上的一跳：某个供应商 + 模型名。
 *
 * 模型为空表示「用该供应商自己的有效模型」；供应商 id 为空表示这条不成立，选路时跳过。
 */
data class FallbackTarget(
    val providerId: String,
    val model: String = ""
)

/** 备用链的存储形态：每行 `供应商 id|模型名`，模型为空时只写供应商 id。 */
fun encodeFallbackChain(chain: List<FallbackTarget>): String =
    chain.joinToString("\n") { if (it.model.isBlank()) it.providerId else "${it.providerId}|${it.model}" }

/** 解析备用链存储串；老库没有这列时读到空串，调用方按空链处理。 */
fun parseFallbackChain(raw: String): List<FallbackTarget> =
    raw.split("\n").mapNotNull { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val sep = trimmed.indexOf('|')
        if (sep < 0) FallbackTarget(trimmed)
        else FallbackTarget(trimmed.substring(0, sep).trim(), trimmed.substring(sep + 1).trim())
    }.filter { it.providerId.isNotEmpty() }

/**
 * 多 Key 模式下的一条候选 Key：值 + 调度权重。
 *
 * [weight] 参与轮询调度：越大被分到的新会话越多；≤ 0 表示该 Key 暂不参与调度（保留但不选用）。
 */
data class ProviderKey(
    val value: String,
    val weight: Int = DEFAULT_KEY_WEIGHT
)

/** 调度权重默认值与上限。 */
const val DEFAULT_KEY_WEIGHT: Int = 1
const val MAX_KEY_WEIGHT: Int = 1_000_000

/** 绝不包含空白的字段（API Key / URL / 代理主机）：连中间空白一并去掉。 */
private fun String.stripAllWhitespace(): String = filterNot { it.isWhitespace() }

/** 允许内部空格的字段（名称 / 模型名 / UA / 路径 / 代理账号）：去换行与制表符，再 trim 首尾。 */
private fun String.stripLineBreaks(): String =
    filterNot { it == '\n' || it == '\r' || it == '\t' }.trim()

/**
 * 清洗手填/粘贴的提供商配置。粘贴 API Key 常带入换行或首尾空格，直接拼进 Authorization
 * 头会被 OkHttp 拒绝（Unexpected char 0x0a in Authorization value）；baseUrl / 代理主机带空白则
 * 拼出非法 URL。写入与读取两侧各清洗一次，已存的脏数据不靠迁移也能恢复可用。
 */
fun AIProviderConfig.sanitized(): AIProviderConfig = copy(
    name = name.stripLineBreaks(),
    apiKey = apiKey.stripAllWhitespace(),
    apiKeys = apiKeys
        .map { it.copy(value = it.value.stripAllWhitespace(), weight = it.weight.coerceIn(0, MAX_KEY_WEIGHT)) }
        .filter { it.value.isNotEmpty() }
        .distinctBy { it.value },
    keySwitchStatusCodes = keySwitchStatusCodes.filter { it in HTTP_MIN..HTTP_MAX }.distinct(),
    maxConcurrentRequests = maxConcurrentRequests.takeIf { it in 0..PROVIDER_MAX_CONCURRENT_REQUESTS } ?: 0,
    baseUrl = baseUrl.stripAllWhitespace(),
    defaultModel = defaultModel.stripLineBreaks(),
    models = models.map { it.stripLineBreaks() }.filter { it.isNotEmpty() }.distinct(),
    selectedModel = selectedModel.stripLineBreaks(),
    // 备用链去空白、去重（同供应商同模型只留一条），丢掉供应商标识为空的残条
    fallbackChain = effectiveFallbackChain
        .map { FallbackTarget(it.providerId.stripAllWhitespace(), it.model.stripLineBreaks()) }
        .filter { it.providerId.isNotEmpty() }
        .distinct(),
    dashboardScriptPath = dashboardScriptPath.stripLineBreaks(),
    customHeaders = customHeaders
        .mapKeys { (k, _) -> k.trim() }
        .mapValues { (_, v) -> v.stripLineBreaks() }
        .filterKeys { it.isNotEmpty() },
    proxyHost = proxyHost.stripAllWhitespace(),
    proxyUsername = proxyUsername.stripLineBreaks(),
    proxyPassword = proxyPassword.stripLineBreaks(),
    scriptParams = scriptParams
        .mapKeys { (k, _) -> k.trim() }
        .mapValues { (_, v) -> v.stripLineBreaks() }
        .filterKeys { it.isNotEmpty() },
    pluginProviderRef = pluginProviderRef?.stripLineBreaks()?.takeIf {
        it.matches(Regex("[A-Za-z][A-Za-z0-9_.-]{0,79}:[A-Za-z][A-Za-z0-9_-]{0,39}"))
    }
)

// 桌面端的本地配置直接以枚举存 provider 类型，需要它自带序列化器
@Serializable
enum class ProviderType {
    OPENAI, ANTHROPIC, GEMINI,

    /**
     * 端侧推理：不走网络，由 [com.aharou.feature.localmodel.runtime.LocalProvider] 直接驱动
     * 本机 GGUF 权重。模型不是从 API 拉列表得来的，而是设置页「本地模型」里已下载的那几个。
     */
    LOCAL
}

/** 默认触发多 Key 自动切换的 HTTP 状态码：鉴权（401）、计费/额度（402）、权限（403）、限流（429）。 */
val DEFAULT_KEY_SWITCH_STATUS_CODES: Set<Int> = setOf(HTTP_UNAUTHORIZED, HTTP_PAYMENT_REQUIRED, HTTP_FORBIDDEN,
    HTTP_TOO_MANY_REQUESTS)

enum class KeyRotationStrategy {
    /** 顺序：始终用第一个未冷却的 Key，只有连续失败达阈值才前移。 */
    SEQUENTIAL,

    /** 轮询：新会话轮流分配起始 Key；同一会话内仍粘住同一个 Key 以保住服务端 prompt 缓存。 */
    ROUND_ROBIN
}

fun defaultProviderApiPath(type: ProviderType): String = when (type) {
    ProviderType.ANTHROPIC -> "v1/messages"
    ProviderType.GEMINI -> "v1beta"
    else -> "v1/chat/completions"
}
