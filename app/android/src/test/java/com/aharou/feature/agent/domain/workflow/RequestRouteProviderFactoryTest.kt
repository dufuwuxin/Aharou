package com.aharou.feature.agent.domain.workflow

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ModelRouteGroupRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteGroupCodec
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class RequestRouteProviderFactoryTest {
    @Test fun rotateUsesAlternatingModelsForSixRequestsInTheSameSession() = runTest {
        assertSixRequests(List(6) { "one" })
    }

    @Test fun rotateSharesItsCursorAcrossTwoSessionsAndWorkspaces() = runTest {
        assertSixRequests(listOf("one", "one", "one", "two", "two", "two"))
    }

    @Test fun defaultDrainStaysOnPrimaryUntilFailureThenCommitsAndKeepsTheWinner() = runTest {
        val fixture = Fixture(ModelRouteStrategy.DRAIN)
        val routed = fixture.providerFor("default")
        val responses = mutableListOf(fixture.request(routed), fixture.request(routed))
        fixture.failNextPrimary = true
        responses += fixture.request(routed)

        assertEquals(ModelRouteMember("p2", "m2"), fixture.groups.recipientAllocation("default", fixture.group.id))
        assertEquals(fixture.group.id, fixture.groups.routeForSession("default"))
        responses += fixture.request(routed)

        assertEquals(listOf("p1/m1", "p1/m1", "p2/m2", "p2/m2"), responses)
        assertEquals(listOf("p1", "p1", "p1", "p2", "p2"), fixture.requested.map { it.providerId })
        assertEquals("p2", routed.providerId)
        assertEquals("m2", routed.model)
    }

    @Test fun explicitSessionRouteFallsBackAndPersistsTheActualWinningModel() = runTest {
        val fixture = Fixture(ModelRouteStrategy.DRAIN)
        val routed = fixture.providerFor("explicit", explicit = true)
        assertEquals(ModelRouteMember("p1", "m1"), fixture.groups.recipientAllocation("explicit", fixture.group.id))
        fixture.failNextPrimary = true

        assertEquals("p2/m2", fixture.request(routed))
        assertEquals(ModelRouteMember("p2", "m2"), fixture.groups.recipientAllocation("explicit", fixture.group.id))
        assertEquals(fixture.group.id, fixture.groups.routeForSession("explicit"))
        assertEquals("p2/m2", fixture.request(routed))
        assertEquals(listOf("p1", "p2", "p2"), fixture.requested.map { it.providerId })
        assertEquals("p2", routed.providerId)
        assertEquals("m2", routed.model)
    }

    private suspend fun assertSixRequests(sessionIds: List<String>) {
        val fixture = Fixture(ModelRouteStrategy.ROTATE)
        val routes = mutableMapOf<String, AIProvider>()
        val responses = sessionIds.map { sessionId ->
            val routed = routes[sessionId] ?: fixture.providerFor(sessionId).also { routes[sessionId] = it }
            fixture.request(routed)
        }

        assertEquals(listOf("p1", "p2", "p1", "p2", "p1", "p2"), fixture.requested.map { it.providerId })
        assertEquals(listOf("m1", "m2", "m1", "m2", "m1", "m2"), fixture.requested.map { it.model })
        assertEquals(listOf("p1/m1", "p2/m2", "p1/m1", "p2/m2", "p1/m1", "p2/m2"), responses)
    }

    private class Fixture(strategy: ModelRouteStrategy) {
        val group = ModelRouteGroup(
            "shared", "Shared route", listOf(ModelRouteMember("p1", "m1"), ModelRouteMember("p2", "m2")),
            strategy = strategy, retryOtherOnFailure = true,
        )
        val groups = ModelRouteGroupRepository(MemoryStore(preferencesOf(
            stringPreferencesKey("groups_json") to ModelRouteGroupCodec.encode(listOf(group)),
        )))
        private val allocation = RouteGroupAllocation(null)
        private val defaults = DefaultModelSettingsRepository(RuntimeEnvironment.getApplication(), groups, allocation)
        private val providers = mockk<AIProviderRepository>()
        private val sessions = mockk<SessionUseCase>()
        private val networkState = mockk<RouteNetworkState>()
        val requested = mutableListOf<ModelRouteMember>()
        var failNextPrimary = false
        private val configs = listOf("p1" to "m1", "p2" to "m2").map { (id, model) ->
            AIProviderConfig(
                id = id, name = id, type = ProviderType.OPENAI, apiKey = "",
                baseUrl = "https://example.invalid", defaultModel = model, models = listOf(model),
            )
        }
        private val backends = configs.associate { config ->
            val backend = mockk<AIProvider>(relaxed = true)
            every { backend.providerId } returns config.id
            every { backend.model } returns config.effectiveModel
            every { backend.completeStream(any(), any(), any(), any()) } returns flow {
                requested += ModelRouteMember(backend.providerId, backend.model)
                if (backend.providerId == "p1" && failNextPrimary) {
                    failNextPrimary = false
                    throw IOException("primary unavailable")
                }
                emit(AIStreamChunk.Final(AIResponse("${backend.providerId}/${backend.model}")))
            }
            config.id to backend
        }

        init {
            coEvery { providers.getProviderById(any()) } answers {
                configs.firstOrNull { it.id == firstArg<String>() }
            }
            coEvery { networkState.isWifiConnected() } returns false
        }

        suspend fun providerFor(sessionId: String, explicit: Boolean = false): AIProvider {
            defaults.setDefaultModel(if (explicit) "p1" else group.selectionId, if (explicit) "m1" else "")
            val session = ChatSessionEntity(
                sessionId, sessionId, 0, 0, workspacePath = "/workspace/$sessionId",
                providerId = if (explicit) group.selectionId else null, model = "",
            )
            coEvery { sessions.getSessionById(sessionId) } returns session
            val initial = resolve(session)
            return routeRequestsPerRecipient(
                provider = initial, session = session, defaults = defaults, sessionUseCase = sessions,
                initialSelectionPrepared = true,
                resolveProvider = { resolve(session) },
            )
        }

        private suspend fun resolve(session: ChatSessionEntity): AIProvider {
            val selected = requireNotNull(defaults.resolveRouting(session, providers))
            return routeConfiguredProvider(
                selected = selected, sessionId = session.id, session = session,
                primary = backends.getValue(selected.id), defaults = defaults, providers = providers,
                networkState = networkState, createProvider = { backends.getValue(it.id) },
            )
        }

        suspend fun request(provider: AIProvider): String = provider.completeStream("", emptyList()).toList()
            .filterIsInstance<AIStreamChunk.Final>().single().response.content
    }

    private class MemoryStore(initial: Preferences) : DataStore<Preferences> {
        private val current = MutableStateFlow(initial)
        override val data: Flow<Preferences> = current
        private val mutex = Mutex()

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(current.value).also { current.value = it }
        }
    }
}
