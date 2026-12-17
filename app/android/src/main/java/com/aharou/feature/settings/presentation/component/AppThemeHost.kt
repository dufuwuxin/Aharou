package com.aharou.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.core.theme.AIEditorTheme
import com.aharou.feature.agent.data.repository.ChatAppearance
import com.aharou.feature.agent.data.repository.ChatAppearanceRepository
import com.aharou.feature.agent.presentation.component.LocalChatAppearance
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** 外观决议结果：明暗与聊天气泡外观。 */
data class AppAppearance(
    val chatAppearance: ChatAppearance
)

/** 读取跨页面共享的聊天外观；应用界面统一使用浅色。 */
@Composable
fun rememberAppAppearance(): AppAppearance {
    val context = LocalContext.current
    val chatRepository = remember(context) {
        EntryPointAccessors
            .fromApplication(context.applicationContext, ChatAppearanceEntryPoint::class.java)
            .chatAppearanceRepository()
    }
    val chatAppearance by chatRepository.settingsFlow
        .collectAsStateWithLifecycle(initialValue = ChatAppearance())
    return AppAppearance(chatAppearance = chatAppearance)
}

/** 按外观决议包裹全局主题，并把聊天气泡外观下发给消息区。 */
@Composable
fun AppThemeHost(appearance: AppAppearance, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalChatAppearance provides appearance.chatAppearance) {
        AIEditorTheme(content = content)
    }
}

/** 外观宿主直读聊天气泡仓库：这条链路不经过行数已满的视图模型。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChatAppearanceEntryPoint {
    fun chatAppearanceRepository(): ChatAppearanceRepository
}
