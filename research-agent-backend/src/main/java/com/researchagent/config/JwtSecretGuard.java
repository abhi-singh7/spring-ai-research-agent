package com.researchagent.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Refuses to boot when the app would sign JWTs with the shipped dev-only default secret.
 *
 * <p>The failure mode this prevents: a deployment that templates {@code ${JWT_SECRET:...}} but
 * whose systemd unit defines no {@code Environment=}/{@code EnvironmentFile=} for it — the jar
 * then silently boots with the committed dev secret, and anyone who has read this repository can
 * forge a valid {@code {"sub":"…"}} token that passes the per-session ownership gate
 * (openspec/changes/session-ownership). {@code JwtService} only checks secret <i>length</i>,
 * which the dev default satisfies, so the guard has to compare against the literal.
 *
 * <p>Tests and CI opt out explicitly via {@code app.security.allow-dev-secret: true}.
 */
@Slf4j
@Component
public class JwtSecretGuard {

    /** Must stay byte-identical to the {@code ${JWT_SECRET:...}} fallback in application.yml. */
    static final String DEV_DEFAULT_SECRET = "dev-only-research-agent-jwt-secret-change-me!";

    private final String secret;
    private final boolean allowDevSecret;

    public JwtSecretGuard(@Value("${app.security.jwt.secret}") String secret,
                          @Value("${app.security.allow-dev-secret:false}") boolean allowDevSecret) {
        this.secret = secret;
        this.allowDevSecret = allowDevSecret;
    }

    @PostConstruct
    void refuseDevSecretInProduction() {
        if (allowDevSecret) {
            log.debug("JWT dev-secret guard bypassed (app.security.allow-dev-secret=true)");
            return;
        }
        if (DEV_DEFAULT_SECRET.equals(secret)) {
            throw new IllegalStateException("""
                    REFUSING TO BOOT: app.security.jwt.secret is the shipped dev-only default.
                    Every token this process mints could be forged by anyone who has read this repo.
                    Write a strong random secret (>= 32 bytes, e.g. `openssl rand -base64 48`) to
                    /home/abhi/research-agent-deploy/.secret.jwt as a systemd EnvironmentFile entry
                    (JWT_SECRET=...) and reload the research-agent service. Tests/CI may opt out with
                    app.security.allow-dev-secret=true.""");
        }
    }
}