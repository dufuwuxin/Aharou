package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.RouteGroupAllocation
import com.aharou.feature.agent.domain.model.RouteModelBinding
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ModelRouteGroupDataException
import com.aharou.feature.settings.data.repository.ModelRouteGroupRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TaskRouteBindingTest {
    private val group = ModelRouteGroup("g", "Ordered", listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B"), ModelRouteMember("c", "C")))
    private val groups = mockk<ModelRouteGroupRepository>()
    private val sessionRoutes = mutableMapOf<String, String>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val providers = mockk<AIProviderRepository>()
    private val allocation = RouteGroupAllocation(null)
    private val resolver = TaskRouteBinding(groups, defaults, providers, allocation)
    private fun parent(id: String = "main", provider: String? = "route:g") = ChatSessionEntity(id = id, title = "main", workspacePath = "/project", createdAt = 1, updatedAt = 1, providerId = provider, model = "g")
    private fun prepare() {
        val configs = group.models.map { AIProviderConfig(it.providerId, it.providerId, ProviderType.OPENAI, "fixture", baseUrl = "https://example.invalid", defaultModel = it.model, models = listOf(it.model)) }
        coEvery { groups.get("g") } returns group
        coEvery { groups.routeForSession(any()) } answers { sessionRoutes[firstArg<String>()] }
        coEvery { groups.bindSessionRoute(any(), any()) } answers {
            val sessionId = firstArg<String>()
            val routeId = secondArg<String?>()
            if (routeId == null) sessionRoutes.remove(sessionId) else sessionRoutes[sessionId] = routeId
            Unit
        }
        coEvery { groups.markMember(any(), any()) } returns Unit
        coEvery { providers.getProviderById(any()) } answers { configs.firstOrNull { it.id == firstArg<String>() } }
        every { providers.getAllProviders() } returns flowOf(configs)
        coEvery { defaults.getDefaultProviderId() } returns "route:g"
    }

    @Test fun rejectedOrFailedCreationDoesNotConsumeAGroupPosition() = runTest {
        prepare()
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
        val accepted = resolver.prepare(parent(), null, null)
        assertEquals(RouteModelBinding("b", "B"), accepted.binding)
        resolver.committed(accepted)
        val next = resolver.prepare(parent(), null, null)
        assertEquals(RouteModelBinding("c", "C"), next.binding)
        resolver.committed(next)
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent("other"), null, null).binding)
    }

    @Test fun fixedRoleOnlyModelAndProviderResolveConcreteBindingsWithoutSpendingSlots() = runTest {
        prepare()
        val fixed = resolver.prepare(parent(), null, "C")
        assertEquals(RouteModelBinding("c", "C"), fixed.binding)
        resolver.committed(fixed)
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), "b", null).binding)
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun parentFollowingTheDefaultGroupUsesItsOwnAllocation() = runTest {
        prepare()
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(provider = null), null, null).binding)
    }

    @Test fun drainKeepsUsingCurrentMemberAfterSuccessfulCommit() = runTest {
        prepare()
        coEvery { groups.get("g") } returns group.copy(strategy = com.aharou.feature.settings.domain.model.ModelRouteStrategy.DRAIN)
        val first = resolver.prepare(parent(), null, null)
        resolver.committed(first)
        assertEquals(first.binding, resolver.prepare(parent(), null, null).binding)
    }

    @Test fun failedSessionWriteRemovesItsPersistentRouteMarkerAndDoesNotAdvance() = runTest {
        prepare()
        sessionRoutes["main"] = group.id
        sessionRoutes["other-child"] = "other-group"
        val marks = mutableListOf<Boolean>()
        coEvery { groups.markMember("new-child", any()) } answers { marks += secondArg<Boolean>() }
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("new-child").copy(parentId = "main", providerId = selected.binding.providerId, model = selected.binding.model)
        val failure = IOException("injected DAO failure")
        val result = runCatching {
            resolver.saveMember(child, selected) {
                assertEquals(groups.routeForSession("main"), groups.routeForSession(child.id))
                throw failure
            }
        }
        assertTrue(result.isFailure)
        assertSame(failure, result.exceptionOrNull())
        assertEquals(listOf(true, false), marks)
        assertNull(groups.routeForSession(child.id))
        assertEquals(group.id, groups.routeForSession("main"))
        assertEquals("other-group", groups.routeForSession("other-child"))
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun corruptGroupStorageFailsWithoutFallbackOrSpendingAnOrderedSlot() = runTest {
        prepare()
        val failure = ModelRouteGroupDataException(IllegalArgumentException("invalid JSON"))
        coEvery { groups.get("g") } throws failure
        assertSame(failure, runCatching { resolver.prepare(parent(), null, null) }.exceptionOrNull())
        coVerify(exactly = 0) { providers.getProviderById(any()) }
        coEvery { groups.get("g") } returns group
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun missingGroupOrUnavailableModelFailsBeforeAConcreteMemberIsCreated() = runTest {
        prepare()
        coEvery { groups.get("g") } returns null
        assertTrue(runCatching { resolver.prepare(parent(), null, null) }.isFailure)
        coEvery { groups.get("g") } returns group
        coEvery { providers.getProviderById("b") } returns null
        assertTrue(runCatching { resolver.prepare(parent(), null, null) }.isFailure)
    }

    @Test fun parentWithConcreteWinnerStillUsesItsPersistedRouteGroup() = runTest {
        prepare()
        coEvery { defaults.getDefaultProviderId() } returns "a"
        val winner = parent(provider = "a").copy(model = "A")
        sessionRoutes[winner.id] = group.id

        val selected = resolver.prepare(winner, null, null)

        assertEquals(RouteModelBinding("b", "B"), selected.binding)
        assertEquals(group, selected.group)
        assertTrue(selected.ordered)
        resolver.committed(selected)
        assertEquals(RouteModelBinding("c", "C"), resolver.prepare(winner, null, null).binding)
        assertEquals(RouteModelBinding(null, null), resolver.prepare(parent("other", "a"), null, null).binding)
    }

    @Test fun inheritedMemberPersistsItsRouteBeforeSavingTheConcreteSession() = runTest {
        prepare()
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("inherited-child").copy(parentId = "main", providerId = selected.binding.providerId, model = selected.binding.model)
        var routeAtSave: String? = null
        var saves = 0

        resolver.saveMember(child, selected) {
            routeAtSave = groups.routeForSession(child.id)
            saves++
        }

        assertEquals(1, saves)
        assertEquals(group.id, routeAtSave)
        assertEquals(group.id, groups.routeForSession(child.id))
        assertEquals("b", child.providerId)
        assertEquals("B", child.model)
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
        resolver.committed(selected)
        assertEquals(RouteModelBinding("c", "C"), resolver.prepare(parent(), null, null).binding)
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, group.id) }
        coVerify(exactly = 1) { groups.markMember(child.id, true) }
    }

    @Test fun explicitProviderOrModelOverridesNeverBindTheInheritedRoute() = runTest {
        prepare()
        val overrides = listOf(
            Triple("a", null, RouteModelBinding("a", "A")),
            Triple(null, "C", RouteModelBinding("c", "C")),
            Triple("b", "B", RouteModelBinding("b", "B")),
        )
        for ((index, override) in overrides.withIndex()) {
            val selected = resolver.prepare(parent(), override.first, override.second)
            val child = parent("fixed-$index").copy(parentId = "main", providerId = selected.binding.providerId, model = selected.binding.model)
            var saves = 0

            resolver.saveMember(child, selected) { saves++ }
            resolver.committed(selected)

            assertEquals(override.third, selected.binding)
            assertFalse(selected.ordered)
            assertEquals(1, saves)
            assertNull(groups.routeForSession(child.id))
            coVerify(exactly = 0) { groups.bindSessionRoute(child.id, any()) }
        }
        assertTrue(sessionRoutes.isEmpty())
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun cancelledInheritedSessionWritePropagatesAndReclaimsOnlyTheChildRoute() = runTest {
        prepare()
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("cancelled-child").copy(parentId = "main", providerId = selected.binding.providerId, model = selected.binding.model)
        sessionRoutes["main"] = group.id
        sessionRoutes["other-child"] = "other-group"
        val marks = mutableListOf<Boolean>()
        coEvery { groups.bindSessionRoute(child.id, null) } coAnswers {
            currentCoroutineContext().ensureActive()
            yield()
            sessionRoutes.remove(child.id)
            Unit
        }
        coEvery { groups.markMember(child.id, any()) } coAnswers {
            val allocated = secondArg<Boolean>()
            if (!allocated) {
                currentCoroutineContext().ensureActive()
                yield()
            }
            marks += allocated
        }
        val enteredSave = CompletableDeferred<Unit>()
        val cancelled = CancellationException("session write cancelled")
        var routeAtSave: String? = null
        var received: CancellationException? = null
        var propagated: CancellationException? = null
        val writing = launch {
            try {
                resolver.saveMember(child, selected) {
                    routeAtSave = groups.routeForSession(child.id)
                    enteredSave.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (actual: CancellationException) {
                        received = actual
                        throw actual
                    }
                }
            } catch (failure: CancellationException) {
                propagated = failure
                throw failure
            }
        }
        enteredSave.await()
        writing.cancel(cancelled)
        writing.join()

        assertNotNull(received)
        assertSame(received, propagated)
        assertTrue(writing.isCancelled)
        assertEquals(listOf(true, false), marks)
        assertNull(groups.routeForSession(child.id))
        assertEquals(group.id, groups.routeForSession("main"))
        assertEquals("other-group", groups.routeForSession("other-child"))
        assertEquals(RouteModelBinding("b", "B"), resolver.prepare(parent(), null, null).binding)
        assertEquals(group.id, routeAtSave)
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, group.id) }
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, null) }
    }
}
