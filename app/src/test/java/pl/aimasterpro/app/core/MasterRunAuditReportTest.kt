package pl.aimasterpro.app.core

import org.junit.Assert.*
import org.junit.Test

class MasterRunAuditReportTest {
    private val task = MasterTaskQueueStore.Task(
        id = "task-123456", title = "Audyt agentów", objective = "Sprawdź współpracę zespołu",
        assignedAgentIds = listOf("lead-agent", "review-agent"), dependencies = emptyList(),
        priority = 2, status = MasterTaskQueueStore.Status.COMPLETED,
        currentStep = "Zakończono", createdAt = 10L, updatedAt = 40L, runId = 3
    )

    private fun event(
        agent: String, status: String, id: String = "event-$agent",
        taskId: String = task.id, runId: Int = 3, at: Long = 20L
    ) = MasterTaskQueueStore.Event(
        id = id, taskId = taskId, actor = "agent:$agent", operation = "AGENT_RESULT",
        fromStatus = "RUNNING", toStatus = status, detail = "Raport $agent",
        timestamp = at, providerId = "groq", model = "openai/gpt-oss-20b", runId = runId
    )

    private fun queue(
        status: MasterTaskQueueStore.ReadStatus = MasterTaskQueueStore.ReadStatus.AVAILABLE,
        tasks: List<MasterTaskQueueStore.Task> = listOf(task),
        events: List<MasterTaskQueueStore.Event> = listOf(
            event("lead-agent", "COMPLETED"), event("review-agent", "COMPLETED", at = 30L)
        )
    ) = MasterTaskQueueStore.Snapshot(status, tasks, events)

    private fun handoffs(
        status: AgentHandoffStore.ReadStatus = AgentHandoffStore.ReadStatus.AVAILABLE,
        messages: List<AgentHandoffStore.Handoff> = emptyList()
    ) = AgentHandoffStore.Snapshot(status, messages)

    @Test fun exactRunWithAllAgentResultsIsCompleteAndConsistent() {
        val result = MasterRunAuditReport.build(queue(), handoffs(), task.id, 3)
        assertTrue(result.isConsistent)
        assertTrue(result.isComplete)
        assertEquals(2, result.reportedAgents)
        assertEquals(2, result.completedAgents)
        assertEquals(0, result.missingAgents)
    }

    @Test fun missingResultOnTerminalTaskIsAnIntegrityIssue() {
        val result = MasterRunAuditReport.build(
            queue(events = listOf(event("lead-agent", "COMPLETED"))), handoffs(), task.id, 3
        )
        assertFalse(result.isConsistent)
        assertFalse(result.isComplete)
        assertEquals(1, result.missingAgents)
        assertTrue(MasterRunAuditReport.Issue.TERMINAL_TASK_MISSING_RESULTS in result.issues)
    }

    @Test fun queueUnavailableIsNotReportedAsAnEmptySuccessfulRun() {
        val result = MasterRunAuditReport.build(
            queue(status = MasterTaskQueueStore.ReadStatus.UNAVAILABLE), handoffs(), task.id, 3
        )
        assertFalse(result.queueReadable)
        assertFalse(result.isConsistent)
        assertTrue(MasterRunAuditReport.Issue.QUEUE_UNAVAILABLE in result.issues)
        assertEquals(0, result.agentResults.size)
    }

    @Test fun runIdMismatchDoesNotReuseResultsFromAnotherExecution() {
        val result = MasterRunAuditReport.build(queue(), handoffs(), task.id, 2)
        assertTrue(MasterRunAuditReport.Issue.RUN_MISMATCH in result.issues)
        assertEquals(2, result.missingAgents)
        assertFalse(result.isComplete)
    }

    @Test fun resultFromUnassignedAgentIsRejected() {
        val result = MasterRunAuditReport.build(
            queue(events = listOf(event("lead-agent", "COMPLETED"),
                event("review-agent", "COMPLETED", at = 30L),
                event("intruder-agent", "COMPLETED", id = "event-intruder"))),
            handoffs(), task.id, 3
        )
        assertTrue(MasterRunAuditReport.Issue.UNASSIGNED_RESULT in result.issues)
        assertFalse(result.isConsistent)
    }

    @Test fun duplicateAgentResultIsReportedAsConflict() {
        val result = MasterRunAuditReport.build(
            queue(events = listOf(event("lead-agent", "COMPLETED"),
                event("lead-agent", "FAILED", id = "event-duplicate", at = 21L),
                event("review-agent", "COMPLETED", at = 30L))),
            handoffs(), task.id, 3
        )
        assertTrue(MasterRunAuditReport.Issue.DUPLICATE_RESULT in result.issues)
        assertFalse(result.isConsistent)
    }

