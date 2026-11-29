package pl.aimasterpro.app.core

/**
 * Read-only, exact-run audit for MASTER diagnostics.
 *
 * It never merges evidence across task/run boundaries and never treats missing storage
 * as an empty result. A terminal queue status is cross-checked against the durable
 * AGENT_RESULT events before it is presented as a verified team outcome.
 */
object MasterRunAuditReport {
    enum class AgentOutcome { COMPLETED, FAILED, BLOCKED, NOT_REPORTED, INVALID }
    enum class Issue {
        QUEUE_UNAVAILABLE,
        HANDOFF_UNAVAILABLE,
        TASK_NOT_FOUND,
        RUN_MISMATCH,
        INVALID_ASSIGNMENT,
        UNASSIGNED_RESULT,
        DUPLICATE_RESULT,
        INVALID_RESULT_STATUS,
        UNASSIGNED_ACTIVITY,
        TERMINAL_TASK_MISSING_RESULTS,
        RUNNING_TASK_ALL_RESULTS_RECORDED,
        INVALID_HANDOFF_PARTICIPANT
    }

    data class AgentResult(
        val agentId: String,
        val outcome: AgentOutcome,
        val detail: String,
        val providerId: String,
        val model: String,
        val timestamp: Long
    )

    data class ActivityLine(
        val agentId: String,
        val operation: String,
        val status: String,
        val detail: String,
        val providerLabel: String,
        val timestamp: Long
    )

    data class HandoffLine(
        val id: String,
        val senderAgentId: String,
        val recipientAgentId: String,
        val state: AgentHandoffStore.State,
        val updatedAt: Long
    )

    data class Snapshot(
        val taskId: String,
        val runId: Int,
        val taskStatus: MasterTaskQueueStore.Status?,
        val taskTitle: String,
        val assignedAgentIds: List<String>,
        val agentResults: List<AgentResult>,
        val activity: List<ActivityLine>,
        val handoffs: List<HandoffLine>,
        val unresolvedHandoffs: Int?,
        val issues: Set<Issue>,
        val queueReadable: Boolean,
        val handoffsReadable: Boolean
    ) {
        val reportedAgents: Int get() = agentResults.count { it.outcome != AgentOutcome.NOT_REPORTED }
        val completedAgents: Int get() = agentResults.count { it.outcome == AgentOutcome.COMPLETED }
        val failedAgents: Int get() = agentResults.count { it.outcome == AgentOutcome.FAILED }
        val blockedAgents: Int get() = agentResults.count { it.outcome == AgentOutcome.BLOCKED }
        val missingAgents: Int get() = agentResults.count { it.outcome == AgentOutcome.NOT_REPORTED }
        val isConsistent: Boolean get() = queueReadable && issues.isEmpty()
        val isComplete: Boolean get() = isConsistent &&
            taskStatus in setOf(MasterTaskQueueStore.Status.COMPLETED,
                MasterTaskQueueStore.Status.FAILED, MasterTaskQueueStore.Status.BLOCKED) &&
            missingAgents == 0
    }

