package org.jbnu.jdevops.jcodeportallogin.service

import org.jbnu.jdevops.jcodeportallogin.entity.Assignment
import org.jbnu.jdevops.jcodeportallogin.entity.AssignmentLifecycleStatus
import org.jbnu.jdevops.jcodeportallogin.entity.AssignmentScheduleStatus
import org.jbnu.jdevops.jcodeportallogin.entity.Course
import org.jbnu.jdevops.jcodeportallogin.entity.WorkspaceOperationAction
import org.jbnu.jdevops.jcodeportallogin.entity.WorkspaceOperationTarget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.ExchangeStrategies
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.time.LocalDateTime

class WorkspaceJobQueueProtocolTest {
    private val operationStore = mock(WorkspaceOperationStore::class.java)
    private val protocols = mutableListOf<String?>()

    private fun reconciler(response: String, jobQueueEnabled: Boolean = true): WorkspaceReconciler {
        val generator = WebClient.builder().exchangeFunction { request ->
            protocols += request.headers().getFirst("X-Workspace-Batch-Protocol")
            Mono.just(
                ClientResponse.create(HttpStatus.OK, ExchangeStrategies.withDefaults())
                    .header("Content-Type", "application/json")
                    .body(response)
                    .build()
            )
        }.build()
        return WorkspaceReconciler(
            operationStore,
            mock(WorkspaceAccessPolicy::class.java),
            mock(GeneratorContractVerifier::class.java),
            ClosedAssignmentAccess { false },
            generator,
            1,
            5,
            null,
            jobQueueEnabled
        )
    }

    private val course = Course(
        id = 1, name = "Algorithms", infrastructureKey = "alg", year = 2026, term = 2,
        professor = "Professor", clss = 1, vnc = false, workspaceRuntimeEnabled = true,
        workspacePolicyRevision = 7, courseKey = "course-key"
    )

    private val assignment = Assignment(
        id = 8, course = course, name = "Sorting", description = null,
        workspaceKey = "assignment-8", dirName = "assignment-8",
        lifecycleStatus = AssignmentLifecycleStatus.ACTIVE,
        scheduleStatus = AssignmentScheduleStatus.CLOSED,
        kickoffDate = LocalDateTime.now().minusDays(1),
        deadlineDate = LocalDateTime.now().minusSeconds(1)
    )

    private val operation = ClaimedWorkspaceOperation(
        11, WorkspaceOperationTarget.ASSIGNMENT, assignment.id,
        WorkspaceOperationAction.ARCHIVE_FINAL_SUBMISSION, null, null,
        "00000000-0000-0000-0000-000000000011", 1
    )

    private fun finalizeReady() {
        `when`(operationStore.claimNext()).thenReturn(operation)
        `when`(operationStore.loadAssignment(assignment.id)).thenReturn(assignment)
        `when`(operationStore.courseMembershipMutationsSettled(course.id)).thenReturn(true)
        `when`(operationStore.activeCourseJcodesReconciled(course.id, assignment.id, 7)).thenReturn(true)
        `when`(operationStore.loadAssignmentJcodes(assignment.id, false)).thenReturn(emptyList())
    }

    @Test
    fun `queued final archive is polled when the generator says`() {
        finalizeReady()

        reconciler("""{"completed":false,"queued":true,"retry_after_seconds":30}""").reconcile()

        assertEquals(listOf<String?>("2"), protocols)
        verify(operationStore).defer(operation, 30)
        verify(operationStore, never()).markSucceeded(operation, null)
    }

    @Test
    fun `finished final archive job completes the operation`() {
        finalizeReady()
        val result = mapOf("finalized" to true, "completed" to true, "processed" to 3, "total" to 3)

        reconciler("""{"finalized":true,"completed":true,"processed":3,"total":3}""").reconcile()

        verify(operationStore).markSucceeded(operation, result)
        verify(operationStore, never()).defer(operation, 3)
    }

    @Test
    fun `retry hints are clamped and batches keep the short poll`() {
        finalizeReady()

        reconciler("""{"completed":false,"retry_after_seconds":86400}""").reconcile()
        reconciler("""{"completed":false}""").reconcile()

        verify(operationStore).defer(operation, 300)
        verify(operationStore).defer(operation, 3)
    }

    @Test
    fun `disabling the job queue falls back to inline batches`() {
        finalizeReady()

        reconciler("""{"completed":false}""", jobQueueEnabled = false).reconcile()

        assertEquals(listOf<String?>("1"), protocols)
        verify(operationStore).defer(operation, 3)
        verify(operationStore, never()).defer(operation, 30)
    }
}
