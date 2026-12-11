package com.researchagent.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.researchagent.model.dto.FollowUpExchangeDTO;
import com.researchagent.model.dto.FollowUpRequest;
import com.researchagent.model.dto.ResearchRequest;
import com.researchagent.model.dto.QualityEvalResult;
import com.researchagent.model.dto.ResearchRoundNote;
import com.researchagent.model.dto.SubTopic;
import com.researchagent.model.entity.FollowUpExchange;
import com.researchagent.model.entity.ResearchSession;
import com.researchagent.model.entity.ResearchStep;
import com.researchagent.model.enums.ResearchStatus;
import com.researchagent.model.enums.StepType;
import com.researchagent.repository.LlmLogRepository;
import com.researchagent.repository.ResearchSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.scheduling.annotation.Async;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ResearchOrchestratorService {

    private static final Logger log = LoggerFactory.getLogger(ResearchOrchestratorService.class);

    /** Per-stage sampling temperatures (tuned for local LLMs): planning/synthesis want determinism, research wants breadth. */
    public static final double TEMP_PLANNING = 0.3;
    public static final double TEMP_RESEARCH = 0.7;
    public static final double TEMP_SYNTHESIS = 0.4;
    /** Follow-up answers must stay grounded in the report — same low-creativity regime as planning. */
    public static final double TEMP_FOLLOWUP = 0.3;

    /** Retry policy for individual LLM calls: 1 initial attempt + 2 retries with short backoff. */
    private static final int MAX_LLM_ATTEMPTS = 3;
    private static final long RETRY_BACKOFF_MILLIS = 500;

    /**
     * Coverage heuristic defaults — a sub-topic counts as covered once its note cites at least
     * {@code min-sources} distinct URLs and is at least {@code min-note-length} chars long. Both are
     * deployment-tunable via {@code app.research.coverage.*} (openspec/changes/post-review-hardening
     * B5); the stop rule that combines coverage with open questions is described once, in
     * openspec/changes/honest-round-iteration/.
     */
    static final int DEFAULT_MIN_SOURCES_FOR_COVERAGE = 3;
    static final int DEFAULT_MIN_NOTE_LENGTH_FOR_COVERAGE = 400;

    /**
     * Hard ceilings on the per-request research knobs. A caller asking for 200 sub-topics would otherwise
     * get 200 sequential multi-round LLM searches (hours of work and a Mongo document that grows with it).
     * Kept in sync with the jakarta {@code @Max} annotations on {@link ResearchRequest}, which reject
     * out-of-range values with 400 before the pipeline starts; these constants are the service-side clamp
     * for direct callers (openspec/changes/bounded-research-params).
     */
    private static final int MAX_SUBTOPICS = 10;
    private static final int MAX_ROUNDS = 6;
    private static final int DEFAULT_SUBTOPIC_COUNT = 5;

    /** Fallback for the iterative research rounds when the request does not specify maxIterations. */
    @Value("${app.research.default-max-iterations:3}")
    private int defaultMaxIterations;

    /** Coverage thresholds backing {@link #isCovered} — field-initialized to the documented defaults. */
    @Value("${app.research.coverage.min-sources:3}")
    private int minSourcesForCoverage = DEFAULT_MIN_SOURCES_FOR_COVERAGE;

    @Value("${app.research.coverage.min-note-length:400}")
    private int minNoteLengthForCoverage = DEFAULT_MIN_NOTE_LENGTH_FOR_COVERAGE;

    /**
     * Per-RUN wall-clock budget (openspec/changes/post-review-hardening B6): the deadline is computed
     * when a pipeline starts and checked where round counts are checked — before each sub-topic AND
     * before each research round ({@code researchOneSubTopic}). A run past it ends as a resumable
     * CANCELLED (not FAILED) so {@code resume} can continue. The stale-session sweeper stays crash
     * recovery; this is the honest "I decided to stop" path.
     */
    @Value("${app.research.max-session-duration:PT30M}")
    private Duration maxSessionDuration = Duration.ofMinutes(30);

    /** Quality gate: run a structured LLM evaluation before final report generation. */
    @Value("${app.research.quality-eval.enabled:true}")
    private boolean qualityEvalEnabled = true;

    /** Minimum overall score (0-10) to pass the quality gate without supplementary research. */
    @Value("${app.research.quality-eval.min-score:6}")
    private int qualityEvalMinScore = 6;

    private final LlmGateway llmGateway;
    private final ObjectMapper objectMapper;
    private final ResearchSessionRepository sessionRepo;
    private final ResearchStreamingService streamService;
    private final Executor researchTaskExecutor;
    private final ResearchCancellationRegistry cancellationRegistry;
    private final LlmLogRepository llmLogRepository;

    public ResearchOrchestratorService(LlmGateway llmGateway, ObjectMapper objectMapper,
                                       ResearchSessionRepository sessionRepo,
                                       ResearchStreamingService streamService,
                                       @org.springframework.beans.factory.annotation.Qualifier("researchTaskExecutor") Executor researchTaskExecutor,
                                       ResearchCancellationRegistry cancellationRegistry,
                                       LlmLogRepository llmLogRepository) {
        this.llmGateway = llmGateway;
        this.objectMapper = objectMapper;
        this.sessionRepo = sessionRepo;
        this.streamService = streamService;
        this.researchTaskExecutor = researchTaskExecutor;
        this.cancellationRegistry = cancellationRegistry;
        this.llmLogRepository = llmLogRepository;
    }

    /**
     * Create a ResearchSession synchronously and kick off the async research process.
     *
     * <p>{@code owner} is the authenticated principal's username (see
     * {@link com.researchagent.controller.ResearchController}); it is stored lowercased to match the
     * {@code sub} claim written by {@link com.researchagent.security.JwtService} and gates every later
     * per-session endpoint. The requested research depth is persisted on the document so a later resume
     * re-runs failed sub-topics with the same budget instead of the configured default.</p>
     */
    public ResearchSession createAndStart(ResearchRequest request, String owner) {
        // Create and persist the session synchronously. Steps are embedded in the document, so later
        // saves write the whole session (session + steps) as one atomic replace.
        ResearchSession session = new ResearchSession();
        session.setTopic(request.getTopic());
        session.setStatus(ResearchStatus.PROCESSING);
        session.setOwner(owner != null ? owner.trim().toLowerCase() : null);
        session.setSubTopicCount(clampSubTopicCount(request.getSubTopicCount()));
        session.setMaxRounds(clampMaxRounds(request.getMaxIterations()));
        LocalDateTime now = LocalDateTime.now();
        session.setCreatedAt(now);
        session.setUpdatedAt(now);

        sessionRepo.save(session);

        log.info("Created research session: {} (owner {})", session.getId(), session.getOwner());
        return session;
    }

    /** Clamp a requested sub-topic count into {@code 1..MAX_SUBTOPICS}; null means "use the default". */
    private int clampSubTopicCount(Integer requested) {
        if (requested == null) {
            return DEFAULT_SUBTOPIC_COUNT;
        }
        return Math.max(1, Math.min(MAX_SUBTOPICS, requested));
    }

    /** Clamp a requested round count into {@code 1..MAX_ROUNDS}; null means "use the configured default". */
    private int clampMaxRounds(Integer requested) {
        if (requested == null) {
            return Math.max(1, Math.min(MAX_ROUNDS, defaultMaxIterations));
        }
        return Math.max(1, Math.min(MAX_ROUNDS, requested));
    }

    // ==================== PROMPTS ====================

    private static final String RESEARCH_ROUND_PROMPT = """
            You are a meticulous web researcher inside an automated research pipeline. You have two tools:
            `search` (web search) and `read_url` (fetches full page content). Follow this method for the assigned sub-topic:

            1. Run searches for EVERY provided query, plus useful variants you judge necessary.
            2. Choose results from DIFFERENT independent sources — prefer authoritative domains (official documentation,
               standards bodies, .gov/.edu institutions, reputable publications). Avoid multiple pages from a single site.
            3. Fetch the full content of at least 3 distinct relevant pages with `read_url` before writing findings —
               search snippets alone are not sufficient evidence.
            4. Pay attention to recency where it matters (note dates/versions) and to anything you could NOT verify
               or that conflicts across sources.
            5. If a search returns "No results from any backend", do NOT retry that query or close variants — the tool
               has already escalated through every available engine; continue with the information you have instead.

            Then report your research note with exactly these three parts — nothing else:

            1. Findings — specific, factual key findings as bullet points; attribute important claims inline like (source: <domain>).
            2. Sources Consulted — one entry per page you ACTUALLY read, formatted "- Title — https://full/url" (list at least 3).
            3. Open Questions — gaps, conflicts or follow-up searches that remain. Write "None" if coverage is complete.
            """;

    private static final String RESEARCH_FOLLOWUP_PROMPT = """
            You are a meticulous web researcher continuing an in-progress investigation. You have two tools:
            `search` (web search) and `read_url` (fetches full page content).

            The research notes for the assigned sub-topic so far are provided in your message, including any open questions.
            Fill ONLY the gaps: run additional targeted searches and page reads that answer the open questions or verify
            conflicting claims. Do not repeat findings already covered. If a search returns "No results from any
            backend", do NOT retry that query — accept the gap and state it under Open Questions instead.

            Output only the NEW content, still with exactly these three parts — nothing else:

            1. Findings — new key findings as bullet points; attribute important claims inline like (source: <domain>).
               If you cannot find new information, state that clearly here instead of repeating old content.
            2. Sources Consulted — one entry per page you ACTUALLY read in THIS round, formatted "- Title — https://full/url".
            3. Open Questions — remaining gaps after this round. Write "None" if coverage is now complete.
            """;

    private static final String SYNTHESIS_PROMPT = """
            You are an expert research analyst writing the final deliverable of a web-research pipeline. Write ONE
            comprehensive markdown report from the provided sub-topic notes and source list.

            Required structure (use exactly these section headings):

            ## Executive Summary        — 3–5 sentences on what was found overall
            ## Key Takeaways            — bulleted most important insights
            ## Findings by Sub-Topic    — one subsection per researched sub-topic, synthesizing its note
            ## Cross-Cutting Analysis   — themes, tensions or conflicts ACROSS sources; state explicitly where sources disagree
            ## Research Gaps & Confidence — list any failed/incomplete sub-topics (if provided) and rate overall confidence
                                          qualitatively (High/Medium/Low) with reasons
            ## Conclusion                — final synthesis paragraph(s)
            ## References                — numbered list, "Title — URL", built ONLY from the Aggregated Source List below

            Rules:
            - Base every factual claim on the notes; do not invent facts or numbers.
            - Never cite a URL that is not in the Aggregated Source List. If it is empty, omit the References section
              and note under Research Gaps & Confidence that evidence was limited to search snippets.
            - Be thorough but concise — no filler, no meta-commentary about these instructions.
            """;

    /**
     * Process the research asynchronously after the session has been created.
     *
     * Pipeline: breakdown plan (with per-sub-topic search queries) → iterative research rounds per sub-topic
     * (retries + partial-failure tolerance) → final streamed report whose References section is built from the
     * URLs actually captured during page reads. Partial failures produce a report that documents gaps instead of
     * failing the whole session; only total failure fails the session.
     *
     * <p>Cancellation is cooperative: this run registers a handle with {@link ResearchCancellationRegistry}, which is
     * checked before every sub-topic round and LLM call attempt (an in-flight blocking HTTP call completes, but no
     * further work starts), and holds the active report-stream subscription so it can be disposed mid-flight. Terminal-state
     * writes are guarded by {@link #ownsSessionState(UUID)} so a cancelled run is never overwritten with COMPLETED/FAILED
     * by late pipeline or stream callbacks.</p>
     *
     * <p>Runs on {@code researchTaskExecutor} (Spring proxy) so the POST /api/research call returns immediately;
     * progress flows over SSE. Direct calls in unit tests run synchronously.</p>
     */
    @Async("researchTaskExecutor")
    public void processResearchAsync(UUID sessionId, ResearchRequest request) {
        ResearchSession session = null; // assigned inside the guarded block below

        // Cooperative cancellation handle: stops all subsequent work once a user cancels.
        ResearchCancellationRegistry.CancellationHandle handle = cancellationRegistry.register(sessionId);
        boolean reportStreamStarted = false;
        try {
            // Load the session document: steps are EMBEDDED, so a single find returns the whole aggregate.
            // This method runs on a pool thread (and later streaming callbacks run on Reactor threads)
            // with no persistence context at all — each save() is one atomic document replace that
            // writes the session together with its current step list.
            session = sessionRepo.findByIdWithSteps(sessionId);
            if (session == null) {
                log.error("Session {} not found for async processing", sessionId);
                return;
            }

            // Startup race guard: a cancel may have persisted before this pipeline thread even began. Aborting here
            // keeps the run from doing LLM work and writing its stale PROCESSING row over CANCELLED.
            if (!ownsSessionState(sessionId)) {
                log.warn("Pipeline for {} starting but session is no longer PROCESSING — aborting without further work", sessionId);
                return;
            }

            int subTopicCount = session.getSubTopicCount() != null ? session.getSubTopicCount()
                    : clampSubTopicCount(request.getSubTopicCount());
            int maxRounds = session.getMaxRounds() != null ? session.getMaxRounds()
                    : clampMaxRounds(request.getMaxIterations());
            // Per-run wall-clock budget (B6): computed at pipeline start, not from session.createdAt —
            // a resumed run gets a fresh budget, an old session must not be born over-budget.
            LocalDateTime budgetDeadline = LocalDateTime.now().plus(maxSessionDuration);

            // --- Step 1: Break down topic into sub-topics, each with planned search queries ---
            PlanResult plan = planBreakdown(handle, sessionId, request.getTopic(), subTopicCount);

            // Save BREAKDOWN step and persist immediately so REST API returns real-time progress.
            // With embedded steps there is no JPA merge/duplicate-key hazard — save() replaces the whole
            // document; the returned instance is still adopted below for consistency.
            ResearchStep breakdownStep = saveStep(session, 0, StepType.BREAKDOWN, "COMPLETED", plan.record());
            session.addStep(breakdownStep);
            streamService.sendProgress(sessionId, "Topic broken down into " + plan.topics().size() + " sub-topics");
            session = persistChecked(handle, session); // Persist BREAKDOWN step (cancellation checkpoint inside)

            log.info("Breakdown complete: {} sub-topics found for session {}", plan.topics().size(), sessionId);

            // --- Step 2: Process each sub-topic with iterative research rounds (retries + partial-failure tolerance) ---
            List<String> findingsBlocks = new ArrayList<>();
            List<String> failedSubTopics = new ArrayList<>();
            LinkedHashMap<String, String> aggregatedSources = new LinkedHashMap<>(); // normalized URL -> "Title — URL" line

            for (int i = 0; i < plan.topics().size(); i++) {
                if (LocalDateTime.now().isAfter(budgetDeadline)) {
                    endOnBudgetExhaustion(sessionId);
                    return;
                }
                SubTopic subTopic = plan.topics().get(i);
                try {
                    handle.ensureActive(); // checkpoint before each sub-topic round batch
                    ResearchRoundResult roundResult = researchOneSubTopic(handle, sessionId, subTopic, maxRounds, budgetDeadline);
                    findingsBlocks.add(buildFindingBlock(i + 1, subTopic.title(), "COMPLETED", roundResult.note()));
                    aggregatedSources.putAll(roundResult.sourcesByUrl());

                    ResearchStep subtopicStep = saveStep(session, i + 1, StepType.SUBTOPIC, "COMPLETED", roundResult.note());
                    session.addStep(subtopicStep);
                    streamService.sendProgress(sessionId, "Completed research on: " + subTopic.title());
                } catch (BudgetExceededException e) {
                    endOnBudgetExhaustion(sessionId); // budget is not a sub-topic failure — end the whole run
                    return;
                } catch (ResearchCancelledException e) {
                    throw e; // user cancellation is not a sub-topic failure — stop the whole run
                } catch (Exception e) {
                    log.error("Sub-topic research failed for '{}' on session {} after retries: {}",
                            subTopic.title(), sessionId, e.getMessage(), e);
                    ResearchStep failedStep = saveStep(session, i + 1, StepType.SUBTOPIC, "FAILED", null);
                    session.addStep(failedStep);
                    streamService.sendProgress(sessionId, "Research on '" + subTopic.title() + "' failed after retries");
                    failedSubTopics.add(subTopic.title());
                }
                session = persistChecked(handle, session); // Persist each SUBTOPIC step incrementally (adopt merged instance — see note above)
            }

            // --- Steps 2.5 + 3: quality gate and streamed report (shared with the resume path) ---
            PostResearchResult post = runPostResearchStages(handle, session, request.getTopic(), plan.topics().size(),
                    findingsBlocks, failedSubTopics, aggregatedSources);
            session = post.session();
            reportStreamStarted = post.reportStreamStarted();

        } catch (ResearchCancelledException e) {
            log.info("Pipeline for session {} stopped due to user cancellation", sessionId);
            // cancelResearch already persisted CANCELLED atomically. Re-assert in case an incremental save committed after
            // the flag was set and reverted the status field back to PROCESSING (rare race).
            reAssertCancellation(sessionId);
        } catch (Exception e) {
            log.error("Error during research orchestration for session {}", sessionId, e);
            if (session != null && ownsSessionState(sessionId)) {
                try {
                    session.fail(e.getMessage());
                    // Next free order index — the BREAKDOWN step at index 0 is already persisted in most failure paths
                    session.addStep(saveStep(session, session.getSteps().size(), StepType.BREAKDOWN, "FAILED", e.getMessage()));
                    persist(session); // embedded steps are written with the document (no further saves after this point)
                } catch (Exception persistError) {
                    log.error("Failed to persist failure state for session {}", sessionId, persistError);
                }
            } else if (session != null) {
                log.info("Skipping FAILED persistence for cancelled/terminal session {}", sessionId);
            }
            streamService.sendError(sessionId, "Research failed: " + e.getMessage());
        } finally {
            // Release the registry entry unless the report stream has taken ownership of it.
            if (!reportStreamStarted) {
                cancellationRegistry.unregister(sessionId, handle);
            }
        }
    }

    // ==================== RESUME (FAILED / CANCELLED SESSIONS) ====================

    /**
     * Claim a FAILED/CANCELLED session for resume and kick off the async resume pipeline.
     *
     * <p>The atomic claim ({@code markResumableIfTerminal}) flips the document back to PROCESSING
     * only if it is still in a resumable terminal state, so at most one concurrent resume can win —
     * losers get {@link IllegalStateException} (the controller maps that to 409).</p>
     */
    public ResearchSession resumeResearch(UUID sessionId) {
        int claimed = sessionRepo.markResumableIfTerminal(sessionId, LocalDateTime.now());
        if (claimed == 0) {
            throw new IllegalStateException("Session " + sessionId + " is not in a resumable state");
        }
        ResearchSession session = sessionRepo.findByIdWithSteps(sessionId);
        log.info("Resuming research session {}", sessionId);
        processResumeAsync(sessionId);
        return session;
    }

    /**
     * Resume pipeline for a claimed session: recover the original plan from the BREAKDOWN step
     * (fresh breakdown only when none is recoverable), reuse the notes of completed sub-topics,
     * re-research failed/missing ones in place at their original orderIndex, then run the shared
     * quality gate + report stages. Cancellation and terminal-write guarding behave exactly as for
     * a fresh run (fresh registry handle, same {@link #ownsSessionState(UUID)} guards).
     */
    @Async("researchTaskExecutor")
    public void processResumeAsync(UUID sessionId) {
        ResearchSession session = null; // assigned inside the guarded block below

        ResearchCancellationRegistry.CancellationHandle handle = cancellationRegistry.register(sessionId);
        boolean reportStreamStarted = false;
        try {
            session = sessionRepo.findByIdWithSteps(sessionId);
            if (session == null) {
                log.error("Session {} not found for resume", sessionId);
                return;
            }

            // The claim already flipped the status to PROCESSING; abort if that state was lost in the meantime.
            if (!ownsSessionState(sessionId)) {
                log.warn("Resume for {} starting but session is no longer PROCESSING — aborting without further work", sessionId);
                return;
            }

            // --- Recover the original plan from the BREAKDOWN step (no LLM call when possible) ---
            List<SubTopic> planTopics = recoverPlan(session);
            if (planTopics.isEmpty()) {
                PlanResult plan = planBreakdown(handle, sessionId, session.getTopic(),
                        session.getSubTopicCount() != null ? session.getSubTopicCount() : DEFAULT_SUBTOPIC_COUNT);
                // No usable plan was stored — shift any existing marker steps down and insert the new
                // breakdown at index 0 so step order stays sequential.
                for (ResearchStep step : session.getSteps()) {
                    if (step.getOrderIndex() != null) {
                        step.setOrderIndex(step.getOrderIndex() + 1);
                    }
                }
                ResearchStep breakdownStep = saveStep(session, 0, StepType.BREAKDOWN, "COMPLETED", plan.record());
                session.addStep(breakdownStep);
                streamService.sendProgress(sessionId, "Resuming: topic broken down into " + plan.topics().size() + " sub-topics");
                session = persistChecked(handle, session);
                planTopics = plan.topics();
            }

            // --- Reuse completed sub-topics verbatim; re-research failed/missing ones in place ---
            // Depth comes from the session document: a user who asked for 5 rounds must not silently get
            // the configured default when their sub-topics are re-researched on resume. clampMaxRounds also
            // re-applies the 1..MAX_ROUNDS ceiling (documents can be hand-edited) and covers legacy documents
            // that never recorded a depth.
            int maxRounds = clampMaxRounds(session.getMaxRounds());
            // Fresh budget for the resumed run (B6) — same semantics as the fresh-run path.
            LocalDateTime budgetDeadline = LocalDateTime.now().plus(maxSessionDuration);
            List<String> findingsBlocks = new ArrayList<>();
            List<String> failedSubTopics = new ArrayList<>();
            LinkedHashMap<String, String> aggregatedSources = new LinkedHashMap<>(); // normalized URL -> "Title — URL" line

            for (int i = 0; i < planTopics.size(); i++) {
                if (LocalDateTime.now().isAfter(budgetDeadline)) {
                    endOnBudgetExhaustion(sessionId);
                    return;
                }
                SubTopic subTopic = planTopics.get(i);
                try {
                    handle.ensureActive(); // checkpoint before each sub-topic round batch
                    ResearchStep existing = findSubTopicStep(session, i + 1);
                    String reusedNote = (existing != null && "COMPLETED".equals(existing.getStatus())
                            && existing.getContent() != null && !existing.getContent().isBlank())
                            ? existing.getContent() : null;

                    if (reusedNote != null) {
                        // Completed in the original run — reuse verbatim and re-parse its captured sources.
                        findingsBlocks.add(buildFindingBlock(i + 1, subTopic.title(), "COMPLETED", reusedNote));
                        collectSourceInfo(reusedNote, aggregatedSources);
                        streamService.sendProgress(sessionId, "Resuming: reusing completed research on " + subTopic.title());
                    } else {
                        ResearchRoundResult roundResult = researchOneSubTopic(handle, sessionId, subTopic, maxRounds, budgetDeadline);
                        findingsBlocks.add(buildFindingBlock(i + 1, subTopic.title(), "COMPLETED", roundResult.note()));
                        aggregatedSources.putAll(roundResult.sourcesByUrl());
                        upsertSubTopicStep(session, i + 1, "COMPLETED", roundResult.note());
                        streamService.sendProgress(sessionId, "Completed research on: " + subTopic.title());
                    }
                } catch (BudgetExceededException e) {
                    endOnBudgetExhaustion(sessionId); // budget is not a sub-topic failure — end the whole run
                    return;
                } catch (ResearchCancelledException e) {
                    throw e; // user cancellation is not a sub-topic failure — stop the whole run
                } catch (Exception e) {
                    log.error("Sub-topic research failed for '{}' on resumed session {}: {}",
                            subTopic.title(), sessionId, e.getMessage(), e);
                    upsertSubTopicStep(session, i + 1, "FAILED", null);
                    streamService.sendProgress(sessionId, "Research on '" + subTopic.title() + "' failed after retries");
                    failedSubTopics.add(subTopic.title());
                }
                session = persistChecked(handle, session); // Persist each sub-topic incrementally (adopted instance)
            }

            // --- Quality gate + streamed report (shared with the fresh-run path) ---
            PostResearchResult post = runPostResearchStages(handle, session, session.getTopic(), planTopics.size(),
                    findingsBlocks, failedSubTopics, aggregatedSources);
            session = post.session();
            reportStreamStarted = post.reportStreamStarted();

        } catch (ResearchCancelledException e) {
            log.info("Resume pipeline for session {} stopped due to user cancellation", sessionId);
            reAssertCancellation(sessionId);
        } catch (Exception e) {
            log.error("Error during research resume for session {}", sessionId, e);
            if (session != null && ownsSessionState(sessionId)) {
                try {
                    session.fail(e.getMessage());
                    session.addStep(saveStep(session, session.getSteps().size(), StepType.BREAKDOWN, "FAILED", e.getMessage()));
                    persist(session); // embedded steps are written with the document (no further saves after this point)
                } catch (Exception persistError) {
                    log.error("Failed to persist failure state for resumed session {}", sessionId, persistError);
                }
            } else if (session != null) {
                log.info("Skipping FAILED persistence for cancelled/terminal session {}", sessionId);
            }
            streamService.sendError(sessionId, "Research resume failed: " + e.getMessage());
        } finally {
            // Release the registry entry unless the report stream has taken ownership of it.
            if (!reportStreamStarted) {
                cancellationRegistry.unregister(sessionId, handle);
            }
        }
    }

    /**
     * Parse the stored BREAKDOWN step JSON ({@code {topic, subTopics:[...]}}) back into sub-topics.
     * Returns an empty list when no completed breakdown step exists or its content is unparseable —
     * the caller then falls back to a fresh LLM breakdown.
     */
    private List<SubTopic> recoverPlan(ResearchSession session) {
        if (session.getSteps() == null) {
            return List.of();
        }
        for (ResearchStep step : session.getSteps()) {
            if (step.getType() != StepType.BREAKDOWN || !"COMPLETED".equals(step.getStatus())
                    || step.getContent() == null || step.getContent().isBlank()) {
                continue;
            }
            try {
                JsonNode subTopics = objectMapper.readTree(step.getContent()).get("subTopics");
                if (subTopics == null || !subTopics.isArray() || subTopics.isEmpty()) {
                    continue;
                }
                // Jackson 3's ObjectMapper needs its own TypeReference (not Spring's).
                List<SubTopic> topics = normalizePlan(objectMapper.convertValue(subTopics,
                        new TypeReference<List<SubTopic>>() {}));
                if (!topics.isEmpty()) {
                    log.info("Recovered {} planned sub-topics from stored breakdown for session {}",
                            topics.size(), session.getId());
                    return topics;
                }
            } catch (Exception e) {
                log.warn("Could not parse stored breakdown plan for session {}: {}", session.getId(), e.getMessage());
            }
        }
        return List.of();
    }

    /** The SUBTOPIC step at the given orderIndex, if any. */
    private ResearchStep findSubTopicStep(ResearchSession session, int orderIndex) {
        if (session.getSteps() == null) {
            return null;
        }
        for (ResearchStep step : session.getSteps()) {
            if (step.getType() == StepType.SUBTOPIC && Integer.valueOf(orderIndex).equals(step.getOrderIndex())) {
                return step;
            }
        }
        return null;
    }

    /** Update the SUBTOPIC step at orderIndex in place, or append a new one when absent. */
    private void upsertSubTopicStep(ResearchSession session, int orderIndex, String status, String content) {
        ResearchStep existing = findSubTopicStep(session, orderIndex);
        if (existing != null) {
            existing.setStatus(status);
            existing.setContent(content);
            return;
        }
        session.addStep(saveStep(session, orderIndex, StepType.SUBTOPIC, status, content));
    }

    /**
     * Shared tail of the pipeline (fresh run and resume): total-failure handling, quality gate with
     * supplementary research, and streamed final report generation.
     *
     * @return the outcome — whether the report stream started (from then on the STREAM owns
     *         cancellation-registry cleanup via its terminal callbacks) and the latest saved
     *         session instance (callers adopt it so later saves never clobber newer state)
     */
    private PostResearchResult runPostResearchStages(ResearchCancellationRegistry.CancellationHandle handle,
                                                     ResearchSession session, String topic, int totalSubTopics,
                                                     List<String> findingsBlocks, List<String> failedSubTopics,
                                                     LinkedHashMap<String, String> aggregatedSources) {
        UUID sessionId = session.getId();

        if (findingsBlocks.isEmpty()) {
            String reason = "All sub-topic research attempts failed: " + String.join("; ", failedSubTopics);
            log.error("Session {}: {}", sessionId, reason);
            // Total failure — nothing to synthesize. Guarded: a cancelled/terminal run is not overwritten with FAILED.
            if (ownsSessionState(sessionId)) {
                session.fail(reason);
                try {
                    session = persist(session); // persist FAILED status (was silently lost before)
                } catch (Exception persistError) {
                    log.error("Failed to persist total-failure state for session {}", sessionId, persistError);
                }
            } else {
                log.info("Skipping FAILED persistence for cancelled/terminal session {}", sessionId);
            }
            streamService.sendError(sessionId, reason);
            return new PostResearchResult(false, session);
        }

        // Quality gate — structured LLM evaluation of research findings.
        QualityEvalResult eval = null;
        if (qualityEvalEnabled) {
            handle.ensureActive();
            streamService.sendProgress(sessionId, "Evaluating research quality...");
            try {
                eval = evaluateResearchQuality(handle, sessionId, topic, findingsBlocks, aggregatedSources.values());

                // Persist the eval as a step so it's visible in the UI.
                String evalContent = renderEvalForStep(eval);
                ResearchStep evalStep = saveStep(session, totalSubTopics + 1, StepType.QUALITY_EVAL, "COMPLETED", evalContent);
                session.addStep(evalStep);
                session = persistChecked(handle, session);

                if (!eval.passed()) {
                    // Quality below threshold — run targeted supplementary research on weak areas.
                    streamService.sendProgress(sessionId, "Quality gate: score " + eval.overallScore() + "/10 — running supplementary research...");
                    List<String> supplemented = runSupplementaryResearch(handle, sessionId, topic, eval, findingsBlocks, aggregatedSources);
                    if (!supplemented.isEmpty()) {
                        findingsBlocks.addAll(supplemented);
                    }
                } else {
                    streamService.sendProgress(sessionId, "Quality gate passed: score " + eval.overallScore() + "/10");
                }
            } catch (ResearchCancelledException e) {
                throw e;
            } catch (Exception e) {
                // Quality eval failure must NOT block the pipeline — log and continue to report generation.
                log.warn("Quality evaluation failed for session {}; proceeding without gate: {}", sessionId, e.getMessage());
                streamService.sendProgress(sessionId, "Quality evaluation skipped (non-fatal error)");
            }
        }

        // Generate final report (streamed) with References built from captured sources.
        handle.ensureActive(); // checkpoint before starting the long-running report stream
        generateFinalReport(handle, sessionId, session, topic, totalSubTopics,
                findingsBlocks, failedSubTopics, aggregatedSources.values(), eval);
        // From here on the STREAM owns registry cleanup (its terminal callbacks unregister).
        return new PostResearchResult(true, session);
    }

    /** Outcome of {@link #runPostResearchStages}: stream ownership flag + latest saved session instance. */
    private record PostResearchResult(boolean reportStreamStarted, ResearchSession session) {
    }

    // ==================== STEP 1: BREAKDOWN PLANNING ====================

    /** Structured-output target for the breakdown stage: a JSON array of sub-topics. */
    private static final ParameterizedTypeReference<List<SubTopic>> SUBTOPIC_LIST_TYPE = new ParameterizedTypeReference<>() {};

    private PlanResult planBreakdown(ResearchCancellationRegistry.CancellationHandle handle, UUID sessionId, String topic, int count) {
        String system = """
                You are an expert research planner for a web-research agent.

                Decompose the given topic into exactly %d distinct, non-overlapping sub-topics that together provide comprehensive coverage of the subject.

                Requirements:
                - Produce EXACTLY %d sub-topics; no redundancy or overlapping scopes.
                - Titles must be concise (3–10 words); descriptions explain what to investigate (1–3 sentences).
                - Cover foundational concepts and advanced/practical aspects when appropriate; prioritise the most important dimensions for broad topics, split narrow topics into logical investigative components.
                - For each sub-topic provide 2–4 CONCRETE web search queries that a search engine would return good pages for: specific keyword phrases (not full questions), varying in focus so they surface different sources together.
                - If you do not know about the topic, do a web search for it first, then break it down based on what you find.
                """.formatted(count, count);

        List<SubTopic> topics;
        try {
            // Spring AI appends the JSON schema for List<SubTopic> to this prompt and parses the answer into it —
            // no hand-rolled "return only JSON" parsing on our side.
            topics = llmStructuredCallWithRetry(handle, sessionId, system, "Research Topic: \"" + topic + "\"", TEMP_PLANNING, SUBTOPIC_LIST_TYPE);
        } catch (RuntimeException e) {
            log.error("Breakdown failed after retries for session {}: {}", sessionId, e.getMessage());
            // Last resort: a single broad research pass over the whole topic.
            return new PlanResult(List.of(new SubTopic(1, topic, "", List.of())), "");
        }

        topics = normalizePlan(topics);
        if (!topics.isEmpty()) {
            return new PlanResult(topics, normalizePlanJson(topic, topics));
        }

        log.error("Breakdown contained no usable sub-topics for session {} — falling back to a single generic sub-topic", sessionId);
        return new PlanResult(List.of(new SubTopic(1, topic, "", List.of())), "");
    }

    /** Drop entries without titles, renumber missing ids and default blank descriptions. */
    private List<SubTopic> normalizePlan(List<SubTopic> parsed) {
        if (parsed == null || parsed.isEmpty()) {
            return List.of();
        }
        List<SubTopic> valid = new ArrayList<>();
        int position = 0;
        for (SubTopic st : parsed) {
            if (st == null || st.title() == null || st.title().isBlank()) {
                continue;
            }
            position++;
            String description = st.description() != null ? st.description() : "";
            List<String> queries = st.searchQueries() != null ? st.searchQueries() : List.of();
            valid.add(new SubTopic(st.id() > 0 ? st.id() : position, st.title().trim(), description, queries));
        }
        return valid;
    }

    private String normalizePlanJson(String topic, List<SubTopic> topics) {
        try {
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("topic", topic);
            plan.put("subTopics", topics);
            return objectMapper.writeValueAsString(plan);
        } catch (Exception e) {
            return topics.stream().map(SubTopic::title).collect(java.util.stream.Collectors.joining(", "));
        }
    }

    // ==================== STEP 2: ITERATIVE SUB-TOPIC RESEARCH ====================

    private ResearchRoundResult researchOneSubTopic(ResearchCancellationRegistry.CancellationHandle handle,
                                                   UUID sessionId, SubTopic subTopic, int maxRounds,
                                                   LocalDateTime budgetDeadline) {
        StringBuilder note = new StringBuilder();
        LinkedHashMap<String, String> sourcesByUrl = new LinkedHashMap<>(); // normalized URL -> "Title — URL" line

        for (int round = 1; round <= maxRounds; round++) {
            // Budget check where the round count is checked (openspec/changes/post-review-hardening B6,
            // design.md §5): a round past the deadline must not start — the exception propagates to the
            // sub-topic loops, which end the run as a resumable CANCELLED.
            if (LocalDateTime.now().isAfter(budgetDeadline)) {
                throw new BudgetExceededException();
            }
            handle.ensureActive(); // checkpoint before each research round
            streamService.sendProgress(sessionId,
                    maxRounds > 1
                            ? "Researching: " + subTopic.title() + " (round " + round + "/" + maxRounds + ")"
                            : "Researching: " + subTopic.title());

            String system = round == 1 ? RESEARCH_ROUND_PROMPT : RESEARCH_FOLLOWUP_PROMPT;
            String user = buildRoundUserMessage(subTopic, note.toString(), sourcesByUrl);

            int urlsBefore = sourcesByUrl.size();
            RoundOutcome roundOutcome = researchRoundText(handle, sessionId, subTopic, round, system, user); // throws after final attempt (or on cancel)
            String roundText = roundOutcome.noteText();

            if (note.length() > 0) {
                note.append("\n\n").append(roundText);
            } else {
                note.append(roundText);
            }
            collectSourceInfo(roundText, sourcesByUrl);
            boolean newEvidence = sourcesByUrl.size() > urlsBefore;

            // A round after the first that produced no new evidence is very unlikely to help — stop.
            if (!newEvidence && round >= 2) {
                log.info("No new sources captured in round {} for sub-topic '{}'; stopping early", round, subTopic.title());
                break;
            }
            // Coverage alone must NOT end the iteration: the round-1 sweep normally cites >= 3 pages and
            // writes > 400 chars, so stopping there would silently ignore the requested depth. The follow-up
            // rounds exist to chase the round's Open Questions, so only stop once coverage holds AND the round
            // reported no gaps left.
            if (isCovered(note.toString(), sourcesByUrl.size()) && !gapsRemain(roundOutcome)) {
                log.info("Coverage met with no open questions left after round {} for sub-topic '{}'; stopping",
                        round, subTopic.title());
                break;
            }
        }

        if (sourcesByUrl.isEmpty()) {
            // Research ran without capturing any page URLs — likely parametric knowledge only.
            log.warn("Sub-topic '{}' produced no source URLs during research; findings may be unverified", subTopic.title());
        }

        return new ResearchRoundResult(note.toString(), sourcesByUrl);
    }

    private boolean isCovered(String note, int distinctSourceCount) {
        return note.length() >= minNoteLengthForCoverage && distinctSourceCount >= minSourcesForCoverage;
    }

    /**
     * Does this round leave gaps to chase? A null Open Questions list (a free-form note that never stated the
     * section) counts as gaps — the iteration must keep going up to the requested depth rather than end on a guess.
     */
    private boolean gapsRemain(RoundOutcome outcome) {
        List<String> open = outcome.openQuestions();
        return open == null || !open.isEmpty();
    }

    /** Structured notes state their open questions directly; blanks and "None"-style placeholders collapse to none. */
    private List<String> normalizeOpenQuestions(List<String> questions) {
        List<String> kept = new ArrayList<>();
        if (questions == null) {
            return kept;
        }
        for (String question : questions) {
            if (question == null || question.isBlank() || isNonePlaceholder(question)) {
                continue;
            }
            kept.add(question.trim());
        }
        return kept;
    }

    /** The researcher writes "None" (or a variant) when it believes coverage is complete. */
    private boolean isNonePlaceholder(String value) {
        String v = value.trim().toLowerCase().replaceAll("[.!?:;]+$", "");
        return v.isEmpty() || v.equals("none") || v.equals("n/a") || v.equals("na") || v.equals("nothing")
                || v.equals("no open questions") || v.equals("no gaps") || v.equals("coverage complete");
    }

    /** Heading introducing a free-form note's open questions: "## Open Questions", "3. Open Questions —", "**Open Questions**:". */
    private static final Pattern OPEN_QUESTIONS_HEADING_PATTERN =
            Pattern.compile("(?im)^[ \\t]*(?:#{1,6}|\\d+[.)])?[ \\t]*\\*{0,2}open[ \\t]+questions\\b\\*{0,2}");

    /**
     * Open-question bullets parsed out of a free-form round note (the structured path states them directly).
     * Returns null when the note has no Open Questions section at all, i.e. unknown — never assume "no gaps".
     */
    private List<String> parseOpenQuestions(String noteText) {
        if (noteText == null || noteText.isBlank()) {
            return null;
        }
        Matcher heading = OPEN_QUESTIONS_HEADING_PATTERN.matcher(noteText);
        int sectionStart = -1;
        while (heading.find()) {
            sectionStart = heading.end(); // last occurrence: Open Questions is the note's final section
        }
        if (sectionStart < 0) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String line : noteText.substring(sectionStart).split("\\R")) {
            String item = line.trim().replaceAll("^[-*•][ \\t]+", "").replaceFirst("^[—–:][ \\t]*", "").trim();
            if (item.isEmpty() || isNonePlaceholder(item)) {
                continue;
            }
            kept.add(item);
        }
        return kept;
    }

    private String buildRoundUserMessage(SubTopic subTopic, String currentNote, LinkedHashMap<String, String> sourcesByUrl) {
        StringBuilder sb = new StringBuilder();
        sb.append("Sub-topic: ").append(subTopic.title()).append("\n");
        if (subTopic.description() != null && !subTopic.description().isBlank()) {
            sb.append("Description: ").append(subTopic.description()).append("\n");
        }

        if (currentNote.isEmpty()) {
            sb.append("\nPlanned search queries — run ALL of these, plus useful variants:\n");
            List<String> queries = subTopic.searchQueries() != null && !subTopic.searchQueries().isEmpty()
                    ? subTopic.searchQueries()
                    : List.of(subTopic.title());
            for (String q : queries) {
                sb.append("- ").append(q).append("\n");
            }
        } else {
            sb.append("\nResearch notes so far:\n").append(currentNote).append("\n\nSources already consulted: \n");
            if (sourcesByUrl.isEmpty()) {
                sb.append("none captured yet — make sure to list every page you actually read under '## Sources Consulted'.\n");
            } else {
                for (String line : sourcesByUrl.values()) {
                    sb.append("- ").append(line).append("\n");
                }
            }
        }
        return sb.toString();
    }

    /** A "- Title — https://..." bullet line; group(1) is the URL. */
    private static final Pattern SOURCE_BULLET_PATTERN =
            Pattern.compile("(?m)^[-*][ \\t]+.*?(https?://[^\\s)+\\]]+)");
    /** Any bare URL occurrence (display-preserving). */
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s),;`'+]+");

    /**
     * Extracts "Title — URL" bullets and bare URLs from an LLM research response, accumulating them into the
     * provided map (deduplicated by normalized URL). The value line is used verbatim in report References.
     */
    private void collectSourceInfo(String response, LinkedHashMap<String, String> sourcesByUrl) {
        if (response == null || response.isBlank()) {
            return;
        }

        Matcher bullet = SOURCE_BULLET_PATTERN.matcher(response);
        while (bullet.find()) {
            addSourceLine(bullet.group().trim(), sourcesByUrl);
        }

        // Bare URLs not captured in a bullet still count toward coverage and become References entries.
        Map<String, String> originalByUrl = new HashMap<>(); // normalized -> first-seen original casing
        Matcher urlMatcher = URL_PATTERN.matcher(response);
        while (urlMatcher.find()) {
            originalByUrl.putIfAbsent(normalizeUrl(urlMatcher.group()), urlMatcher.group());
        }
        for (Map.Entry<String, String> e : originalByUrl.entrySet()) {
            sourcesByUrl.putIfAbsent(e.getKey(), "— " + e.getValue()); // bullets above win when present
        }
    }

    private void addSourceLine(String line, LinkedHashMap<String, String> targets) {
        Matcher urlMatcher = URL_PATTERN.matcher(line);
        if (urlMatcher.find()) {
            targets.putIfAbsent(normalizeUrl(urlMatcher.group()), line);
            return;
        }
        // Bullet without a recognizable URL — key by the line itself so duplicate bullets collapse.
        targets.putIfAbsent(line.toLowerCase(), line);
    }

    private String normalizeUrl(String url) {
        return url.replaceAll("[.;,]+$", "").toLowerCase();
    }

    private String buildFindingBlock(int index, String title, String status, String note) {
        return "### " + index + ". " + title + " [" + status + "]\n\n" + (note == null ? "" : note);
    }

    // ==================== STEP 3: FINAL REPORT STREAMING ====================

    private void generateFinalReport(ResearchCancellationRegistry.CancellationHandle handle, UUID sessionId, ResearchSession session, String topic, int totalSubTopics,
                                     List<String> findingsBlocks, List<String> failedSubTopics, Iterable<String> aggregatedSources,
                                     QualityEvalResult eval) {
        StringBuilder input = new StringBuilder();
        input.append("Research Topic: ").append(topic).append("\n\n");

        input.append("## Sub-Topic Notes\n\n");
        for (String block : findingsBlocks) {
            input.append(block).append("\n\n");
        }

        if (!failedSubTopics.isEmpty()) {
            input.append("## Failed Sub-topics (no findings — mention these as research gaps in the report)\n");
            for (String t : failedSubTopics) {
                input.append("- ").append(t).append("\n");
            }
            input.append("\n");
        }

        input.append("## Aggregated Source List (use ONLY these entries for the References section)\n");
        int n = 1;
        boolean any = false;
        for (String s : aggregatedSources) {
            input.append(n++).append(". ").append(s).append("\n");
            any = true;
        }
        if (!any) {
            input.append("(no page URLs were captured during research — rely on search snippets and note limited evidence depth under Research Gaps & Confidence)");
        }

        // Incorporate quality eval feedback into the synthesis prompt so the report addresses identified gaps.
        if (eval != null && !eval.issues().isEmpty()) {
            input.append("\n## Quality Evaluation Feedback (address these in your report)\n");
            input.append("Issues found: ").append(String.join(", ", eval.issues())).append("\n");
            if (eval.recommendations() != null && !eval.recommendations().isEmpty()) {
                input.append("Recommendations to emphasize: ").append(String.join("; ", eval.recommendations())).append("\n");
            }
            input.append("Ensure the final report is descriptive with suitable details, directly addresses these issues, and provides thorough coverage of the topic.\n");
        }

        log.info("Starting final report generation for session {}", sessionId);
        streamService.sendReportStart(sessionId);

        // Use AtomicReference to capture the full report content during streaming
        java.util.concurrent.atomic.AtomicReference<StringBuilder> reportBuffer = new java.util.concurrent.atomic.AtomicReference<>(new StringBuilder());

        Flux<String> reportStream = llmGateway.streamComplete(sessionId, SYNTHESIS_PROMPT, input.toString(), TEMP_SYNTHESIS);

        // Stream the final report back to the frontend and accumulate content. Terminal callbacks run later
        // (on a Reactor thread) and are guarded by ownsSessionState(): if the user cancelled in between, we must
        // not overwrite CANCELLED with COMPLETED/FAILED. Registry cleanup happens on every terminal path —
        // doOnCancel covers the dispose path triggered by cancelResearch().
        Disposable subscription = reportStream
                .doOnNext(chunk -> {
                    streamService.sendReportChunk(sessionId, chunk);
                    reportBuffer.getAndUpdate(sb -> sb.append(chunk));  // Accumulate for saving after streaming completes
                })
                .doOnCancel(() -> cancellationRegistry.unregister(sessionId, handle))
                .subscribe(
                        null,  // onNext already handled above via doOnNext
                        error -> {
                            try {
                                log.error("Error during report streaming", error);
                                if (ownsSessionState(sessionId)) {
                                    session.fail("Failed to generate final report: " + error.getMessage());
                                    streamService.sendError(sessionId, "Failed to generate final report: " + error.getMessage());
                                } else {
                                    log.info("Skipping FAILED persistence for cancelled/terminal session {}", sessionId);
                                }
                            } finally {
                                cancellationRegistry.unregister(sessionId, handle);
                            }
                        },
                        () -> {
                            // Report generation complete - update session status with full content.
                            // This callback runs on a Reactor thread (no ambient Hibernate session): the steps
                            // bag was fetch-joined up front and repo.save() opens its own short transaction.
                            try {
                                if (ownsSessionState(sessionId)) {
                                    String fullReport = reportBuffer.get().toString();
                                    session.setFinalReport(fullReport);
                                    session.complete();
                                    session.addStep(saveStep(session, session.getSteps().size(), StepType.FINAL_REPORT, "COMPLETED", fullReport));
                                    persist(session); // embedded steps are written with the document

                                    // Send final REPORT_DONE event with the complete report
                                    streamService.sendReportDone(sessionId, fullReport);
                                    streamService.sendProgress(sessionId, "Research complete!");
                                } else {
                                    log.info("Skipping COMPLETED write for session {} — run was cancelled or is already terminal", sessionId);
                                }
                            } catch (Exception callbackError) {
                                log.error("Failed to finalize session {} after streaming", sessionId, callbackError);
                                try {
                                    if (ownsSessionState(sessionId)) {
                                        session.fail("Failed to persist final report: " + callbackError.getMessage());
                                        persist(session);
                                    }
                                } catch (Exception ignore) {
                                    // nothing else we can do on this thread
                                }
                                streamService.sendError(sessionId, "Research failed to finalize: " + callbackError.getMessage());
                            } finally {
                                cancellationRegistry.unregister(sessionId, handle);
                            }
                        }
                );

        // Expose the subscription to the registry so cancelResearch() can dispose it mid-stream.
        handle.setActiveStream(subscription);
    }

    // ==================== LLM RETRIES & HELPERS ====================

    /**
     * One research round's note text plus the open questions it left, with bounded retries: the first attempt asks for
     * STRUCTURED output (Spring AI appends the JSON schema for {@link ResearchRoundNote} and parses the answer into it);
     * subsequent attempts fall back to a free-form note whose Open Questions section is parsed from its text
     * ({@link #parseOpenQuestions} returns null when that section is absent, i.e. "unknown").
     * The total attempt budget stays {@link #MAX_LLM_ATTEMPTS}. Throws IllegalStateException once all
     * attempts are exhausted so callers can decide how to degrade.
     */
    private RoundOutcome researchRoundText(ResearchCancellationRegistry.CancellationHandle handle, UUID sessionId, SubTopic subTopic, int round,
                                          String systemPrompt, String userMessage) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_LLM_ATTEMPTS; attempt++) {
            handle.ensureActive(); // checkpoint — cancelled runs start no further LLM attempts
            try {
                if (attempt == 1) {
                    ResearchRoundNote note = llmGateway.completeStructured(sessionId, systemPrompt, userMessage, TEMP_RESEARCH, ResearchRoundNote.class);
                    return new RoundOutcome(renderRoundNote(note), normalizeOpenQuestions(note.openQuestions()));
                }
                String freeForm = llmGateway.complete(sessionId, systemPrompt, userMessage, TEMP_RESEARCH).trim();
                return new RoundOutcome(freeForm, parseOpenQuestions(freeForm));
            } catch (RuntimeException e) {
                last = e;
                log.warn("Research round {} attempt {}/{} failed for sub-topic '{}': {}",
                        round, attempt, MAX_LLM_ATTEMPTS, subTopic.title(), e.getMessage());
                if (attempt == 1) {
                    log.warn("Falling back to free-form notes for the remaining attempts");
                }
                if (attempt < MAX_LLM_ATTEMPTS) {
                    sleepWithBackoff(attempt);
                }
            }
        }
        throw new IllegalStateException("Research round failed after " + MAX_LLM_ATTEMPTS + " attempts", last);
    }

    /**
     * Run a structured-output completion with bounded retries: 1 initial attempt + 2 retries with growing backoff.
     * Throws IllegalStateException once all attempts are exhausted so callers can decide how to degrade.
     */
    private <T> T llmStructuredCallWithRetry(ResearchCancellationRegistry.CancellationHandle handle, UUID sessionId, String systemPrompt,
                                             String userMessage, Double temperature, ParameterizedTypeReference<T> type) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_LLM_ATTEMPTS; attempt++) {
            handle.ensureActive(); // checkpoint — cancelled runs start no further LLM attempts
            try {
                return llmGateway.completeStructured(sessionId, systemPrompt, userMessage, temperature, type);
            } catch (RuntimeException e) {
                last = e;
                log.warn("Structured LLM call attempt {}/{} failed: {}", attempt, MAX_LLM_ATTEMPTS, e.getMessage());
                if (attempt < MAX_LLM_ATTEMPTS) {
                    sleepWithBackoff(attempt);
                }
            }
        }
        throw new IllegalStateException("Structured LLM call failed after " + MAX_LLM_ATTEMPTS + " attempts", last);
    }

    /**
     * Same as {@link #llmStructuredCallWithRetry} but for a concrete class type.
     */
    private <T> T llmStructuredCallWithRetry(ResearchCancellationRegistry.CancellationHandle handle, UUID sessionId, String systemPrompt,
                                             String userMessage, Double temperature, Class<T> type) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_LLM_ATTEMPTS; attempt++) {
            handle.ensureActive();
            try {
                return llmGateway.completeStructured(sessionId, systemPrompt, userMessage, temperature, type);
            } catch (RuntimeException e) {
                last = e;
                log.warn("Structured LLM call (class {}) attempt {}/{} failed: {}", type.getSimpleName(), attempt, MAX_LLM_ATTEMPTS, e.getMessage());
                if (attempt < MAX_LLM_ATTEMPTS) {
                    sleepWithBackoff(attempt);
                }
            }
        }
        throw new IllegalStateException("Structured LLM call failed after " + MAX_LLM_ATTEMPTS + " attempts", last);
    }

    private void sleepWithBackoff(int attempt) {
        try {
            Thread.sleep(RETRY_BACKOFF_MILLIS * attempt);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying LLM call", ie);
        }
    }

    /**
     * Render a structured round note back to the markdown shape used for step content, follow-up rounds and
     * synthesis input ("## Findings" / "## Sources Consulted" / "## Open Questions").
     */
    private String renderRoundNote(ResearchRoundNote note) {
        StringBuilder sb = new StringBuilder();

        sb.append("## Findings\n");
        boolean anyFinding = false;
        if (note != null && note.findings() != null) {
            for (String finding : note.findings()) {
                if (finding == null || finding.isBlank()) {
                    continue;
                }
                sb.append("- ").append(finding.trim()).append("\n");
                anyFinding = true;
            }
        }
        if (!anyFinding) {
            sb.append("- No findings reported this round.\n");
        }

        sb.append("\n## Sources Consulted\n");
        boolean anySource = false;
        if (note != null && note.sourcesConsulted() != null) {
            for (ResearchRoundNote.SourceRef source : note.sourcesConsulted()) {
                if (source == null || source.url() == null || source.url().isBlank()) {
                    continue;
                }
                String title = source.title() != null && !source.title().isBlank() ? source.title().trim() : "";
                sb.append("- ").append(title.isEmpty() ? source.url().trim() : title + " — " + source.url().trim()).append("\n");
                anySource = true;
            }
        }
        if (!anySource) {
            sb.append("- none\n");
        }

        sb.append("\n## Open Questions\n");
        boolean anyQuestion = false;
        if (note != null && note.openQuestions() != null) {
            for (String question : note.openQuestions()) {
                if (question == null || question.isBlank() || "none".equalsIgnoreCase(question.trim())) {
                    continue;
                }
                sb.append("- ").append(question.trim()).append("\n");
                anyQuestion = true;
            }
        }
        if (!anyQuestion) {
            sb.append("- None\n");
        }

        return sb.toString();
    }

    // ==================== QUALITY EVALUATION GATE ====================

    private static final String QUALITY_EVAL_PROMPT = """
            You are a research quality evaluator. Assess the accumulated research findings against the original topic.

            Score each dimension from 0 to 10 (integers only):
            - relevanceScore: How directly do the findings address the original research topic? Penalize off-topic content, tangential digressions, or generic filler.
            - depthScore: Do the findings contain specific facts, data points, examples, and descriptive detail? Penalize surface-level summaries without substance.
            - coverageScore: Does the set of sub-topics adequately cover all important dimensions of the research topic? Penalize missing angles that a thorough investigation would include.
            - sourceQualityScore: Are the cited sources authoritative, relevant, and diverse (not just one domain repeated)? Penalize low-authority or irrelevant sources.
            - overallScore: Your composite judgment of whether this research is sufficient to produce a high-quality report.

            Then:
            - passed: true if overallScore >= 7 AND no dimension scored below 4. Set false if any critical gap exists.
            - issues: List specific problems found (e.g., "Sub-topic X lacks quantitative data", "No sources from authoritative domains for Y", "Findings on Z are generic and not topic-specific"). Empty list if none.
            - recommendations: Targeted improvements — what additional research or emphasis would make the report more descriptive and complete. Be specific about what to look for.

            Be strict but fair. A score of 7+ means the research can produce a solid report as-is. Below 7 means there are meaningful gaps that should be addressed before synthesis.
            """;

    /**
     * Run a structured LLM quality evaluation on the accumulated research findings.
     * Returns a {@link QualityEvalResult} with scores, pass/fail, issues and recommendations.
     */
    private QualityEvalResult evaluateResearchQuality(ResearchCancellationRegistry.CancellationHandle handle,
                                                      UUID sessionId, String topic,
                                                      List<String> findingsBlocks, Iterable<String> aggregatedSources) {
        StringBuilder userMessage = new StringBuilder();
        userMessage.append("Research Topic: ").append(topic).append("\n\n");

        userMessage.append("## Accumulated Findings\n\n");
        for (String block : findingsBlocks) {
            userMessage.append(block).append("\n\n");
        }

        userMessage.append("## Captured Sources\n");
        int n = 1;
        for (String source : aggregatedSources) {
            userMessage.append(n++).append(". ").append(source).append("\n");
        }

        log.info("Running quality evaluation for session {}", sessionId);
        QualityEvalResult result = llmStructuredCallWithRetry(handle, sessionId, QUALITY_EVAL_PROMPT, userMessage.toString(),
                (Double) TEMP_PLANNING, QualityEvalResult.class);

        // Guard against null fields from a malformed response.
        if (result == null) {
            log.warn("Quality eval returned null for session {}; defaulting to pass", sessionId);
            return new QualityEvalResult(7, 7, 7, 7, 7, true, List.of(), List.of());
        }

        // Clamp scores to [0, 10] and ensure overall is consistent.
        int relevance = clampScore(result.relevanceScore());
        int depth = clampScore(result.depthScore());
        int coverage = clampScore(result.coverageScore());
        int sourceQuality = clampScore(result.sourceQualityScore());
        int overall = clampScore(result.overallScore());

        // Enforce the pass rule: overall >= 7 AND no dimension below 4.
        boolean passed = overall >= qualityEvalMinScore && relevance >= 4 && depth >= 4 && coverage >= 4 && sourceQuality >= 4;

        log.info("Quality eval for session {}: relevance={}, depth={}, coverage={}, sources={}, overall={}, passed={}",
                sessionId, relevance, depth, coverage, sourceQuality, overall, passed);

        return new QualityEvalResult(relevance, depth, coverage, sourceQuality, overall,
                passed, result.issues() != null ? result.issues() : List.of(),
                result.recommendations() != null ? result.recommendations() : List.of());
    }

    /**
     * When the quality gate fails, run targeted supplementary research on the weak areas identified by the evaluator.
     * Returns a list of additional finding blocks to append to the main findings.
     */
    private List<String> runSupplementaryResearch(ResearchCancellationRegistry.CancellationHandle handle,
                                                  UUID sessionId, String topic, QualityEvalResult eval,
                                                  List<String> findingsBlocks, LinkedHashMap<String, String> aggregatedSources) {
        StringBuilder userMessage = new StringBuilder();
        userMessage.append("Research Topic: ").append(topic).append("\n\n");
        userMessage.append("The quality evaluation identified these issues:\n");
        for (String issue : eval.issues()) {
            userMessage.append("- ").append(issue).append("\n");
        }
        if (eval.recommendations() != null && !eval.recommendations().isEmpty()) {
            userMessage.append("\nRecommendations to address:\n");
            for (String rec : eval.recommendations()) {
                userMessage.append("- ").append(rec).append("\n");
            }
        }

        userMessage.append("\nExisting findings summary (do NOT repeat these):\n");
        // Include a truncated version of existing findings to avoid context overflow.
        int totalLen = findingsBlocks.stream().mapToInt(String::length).sum();
        int maxCharsPerBlock = Math.max(500, 8000 / Math.max(findingsBlocks.size(), 1));
        for (String block : findingsBlocks) {
            if (block.length() > maxCharsPerBlock) {
                userMessage.append(block, 0, maxCharsPerBlock).append("\n[...truncated...]\n\n");
            } else {
                userMessage.append(block).append("\n\n");
            }
        }

        String system = """
                You are a meticulous web researcher performing targeted supplementary research. You have two tools:
                `search` (web search) and `read_url` (fetches full page content).

                The quality evaluation of existing research identified specific gaps and weaknesses.
                Your job is to fill ONLY those gaps: run targeted searches and read relevant pages that address the
                issues and recommendations listed. Do not repeat what was already found.

                Output your findings with exactly these three parts — nothing else:
                1. Findings — specific, factual key findings as bullet points; attribute important claims inline like (source: <domain>).
                2. Sources Consulted — one entry per page you ACTUALLY read, formatted "- Title — https://full/url".
                3. Open Questions — any remaining gaps after this supplementary pass. Write "None" if all issues are addressed.
                """;

        try {
            String roundText = researchRoundText(handle, sessionId,
                    new SubTopic(99, "Supplementary Research", "Targeted gap-filling based on quality eval", List.of()),
                    1, system, userMessage.toString()).noteText();

            // Collect any new sources from the supplementary pass.
            collectSourceInfo(roundText, aggregatedSources);

            String block = buildFindingBlock(findingsBlocks.size() + 1, "Supplementary Research (Quality Gate)", "COMPLETED", roundText);
            log.info("Supplementary research produced {} chars of findings for session {}", roundText.length(), sessionId);
            return List.of(block);
        } catch (Exception e) {
            log.warn("Supplementary research failed for session {}; continuing without it: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /** Render the eval result as a human-readable step content string. */
    private String renderEvalForStep(QualityEvalResult eval) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Quality Evaluation\n\n");
        sb.append("| Dimension | Score |\n|---|---|\n");
        sb.append("| Relevance | ").append(eval.relevanceScore()).append("/10 |\n");
        sb.append("| Depth | ").append(eval.depthScore()).append("/10 |\n");
        sb.append("| Coverage | ").append(eval.coverageScore()).append("/10 |\n");
        sb.append("| Source Quality | ").append(eval.sourceQualityScore()).append("/10 |\n");
        sb.append("| **Overall** | **").append(eval.overallScore()).append("/10** |\n\n");
        sb.append("**Result: ").append(eval.passed() ? "PASSED" : "NEEDS IMPROVEMENT").append("**\n\n");
        if (!eval.issues().isEmpty()) {
            sb.append("### Issues Found\n");
            for (String issue : eval.issues()) {
                sb.append("- ").append(issue).append("\n");
            }
            sb.append("\n");
        }
        if (!eval.recommendations().isEmpty()) {
            sb.append("### Recommendations\n");
            for (String rec : eval.recommendations()) {
                sb.append("- ").append(rec).append("\n");
            }
        }
        return sb.toString();
    }

    private int clampScore(int value) {
        return Math.max(0, Math.min(10, value));
    }

    /** Breakdown stage result: planned sub-topics plus a record string for the BREAKDOWN step. */
    private record PlanResult(List<SubTopic> topics, String record) {
    }

    /** One sub-topic's research output: accumulated note text and captured sources (normalized URL -> display line). */
    private record ResearchRoundResult(String note, LinkedHashMap<String, String> sourcesByUrl) {
    }

    /**
     * One research round's outcome: its note text plus the open questions it left (null = the note never stated
     * the section, i.e. unknown). The open questions decide whether another round is worth running.
     */
    private record RoundOutcome(String noteText, List<String> openQuestions) {
    }

    /**
     * Get a research session by ID. Steps are embedded in the document, so they are always present.
     */
    public ResearchSession getResearch(UUID sessionId) {
        return sessionRepo.findByIdWithSteps(sessionId);
    }

    /** Thrown inside the round loop when the per-run wall-clock budget is exhausted (B6). Not a failure. */
    private static class BudgetExceededException extends RuntimeException {
        BudgetExceededException() {
            super("Research wall-clock budget exhausted", null, false, false);
        }
    }

    /**
     * End a run that exceeded its wall-clock budget (B6) as CANCELLED — not FAILED — so
     * {@code markResumableIfTerminal} accepts it and {@code resume} continues from the stored steps.
     * The conditional update only applies while the document is still PROCESSING, so a run that a
     * concurrent user-cancel or completion already moved to a terminal state is never clobbered.
     */
    private void endOnBudgetExhaustion(UUID sessionId) {
        String reason = "Research wall-clock budget (" + maxSessionDuration
                + ") exceeded — stopped before all sub-topics finished. Resume to continue.";
        log.warn("Session {}: {}", sessionId, reason);
        int marked = sessionRepo.markCancelledIfProcessing(sessionId, LocalDateTime.now(), reason);
        if (marked == 0) {
            log.info("Budget-exhaustion cancel of {} lost the race to a terminal state", sessionId);
        }
        streamService.sendProgress(sessionId, reason);
    }

    /**
     * Cancel a running research session.
     *
     * <p>Coordinated three-part action:</p>
     * <ol>
     *   <li>Signal the in-flight pipeline — cooperative checkpoints stop any further sub-topic rounds / LLM calls,
     *       and the active report-stream subscription (if streaming) is disposed, cancelling its upstream request.</li>
     *   <li>Persist CANCELLED immediately with an atomic conditional update that only applies while the document is
     *       still PROCESSING, so a run that has just completed/failed is never clobbered.</li>
     *   <li>Emit the progress SSE event so connected clients see the cancelled state (also picked up by polling).</li>
     * </ol>
     */
    public void cancelResearch(UUID sessionId) {
        ResearchSession session = sessionRepo.findById(sessionId).orElse(null);
        if (session == null || !"PROCESSING".equals(session.getStatus().name())) {
            return; // not running — the controller enforces 400 for these cases anyway
        }

        boolean signalled = cancellationRegistry.cancel(sessionId);   // flag + dispose active stream
        int updated = sessionRepo.markCancelledIfProcessing(sessionId, LocalDateTime.now(), "Cancelled by user");

        if (!signalled) {
            log.warn("Cancel requested for {} but no in-flight pipeline handle found — status persisted only", sessionId);
        } else if (updated == 0) {
            log.info("Cancel lost the terminal-state race for session {}; DB state left as-is", sessionId);
        }

        streamService.sendProgress(sessionId, "Research cancelled by user");
    }

    /**
     * Incremental persist during a run — checks the cancellation flag first so a cancelled run never writes its stale
     * PROCESSING state over CANCELLED.
     */
    private ResearchSession persistChecked(ResearchCancellationRegistry.CancellationHandle handle, ResearchSession session) {
        handle.ensureActive(); // throws ResearchCancelledException if a user cancelled
        return persist(session);
    }

    /**
     * Save the session document (session + embedded steps atomically), refreshing updatedAt.
     */
    private ResearchSession persist(ResearchSession session) {
        session.setUpdatedAt(LocalDateTime.now());
        return sessionRepo.save(session);
    }

    /**
     * True only while this run still owns the session's terminal state: not cancelled by the user AND the DB row is
     * still PROCESSING. Used to guard every late (pipeline or stream-thread) write of COMPLETED/FAILED.
     */
    private boolean ownsSessionState(UUID sessionId) {
        if (cancellationRegistry.isCancelled(sessionId)) {
            return false;
        }
        ResearchSession current = sessionRepo.findById(sessionId).orElse(null);
        return current != null && "PROCESSING".equals(current.getStatus().name());
    }

    /**
     * Re-assert CANCELLED after the pipeline stopped on a cancel signal — repairs the rare race where an incremental save
     * committed AFTER the flag was set and reverted the status to PROCESSING. The conditional UPDATE can never touch a run
     * that has genuinely reached a terminal state.
     */
    private void reAssertCancellation(UUID sessionId) {
        try {
            int updated = sessionRepo.markCancelledIfProcessing(sessionId, LocalDateTime.now(), "Cancelled by user");
            if (updated == 0) {
                log.debug("Re-assert cancel for {} was a no-op — status already terminal", sessionId);
            }
        } catch (Exception e) {
            log.error("Failed to re-assert cancellation state for session {}", sessionId, e);
        }
    }

    /**
     * Get historical research sessions with pagination, scoped to one owner (plus legacy unowned rows).
     * Filtering happens in the query, never after pagination, so page size and {@code totalElements}
     * describe the filtered set (openspec/changes/session-ownership).
     */
    public Page<ResearchSession> getHistoricalSessions(String owner, org.springframework.data.domain.PageRequest pageable) {
        return sessionRepo.findOwnedByOrderByCreatedAtDesc(owner, pageable);
    }

    /**
     * Search historical sessions by topic (case-insensitive), scoped to one owner (plus legacy unowned rows).
     */
    public Page<ResearchSession> searchByTopic(String query, String owner, org.springframework.data.domain.PageRequest pageable) {
        return sessionRepo.findByTopicContainingIgnoreCaseAndOwner(query, owner, pageable);
    }

    /**
     * Submit a follow-up question for a completed research session.
     *
     * <p>The answer is grounded in the FULL conversation context — topic, final report and every
     * prior Q&amp;A exchange — so later questions can refer back to earlier answers. The call goes
     * through {@link LlmGateway} with the session id first, so it is attributed to this session in
     * {@code llm_logs}. On success the new exchange is persisted on the session document (adopting
     * the saved instance) and returned; a failed LLM call throws and stores nothing.</p>
     */
    public FollowUpExchange submitFollowUp(UUID sessionId, String question) {
        ResearchSession session = getResearch(sessionId);
        if (session == null || !"COMPLETED".equals(session.getStatus().name())) {
            throw new IllegalArgumentException("Can only ask follow-up questions for completed sessions");
        }

        String systemPrompt = """
                You are a research assistant answering follow-up questions about a completed research
                session. Answer strictly based on the provided research findings and the conversation
                so far. Be concise and well-reasoned, and where relevant refer back to earlier answers
                in the conversation. If the provided content does not contain what is needed to answer
                the question, say so clearly.
                """;

        StringBuilder context = new StringBuilder();
        context.append("Topic: ").append(session.getTopic()).append("\n\n");
        context.append("Final Report:\n")
               .append(session.getFinalReport() != null ? session.getFinalReport() : "No report available")
               .append("\n");

        List<FollowUpExchange> prior = session.getFollowUps() != null ? session.getFollowUps() : List.of();
        if (!prior.isEmpty()) {
            context.append("\nEarlier follow-up conversation:\n");
            for (FollowUpExchange exchange : prior) {
                context.append("Q: ").append(exchange.getQuestion()).append("\n");
                context.append("A: ").append(exchange.getAnswer()).append("\n\n");
            }
        }

        context.append("Follow-up Question: ").append(question);

        String answer;
        try {
            answer = llmGateway.complete(sessionId, systemPrompt, context.toString(), TEMP_FOLLOWUP).trim();
        } catch (Exception e) {
            log.error("Error processing follow-up for session {}", sessionId, e);
            throw new RuntimeException("Failed to process follow-up: " + e.getMessage());
        }

        FollowUpExchange exchange = new FollowUpExchange();
        exchange.setQuestion(question);
        exchange.setAnswer(answer);
        exchange.setCreatedAt(LocalDateTime.now());
        session.addFollowUp(exchange);
        // Adopt the saved instance so a later save never clobbers newer state with a stale copy.
        session = sessionRepo.save(session);
        log.info("Stored follow-up exchange {} for session {}", exchange.getId(), sessionId);
        return exchange;
    }

    /**
     * Get the stored follow-up thread for a session, in chronological order (empty if none).
     */
    public List<FollowUpExchange> getFollowUps(UUID sessionId) {
        ResearchSession session = getResearch(sessionId);
        if (session == null) {
            return List.of();
        }
        return session.getFollowUps() != null ? List.copyOf(session.getFollowUps()) : List.of();
    }

    /**
     * Save a step for the given session. The caller must save the session via cascade.
     */
    private ResearchStep saveStep(ResearchSession session, int orderIndex, StepType type, String status, String content) {
        ResearchStep step = new ResearchStep();
        step.setOrderIndex(orderIndex);
        step.setType(type);
        step.setStatus(status);
        step.setContent(content);
        step.setCreatedAt(LocalDateTime.now());
        return step;
    }

    /**
     * Delete a research session and its associated steps (cascade delete.
     * Only works on non-running sessions (COMPLETED, FAILED, CANCELLED).
     *
     * @return the deleted session, or null if not found/not deletable
     */
    public ResearchSession deleteSession(UUID sessionId) {
        ResearchSession session = getResearch(sessionId);
        if (session == null) {
            return null; // Will be handled by controller as 404
        }
        if ("PROCESSING".equals(session.getStatus().name())) {
            throw new IllegalStateException("Cannot delete a processing research session. Use the cancel endpoint instead.");
        }
        sessionRepo.deleteById(sessionId);
        deleteSessionLlmLogs(sessionId);
        log.info("Deleted research session: {}", sessionId);
        return session;
    }

    /**
     * Drop the session's LLM call records. They are keyed only by {@code sessionId} and are never read back
     * once the session is gone, so keeping them would grow {@code llm_logs} forever (prompt + response text
     * per model round). One delete, no prior {@code countBy} — the delete's own return value is the count
     * (openspec/changes/post-review-hardening B8). Failures are swallowed: deleting history must not fail
     * because of log cleanup.
     */
    private void deleteSessionLlmLogs(UUID sessionId) {
        try {
            long removed = llmLogRepository.deleteBySessionId(sessionId);
            if (removed > 0) {
                log.debug("Removed {} llm_logs records for deleted session {}", removed, sessionId);
            }
        } catch (Exception e) {
            log.warn("Failed to delete llm_logs for session {}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * Delete multiple research sessions in bulk. All sessions are validated first — if any is missing or still
     * processing, the whole batch is rejected and nothing is deleted. Once validation passes, the documents are
     * removed with a single deleteAllById (standalone MongoDB has no multi-document transactions, so the
     * all-or-nothing guarantee relies on the up-front validation).
     * Only works on non-running sessions (COMPLETED, FAILED, CANCELLED).
     *
     * @return list of deleted sessions (always the full list if this method succeeds)
     */
    public List<ResearchSession> deleteSessionsInBulk(List<UUID> sessionIds) {
        // ONE batched read for the whole batch instead of 2 × per-id findById (openspec/changes/
        // post-review-hardening B7). All-or-nothing semantics unchanged: standalone Mongo has no
        // multi-document transactions, so the guarantee relies on this up-front validation.
        Map<UUID, ResearchSession> found = new HashMap<>();
        for (ResearchSession s : sessionRepo.findAllById(sessionIds)) {
            found.put(s.getId(), s);
        }

        // Validate all sessions first — if any fail validation, reject entire batch (rollback behavior)
        for (UUID id : sessionIds) {
            ResearchSession session = found.get(id);
            if (session == null || "PROCESSING".equals(session.getStatus().name())) {
                throw new IllegalStateException("Cannot delete session: " + id + (session == null ? " (not found)" : " — is still processing"));
            }
        }

        // All validations passed — proceed with batch deletion, in the requested order
        List<ResearchSession> sessions = new java.util.ArrayList<>();
        for (UUID id : sessionIds) {
            sessions.add(found.get(id));
        }

        List<UUID> idsToDelete = sessions.stream().map(ResearchSession::getId).toList();
        if (!idsToDelete.isEmpty()) {
            sessionRepo.deleteAllById(idsToDelete); // embedded steps go away with their session document
            idsToDelete.forEach(this::deleteSessionLlmLogs);
            log.info("Deleted {} research sessions in bulk: {}", idsToDelete.size(), idsToDelete);
        }

        return sessions;
    }

}
