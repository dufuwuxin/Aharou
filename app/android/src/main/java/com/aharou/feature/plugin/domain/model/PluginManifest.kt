package com.aharou.feature.plugin.domain.model

import kotlinx.serialization.Serializable

private const val MAX_PORT = 65535

/**
 * 插件清单：`manifest.json`，位于插件包（`.txplugin`，实为 zip）根目录。
 *
 * 沿用太墟（TaiXu）插件包的字段契约，使现成的 `.txplugin` 包无需改造即可被本应用识别：
 * 未声明 hostRuntime 的旧包仍在容器运行；显式声明的可信 JS/DEX 在宿主同 UID 运行。
 */
@Serializable
data class PluginManifest(
    val schemaVersion: Int = 1,
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val version: String = "",
    val publisher: String = "",
    val homepage: String = "",
    val icon: String = "",
    val category: String = "",
    /** 支持的 CPU 架构，如 ARM64。留空表示不限。 */
    val architectures: List<String> = emptyList(),
    /** Requested host capabilities. Enforced only when hostRuntime.capabilityMode is SCOPED; PROCESS grants are
     * currently descriptive. */
    val permissions: List<String> = emptyList(),
    /** 启动形态：v2 PROCESS 的 pty 使用交互终端。 */
    val launchType: String = "",
    /** 服务端口：启动后宿主轮询它判定就绪。0 表示不是常驻服务。 */
    val servicePort: Int = 0,
    /** 就绪探测路径（如 `/v1/models`），配合 [servicePort] 使用。 */
    val servicePath: String = "",
    /** 安装步骤：逐条在容器里执行。 */
    val installSteps: List<String> = emptyList(),
    /** 卸载步骤：逐条在容器里执行。 */
    val uninstallSteps: List<String> = emptyList(),
    /** 启动入口：可执行文件名或容器内绝对路径，不是 shell 脚本。 */
    val launchCommand: String = "",
    /** 安装后自检命令：退出码非 0 视为失败。 */
    val verifyCommand: String = "",
    /** 命令入口名列表，安装时由安装脚本负责放到容器 PATH。 */
    val commandLinks: List<String> = emptyList(),
    /** 启动时注入容器的环境变量。 */
    val environment: Map<String, String> = emptyMap(),
    val hostRuntime: HostRuntimeSpec? = null,
    val plugin: ProcessPluginSpec? = null,
) {
    /** 是否常驻服务（有服务端口）。 */
    val isService: Boolean get() = servicePort in 1..MAX_PORT
    val isProcessV2: Boolean get() = schemaVersion == 2 && hostRuntime == null && plugin?.execution == "PROCESS"
    val isPty: Boolean get() = isProcessV2 && launchType == "pty"
}

data class PluginSettingsPage(val id: String, val title: String, val description: String)

@Serializable
data class ProcessPluginSpec(
    val execution: String,
    val integrity: Map<String, String>,
)

/** entry/artifact are relative to payload/; DEX entry is a fully qualified class name. */
@Serializable
data class HostRuntimeSpec(
    val runtime: String,
    val entry: String,
    val artifact: String = "",
    val apiVersion: Int = 1,
    val compileCommand: String = "",
    /** legacy preserves v1 host access; SCOPED enforces only known manifest-declared host capabilities. */
    val capabilityMode: String = "legacy",
)

/** 插件运行状态（内存态，不落盘）。 */
enum class PluginStatus {
    /** 未运行。 */
    STOPPED,

    /** 运行中（端口可访问）。 */
    RUNNING,

    /** 已安装但启动失败或异常退出（列表会带出失败原因）。 */
    FAILED,
}

/** 一条已安装插件的记录：清单 + 落盘位置 + 运行态。 */
data class InstalledPlugin(
    val manifest: PluginManifest,
    /** 宿主侧插件根目录（`filesDir/aharou/plugins/<id>`）。 */
    val hostDir: String,
    val installedAt: Long,
    val status: PluginStatus = PluginStatus.STOPPED,
    /** 最近一次操作的说明（错误信息或就绪提示）。 */
    val detail: String = "",
    val enabled: Boolean = false,
    val grantedCapabilities: Set<String> = emptySet(),
)
