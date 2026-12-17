package com.aharou.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import javax.inject.Inject
import javax.inject.Singleton

private val Context.themeDataStore by preferencesDataStore(
    name = "theme_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

enum class AppThemeMode {
    LIGHT
}

/** 持久化兼容字段，但当前界面统一使用浅色。 */
@Singleton
class ThemeSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val THEME_MODE_KEY = stringPreferencesKey("theme_mode")
        val THEME_PRESET_KEY = stringPreferencesKey("theme_preset_id")
        val THEME_SKIN_KEY = stringPreferencesKey("theme_skin_id")
        val CUSTOM_SKINS_KEY = stringPreferencesKey("theme_custom_skins")
        val DYNAMIC_COLOR_KEY = booleanPreferencesKey("dynamic_color_enabled")
    }

    val themeModeFlow: Flow<AppThemeMode> = flowOf(AppThemeMode.LIGHT)

    suspend fun setThemeMode() {
        context.themeDataStore.edit { it[THEME_MODE_KEY] = AppThemeMode.LIGHT.name }
    }

    /** 备份快照：返回当前持久化的主题模式名（未设置时为 null，导入时回退默认）。 */
    suspend fun snapshot(): String? = themeModeFlow.first().name

    /** 旧备份中的 AUTO/DARK 均迁移为浅色。 */
    @Suppress("UNUSED_PARAMETER")
    suspend fun restore(value: String?) {
        context.themeDataStore.edit { it[THEME_MODE_KEY] = AppThemeMode.LIGHT.name }
    }

    /** 旧备份字段保留兼容，但值固定。 */
    suspend fun presetSnapshot(): String = "xiaocheng"

    suspend fun dynamicColorSnapshot(): Boolean = false

    /** 旧皮肤、自定义配色及动态取色全部失效。 */
    @Suppress("UNUSED_PARAMETER")
    suspend fun restoreColors(presetId: String?, dynamicColor: Boolean) {
        context.themeDataStore.edit {
            it.remove(THEME_SKIN_KEY)
            it.remove(THEME_PRESET_KEY)
            it.remove(CUSTOM_SKINS_KEY)
            it.remove(DYNAMIC_COLOR_KEY)
        }
    }
}