    @Test fun unsupportedResultStateIsNeverCountedAsCompleted() {
        val result = MasterRunAuditReport.build(
            queue(events = listOf(event("lead-agent", "RUNNING"),
                event("review-agent", "COMPLETED", at = 30L))),
            handoffs(), task.id, 3
        )
        assertTrue(MasterRunAuditReport.Issue.INVALID_RESULT_STATUS in result.issues)
        assertEquals(MasterRunAuditReport.AgentOutcome.INVALID, result.agentResults.first().outcome)
    }

    @Test fun handoffsAreScopedToExactTaskAndRunAndUnresolvedAreCounted() {
        val rows = listOf(
            AgentHandoffStore.Handoff("handoff-001", task.id, 3, "lead-agent", "review-agent",
                "Przeanalizuj wynik", AgentHandoffStore.State.PENDING, 10L, 15L),
            AgentHandoffStore.Handoff("handoff-002", task.id, 2, "lead-agent", "review-agent",
                "Stary przebieg", AgentHandoffStore.State.CLAIMED, 11L, 16L),
            AgentHandoffStore.Handoff("handoff-003", "other-task-123", 3, "lead-agent", "review-agent",
                "Inne zadanie", AgentHandoffStore.State.CLAIMED, 12L, 17L)
        )
        val result = MasterRunAuditReport.build(queue(), handoffs(messages = rows), task.id, 3)
        assertEquals(1, result.handoffs.size)
        assertEquals(1, result.unresolvedHandoffs)
    }

    @Test fun unavailableHandoffStoreIsExplicitAndUnknownNotZero() {
        val result = MasterRunAuditReport.build(
            queue(), handoffs(status = AgentHandoffStore.ReadStatus.UNAVAILABLE), task.id, 3
        )
        assertFalse(result.handoffsReadable)
        assertNull(result.unresolvedHandoffs)
        assertTrue(MasterRunAuditReport.Issue.HANDOFF_UNAVAILABLE in result.issues)
    }

    @Test fun activityTraceIsScopedToExactTaskAndRun() {
        val rows = listOf(
            MasterTaskQueueStore.Event("trace-current", task.id, "agent:lead-agent", "AGENT_PROGRESS",
                "RUNNING", "REQUESTING", "Bieżące żądanie", 25L, providerId = "groq", model = "gpt-oss", runId = 3),
            MasterTaskQueueStore.Event("trace-old-run", task.id, "agent:lead-agent", "AGENT_PROGRESS",
                "RUNNING", "COMPLETED", "Poprzedni przebieg", 26L, runId = 2),
            MasterTaskQueueStore.Event("trace-other-task", "other-task-123", "agent:lead-agent", "AGENT_PROGRESS",
                "RUNNING", "FAILED", "Inne zadanie", 27L, runId = 3)
        )
        val result = MasterRunAuditReport.build(queue(events = listOf(
            event("lead-agent", "COMPLETED"), event("review-agent", "COMPLETED", at = 30L)
        ) + rows), handoffs(), task.id, 3)
        assertEquals(1, result.activity.size)
        assertEquals("Bieżące żądanie", result.activity.single().detail)
        assertEquals("groq / gpt-oss", result.activity.single().providerLabel)
    }

    @Test fun handoffWithUnassignedParticipantIsAnIntegrityIssue() {
        val row = AgentHandoffStore.Handoff("handoff-004", task.id, 3, "lead-agent", "outsider-agent",
            "Niepoprawne przekazanie", AgentHandoffStore.State.PENDING, 10L, 15L)
        val result = MasterRunAuditReport.build(queue(), handoffs(messages = listOf(row)), task.id, 3)
        assertTrue(MasterRunAuditReport.Issue.INVALID_HANDOFF_PARTICIPANT in result.issues)
        assertFalse(result.isConsistent)
    }

    @Test fun completedResultsCannotMasqueradeAsAStillRunningTask() {
        val running = task.copy(status = MasterTaskQueueStore.Status.RUNNING)
        val result = MasterRunAuditReport.build(queue(tasks = listOf(running)), handoffs(), task.id, 3)
        assertTrue(MasterRunAuditReport.Issue.RUNNING_TASK_ALL_RESULTS_RECORDED in result.issues)
        assertFalse(result.isConsistent)
    }
}
