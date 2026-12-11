package com.researchagent.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.stereotype.Component;

/**
 * Explicitly ensures the {@code research_session} index that backs the owner-scoped history query
 * ({@code findOwnedByOrderByCreatedAtDesc}: filter {@code owner $in [user, null]}, sort
 * {@code createdAt} desc, skip/limit).
 *
 * <p>Spring Data MongoDB 5.x (Spring Boot 4) defaults
 * {@code spring.data.mongodb.auto-index-creation} to <b>false</b>, so the {@code @Indexed}
 * annotations on {@code ResearchSession.owner}/{@code createdAt} are DOCUMENTATION ONLY — no index
 * exists unless created here (precedent wording: {@code WebPageCacheEntry}). Without it every
 * history page is a collection scan + in-memory sort.
 */
@Slf4j
@Component
public class ResearchSessionIndexInitializer {

    private final MongoOperations mongoOperations;

    public ResearchSessionIndexInitializer(MongoOperations mongoOperations) {
        this.mongoOperations = mongoOperations;
    }

    @PostConstruct
    void ensureIndexes() {
        // Must stay in sync with @Document(collection = "research_session") on ResearchSession.
        mongoOperations.indexOps("research_session").ensureIndex(
                new Index().on("owner", Sort.Direction.ASC)
                        .on("createdAt", Sort.Direction.DESC)
                        .named("research_session_owner_1_created_at_-1"));
        // The stale-session sweeper (AbandonedSessionCleanupService) is one criteria query
        // {status, createdAt < cutoff} — this keeps its PT5M sweep an indexed read (post-review-hardening B6).
        mongoOperations.indexOps("research_session").ensureIndex(
                new Index().on("status", Sort.Direction.ASC)
                        .on("createdAt", Sort.Direction.ASC)
                        .named("research_session_status_1_created_at_1"));
        log.info("Ensured research_session indexes: {owner:1, createdAt:-1} and {status:1, createdAt:1}");
    }
}