    fun build(
        queue: MasterTaskQueueStore.Snapshot,
        handoffs: AgentHandoffStore.Snapshot,
        taskId: String,
        runId: Int,
        eventLimit: Int = 40
    ): Snapshot {
        val issues = linkedSetOf<Issue>()
        if (queue.status != MasterTaskQueueStore.ReadStatus.AVAILABLE) {
            issues += Issue.QUEUE_UNAVAILABLE
            return Snapshot(taskId, runId, null, "", emptyList(), emptyList(), emptyList(),
                emptyList(), null, issues, queueReadable = false,
                handoffsReadable = handoffs.status == AgentHandoffStore.ReadStatus.AVAILABLE)
        }
        val task = queue.tasks.firstOrNull { it.id == taskId }
        if (task == null) {
            issues += Issue.TASK_NOT_FOUND
            return Snapshot(taskId, runId, null, "", emptyList(), emptyList(), emptyList(),
                emptyList(), null, issues, queueReadable = true,
                handoffsReadable = handoffs.status == AgentHandoffStore.ReadStatus.AVAILABLE)
        }
        if (runId <= 0 || task.runId != runId) issues += Issue.RUN_MISMATCH
        val assigned = task.assignedAgentIds
        if (assigned.isEmpty() || assigned.size > 8 || assigned.any { it.isBlank() } ||
            assigned.distinct().size != assigned.size) issues += Issue.INVALID_ASSIGNMENT

        val scopedResults = queue.events.filter {
            it.taskId == taskId && it.runId == runId && it.operation == "AGENT_RESULT"
        }.sortedWith(compareBy<MasterTaskQueueStore.Event> { it.timestamp }.thenBy { it.id })
        val resultByAgent = linkedMapOf<String, MasterTaskQueueStore.Event>()
        scopedResults.forEach { event ->
            val agentId = event.actor.removePrefix("agent:")
            if (!event.actor.startsWith("agent:") || agentId !in assigned) {
                issues += Issue.UNASSIGNED_RESULT
            } else if (resultByAgent.put(agentId, event) != null) {
                issues += Issue.DUPLICATE_RESULT
            }
            if (event.toStatus !in setOf("COMPLETED", "FAILED", "BLOCKED")) {
                issues += Issue.INVALID_RESULT_STATUS
            }
        }

        val results = assigned.map { agentId ->
            val event = resultByAgent[agentId]
            val outcome = when (event?.toStatus) {
                "COMPLETED" -> AgentOutcome.COMPLETED
                "FAILED" -> AgentOutcome.FAILED
                "BLOCKED" -> AgentOutcome.BLOCKED
                null -> AgentOutcome.NOT_REPORTED
                else -> AgentOutcome.INVALID
            }
            AgentResult(
                agentId = agentId,
                outcome = outcome,
                detail = event?.detail.orEmpty(),
                providerId = event?.providerId.orEmpty(),
                model = event?.model.orEmpty(),
                timestamp = event?.timestamp ?: 0L
            )
        }

        if (task.status in setOf(MasterTaskQueueStore.Status.COMPLETED, MasterTaskQueueStore.Status.FAILED) &&
            results.any { it.outcome == AgentOutcome.NOT_REPORTED }) {
            issues += Issue.TERMINAL_TASK_MISSING_RESULTS
        }
        if (task.status == MasterTaskQueueStore.Status.RUNNING &&
            results.isNotEmpty() && results.all { it.outcome != AgentOutcome.NOT_REPORTED }) {
            issues += Issue.RUNNING_TASK_ALL_RESULTS_RECORDED
        }

        val scopedActivity = queue.events.asSequence()
            .filter { it.taskId == taskId && it.runId == runId }
            .filter { it.operation in setOf("AGENT_PROGRESS", "AGENT_MESSAGE", "AGENT_TRACE") }
            .filter { it.actor.startsWith("agent:") }
            .sortedWith(compareBy<MasterTaskQueueStore.Event> { it.timestamp }.thenBy { it.id })
            .onEach { event ->
                if (event.actor.removePrefix("agent:") !in assigned) issues += Issue.UNASSIGNED_ACTIVITY
            }
            .takeLast(eventLimit.coerceIn(1, 200))
            .map { event ->
                ActivityLine(
                    agentId = event.actor.removePrefix("agent:"),
                    operation = event.operation,
                    status = event.toStatus,
                    detail = CommunicationLogSanitizer.sanitize(event.detail),
                    providerLabel = listOf(event.providerId, event.model).filter { it.isNotBlank() }.joinToString(" / "),
                    timestamp = event.timestamp
                )
            }.toList()

        val handoffsReadable = handoffs.status == AgentHandoffStore.ReadStatus.AVAILABLE
        if (!handoffsReadable) issues += Issue.HANDOFF_UNAVAILABLE
        val scopedHandoffs = if (handoffsReadable && task.runId == runId) {
            handoffs.messages.filter { it.taskId == taskId && it.runId == runId }
                .sortedWith(compareBy<AgentHandoffStore.Handoff> { it.updatedAt }.thenBy { it.id })
                .onEach {
                    if (it.senderAgentId !in assigned || it.recipientAgentId !in assigned) {
                        issues += Issue.INVALID_HANDOFF_PARTICIPANT
                    }
                }
                .takeLast(eventLimit.coerceIn(1, 200))
                .map { HandoffLine(it.id, it.senderAgentId, it.recipientAgentId, it.state, it.updatedAt) }
        } else emptyList()
        val unresolved = if (handoffsReadable) scopedHandoffs.count {
            it.state == AgentHandoffStore.State.PENDING || it.state == AgentHandoffStore.State.CLAIMED
        } else null

        return Snapshot(
            taskId = taskId,
            runId = runId,
            taskStatus = task.status,
            taskTitle = task.title,
            assignedAgentIds = assigned,
            agentResults = results,
            activity = scopedActivity,
            handoffs = scopedHandoffs,
            unresolvedHandoffs = unresolved,
            issues = issues,
            queueReadable = true,
            handoffsReadable = handoffsReadable
        )
    }
}
