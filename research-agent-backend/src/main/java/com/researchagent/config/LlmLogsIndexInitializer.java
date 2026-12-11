package com.researchagent.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.stereotype.Component;

/**
 * Explicitly ensures the {@code llm_logs} index that backs the two sessionId-keyed reads:
 * the per-session call history ({@code findBySessionIdOrderByCreatedAtAsc}) and the delete-time
 * cascade on session deletion ({@code deleteBySessionId}). Spring Data MongoDB 5.x does not
 * auto-create annotation indexes (see {@code WebPageCacheIndexInitializer} for the full story).
 */
@Slf4j
@Component
public class LlmLogsIndexInitializer {

    private final MongoOperations mongoOperations;

    public LlmLogsIndexInitializer(MongoOperations mongoOperations) {
        this.mongoOperations = mongoOperations;
    }

    @PostConstruct
    void ensureIndexes() {
        mongoOperations.indexOps("llm_logs").ensureIndex(
                new Index("sessionId", Sort.Direction.ASC).named("llm_logs_session_id_1"));
        log.info("Ensured llm_logs index: {sessionId: 1}");
    }
}