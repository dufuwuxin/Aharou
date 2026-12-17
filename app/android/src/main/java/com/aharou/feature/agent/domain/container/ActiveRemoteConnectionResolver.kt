package com.aharou.feature.agent.domain.container

import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aharou.feature.workspace.data.local.entity.RemoteConnectionEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 当前激活容器 profile 对应的远程连接配置解析器。
 *
 * 取代旧的 execution_mode_prefs 连接参数副本：激活 profile 变化、profile 内容变化（编辑远程路径或换绑通道）
 * 或连接表变化（改 host/端口/账号密码）都会重新解析，产出可直接交给 [RemoteSshConnection.connect] 的
 * [RemoteConnectionConfig]，因此改连接即时生效，无需切换容器再切回。
 */
@Singleton
class ActiveRemoteConnectionResolver @Inject constructor(
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val dao: RemoteConnectionDao
) {
    /** 激活 profile 解析出的连接配置；本地 profile、通道缺失或连接被删时为 null。 */
    val activeConfigFlow: Flow<RemoteConnectionConfig?> = combine(
        containerSettingsRepository.activeProfileIdFlow,
        containerSettingsRepository.customProfilesFlow,
        dao.getAllConnections()
    ) { activeId, profiles, connections ->
        resolve(activeId, profiles, connections)
    }.distinctUntilChanged()

    /**
     * 按 **profile id** 解析连接配置（不看全局 active_profile）。
     *
     * 容器可以按工作区指定后，执行时拿到的 profile 可能不是全局激活的那个；
     * 只按 active_profile 解析会得到 null，表现为「SSH 连接失败: 未配置 SSH 连接」。
     */
    suspend fun configForProfile(profileId: String): RemoteConnectionConfig? {
        val profile = containerSettingsRepository.customProfilesFlow.first()
            .firstOrNull { it.id == profileId } ?: return null
        val connections = dao.getAllConnections().first()
        return resolve(profile.id, listOf(profile), connections)
    }

    private fun resolve(
        activeId: String,
        profiles: List<ContainerProfile>,
        connections: List<RemoteConnectionEntity>
    ): RemoteConnectionConfig? {
        val profile = profiles.firstOrNull { it.id == activeId }
            ?: ContainerProfile.BUILTIN_UBUNTU.takeIf { it.id == activeId }
            ?: return null
        return null
    }
}
