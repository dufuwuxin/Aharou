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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    @Test fun ordinaryOrderedRouteStartsFromFirstMemberAfterFallback() = runTest {
        val fixture = Fixture(ModelRouteStrategy.ORDERED)
        val routed = fixture.providerFor("ordered", explicit = true)
        fixture.failNextPrimary = true

        assertEquals("p2/m2", fixture.request(routed))
        assertEquals(ModelRouteMember("p2", "m2"), fixture.groups.recipientAllocation("ordered", fixture.group.id))
        assertEquals("p1/m1", fixture.request(routed))
        assertEquals(listOf("p1", "p2", "p1"), fixture.requested.map { it.providerId })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun workspaceRouteWinnerDoesNotReplaceSessionRouteBinding() = runTest {
        val oldGroup = ModelRouteGroup("old", "Old route", listOf(ModelRouteMember("old-provider", "old-model")))
        val workspaceGroup = ModelRouteGroup(
            "workspace", "Workspace route", listOf(ModelRouteMember("p1", "m1"), ModelRouteMember("p2", "m2")),
            strategy = ModelRouteStrategy.ORDERED, retryOtherOnFailure = true,
        )
        val groups = ModelRouteGroupRepository(MemoryStore(preferencesOf(
            stringPreferencesKey("groups_json") to ModelRouteGroupCodec.encode(listOf(oldGroup, workspaceGroup)),
        )))
        groups.commitRecipientRoute("session", oldGroup.id, ModelRouteMember("old-provider", "old-model"))
        groups.allocateRecipient(
            "session", workspaceGroup, workspaceGroup.models, preferred = ModelRouteMember("p2", "m2"),
        )
        val defaults = DefaultModelSettingsRepository(
            RuntimeEnvironment.getApplication(), groups, RouteGroupAllocation(null),
        )
        val sessions = mockk<SessionUseCase>()
        val session = ChatSessionEntity("session", "Session", 0, 0)
        coEvery { sessions.getSessionById("session") } returns session
        val providers = mockk<AIProviderRepository>()
        val configs = listOf("p1" to "m1", "p2" to "m2").map { (id, model) ->
            AIProviderConfig(id, id, ProviderType.OPENAI, "fixture", baseUrl = "https://example.invalid",
                defaultModel = model, models = listOf(model))
        }
        val disabled = mutableSetOf<String>()
        coEvery { providers.getProviderById(any()) } answers {
            configs.firstOrNull { it.id == firstArg<String>() }?.let { it.copy(isEnabled = it.id !in disabled) }
        }
        val networkState = mockk<RouteNetworkState>()
        coEvery { networkState.isWifiConnected() } returns false
        val requested = mutableListOf<String>()
        var failFirstPrimary = true
        var reorderOnNextRequest = false
        val reorderedGroup = workspaceGroup.copy(models = workspaceGroup.models.reversed())
        val backends = configs.associate { config ->
            val backend = mockk<AIProvider>(relaxed = true)
            every { backend.providerId } returns config.id
            every { backend.model } returns config.effectiveModel
            every { backend.completeStream(any(), any(), any(), any()) } returns flow {
                requested += "${config.id}/${config.effectiveModel}"
                if (config.id == "p1" && failFirstPrimary) {
                    failFirstPrimary = false
                    throw IOException("primary unavailable")
                }
                if (reorderOnNextRequest) {
                    reorderOnNextRequest = false
                    groups.update(
                        reorderedGroup.id, reorderedGroup.name, reorderedGroup.models, reorderedGroup.strategy,
                        reorderedGroup.retryOtherOnFailure, reorderedGroup.raceAllModels, reorderedGroup.raceWifiOnly,
                    )
                }
                emit(AIStreamChunk.Final(AIResponse("${config.id}/${config.effectiveModel}")))
            }
            config.id to backend
        }
        val routed = routeRequestsPerRecipient(
            backends.getValue("p1"), session, defaults, sessions, routeSelectionOverride = workspaceGroup.selectionId,
        ) {
            val selected = requireNotNull(defaults.reserveRouting(session, providers, workspaceGroup.selectionId))
            routeConfiguredProvider(
                selected = selected, sessionId = session.id, session = session,
                primary = backends.getValue(selected.id), defaults = defaults, providers = providers,
                networkState = networkState, createProvider = { backends.getValue(it.id) },
                selectionOverride = workspaceGroup.selectionId,
            )
        }

        assertEquals(ModelRouteMember("p2", "m2"), groups.recipientAllocation("session", workspaceGroup.id))
        repeat(2) {
            val result = routed.completeStream("", emptyList(), emptyList(), null).toList()
                .filterIsInstance<AIStreamChunk.Final>().single().response.content
            assertEquals("p2/m2", result)
        }
        assertEquals(oldGroup.id, groups.routeForSession("session"))
        assertEquals(ModelRouteMember("p2", "m2"), groups.recipientAllocation("session", workspaceGroup.id))
        assertEquals(ModelRouteMember("p2", "m2"), groups.successfulRecipientAllocation("session", workspaceGroup.id))

        disabled += "p2"
        val result = routed.completeStream("", emptyList(), emptyList(), null).toList()
            .filterIsInstance<AIStreamChunk.Final>().single().response.content
        assertEquals("p1/m1", result)
        assertEquals(listOf("p1/m1", "p2/m2", "p2/m2", "p1/m1"), requested)
        assertEquals(ModelRouteMember("p1", "m1"), groups.recipientAllocation("session", workspaceGroup.id))
        assertEquals(oldGroup.id, groups.routeForSession("session"))

        reorderOnNextRequest = true
        val staleResponse = routed.completeStream("", emptyList(), emptyList(), null).toList()
            .filterIsInstance<AIStreamChunk.Final>().single().response.content
        assertEquals("p1/m1", staleResponse)
        assertEquals(null, groups.successfulRecipientAllocation("session", workspaceGroup.id))
        assertEquals(ModelRouteMember("p1", "m1"), groups.recipientAllocation("session", workspaceGroup.id))
        assertEquals(oldGroup.id, groups.routeForSession("session"))
    }

    @Test fun sessionRouteDoesNotCommitAResponseAfterItsGroupChanges() = runTest {
        val fixture = Fixture(ModelRouteStrategy.ORDERED)
        val routed = fixture.providerFor("session", explicit = true)
        val allocation = fixture.groups.recipientAllocation("session", fixture.group.id)
        fixture.reorderOnNextRequest = true

        assertEquals("p1/m1", fixture.request(routed))
        assertEquals(null, fixture.groups.routeForSession("session"))
        assertEquals(allocation, fixture.groups.recipientAllocation("session", fixture.group.id))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun reservationsShareAcrossRecipientsWithoutHoldingTheNetworkLock() = runTest {
        val expectedResults = mapOf("p1" to "p1/m1", "p2" to "p2/m2")
        for (strategy in listOf(
            ModelRouteStrategy.ROTATE,
            ModelRouteStrategy.ROUND_ROBIN,
            ModelRouteStrategy.WEIGHTED
        )) {
            val fixture = Fixture(strategy)
            val firstProviderId = if (strategy == ModelRouteStrategy.WEIGHTED) "p2" else "p1"
            val secondProviderId = if (firstProviderId == "p1") "p2" else "p1"
            fixture.blockedProviderId = firstProviderId
            val one = fixture.providerFor("one")
            val two = fixture.providerFor("two")
            val release = CompletableDeferred<Unit>().also { fixture.requestRelease = it }
            val first = async { fixture.request(one) }
            fixture.requestStarted.await()
            val second = async { fixture.request(two) }
            runCurrent()

            val secondResult = withContext(Dispatchers.Default) {
                withTimeout(10_000L) { second.await() }
            }
            assertEquals(false, first.isCompleted)
            assertEquals(expectedResults.getValue(secondProviderId), secondResult)
            release.complete(Unit)
            assertEquals(expectedResults.getValue(firstProviderId), first.await())
            assertEquals("p1/m1", fixture.request(one))
            assertEquals(listOf(firstProviderId, secondProviderId, "p1"), fixture.requested.map { it.providerId })
        }
    }

    @Test fun cancelledRequestKeepsItsReservedSlotAcrossRecipients() = runTest {
        val expectedResults = mapOf("p1" to "p1/m1", "p2" to "p2/m2")
        for (strategy in listOf(
            ModelRouteStrategy.ROTATE,
            ModelRouteStrategy.ROUND_ROBIN,
            ModelRouteStrategy.WEIGHTED
        )) {
            val fixture = Fixture(strategy)
            val firstProviderId = if (strategy == ModelRouteStrategy.WEIGHTED) "p2" else "p1"
            val secondProviderId = if (firstProviderId == "p1") "p2" else "p1"
            fixture.blockedProviderId = firstProviderId
            val one = fixture.providerFor("one")
            val two = fixture.providerFor("two")
            val release = CompletableDeferred<Unit>().also { fixture.requestRelease = it }
            val first = async { fixture.request(one) }
            fixture.requestStarted.await()
            first.cancelAndJoin()

            assertEquals(expectedResults.getValue(secondProviderId), fixture.request(two))
            release.complete(Unit)
            assertEquals("p1/m1", fixture.request(one))
            assertEquals(listOf(firstProviderId, secondProviderId, "p1"), fixture.requested.map { it.providerId })
        }
    }


    @Test fun roundRobinReservationsShareTheirCursorAcrossSessions() = runTest {
        assertSixRequests(listOf("one", "one", "one", "two", "two", "two"), ModelRouteStrategy.ROUND_ROBIN)
    }

    @Test fun weightedReservationsShareTheirCursorAcrossSessions() = runTest {
        assertSixRequests(listOf("one", "one", "one", "two", "two", "two"), ModelRouteStrategy.WEIGHTED)
    }

    private suspend fun assertSixRequests(
        sessionIds: List<String>,
        strategy: ModelRouteStrategy = ModelRouteStrategy.ROTATE,
    ) {
        val fixture = Fixture(strategy)
        val routes = mutableMapOf<String, AIProvider>()
        val responses = sessionIds.map { sessionId ->
            val routed = routes[sessionId] ?: fixture.providerFor(sessionId).also { routes[sessionId] = it }
            fixture.request(routed)
        }

        val expectedProviderIds = if (strategy == ModelRouteStrategy.WEIGHTED) {
            listOf("p2", "p1", "p1", "p2", "p1", "p2")
        } else {
            listOf("p1", "p2", "p1", "p2", "p1", "p2")
        }
        assertEquals(expectedProviderIds, fixture.requested.map { it.providerId })
        assertEquals(expectedProviderIds.map { if (it == "p1") "m1" else "m2" }, fixture.requested.map { it.model })
        assertEquals(expectedProviderIds.map { "$it/${if (it == "p1") "m1" else "m2"}" }, responses)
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
        var reorderOnNextRequest = false
        var blockedProviderId = "p1"
        val requestStarted = CompletableDeferred<Unit>()
        var requestRelease: CompletableDeferred<Unit>? = null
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
                if (backend.providerId == blockedProviderId) {
                    requestStarted.complete(Unit)
                    requestRelease?.await()
                }
                if (backend.providerId == "p1" && failNextPrimary) {
                    failNextPrimary = false
                    throw IOException("primary unavailable")
                }
                if (reorderOnNextRequest) {
                    reorderOnNextRequest = false
                    val reordered = group.copy(models = group.models.reversed())
                    groups.update(
                        reordered.id, reordered.name, reordered.models, reordered.strategy,
                        reordered.retryOtherOnFailure, reordered.raceAllModels, reordered.raceWifiOnly,
                    )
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
                resolveProvider = { resolve(session, reserve = true) },
            )
        }

        private suspend fun resolve(session: ChatSessionEntity, reserve: Boolean = false): AIProvider {
            val selected = requireNotNull(if (reserve) defaults.reserveRouting(session, providers)
                else defaults.resolveRouting(session, providers))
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
