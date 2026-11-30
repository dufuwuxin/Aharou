package com.aharou.feature.agent.domain.subagent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SubAgentSettingsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("aharou_subagent_prefs", Context.MODE_PRIVATE)

    @Before
    fun clearPreferences() {
        prefs.edit().clear().commit()
    }

    @Test
    fun missingDepthKeepsTheExistingTwoLevelLimit() {
        val settings = SubAgentSettings(context)

        assertEquals(2, settings.maxDepth())
        assertEquals(2, settings.maxDepthFlow.value)
    }

    @Test
    fun settingDepthClampsBothBoundsAndPersistsChanges() {
        val settings = SubAgentSettings(context)

        for ((requested, expected) in listOf(Int.MIN_VALUE to 0, 1 to 1, Int.MAX_VALUE to 2)) {
            settings.setMaxDepth(requested)

            assertEquals(expected, settings.maxDepth())
            assertEquals(expected, settings.maxDepthFlow.value)
            assertEquals(expected, SubAgentSettings(context).maxDepth())
        }
    }

    @Test
    fun storedOutOfRangeDepthFallsBackToTheDefaultLimit() {
        for (stored in listOf(-1, 3)) {
            prefs.edit().putInt("subagent_max_depth", stored).apply()

            assertEquals(2, SubAgentSettings(context).maxDepthFlow.value)
        }
    }
}
