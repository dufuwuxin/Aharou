package com.aharou.feature.settings.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteGroupCodec
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRouteGroupRepositoryTest {
    private val groupsKey = stringPreferencesKey("groups_json")
    private val membersKey = stringSetPreferencesKey("allocated_member_sessions")
    private val models = listOf(ModelRouteMember("provider", "model"))
    private val existing = ModelRouteGroup("existing", "Original", models)

    @Test fun missingOrEmptyConfigurationSupportsCrudWithoutLosingMemberMarkers() = runTest {
        for (initial in listOf(emptyPreferences(), preferencesOf(groupsKey to "[]"))) {
            val store = MemoryStore(initial)
            val repository = ModelRouteGroupRepository(store)
            assertEquals(emptyList<ModelRouteGroup>(), repository.snapshot())
            repository.markMember("child", true)
            val created = repository.create(" Created ", models, ModelRouteStrategy.WEIGHTED)
            assertEquals("Created", created.name)
            assertEquals(ModelRouteStrategy.WEIGHTED, repository.get(created.id)?.strategy)
            assertEquals(created, repository.get(created.id))
            assertEquals(
                ModelRouteStrategy.WEIGHTED,
                ModelRouteGroupCodec.decode(store.current.value[groupsKey]!!).single().strategy,
            )
            val updated = repository.update(created.id, " Updated ", models, ModelRouteStrategy.ROUND_ROBIN)
            assertEquals(listOf(updated), repository.snapshot())
            assertEquals("Updated", updated.name)
            assertEquals(ModelRouteStrategy.ROUND_ROBIN, updated.strategy)
            assertTrue(repository.delete(created.id))
            assertFalse(repository.delete(created.id))
            assertEquals(emptyList<ModelRouteGroup>(), repository.snapshot())
            assertTrue(repository.isAllocatedMember("child"))
        }
    }

    @Test fun recipientsSharingARouteGroupGetDistinctModelsAndStableBindingsAcrossRepositories() = runTest {
        val route = existing.copy(
            models = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B"), ModelRouteMember("c", "C")),
            strategy = ModelRouteStrategy.ORDERED,
        )
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val firstRepository = ModelRouteGroupRepository(store)
        val secondRepository = ModelRouteGroupRepository(store)
        val group = firstRepository.get(route.id)!!

        val first = firstRepository.allocateRecipient("recipient-one", group, group.models)
        val second = secondRepository.allocateRecipient("recipient-two", group, group.models)
        val firstAgain = secondRepository.allocateRecipient("recipient-one", group, group.models)
        val anotherProjectRecipient = secondRepository.allocateRecipient("recipient-three", group, group.models)
        val reopened = ModelRouteGroupRepository(store).allocateRecipient("recipient-one", group, group.models)

        assertEquals(ModelRouteMember("a", "A"), first)
        assertEquals(ModelRouteMember("b", "B"), second)
        assertEquals(ModelRouteMember("c", "C"), anotherProjectRecipient)
        assertEquals(first, firstAgain)
        assertEquals(first, reopened)
    }

    @Test fun recipientBindingRoundTripsWeightedMember() = runTest {
        val weighted = existing.copy(models = listOf(ModelRouteMember("provider", "model", weight = 5)))
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(weighted))))
        val repository = ModelRouteGroupRepository(store)
        val selected = repository.allocateRecipient("recipient", weighted, weighted.models)

        assertEquals(weighted.models.single(), selected)
        assertEquals(selected, repository.recipientAllocation("recipient", weighted.id))
    }

    @Test fun concurrentRecipientReservationsUseDistinctMembers() = runTest {
        val route = existing.copy(models = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B")))
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val first = ModelRouteGroupRepository(store)
        val second = ModelRouteGroupRepository(store)
        val group = first.get(route.id)!!

        val assignments = listOf(
            async { first.allocateRecipient("recipient-one", group, group.models) },
            async { second.allocateRecipient("recipient-two", group, group.models) },
        ).awaitAll()

        assertEquals(setOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B")), assignments.toSet())
    }

    @Test fun clearingSessionBindingAndDeletingGroupRemoveRecipientAllocations() = runTest {
        val route = existing.copy(models = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B")))
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val repository = ModelRouteGroupRepository(store)
        repository.allocateRecipient("session", route, route.models)
        repository.commitRecipientWinner("session", route.id, route.models.first())
        repository.bindSessionRoute("session", route.id)
        repository.bindSessionRoute("other-session", route.id)
        assertTrue(store.current.value.asMap().keys.any { it.name.startsWith("recipient_route_") })

        repository.clearSessionRouteAllocations("session")
        assertNull(repository.recipientAllocation("session", route.id))
        assertNull(repository.successfulRecipientAllocation("session", route.id))
        assertEquals(route.id, repository.routeForSession("other-session"))

        repository.allocateRecipient("other-session", route, route.models)
        repository.commitRecipientWinner("other-session", route.id, route.models.last())
        assertTrue(repository.delete(route.id))
        assertNull(repository.routeForSession("other-session"))
        assertNull(repository.successfulRecipientAllocation("other-session", route.id))
        assertFalse(store.current.value.asMap().keys.any { it.name.startsWith("recipient_route_") })
    }

    @Test fun deletingGroupBeforeWritePreventsStaleRecipientAndSessionBindings() = runTest {
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing))))
        val repository = ModelRouteGroupRepository(store)
        val group = requireNotNull(repository.get(existing.id))
        val member = group.models.single()
        val writes: List<suspend () -> Unit> = listOf(
            { repository.allocateRecipient("child", group, group.models) },
            { repository.bindRecipientAllocation("child", group.id, member) },
            { repository.commitRecipientRoute("child", group.id, member) },
            { repository.bindSessionRoute("child", group.id) },
        )
        val deleted = preferencesOf(groupsKey to "[]", membersKey to setOf("other"))
        for (write in writes) {
            store.current.value = preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(group)))
            store.beforeUpdate = { store.current.value = deleted }
            val failure = runCatching { write() }.exceptionOrNull()
            assertEquals(deleted, store.current.value)
            assertTrue(failure is IllegalStateException)
            assertEquals("MODEL_ROUTE_GROUP_REMOVED", failure?.message)
        }
        assertEquals(0, store.commits)
        store.beforeUpdate = null
        repository.bindSessionRoute("child", null)
        assertEquals(deleted, store.current.value)
    }

    @Test fun clearingRecipientReleasesItsShareWithoutMovingOtherBindings() = runTest {
        val route = existing.copy(models = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B")))
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val repository = ModelRouteGroupRepository(store)
        val first = repository.allocateRecipient("one", route, route.models)
        val second = repository.allocateRecipient("two", route, route.models)
        repository.commitRecipientWinner("two", route.id, second)
        repository.clearRecipientAllocation("two", route.id)
        assertNull(repository.successfulRecipientAllocation("two", route.id))
        repository.clearSessionRouteAllocations("two")
        assertEquals(second, ModelRouteGroupRepository(store).allocateRecipient("three", route, route.models))
        assertEquals(first, repository.recipientAllocation("one", route.id))
        assertNull(repository.recipientAllocation("two", route.id))
    }

    @Test fun failedRecipientCanBeReassignedAndThenRemainsBoundToReplacement() = runTest {
        val route = existing.copy(models = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B")))
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val repository = ModelRouteGroupRepository(store)
        val first = repository.allocateRecipient("recipient", route, route.models)
        val replacement = repository.allocateRecipient(
            "recipient",
            route,
            route.models,
            excluded = first,
            replaceExisting = true
        )

        assertEquals(ModelRouteMember("a", "A"), first)
        assertEquals(ModelRouteMember("b", "B"), replacement)
        assertEquals(replacement, repository.allocateRecipient("recipient", route, route.models))
    }

    @Test fun corruptConfigurationFailsReadsAndEveryMutationWithoutReplacingPreferences() = runTest {
        val invalid = listOf(
            "{broken",
            "{}",
            "null",
            "",
            "  ",
            """[{"id":"existing","name":"Original","models":[]}]""",
            """[{"id":"existing","name":"Original","models":[{"providerId":"provider"}]}]""",
        )
        for (raw in invalid) {
            val initial = preferencesOf(groupsKey to raw, membersKey to setOf("child"))
            val store = MemoryStore(initial)
            val repository = ModelRouteGroupRepository(store)
            val operations: List<suspend () -> Any?> = listOf(
                { repository.readState.first().getOrThrow() },
                { repository.snapshot() },
                { repository.get(existing.id) },
                { repository.create("New", models) },
                { repository.update(existing.id, "Changed", models) },
                { repository.delete(existing.id) },
            )
            for (operation in operations) {
                val failure = runCatching { operation() }.exceptionOrNull()
                assertTrue("Expected an explicit corrupt-data failure", failure is ModelRouteGroupDataException)
                assertEquals("MODEL_ROUTE_GROUP_DATA_INVALID", failure?.message)
                assertNotNull(failure?.cause)
                assertEquals(initial, store.current.value)
                assertEquals(0, store.commits)
            }
            store.current.value = preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing)))
            assertEquals(existing, repository.get(existing.id))
        }
    }

    @Test fun listSubscribersDoNotReceiveAnEmptyListForCorruptionAndRecoverAfterRepair() = runTest {
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing))))
        val repository = ModelRouteGroupRepository(store)
        val observed = mutableListOf<List<ModelRouteGroup>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.groups.collect { observed += it }
        }
        assertEquals(listOf(listOf(existing)), observed)
        store.current.value = preferencesOf(groupsKey to "{broken")
        yield()
        assertTrue(repository.readState.first().exceptionOrNull() is ModelRouteGroupDataException)
        assertEquals(listOf(listOf(existing)), observed)
        val repaired = existing.copy(name = "Repaired")
        store.current.value = preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(repaired)))
        yield()
        assertEquals(listOf(listOf(existing), listOf(repaired)), observed)
        assertEquals(listOf(repaired), repository.readState.first().getOrThrow())
    }

    @Test fun mutationsValidateTheCurrentTransactionInsteadOfAnEarlierSnapshot() = runTest {
        val operations: List<suspend (ModelRouteGroupRepository) -> Any?> = listOf(
            { it.create("New", models) },
            { it.update(existing.id, "Changed", models) },
            { it.delete(existing.id) },
        )
        for (operation in operations) {
            val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing))))
            val repository = ModelRouteGroupRepository(store)
            assertEquals(listOf(existing), repository.snapshot())
            val corrupt = preferencesOf(groupsKey to "{broken", membersKey to setOf("child"))
            store.beforeUpdate = { store.current.value = corrupt }
            val failure = runCatching { operation(repository) }.exceptionOrNull()
            assertTrue(failure is ModelRouteGroupDataException)
            assertEquals(corrupt, store.current.value)
            assertEquals(0, store.commits)
        }
    }

    @Test fun repositoriesSharingAStoreDoNotLoseConcurrentCreates() = runTest {
        val store = MemoryStore(emptyPreferences())
        val first = ModelRouteGroupRepository(store)
        val second = ModelRouteGroupRepository(store)
        val created = listOf(
            async { first.create("First", models) },
            async { second.create("Second", models) },
        ).awaitAll()
        assertEquals(created.toSet(), first.snapshot().toSet())
        assertEquals(2, store.commits)
    }

    @Test fun updatingRouteGroupClearsWinnerWithoutChangingRecipientAllocation() = runTest {
        val winner = ModelRouteMember("other", "other-model")
        val route = existing.copy(models = models + winner, strategy = ModelRouteStrategy.ORDERED)
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val repository = ModelRouteGroupRepository(store)
        repository.bindRecipientAllocation("session", route.id, models.single())
        assertEquals(true, repository.commitRecipientWinner("session", route.id, winner, expectedGroup = route))
        assertEquals(winner, repository.recipientAllocation("session", route.id))
        assertEquals(winner, repository.successfulRecipientAllocation("session", route.id))

        val reordered = route.copy(models = route.models.reversed())
        repository.update(reordered.id, reordered.name, reordered.models, reordered.strategy)
        assertEquals(false, repository.commitRecipientWinner("session", route.id, winner, expectedGroup = route))

        assertNull(repository.successfulRecipientAllocation("session", route.id))
        assertEquals(winner, repository.recipientAllocation("session", route.id))
    }

    @Test fun staleGroupSnapshotsRejectAllocationAndSessionRouteWrites() = runTest {
        val members = listOf(ModelRouteMember("a", "A"), ModelRouteMember("b", "B"))
        val route = existing.copy(models = members, strategy = ModelRouteStrategy.ROUND_ROBIN)
        val store = MemoryStore(preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(route))))
        val repository = ModelRouteGroupRepository(store)
        repository.bindRecipientAllocation("session", route.id, members.first())
        val reordered = route.copy(models = members.reversed())
        repository.update(reordered.id, reordered.name, reordered.models, reordered.strategy)
        val allocationFailure = runCatching {
            repository.allocateRecipient("late-allocation", route, members)
        }.exceptionOrNull()

        assertEquals("MODEL_ROUTE_GROUP_CHANGED", allocationFailure?.message)
        assertNull(repository.recipientAllocation("late-allocation", route.id))
        val routeFailure = runCatching { repository.bindSessionRoute("late-session", route) }.exceptionOrNull()
        assertEquals("MODEL_ROUTE_GROUP_CHANGED", routeFailure?.message)
        assertNull(repository.routeForSession("late-session"))
        assertEquals(false, repository.bindRecipientAllocation(
            "session", route.id, members.last(), expectedGroup = route,
        ))
        assertEquals(false, repository.commitRecipientRoute(
            "late-session", route.id, members.last(), expectedGroup = route,
        ))
        assertEquals(members.first(), repository.recipientAllocation("session", route.id))
        assertNull(repository.recipientAllocation("late-session", route.id))
        assertNull(repository.routeForSession("late-session"))
    }

    @Test fun missingIdsLeaveValidConfigurationUnchanged() = runTest {
        val initial = preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing)))
        val store = MemoryStore(initial)
        val repository = ModelRouteGroupRepository(store)
        assertTrue(runCatching { repository.update("missing", "Changed", models) }.isFailure)
        assertFalse(repository.delete("missing"))
        assertEquals(initial, store.current.value)
        assertEquals(existing, repository.get(existing.id))
    }

    @Test fun storageFailuresAndCancellationAreNotReportedAsInvalidJson() = runTest {
        val initial = preferencesOf(groupsKey to ModelRouteGroupCodec.encode(listOf(existing)))
        for (failure in listOf(IOException("injected write failure"), CancellationException("cancelled"))) {
            val store = MemoryStore(initial)
            store.beforeUpdate = { throw failure }
            val repository = ModelRouteGroupRepository(store)
            assertSame(failure, runCatching { repository.create("New", models) }.exceptionOrNull())
            assertEquals(initial, store.current.value)
            assertEquals(0, store.commits)
        }
        val failure = IOException("injected read failure")
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = kotlinx.coroutines.flow.flow { throw failure }
            override suspend fun updateData(
                transform: suspend (Preferences) -> Preferences
            ): Preferences = error("unexpected write")
        }
        assertSame(failure, runCatching { ModelRouteGroupRepository(store).snapshot() }.exceptionOrNull())
    }

    private class MemoryStore(initial: Preferences) : DataStore<Preferences> {
        val current = MutableStateFlow(initial)
        override val data: Flow<Preferences> = current
        private val mutex = Mutex()
        var commits = 0
        var beforeUpdate: (() -> Unit)? = null

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            yield()
            return mutex.withLock {
                beforeUpdate?.invoke()
                transform(current.value).also {
                    current.value = it
                    commits++
                }
            }
        }
    }
}
