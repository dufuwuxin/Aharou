package com.aharou.feature.agent.domain.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScheduledRunRequestTest {
    @Test fun snapshotRoundTripsPromptAndRoute() {
        val request = ScheduledRunRequest(
            taskId = "task",
            taskName = "name",
            prompt = "line 1\nline 2",
            targetSessionId = "session",
            workspacePath = "/workspace",
        )

        assertEquals(request, ScheduledRunSnapshot.decode(ScheduledRunSnapshot.encode(request)))
    }

    @Test fun malformedOrLegacyPendingPromptIsRejected() {
        assertNull(ScheduledRunSnapshot.decode("plain prompt"))
        assertNull(ScheduledRunSnapshot.decode("aharou-scheduled-run-v1:{}"))
    }
}
