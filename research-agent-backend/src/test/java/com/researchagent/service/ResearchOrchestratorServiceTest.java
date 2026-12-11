package com.researchagent.service;

import com.researchagent.model.dto.ResearchRequest;
import com.researchagent.model.dto.SubTopic;
import com.researchagent.model.entity.FollowUpExchange;
import com.researchagent.model.entity.ResearchSession;
import com.researchagent.model.entity.ResearchStep;
import com.researchagent.model.enums.ResearchStatus;
import com.researchagent.model.enums.StepType;
import com.researchagent.repository.LlmLogRepository;
import com.researchagent.repository.ResearchSessionRepository;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ResearchOrchestratorServiceTest {

    @Mock private LlmGateway llmGateway;
    @Mock private ResearchSessionRepository sessionRepo;
    @Mock private ResearchStreamingService streamService;
    @Mock private Executor researchTaskExecutor;
    @Mock private ResearchCancellationRegistry cancellationRegistry;
    @Mock private LlmLogRepository llmLogRepository;
    @org.mockito.Spy private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private ResearchOrchestratorService service;

    // ---------- createAndStart ----------

    @Test
    void createAndStart_shouldPersistSessionWithProcessingStatus() {
        // Given: a valid research request
        ResearchRequest request = new ResearchRequest();
        request.setTopic("AI in healthcare");

        UUID savedId = UUID.randomUUID();
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(invocation -> {
            ResearchSession s = invocation.getArgument(0);
            s.setId(savedId);
            return s;
        });

        // When
        ResearchSession session = service.createAndStart(request, "alice");

        // Then: session is persisted with PROCESSING status
        assertThat(session).isNotNull();
        assertThat(session.getId()).isEqualTo(savedId);
        assertThat(session.getStatus()).isEqualTo(ResearchStatus.PROCESSING);
        verify(sessionRepo).save(any(ResearchSession.class));
    }

    // ---------- getResearch ----------

    @Test
    void getResearch_shouldReturnSessionFromRepository() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(mockSession);

        // When
        ResearchSession result = service.getResearch(sessionId);

        assertThat(result).isNotNull();
        assertThat(result.getId()).isEqualTo(sessionId);
    }

    @Test
    void getResearch_shouldReturnNullWhenNotExists() {
        UUID nonExistentId = UUID.randomUUID();
        when(sessionRepo.findByIdWithSteps(nonExistentId)).thenReturn(null);

        ResearchSession result = service.getResearch(nonExistentId);
        assertThat(result).isNull();
    }

    // ---------- cancelResearch ----------

    @Test
    void cancelResearch_shouldAtomicallyPersistCancelledAndNotify() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        mockSession.setStatus(ResearchStatus.PROCESSING);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(mockSession));
        when(cancellationRegistry.cancel(eq(sessionId))).thenReturn(true);
        when(sessionRepo.markCancelledIfProcessing(any(UUID.class), any(LocalDateTime.class), eq("Cancelled by user"))).thenReturn(1);

        service.cancelResearch(sessionId);

        // CANCELLED is persisted with an atomic conditional update (only while still PROCESSING) — never a stale in-memory mutation.
        verify(sessionRepo).markCancelledIfProcessing(eq(sessionId), any(LocalDateTime.class), eq("Cancelled by user"));
        verify(streamService).sendProgress(eq(sessionId), eq("Research cancelled by user"));
    }

    @Test
    void cancelResearch_shouldPersistEvenWithoutInFlightHandle() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        mockSession.setStatus(ResearchStatus.PROCESSING);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(mockSession));
        // No live pipeline handle (e.g. the run just finished) — status is still persisted.
        when(cancellationRegistry.cancel(eq(sessionId))).thenReturn(false);

        service.cancelResearch(sessionId);

        verify(sessionRepo).markCancelledIfProcessing(eq(sessionId), any(LocalDateTime.class), eq("Cancelled by user"));
    }

    @Test
    void cancelResearch_shouldDoNothingForNonProcessingSessions() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        mockSession.setStatus(ResearchStatus.COMPLETED);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(mockSession));

        service.cancelResearch(sessionId);

        assertThat(mockSession.getStatus()).isEqualTo(ResearchStatus.COMPLETED);
        verify(cancellationRegistry, never()).cancel(any());
        verifyNoInteractions(streamService);
    }

    @Test
    void cancelResearch_shouldDoNothingForNullSession() {
        UUID nonExistentId = UUID.randomUUID();
        when(sessionRepo.findById(nonExistentId)).thenReturn(Optional.empty());

        service.cancelResearch(nonExistentId);

        verify(cancellationRegistry, never()).cancel(any());
        verifyNoInteractions(streamService);
    }

    // ---------- getHistoricalSessions / searchByTopic ----------

    @Test
    void getHistoricalSessions_shouldReturnPaginatedResults() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        ResearchSession s1 = createMockSession(id1, "Topic A");
        ResearchSession s2 = createMockSession(id2, "Topic B");
        PageImpl<ResearchSession> page = new PageImpl<>(List.of(s2, s1), PageRequest.of(0, 20), 2);
        when(sessionRepo.findOwnedByOrderByCreatedAtDesc(any(String.class), any(PageRequest.class))).thenReturn(page);

        var result = service.getHistoricalSessions("alice", PageRequest.of(0, 20));

        assertThat(result.getContent()).hasSize(2);
    }

    @Test
    void searchByTopic_shouldReturnMatchingSessions() {
        UUID id1 = UUID.randomUUID();
        ResearchSession s1 = createMockSession(id1, "Spring Boot testing");
        PageImpl<ResearchSession> page = new PageImpl<>(List.of(s1), PageRequest.of(0, 20), 1);
        when(sessionRepo.findByTopicContainingIgnoreCaseAndOwner(eq("testing"), any(String.class), any(PageRequest.class))).thenReturn(page);

        var result = service.searchByTopic("testing", "alice", PageRequest.of(0, 20));

        assertThat(result.getContent()).hasSize(1);
    }

    // ---------- submitFollowUp ----------

    @Test
    void submitFollowUp_shouldThrowExceptionForNonCompletedSession() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        mockSession.setStatus(ResearchStatus.PROCESSING);
        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(mockSession);

        assertThatThrownBy(() -> service.submitFollowUp(sessionId, "What?"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("completed sessions");
    }

    @Test
    void submitFollowUp_shouldThrowExceptionForNullSession() {
        UUID nonExistentId = UUID.randomUUID();
        when(sessionRepo.findByIdWithSteps(nonExistentId)).thenReturn(null);

        assertThatThrownBy(() -> service.submitFollowUp(nonExistentId, "What?"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("completed sessions");
    }

    @Test
    void submitFollowUp_shouldPersistExchangeOnAdoptedSessionWithFullContext() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = new ResearchSession();
        session.setId(sessionId);
        session.setStatus(ResearchStatus.COMPLETED);
        session.setTopic("Quantum computing");
        session.setFinalReport("# Quantum computing\nQubits are the basic unit...");

        // A prior exchange that must appear in the prompt as conversation context
        FollowUpExchange prior = new FollowUpExchange();
        prior.setQuestion("What is a qubit?");
        prior.setAnswer("A qubit is the quantum analogue of a bit.");
        session.addFollowUp(prior);

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(llmGateway.complete(eq(sessionId), anyString(), anyString(), eq(ResearchOrchestratorService.TEMP_FOLLOWUP)))
            .thenReturn("Superposition lets a qubit hold 0 and 1 at once.");
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(inv -> inv.getArgument(0));

        FollowUpExchange result = service.submitFollowUp(sessionId, "What is superposition?");

        // The returned exchange is the stored one (id + timestamp populated)
        assertThat(result.getId()).isNotNull();
        assertThat(result.getQuestion()).isEqualTo("What is superposition?");
        assertThat(result.getAnswer()).isEqualTo("Superposition lets a qubit hold 0 and 1 at once.");
        assertThat(result.getCreatedAt()).isNotNull();

        // The prompt carries topic, report AND the prior Q&A transcript
        org.mockito.ArgumentCaptor<String> userMsg = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(llmGateway).complete(eq(sessionId), anyString(), userMsg.capture(), eq(ResearchOrchestratorService.TEMP_FOLLOWUP));
        String prompt = userMsg.getValue();
        assertThat(prompt).contains("Quantum computing")
            .contains("Qubits are the basic unit")
            .contains("What is a qubit?")
            .contains("A qubit is the quantum analogue of a bit.")
            .contains("What is superposition?");

        // The exchange was persisted on the session that was saved (adopted instance)
        org.mockito.ArgumentCaptor<ResearchSession> saved = org.mockito.ArgumentCaptor.forClass(ResearchSession.class);
        verify(sessionRepo).save(saved.capture());
        assertThat(saved.getValue().getFollowUps()).hasSize(2);
        assertThat(saved.getValue().getFollowUps().get(1)).isSameAs(result);
    }

    @Test
    void submitFollowUp_shouldNotSaveWhenLlmCallFails() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = new ResearchSession();
        session.setId(sessionId);
        session.setStatus(ResearchStatus.COMPLETED);
        session.setTopic("Quantum computing");
        session.setFinalReport("# Quantum computing");

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(llmGateway.complete(eq(sessionId), anyString(), anyString(), eq(ResearchOrchestratorService.TEMP_FOLLOWUP)))
            .thenThrow(new RuntimeException("LLM down"));

        assertThatThrownBy(() -> service.submitFollowUp(sessionId, "What?"))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Failed to process follow-up");

        verify(sessionRepo, never()).save(any(ResearchSession.class));
        assertThat(session.getFollowUps()).isEmpty();
    }

    // ---------- deleteSession ----------

    @Test
    void deleteSession_shouldDeleteNonProcessingSessions() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(mockSession);

        ResearchSession result = service.deleteSession(sessionId);

        assertThat(result).isNotNull();
        verify(sessionRepo).deleteById(sessionId);
    }

    @Test
    void deleteSession_shouldReturnNullForNonExistentSessions() {
        UUID nonExistentId = UUID.randomUUID();
        when(sessionRepo.findByIdWithSteps(nonExistentId)).thenReturn(null);

        ResearchSession result = service.deleteSession(nonExistentId);
        assertThat(result).isNull();
    }

    @Test
    void deleteSession_shouldThrowForProcessingSessions() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession mockSession = new ResearchSession();
        mockSession.setId(sessionId);
        mockSession.setStatus(ResearchStatus.PROCESSING);
        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(mockSession);

        assertThatThrownBy(() -> service.deleteSession(sessionId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Cannot delete a processing research session");
    }

    // ---------- deleteSessionsInBulk ----------

    @Test
    void deleteSessionsInBulk_shouldDeleteAllValidSessions() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        ResearchSession s1 = createMockSession(id1, "Topic A");
        ResearchSession s2 = createMockSession(id2, "Topic B");

        // ONE batched read for the whole batch (post-review-hardening B7) — not per-id findById.
        when(sessionRepo.findAllById(List.of(id1, id2))).thenReturn(List.of(s1, s2));

        List<ResearchSession> result = service.deleteSessionsInBulk(List.of(id1, id2));

        assertThat(result).hasSize(2);
        // One atomic multi-delete of the whole validated batch (Mongo has no per-row rollback)
        verify(sessionRepo).deleteAllById(List.of(id1, id2));
        verify(sessionRepo, never()).findByIdWithSteps(any(UUID.class));
    }

    @Test
    void deleteSessionsInBulk_shouldThrowWhenAnySessionIsProcessing() {
        UUID validId = UUID.randomUUID();
        UUID processingId = UUID.randomUUID();
        ResearchSession validSession = createMockSession(validId, "Topic A");
        validSession.setStatus(ResearchStatus.COMPLETED);
        ResearchSession processingSession = new ResearchSession();
        processingSession.setId(processingId);
        processingSession.setStatus(ResearchStatus.PROCESSING);

        when(sessionRepo.findAllById(List.of(validId, processingId))).thenReturn(List.of(validSession, processingSession));

        assertThatThrownBy(() -> service.deleteSessionsInBulk(List.of(validId, processingId)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Cannot delete session");

        verify(sessionRepo, never()).deleteAllById(anyList());
    }

    @Test
    void deleteSessionsInBulk_shouldThrowWhenAnySessionNotFound() {
        UUID validId = UUID.randomUUID();
        UUID notFoundId = UUID.randomUUID();
        ResearchSession validSession = createMockSession(validId, "Topic A");

        // findAllById simply omits the missing id — the batched read is the single validation source.
        when(sessionRepo.findAllById(List.of(validId, notFoundId))).thenReturn(List.of(validSession));

        assertThatThrownBy(() -> service.deleteSessionsInBulk(List.of(validId, notFoundId)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Cannot delete session");

        verify(sessionRepo, never()).deleteAllById(anyList());
    }

    // ---------- resume (FAILED / CANCELLED sessions) ----------

    @Test
    void resumeResearch_shouldThrowWhenClaimFails() {
        UUID sessionId = UUID.randomUUID();
        when(sessionRepo.markResumableIfTerminal(eq(sessionId), any(LocalDateTime.class))).thenReturn(0);

        assertThatThrownBy(() -> service.resumeResearch(sessionId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not in a resumable state");

        // No pipeline work may start when the atomic claim is lost.
        verify(cancellationRegistry, never()).register(any(UUID.class));
    }

    @Test
    void resumeResearch_shouldClaimTerminalSessionAndHandOffToAsyncPipeline() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Topic A");
        session.setStatus(ResearchStatus.PROCESSING);

        when(sessionRepo.markResumableIfTerminal(eq(sessionId), any(LocalDateTime.class))).thenReturn(1);
        // First call (claim read-back) returns the session; second call (async start) returns null → clean abort.
        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session, null);
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);

        ResearchSession result = service.resumeResearch(sessionId);

        assertThat(result).isSameAs(session);
        verify(cancellationRegistry).unregister(sessionId, handle);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoverPlan_shouldParseStoredBreakdownStep() {
        ResearchSession session = new ResearchSession();
        session.addStep(breakdownStep("""
                {"topic":"T","subTopics":[
                  {"id":1,"title":"Alpha","description":"d1","searchQueries":["q1"]},
                  {"id":2,"title":"Beta","description":"","searchQueries":[]}
                ]}"""));

        List<SubTopic> plan = (List<SubTopic>) ReflectionTestUtils.invokeMethod(service, "recoverPlan", session);

        assertThat(plan).hasSize(2);
        assertThat(plan.get(0).title()).isEqualTo("Alpha");
        assertThat(plan.get(1).title()).isEqualTo("Beta");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoverPlan_shouldReturnEmptyWhenBreakdownMissingOrUnparseable() {
        ResearchSession noBreakdown = new ResearchSession();
        noBreakdown.addStep(step(StepType.SUBTOPIC, 1, "COMPLETED", "note"));

        ResearchSession badJson = new ResearchSession();
        badJson.addStep(breakdownStep("this is not json"));

        assertThat((List<SubTopic>) ReflectionTestUtils.invokeMethod(service, "recoverPlan", noBreakdown)).isEmpty();
        assertThat((List<SubTopic>) ReflectionTestUtils.invokeMethod(service, "recoverPlan", badJson)).isEmpty();
    }

    @Test
    void upsertSubTopicStep_shouldUpdateExistingStepInPlace() {
        ResearchSession session = new ResearchSession();
        ResearchStep existing = step(StepType.SUBTOPIC, 1, "FAILED", null);
        session.addStep(existing);

        ReflectionTestUtils.invokeMethod(service, "upsertSubTopicStep", session, 1, "COMPLETED", "new note");

        assertThat(session.getSteps()).hasSize(1);
        assertThat(existing.getStatus()).isEqualTo("COMPLETED");
        assertThat(existing.getContent()).isEqualTo("new note");
    }

    @Test
    void upsertSubTopicStep_shouldAppendWhenAbsent() {
        ResearchSession session = new ResearchSession();

        ReflectionTestUtils.invokeMethod(service, "upsertSubTopicStep", session, 2, "COMPLETED", "note");

        assertThat(session.getSteps()).hasSize(1);
        assertThat(session.getSteps().get(0).getType()).isEqualTo(StepType.SUBTOPIC);
        assertThat(session.getSteps().get(0).getOrderIndex()).isEqualTo(2);
    }

    @Test
    void processResumeAsync_shouldReuseCompletedSubTopicAndGenerateReport() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[{"id":1,"title":"Alpha","description":"d","searchQueries":["q"]}]}"""));
        String note = "Findings about Alpha.\n\n## Sources\n- Some Title — https://example.com/a";
        session.addStep(step(StepType.SUBTOPIC, 1, "COMPLETED", note));

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(java.util.Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);
        when(llmGateway.streamComplete(eq(sessionId), anyString(), anyString(), anyDouble()))
            .thenReturn(Flux.just("# Final Report"));

        service.processResumeAsync(sessionId);

        // The reused sub-topic must not trigger any research LLM call; the report stream completes the session.
        verify(llmGateway, never()).completeStructured(any(UUID.class), anyString(), anyString(), anyDouble(), any(Class.class));
        assertThat(session.getStatus()).isEqualTo(ResearchStatus.COMPLETED);
        assertThat(session.getFinalReport()).isEqualTo("# Final Report");
    }

    @Test
    void processResumeAsync_shouldRereearchFailedSubTopicInPlace() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[
                  {"id":1,"title":"Alpha","description":"d","searchQueries":["q"]},
                  {"id":2,"title":"Beta","description":"d","searchQueries":["q"]}
                ]}"""));
        session.addStep(step(StepType.SUBTOPIC, 1, "COMPLETED", "Alpha note.\n\n## Sources\n- A — https://a.example/1"));
        ResearchStep failedBeta = step(StepType.SUBTOPIC, 2, "FAILED", null);
        session.addStep(failedBeta);

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(java.util.Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "defaultMaxIterations", 1);
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);
        // Only the failed sub-topic (Beta) needs research; Alpha is reused.
        com.researchagent.model.dto.ResearchRoundNote betaNote = new com.researchagent.model.dto.ResearchRoundNote(
                List.of("Beta findings."),
                List.of(new com.researchagent.model.dto.ResearchRoundNote.SourceRef("B", "https://b.example/2")),
                List.of());
        when(llmGateway.completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class)))
            .thenReturn(betaNote);
        when(llmGateway.streamComplete(eq(sessionId), anyString(), anyString(), anyDouble()))
            .thenReturn(Flux.just("# Final Report"));

        service.processResumeAsync(sessionId);

        // The failed step is updated IN PLACE at its original orderIndex — no duplicate steps.
        assertThat(session.getSteps()).anySatisfy(s -> {
            if (s.getType() == StepType.SUBTOPIC && s.getOrderIndex() == 2) {
                assertThat(s.getStatus()).isEqualTo("COMPLETED");
                assertThat(s.getContent()).contains("Beta findings");
            }
        });
        long betaSteps = session.getSteps().stream()
                .filter(s -> s.getType() == StepType.SUBTOPIC && s.getOrderIndex() == 2).count();
        assertThat(betaSteps).isEqualTo(1);
        // Beta was researched exactly once (single round).
        verify(llmGateway, times(1)).completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class));
        assertThat(session.getStatus()).isEqualTo(ResearchStatus.COMPLETED);
    }

    @Test
    void processResumeAsync_shouldReplayTheStoredRoundDepth_andStreamRoundCounters() {
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        // The document records the depth the plan was built with; the configured default must not win.
        session.setMaxRounds(3);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[
                  {"id":1,"title":"Alpha","description":"d","searchQueries":["q"]},
                  {"id":2,"title":"Beta","description":"d","searchQueries":["q"]}
                ]}"""));
        session.addStep(step(StepType.SUBTOPIC, 1, "COMPLETED", "Alpha note.\n\n## Sources\n- A — https://a.example/1"));
        session.addStep(step(StepType.SUBTOPIC, 2, "FAILED", null));

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(java.util.Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "defaultMaxIterations", 1);
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);

        // Round 1 already cites three pages (coverage met) but still leaves a gap, so a chase round is due.
        com.researchagent.model.dto.ResearchRoundNote gapped = new com.researchagent.model.dto.ResearchRoundNote(java.util.List.of(
                "Beta finding one, long enough to be substantive about the withdrawn feature set.",
                "Beta finding two, also substantive and supported by the sources listed below.",
                "Beta finding three, adding more length so the coverage threshold is clearly satisfied."),
                java.util.List.of(new com.researchagent.model.dto.ResearchRoundNote.SourceRef("One", "https://b.example/1"),
                        new com.researchagent.model.dto.ResearchRoundNote.SourceRef("Two", "https://b.example/2"),
                        new com.researchagent.model.dto.ResearchRoundNote.SourceRef("Three", "https://b.example/3")),
                java.util.List.of("Was the feature reinstated in the following release?"));
        // Round 2 reads a new page and closes the gap, so the sub-topic finishes after two rounds of three.
        com.researchagent.model.dto.ResearchRoundNote closed = new com.researchagent.model.dto.ResearchRoundNote(java.util.List.of(
                "The changelog says the feature was reinstated in the following release."),
                java.util.List.of(new com.researchagent.model.dto.ResearchRoundNote.SourceRef("Changelog", "https://b.example/4")),
                java.util.List.of("none"));
        when(llmGateway.completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class)))
            .thenReturn(gapped, closed);
        when(llmGateway.streamComplete(eq(sessionId), anyString(), anyString(), anyDouble()))
            .thenReturn(Flux.just("# Final Report"));

        service.processResumeAsync(sessionId);

        // The re-researched sub-topic honours the stored depth, so the UI sees the round counter advancing.
        verify(streamService).sendProgress(eq(sessionId), eq("Resuming: reusing completed research on Alpha"));
        verify(streamService).sendProgress(eq(sessionId), eq("Researching: Beta (round 1/3)"));
        verify(streamService).sendProgress(eq(sessionId), eq("Researching: Beta (round 2/3)"));
        verify(streamService, never()).sendProgress(eq(sessionId), eq("Researching: Beta (round 3/3)"));
        verify(llmGateway, times(2)).completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class));
        assertThat(session.getMaxRounds()).isEqualTo(3);
        assertThat(session.getStatus()).isEqualTo(ResearchStatus.COMPLETED);
    }

    // ---------- helpers ----------

    private ResearchStep step(StepType type, int orderIndex, String status, String content) {
        ResearchStep s = new ResearchStep();
        s.setType(type);
        s.setOrderIndex(orderIndex);
        s.setStatus(status);
        s.setContent(content);
        return s;
    }

    // ---------- wall-clock budget (post-review-hardening B6 / spec: "A session has a wall-clock budget") ----------

    @Test
    void processResumeAsync_budgetAlreadyExhausted_endsCancelledWithReasonWithoutResearch() {
        // Spec scenario: a run past app.research.max-session-duration ends CANCELLED-with-a-reason
        // (never FAILED) so resume's markResumableIfTerminal can continue it later.
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[
                  {"id":1,"title":"Alpha","description":"d","searchQueries":["q"]}
                ]}"""));
        session.addStep(step(StepType.SUBTOPIC, 1, "FAILED", null));

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        // A negative budget = the deadline was already passed when the run started.
        ReflectionTestUtils.setField(service, "maxSessionDuration", java.time.Duration.ofSeconds(-1));

        service.processResumeAsync(sessionId);

        // No research happened at all, and the run ended as a budget CANCELLED carrying its reason.
        verify(llmGateway, never()).completeStructured(any(UUID.class), anyString(), anyString(), anyDouble(), any(Class.class));
        verify(llmGateway, never()).streamComplete(any(UUID.class), anyString(), anyString(), anyDouble());
        verify(sessionRepo).markCancelledIfProcessing(eq(sessionId), any(LocalDateTime.class),
                argThat(reason -> reason != null && reason.contains("wall-clock budget")));
    }

    @Test
    void researchRound_budgetExhaustedMidSubTopic_cancelsInsteadOfRunningTheNextRound() {
        // Spec scenario, round-level: "When the pipeline checks its NEXT ROUND" — the budget must be
        // enforced inside researchOneSubTopic's round loop (design.md §5: "checks elapsed time at the
        // same place it checks round counts"), not only between sub-topics. Round 1 burns the budget;
        // round 2 must never start and the session must end CANCELLED, not run to completion.
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        session.setMaxRounds(2);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[
                  {"id":1,"title":"Alpha","description":"d","searchQueries":["q"]}
                ]}"""));
        session.addStep(step(StepType.SUBTOPIC, 1, "FAILED", null));

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        // 30ms budget; round 1's LLM call burns 120ms of it, so the deadline has passed by round 2.
        ReflectionTestUtils.setField(service, "maxSessionDuration", java.time.Duration.ofMillis(30));
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);
        com.researchagent.model.dto.ResearchRoundNote shortNote = new com.researchagent.model.dto.ResearchRoundNote(
                List.of("Too short to be covered."),
                List.of(new com.researchagent.model.dto.ResearchRoundNote.SourceRef("A", "https://a.example/1")),
                List.of("What about the rest?"));
        when(llmGateway.completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class)))
                .thenAnswer(inv -> {
                    Thread.sleep(120);
                    return shortNote;
                });

        service.processResumeAsync(sessionId);

        // Exactly ONE round ran — the budget stopped the loop before round 2's LLM call.
        verify(llmGateway, times(1)).completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class));
        verify(sessionRepo).markCancelledIfProcessing(eq(sessionId), any(LocalDateTime.class),
                argThat(reason -> reason != null && reason.contains("wall-clock budget")));
    }

    // ---------- coverage thresholds are config (spec: "Coverage heuristic is operator-tunable") ----------

    @Test
    void coverageThresholds_minSourcesLoweredToTwo_twoSourceNoteIsCoveredAndStopsAfterRoundOne() {
        // Spec scenario: with app.research.coverage.min-sources: 2, a note citing 2 URLs is covered
        // (with no open questions) WITHOUT recompiling — the sub-topic stops after a single round.
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = resumeSessionWithOneFailedSubTopic(sessionId);
        ReflectionTestUtils.setField(service, "minSourcesForCoverage", 2);
        ReflectionTestUtils.setField(service, "defaultMaxIterations", 2);
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);
        when(llmGateway.completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class)))
                .thenReturn(longNoteWithSources(2));
        when(llmGateway.streamComplete(eq(sessionId), anyString(), anyString(), anyDouble()))
                .thenReturn(Flux.just("# Final Report"));

        service.processResumeAsync(sessionId);

        verify(llmGateway, times(1)).completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class));
    }

    @Test
    void coverageThresholds_defaultThree_twoSourceNoteIsNotCovered_andIterationContinues() {
        // Same note under the default min-sources: 3 is NOT covered — iteration must keep going
        // (open questions notwithstanding) up to the requested depth. The dial is real config.
        UUID sessionId = UUID.randomUUID();
        ResearchSession session = resumeSessionWithOneFailedSubTopic(sessionId);
        ReflectionTestUtils.setField(service, "defaultMaxIterations", 2);
        ReflectionTestUtils.setField(service, "qualityEvalEnabled", false);
        when(llmGateway.completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class)))
                .thenReturn(longNoteWithSources(2));
        when(llmGateway.streamComplete(eq(sessionId), anyString(), anyString(), anyDouble()))
                .thenReturn(Flux.just("# Final Report"));

        service.processResumeAsync(sessionId);

        verify(llmGateway, times(2)).completeStructured(eq(sessionId), anyString(), anyString(), anyDouble(), eq(com.researchagent.model.dto.ResearchRoundNote.class));
    }

    /** A PROCESSING session with a 1-sub-topic plan whose only sub-topic step is FAILED (re-research due). */
    private ResearchSession resumeSessionWithOneFailedSubTopic(UUID sessionId) {
        ResearchSession session = createMockSession(sessionId, "Test topic");
        session.setStatus(ResearchStatus.PROCESSING);
        session.addStep(breakdownStep("""
                {"topic":"Test topic","subTopics":[
                  {"id":1,"title":"Alpha","description":"d","searchQueries":["q"]}
                ]}"""));
        session.addStep(step(StepType.SUBTOPIC, 1, "FAILED", null));

        when(sessionRepo.findByIdWithSteps(sessionId)).thenReturn(session);
        when(sessionRepo.findById(sessionId)).thenReturn(Optional.of(session));
        ResearchCancellationRegistry.CancellationHandle handle = mock(ResearchCancellationRegistry.CancellationHandle.class);
        when(cancellationRegistry.register(sessionId)).thenReturn(handle);
        when(sessionRepo.save(any(ResearchSession.class))).thenAnswer(inv -> inv.getArgument(0));
        return session;
    }

    /**
     * A round note that clears min-note-length (>= 400 chars) citing exactly {@code n} distinct URLs
     * and reports no open questions — so ONLY the min-sources dial decides coverage for it.
     */
    private com.researchagent.model.dto.ResearchRoundNote longNoteWithSources(int n) {
        StringBuilder findings = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            findings.append("Finding line ").append(i)
                    .append(" that pads the note well past the four-hundred-character coverage floor ")
                    .append("so the length half of the heuristic is satisfied regardless of the dial.\n");
        }
        List<com.researchagent.model.dto.ResearchRoundNote.SourceRef> sources = new java.util.ArrayList<>();
        for (int i = 1; i <= n; i++) {
            sources.add(new com.researchagent.model.dto.ResearchRoundNote.SourceRef("Src" + i, "https://example.com/" + i));
        }
        return new com.researchagent.model.dto.ResearchRoundNote(List.of(findings.toString()), sources, List.of("none"));
    }

    private ResearchStep breakdownStep(String content) {
        return step(StepType.BREAKDOWN, 0, "COMPLETED", content);
    }

    private ResearchSession createMockSession(UUID id, String topic) {
        ResearchSession session = new ResearchSession();
        try {
            java.lang.reflect.Field idField = ResearchSession.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(session, id);
            java.lang.reflect.Field topicField = ResearchSession.class.getDeclaredField("topic");
            topicField.setAccessible(true);
            topicField.set(session, topic);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return session;
    }
}
