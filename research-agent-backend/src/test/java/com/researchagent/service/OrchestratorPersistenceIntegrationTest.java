package com.researchagent.service;

import com.researchagent.model.dto.QualityEvalResult;
import com.researchagent.model.dto.ResearchRequest;
import com.researchagent.model.dto.ResearchRoundNote;
import com.researchagent.model.dto.ResearchRoundNote.SourceRef;
import com.researchagent.model.dto.SubTopic;
import com.researchagent.model.entity.LLMLogs;
import com.researchagent.model.entity.ResearchSession;
import com.researchagent.model.enums.ResearchStatus;
import com.researchagent.model.enums.StepType;
import com.researchagent.repository.LlmLogRepository;
import com.researchagent.repository.ResearchSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Full-context regression test for the research pipeline's persistence behavior.
 *
 * <p>Runs the REAL orchestrator (including its {@code @Async} proxy) against REAL Spring Data MongoDB on the
 * local test database, with a mocked {@link LlmGateway}. With embedded steps every save() is a whole-document
 * replace, so this guards that repeated incremental saves never duplicate or drop step entries — exactly 4
 * steps with unique sequential order indexes after a full run. The earlier unit tests (mocked repository)
 * cannot catch this; only a real persistence environment can.</p>
 */
@SpringBootTest
class OrchestratorPersistenceIntegrationTest {

    @Autowired
    private ResearchOrchestratorService orchestrator;

    @Autowired
    private ResearchSessionRepository sessionRepo;

    @Autowired
    private LlmLogRepository llmLogRepository;

    @MockitoBean
    private LlmGateway llmGateway;

    /** The test database persists across runs on the local MongoDB — start each test from a clean slate. */
    @BeforeEach
    void cleanDatabase() {
        sessionRepo.deleteAll();
        llmLogRepository.deleteAll();
    }

    // ---------- post-review-hardening B9: owner-scoped history + delete cascade against real Mongo ----------

    @Test
    void ownedHistory_includesOwnAndLegacyUnowned_excludesForeign_newestFirst() {
        ResearchSession mine = new ResearchSession();
        mine.setTopic("mine old");
        mine.setOwner("alice");
        mine.setStatus(ResearchStatus.COMPLETED);
        mine.setCreatedAt(LocalDateTime.now().minusDays(2));

        ResearchSession legacy = new ResearchSession(); // no owner field at all — pre-ownership document
        legacy.setTopic("legacy unowned");
        legacy.setStatus(ResearchStatus.COMPLETED);
        legacy.setCreatedAt(LocalDateTime.now().minusDays(1));

        ResearchSession foreign = new ResearchSession();
        foreign.setTopic("bob's");
        foreign.setOwner("bob");
        foreign.setStatus(ResearchStatus.COMPLETED);
        foreign.setCreatedAt(LocalDateTime.now());

        sessionRepo.saveAll(List.of(mine, legacy, foreign));

        var page = sessionRepo.findOwnedByOrderByCreatedAtDesc("alice",
                org.springframework.data.domain.PageRequest.of(0, 20));

        // $in: [username, null] is the load-bearing clause: matches the owner AND missing-field docs.
        assertEquals(2, page.getTotalElements());
        assertEquals(List.of("legacy unowned", "mine old"),
                page.getContent().stream().map(ResearchSession::getTopic).toList());
    }

    @Test
    void deleteSession_removesItsLlmLogs() {
        ResearchSession session = new ResearchSession();
        session.setTopic("cascade target");
        session.setStatus(ResearchStatus.COMPLETED);
        ResearchSession saved = sessionRepo.save(session);
        final UUID sessionId = saved.getId();

        LLMLogs log1 = new LLMLogs();
        log1.setSessionId(sessionId);
        log1.setPrompt("p1");
        log1.setCreatedAt(LocalDateTime.now());
        LLMLogs log2 = new LLMLogs();
        log2.setSessionId(sessionId);
        log2.setPrompt("p2");
        log2.setCreatedAt(LocalDateTime.now());
        LLMLogs other = new LLMLogs(); // a different session's logs must survive
        other.setSessionId(UUID.randomUUID());
        other.setPrompt("other");
        other.setCreatedAt(LocalDateTime.now());
        llmLogRepository.saveAll(List.of(log1, log2, other));

        ResearchSession deleted = orchestrator.deleteSession(sessionId);

        assertNotNull(deleted);
        assertTrue(sessionRepo.findById(sessionId).isEmpty());
        // Only the cascade target's records are gone; the other session's log survives.
        assertTrue(llmLogRepository.findAll().stream()
                        .noneMatch(l -> sessionId.equals(l.getSessionId())),
                "deleted session's llm_logs must be gone");
        assertEquals(1, llmLogRepository.count(), "unrelated session's llm_logs must survive");
    }

