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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TaskRouteBindingTest {
    private val group = ModelRouteGroup("g", "Ordered", listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B"),
        ModelRouteMember("c", "C")))
    private val groups = mockk<ModelRouteGroupRepository>()
    private val sessionRoutes = mutableMapOf<String, String>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val providers = mockk<AIProviderRepository>()
    private val assignments = mutableMapOf<Pair<String, String>, ModelRouteMember>()
    private val allocatedMembers = mutableSetOf<String>()
    private val resolver = TaskRouteBinding(groups, defaults, providers, RouteGroupAllocation(null))
    private fun parent(id: String = "main", provider: String? = "route:g") = ChatSessionEntity(id = id, title = "main",
        workspacePath = "/project", createdAt = 1, updatedAt = 1, providerId = provider, model = "g")
    private fun prepare() {
        val configs = group.models.map { AIProviderConfig(it.providerId, it.providerId, ProviderType.OPENAI, "fixture",
            baseUrl = "https://example.invalid", defaultModel = it.model, models = listOf(it.model)) }
        coEvery { groups.get("g") } returns group
        coEvery { groups.routeForSession(any()) } answers { sessionRoutes[firstArg<String>()] }
        coEvery { groups.bindSessionRoute(any(), any<ModelRouteGroup>()) } answers {
            val snapshot = secondArg<ModelRouteGroup>()
            sessionRoutes[firstArg<String>()] = snapshot.id
        }
        coEvery { groups.bindSessionRoute(any(), anyNullable<String>()) } answers {
            val sessionId = firstArg<String>()
            val routeId = secondArg<String?>()
            if (routeId == null) sessionRoutes.remove(sessionId) else sessionRoutes[sessionId] = routeId
            Unit
        }
        coEvery { groups.markMember(any(), any()) } answers {
            val id = firstArg<String>()
            if (secondArg<Boolean>()) allocatedMembers += id else allocatedMembers -= id
        }
        coEvery { groups.isAllocatedMember(any()) } answers { firstArg<String>() in allocatedMembers }
        coEvery { groups.clearRecipientAllocation(any(), any()) } answers {
            assignments.remove(secondArg<String>() to firstArg<String>())
            Unit
        }
        coEvery { groups.allocateRecipient(any(), any(), any(), any(), any(), any()) } coAnswers {
            val recipient = firstArg<String>()
            val route = secondArg<ModelRouteGroup>()
            val available = thirdArg<List<ModelRouteMember>>()
            val preferred = arg<ModelRouteMember?>(3)
            val excluded = arg<ModelRouteMember?>(4)
            val replace = arg<Boolean>(5)
            val key = route.id to recipient
            val existing = assignments[key]?.takeIf { it in available && !replace && it != excluded }
            val choices = if (excluded != null && available.any { it != excluded }) available.filterNot { it ==
                excluded } else available
            val selected = existing ?: preferred?.takeIf { it in choices } ?: choices.minByOrNull { candidate ->
                assignments.values.count { it == candidate }
            } ?: available.first()
            assignments[key] = selected
            selected
        }
        coEvery { providers.getProviderById(any()) } answers { configs.firstOrNull { it.id == firstArg<String>() } }
        every { providers.getAllProviders() } returns flowOf(configs)
        coEvery { defaults.getDefaultProviderId() } returns "route:g"
    }

    @Test fun recipientsSharingRouteGroupGetDifferentModelsAndKeepTheirAssignments() = runTest {
        prepare()
        val first = resolver.prepare(parent(), null, null, recipientId = "recipient:coder")
        val firstSession = parent("child-one").copy(parentId = "main", providerId = first.binding.providerId,
            model = first.binding.model)
        resolver.saveMember(firstSession, first) {}
        val second = resolver.prepare(parent(), null, null, recipientId = "recipient:researcher")
        val secondSession = parent("child-two").copy(parentId = "main", providerId = second.binding.providerId,
            model = second.binding.model)
        resolver.saveMember(secondSession, second) {}

        assertEquals(RouteModelBinding("a", "A"), first.binding)
        assertEquals(RouteModelBinding("b", "B"), second.binding)
        assertEquals(first.binding, resolver.prepare(firstSession, null, null, recipientId = "recipient:coder").binding)
        assertEquals(second.binding, resolver.prepare(secondSession, null, null,
            recipientId = "recipient:researcher").binding)
        assertEquals("g", groups.routeForSession(firstSession.id))
        assertEquals("g", groups.routeForSession(secondSession.id))
    }

    @Test fun recipientAssignmentsShareRoutePoolAndManualModelsDoNotReserveSlots() = runTest {
        prepare()
        val first = resolver.prepare(parent(), null, null, recipientId = "recipient:project-one-coder")
        val second = resolver.prepare(parent(), null, null, recipientId = "recipient:project-two-coder")
        assertEquals(RouteModelBinding("a", "A"), first.binding)
        assertEquals(RouteModelBinding("b", "B"), second.binding)

        val fixed = resolver.prepare(parent(), null, "C", recipientId = "recipient:fixed")
        assertEquals(RouteModelBinding("c", "C"), fixed.binding)
        val next = resolver.prepare(parent(), null, null, recipientId = "recipient:next")
        assertEquals(RouteModelBinding("c", "C"), next.binding)
    }

    @Test fun failedSessionWriteReleasesOnlyItsRecipientReservation() = runTest {
        prepare()
        val selected = resolver.prepare(parent(), null, null, recipientId = "recipient:coder")
        val child = parent("new-child").copy(parentId = "main", providerId = selected.binding.providerId,
            model = selected.binding.model)
        val failure = IOException("injected DAO failure")
        val result = runCatching { resolver.saveMember(child, selected) { throw failure } }

        assertTrue(result.isFailure)
        assertSame(failure, result.exceptionOrNull())
        assertNull(groups.routeForSession(child.id))
        assertFalse(groups.isAllocatedMember(child.id))
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null,
            recipientId = "recipient:coder").binding)
    }

    @Test fun drainKeepsRecipientBindingAfterSuccessfulCreation() = runTest {
        prepare()
        coEvery { groups.get("g") } returns group.copy(strategy =
            com.aharou.feature.settings.domain.model.ModelRouteStrategy.DRAIN)
        val first = resolver.prepare(parent(), null, null, recipientId = "recipient:coder")
        val session = parent("child").copy(parentId = "main", providerId = first.binding.providerId,
            model = first.binding.model)
        resolver.saveMember(session, first) {}
        assertEquals(first.binding, resolver.prepare(session, null, null, recipientId = "recipient:coder").binding)
    }

    @Test fun failedSessionWriteRemovesItsPersistentRouteMarkerAndDoesNotAdvance() = runTest {
        prepare()
        sessionRoutes["main"] = group.id
        sessionRoutes["other-child"] = "other-group"
        val marks = mutableListOf<Boolean>()
        coEvery { groups.markMember("new-child", any()) } answers { marks += secondArg<Boolean>() }
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("new-child").copy(parentId = "main", providerId = selected.binding.providerId,
            model = selected.binding.model)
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
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun corruptGroupStorageFailsWithoutFallbackOrSpendingAnOrderedSlot() = runTest {
        prepare()
        val failure = ModelRouteGroupDataException(IllegalArgumentException("invalid JSON"))
        coEvery { groups.get("g") } throws failure
        assertSame(failure, runCatching { resolver.prepare(parent(), null, null) }.exceptionOrNull())
        coVerify(exactly = 0) { providers.getProviderById(any()) }
        coEvery { groups.get("g") } returns group
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun missingGroupOrUnavailableModelFailsBeforeAConcreteMemberIsCreated() = runTest {
        prepare()
        coEvery { groups.get("g") } returns null
        assertTrue(runCatching { resolver.prepare(parent(), null, null) }.isFailure)
        coEvery { groups.get("g") } returns group
        coEvery { providers.getProviderById("a") } returns null
        coEvery { providers.getProviderById("b") } returns null
        coEvery { providers.getProviderById("c") } returns null
        assertTrue(runCatching { resolver.prepare(parent(), null, null) }.isFailure)
    }

    @Test fun parentWithConcreteWinnerStillUsesItsPersistedRouteGroup() = runTest {
        prepare()
        coEvery { defaults.getDefaultProviderId() } returns "a"
        val winner = parent(provider = "a").copy(model = "A")
        sessionRoutes[winner.id] = group.id

        val selected = resolver.prepare(winner, null, null)

        assertEquals(RouteModelBinding("a", "A"), selected.binding)
        assertEquals(group, selected.group)
        assertTrue(selected.ordered)
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(winner, null, null).binding)
        assertEquals(RouteModelBinding(null, null), resolver.prepare(parent("other", "a"), null, null).binding)
    }

    @Test fun cancelledAllocationAfterPersistenceReleasesItsRecipientSlot() = runTest {
        prepare()
        val recipient = "recipient:allocation-cancelled"
        coEvery { groups.allocateRecipient(any(), any(), any(), any(), any(), any()) } coAnswers {
            assignments[group.id to recipient] = group.models.first()
            throw CancellationException("allocation cancelled after persistence")
        }

        val result = runCatching { resolver.prepare(parent(), null, null, recipientId = recipient) }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNull(assignments[group.id to recipient])
        coVerify(exactly = 1) { groups.clearRecipientAllocation(recipient, group.id) }
    }

    @Test fun inheritedMemberPersistsItsRouteBeforeSavingTheConcreteSession() = runTest {
        prepare()
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("inherited-child").copy(parentId = "main", providerId = selected.binding.providerId,
            model = selected.binding.model)
        var routeAtSave: String? = null
        var saves = 0

        resolver.saveMember(child, selected) {
            routeAtSave = groups.routeForSession(child.id)
            saves++
        }

        assertEquals(1, saves)
        assertEquals(group.id, routeAtSave)
        assertEquals(group.id, groups.routeForSession(child.id))
        assertEquals("a", child.providerId)
        assertEquals("A", child.model)
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, group) }
        coVerify(exactly = 1) { groups.markMember(child.id, true) }
    }

    @Test fun staleGroupSelectionDoesNotSaveChildAndReleasesItsAllocation() = runTest {
        prepare()
        val selection = resolver.prepare(parent(), null, null, "stale-child")
        val child = parent("stale-child").copy(
            parentId = "main",
            providerId = selection.binding.providerId,
            model = selection.binding.model,
        )
        val currentGroup = group.copy(name = "Edited")
        coEvery { groups.bindSessionRoute(child.id, any<ModelRouteGroup>()) } answers {
            val snapshot = secondArg<ModelRouteGroup>()
            check(snapshot == currentGroup) { "MODEL_ROUTE_GROUP_CHANGED" }
            sessionRoutes[child.id] = snapshot.id
        }
        coEvery { groups.bindSessionRoute(child.id, null) } answers { sessionRoutes.remove(child.id); Unit }
        var saved = false

        val thrown = runCatching { resolver.saveMember(child, selection) { saved = true } }.exceptionOrNull()

        assertEquals("MODEL_ROUTE_GROUP_CHANGED", thrown?.message)
        assertFalse(saved)
        assertNull(assignments[group.id to child.id])
        assertNull(groups.routeForSession(child.id))
        assertFalse(groups.isAllocatedMember(child.id))
        coVerify(exactly = 1) { groups.clearRecipientAllocation(child.id, group.id) }
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, null) }
        coVerify(exactly = 1) { groups.markMember(child.id, false) }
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
            val child = parent("fixed-$index").copy(parentId = "main", providerId = selected.binding.providerId,
                model = selected.binding.model)
            var saves = 0

            resolver.saveMember(child, selected) { saves++ }

            assertEquals(override.third, selected.binding)
            assertFalse(selected.ordered)
            assertEquals(1, saves)
            assertNull(groups.routeForSession(child.id))
            coVerify(exactly = 0) { groups.bindSessionRoute(child.id, any<ModelRouteGroup>()) }
        }
        assertTrue(sessionRoutes.isEmpty())
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
    }

    @Test fun cancelledInheritedSessionWritePropagatesAndReclaimsOnlyTheChildRoute() = runTest {
        prepare()
        val selected = resolver.prepare(parent(), null, null)
        val child = parent("cancelled-child").copy(parentId = "main", providerId = selected.binding.providerId,
            model = selected.binding.model)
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
        assertEquals(RouteModelBinding("a", "A"), resolver.prepare(parent(), null, null).binding)
        assertEquals(group.id, routeAtSave)
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, group) }
        coVerify(exactly = 1) { groups.bindSessionRoute(child.id, null) }
    }
}