    /** Planning (breakdown) output: a typed list of 2 sub-topics per the planner's structured-output schema. */
    private static List<SubTopic> breakdownPlan() {
        return List.of(
                new SubTopic(1, "Alpha", "alpha scope", List.of("alpha query")),
                new SubTopic(2, "Beta", "beta scope", List.of("beta query")));
    }

    /** Research note: >400 chars and 3 captured sources → coverage met after a single round. */
    private static ResearchRoundNote researchNote() {
        return new ResearchRoundNote(
                List.of("The topic has been investigated across multiple independent sources. Sources agree on the core facts, with minor differences in emphasis; cross-checking several of them confirms the central claims and provides concrete examples, dates, and figures that support each assertion made here."),
                List.of(new SourceRef("Source One", "http://source1.example.com/a"),
                        new SourceRef("Source Two", "http://source2.example.com/b"),
                        new SourceRef("Source Three", "http://source3.example.com/c")),
                List.of("none"));
    }

    @Test
    void fullResearchFlow_persistsEveryStepWithoutDuplicateKeyViolation() throws InterruptedException {
        // Arrange: a session document as created by createAndStart (PROCESSING, started).
        // The UUID is generated in the entity constructor; save it and read the id back.
        ResearchSession session = new ResearchSession();
        session.setTopic("Integration persistence check");
        session.setStatus(ResearchStatus.PROCESSING);
        sessionRepo.save(session);
        UUID sessionId = session.getId();

        // LLM stubs per phase (temperatures match the service constants: planning 0.3 / research 0.7 / synthesis 0.4)
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), any(ParameterizedTypeReference.class)))
                .thenReturn(breakdownPlan());
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.7), eq(ResearchRoundNote.class)))
                .thenReturn(researchNote());
        // Quality eval gate (also uses planning temperature 0.3 but with Class<QualityEvalResult> type)
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), eq(QualityEvalResult.class)))
                .thenReturn(new QualityEvalResult(8, 8, 8, 8, 9, true, List.of(), List.of()));
        when(llmGateway.streamComplete(any(UUID.class), anyString(), anyString(), eq(0.4)))
                .thenReturn(reactor.core.publisher.Flux.just("# Final Report\n", "Body text."));

        // Act: real @Async execution on the research executor
        ResearchRequest request = new ResearchRequest();
        request.setTopic("Integration persistence check");
        request.setSubTopicCount(2);
        request.setMaxIterations(1);
        orchestrator.processResearchAsync(sessionId, request);

        // Poll until the async run settles (max 60s; mocked LLM → should finish in well under that)
        ResearchStatus status = ResearchStatus.PROCESSING;
        long deadline = System.currentTimeMillis() + 60_000;
        while ((status == ResearchStatus.PROCESSING || status == ResearchStatus.PENDING) && System.currentTimeMillis() < deadline) {
            Thread.sleep(250);
            status = sessionRepo.findById(sessionId).orElseThrow().getStatus();
        }

        // Assert: completed, and exactly 5 embedded steps with unique order indexes (no duplicates)
        // Steps: BREAKDOWN(0), SUBTOPIC Alpha(1), SUBTOPIC Beta(2), QUALITY_EVAL(3), FINAL_REPORT(4)
        assertEquals(ResearchStatus.COMPLETED, status, "research run must complete without persistence errors");
        ResearchSession finished = sessionRepo.findByIdWithSteps(sessionId);
        List<Integer> orderIndexes = finished.getSteps().stream()
                .map(step -> step.getOrderIndex())
                .sorted()
                .toList();
        assertTrue(orderIndexes.equals(List.of(0,1,2,3,4)), "unexpected steps: " + finished.getSteps().stream().map(s -> s.getType() + "@" + s.getOrderIndex()).toList());
        assertEquals(List.of(0, 1, 2, 3, 4), orderIndexes, "order indexes must be sequential and unique");
        assertNotNull(finished.getFinalReport());
        assertTrue(finished.getFinalReport().contains("Final Report"));
    }

    /**
     * Cancelling a running pipeline must persist CANCELLED atomically (the conditional updateFirst, which also
     * proves UUID parameters bind correctly) and stop all further work — no report generation after cancel.
     */
    @Test
    void cancelMidPipeline_persistsCancelledAtomically_andStopsRun() throws InterruptedException {
        ResearchSession session = new ResearchSession();
        session.setTopic("Cancel mid-pipeline check");
        session.setStatus(ResearchStatus.PROCESSING);
        sessionRepo.save(session);
        UUID sessionId = session.getId();

        AtomicInteger researchCalls = new AtomicInteger();
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), any(ParameterizedTypeReference.class)))
                .thenReturn(breakdownPlan());
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.7), eq(ResearchRoundNote.class))).thenAnswer(inv -> {
            if (researchCalls.incrementAndGet() == 1) {
                // User cancels while the first research LLM call is in flight.
                orchestrator.cancelResearch(sessionId);
            }
            return researchNote();
        });

        ResearchRequest request = new ResearchRequest();
        request.setTopic("Cancel mid-pipeline check");
        request.setSubTopicCount(2);
        request.setMaxIterations(1);
        orchestrator.processResearchAsync(sessionId, request);

        // Poll until the run settles (cancellation lands fast — no report generation after it).
        ResearchStatus status = ResearchStatus.PROCESSING;
        long deadline = System.currentTimeMillis() + 60_000;
        while ((status == ResearchStatus.PROCESSING || status == ResearchStatus.PENDING) && System.currentTimeMillis() < deadline) {
            Thread.sleep(250);
            status = sessionRepo.findById(sessionId).orElseThrow().getStatus();
        }

        assertEquals(ResearchStatus.CANCELLED, status, "cancelling a running pipeline must persist CANCELLED");
        ResearchSession cancelled = sessionRepo.findByIdWithSteps(sessionId);
        assertEquals("Cancelled by user", cancelled.getFinalReport());
        // Only the BREAKDOWN step was persisted before the cancel; no sub-topic or report work followed.
        assertTrue(cancelled.getSteps().stream()
                .anyMatch(s -> s.getOrderIndex() == 0 && s.getType() == StepType.BREAKDOWN));
        assertEquals(1, cancelled.getSteps().size(), "no steps may be written after the cancel signal: " +
                cancelled.getSteps().stream().map(s -> s.getType() + "@" + s.getOrderIndex()).toList());
    }

    /**
     * Resuming a CANCELLED session must recover the plan from the stored BREAKDOWN step (no new planning LLM
     * call), reuse the completed sub-topic verbatim (no research LLM call for it), re-research only the
     * missing one IN PLACE, and finish with a normal quality gate + report — no duplicate steps.
     */
    @Test
    void resumeCancelledSession_reusesCompletedSubTopic_andCompletes() throws InterruptedException {
        ResearchSession session = new ResearchSession();
        session.setTopic("Resume after cancel check");
        session.setStatus(ResearchStatus.PROCESSING);
        sessionRepo.save(session);
        UUID sessionId = session.getId();

        AtomicInteger planningCalls = new AtomicInteger();
        AtomicInteger researchCalls = new AtomicInteger();
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), any(ParameterizedTypeReference.class)))
                .thenAnswer(inv -> {
                    planningCalls.incrementAndGet();
                    return breakdownPlan();
                });
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.7), eq(ResearchRoundNote.class)))
                .thenAnswer(inv -> {
                    if (researchCalls.incrementAndGet() == 2) {
                        // User cancels while the second sub-topic's research call is in flight.
                        orchestrator.cancelResearch(sessionId);
                    }
                    return researchNote();
                });

        // Run 1: Alpha completes, cancel lands during Beta's research → CANCELLED with one completed sub-topic step.
        ResearchRequest request = new ResearchRequest();
        request.setTopic("Resume after cancel check");
        request.setSubTopicCount(2);
        request.setMaxIterations(1);
        orchestrator.processResearchAsync(sessionId, request);
        assertSettlesTo(sessionId, ResearchStatus.CANCELLED);

        ResearchSession cancelled = sessionRepo.findByIdWithSteps(sessionId);
        assertEquals(2, cancelled.getSteps().size(), "expected BREAKDOWN + one completed SUBTOPIC before cancel: "
                + cancelled.getSteps().stream().map(s -> s.getType() + "@" + s.getOrderIndex()).toList());
        int researchCallsBeforeResume = researchCalls.get(); // Alpha (run 1) + Beta's cancelled in-flight call

        // Run 2 (resume): research now succeeds; the plan must be recovered from the stored breakdown.
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), eq(QualityEvalResult.class)))
                .thenReturn(new QualityEvalResult(8, 8, 8, 8, 9, true, List.of(), List.of()));
        when(llmGateway.streamComplete(any(UUID.class), anyString(), anyString(), eq(0.4)))
                .thenReturn(reactor.core.publisher.Flux.just("# Final Report\n", "Body text."));

        ResearchSession resumed = orchestrator.resumeResearch(sessionId);
        assertEquals(ResearchStatus.PROCESSING, resumed.getStatus());
        assertSettlesTo(sessionId, ResearchStatus.COMPLETED);

        // No new planning call — the plan came from the stored BREAKDOWN step.
        assertEquals(1, planningCalls.get(), "resume must recover the plan without a new LLM breakdown");
        // Alpha was researched in run 1 and reused on resume; only Beta was re-researched (one new call).
        assertEquals(researchCallsBeforeResume + 1, researchCalls.get(),
                "resume must reuse the completed sub-topic and research only the missing one");

        ResearchSession finished = sessionRepo.findByIdWithSteps(sessionId);
        List<Integer> orderIndexes = finished.getSteps().stream().map(s -> s.getOrderIndex()).sorted().toList();
        assertEquals(List.of(0, 1, 2, 3, 4), orderIndexes, "no duplicate steps after resume: "
                + finished.getSteps().stream().map(s -> s.getType() + "@" + s.getOrderIndex()).toList());
        assertTrue(finished.getSteps().stream().anyMatch(s -> s.getType() == StepType.SUBTOPIC && s.getOrderIndex() == 2
                && "COMPLETED".equals(s.getStatus())), "Beta step must be updated in place at orderIndex 2");
        assertNotNull(finished.getFinalReport());
        assertTrue(finished.getFinalReport().contains("Final Report"));
    }

    /**
     * Resuming a FAILED session (total research failure) must re-research every sub-topic from the recovered
     * plan and complete normally — the failure report is cleared by the atomic claim.
     */
    @Test
    void resumeFailedSession_rereearchesAllSubTopics_andCompletes() throws InterruptedException {
        ResearchSession session = new ResearchSession();
        session.setTopic("Resume after failure check");
        session.setStatus(ResearchStatus.PROCESSING);
        sessionRepo.save(session);
        UUID sessionId = session.getId();

        // Run 1: every research attempt fails → total failure → FAILED.
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), any(ParameterizedTypeReference.class)))
                .thenReturn(breakdownPlan());
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.7), eq(ResearchRoundNote.class)))
                .thenThrow(new IllegalStateException("simulated research outage"));

        ResearchRequest request = new ResearchRequest();
        request.setTopic("Resume after failure check");
        request.setSubTopicCount(2);
        request.setMaxIterations(1);
        orchestrator.processResearchAsync(sessionId, request);
        assertSettlesTo(sessionId, ResearchStatus.FAILED);

        // Run 2 (resume): research now succeeds for both sub-topics.
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.7), eq(ResearchRoundNote.class)))
                .thenReturn(researchNote());
        when(llmGateway.completeStructured(any(UUID.class), anyString(), anyString(), eq(0.3), eq(QualityEvalResult.class)))
                .thenReturn(new QualityEvalResult(8, 8, 8, 8, 9, true, List.of(), List.of()));
        when(llmGateway.streamComplete(any(UUID.class), anyString(), anyString(), eq(0.4)))
                .thenReturn(reactor.core.publisher.Flux.just("# Final Report\n", "Body text."));

        orchestrator.resumeResearch(sessionId);
        assertSettlesTo(sessionId, ResearchStatus.COMPLETED);

        ResearchSession finished = sessionRepo.findByIdWithSteps(sessionId);
        List<Integer> orderIndexes = finished.getSteps().stream().map(s -> s.getOrderIndex()).sorted().toList();
        assertEquals(List.of(0, 1, 2, 3, 4), orderIndexes, "no duplicate steps after resume: "
                + finished.getSteps().stream().map(s -> s.getType() + "@" + s.getOrderIndex()).toList());
        assertTrue(finished.getSteps().stream().noneMatch(s -> "FAILED".equals(s.getStatus())), "failed markers must be replaced in place");
        assertNotNull(finished.getFinalReport());
        assertTrue(finished.getFinalReport().contains("Final Report"), "failure report must be cleared by the claim");
    }

    /** Poll the real database until the session reaches the expected terminal status (max 90s). */
    private void assertSettlesTo(UUID sessionId, ResearchStatus expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000;
        ResearchStatus status = sessionRepo.findById(sessionId).orElseThrow().getStatus();
        while (status == ResearchStatus.PROCESSING || status == ResearchStatus.PENDING) {
            if (System.currentTimeMillis() > deadline) {
                org.junit.jupiter.api.Assertions.fail("session did not settle to " + expected + "; stuck at " + status);
            }
            Thread.sleep(250);
            status = sessionRepo.findById(sessionId).orElseThrow().getStatus();
        }
        assertEquals(expected, status, "session must settle to the expected terminal status");
    }

    /**
     * Follow-up exchanges are embedded in the session document: two submits must round-trip through a real
     * save/reload in chronological order, and the second prompt must carry the first exchange as context.
     */
    @Test
    void followUps_roundTripThroughSessionDocument() {
        ResearchSession session = new ResearchSession();
        session.setTopic("Follow-up persistence check");
        session.setStatus(ResearchStatus.COMPLETED);
        session.setFinalReport("# Report\nSome findings.");
        sessionRepo.save(session);
        UUID sessionId = session.getId();

        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(llmGateway.complete(any(UUID.class), anyString(), anyString(), eq(ResearchOrchestratorService.TEMP_FOLLOWUP)))
                .thenAnswer(inv -> {
                    if (calls.incrementAndGet() == 2) {
                        // The second prompt must contain the first exchange's Q and A
                        String prompt = inv.getArgument(2);
                        assertTrue(prompt.contains("first question"), "second prompt must include the prior question: " + prompt);
                        assertTrue(prompt.contains("answer 1"), "second prompt must include the prior answer: " + prompt);
                    }
                    return "answer " + calls.get();
                });

        orchestrator.submitFollowUp(sessionId, "first question");
        orchestrator.submitFollowUp(sessionId, "second question");

        ResearchSession reloaded = sessionRepo.findByIdWithSteps(sessionId);
        assertEquals(2, reloaded.getFollowUps().size(), "both exchanges must be embedded in the document");
        assertEquals("first question", reloaded.getFollowUps().get(0).getQuestion());
        assertEquals("answer 1", reloaded.getFollowUps().get(0).getAnswer());
        assertEquals("second question", reloaded.getFollowUps().get(1).getQuestion());
        assertEquals("answer 2", reloaded.getFollowUps().get(1).getAnswer());
        assertNotNull(reloaded.getFollowUps().get(0).getId());
        assertNotNull(reloaded.getFollowUps().get(0).getCreatedAt());

        // The dedicated thread accessor returns the stored list in order
        assertEquals(List.of("first question", "second question"),
                orchestrator.getFollowUps(sessionId).stream()
                        .map(com.researchagent.model.entity.FollowUpExchange::getQuestion)
                        .toList());
    }
}
