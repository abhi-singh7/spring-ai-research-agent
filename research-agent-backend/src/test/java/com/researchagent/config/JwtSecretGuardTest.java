package com.researchagent.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guard has exactly one job: a deployment that forgot to set JWT_SECRET must fail loudly at
 * boot instead of running with the forgeable shipped default (openspec/changes/post-review-hardening A1).
 */
class JwtSecretGuardTest {

    private static final String ROTATED_SECRET = "a-rotated-secret-of-considerable-length-0123456789";

    @Test
    void defaultSecretWithoutOptOut_refusesToBoot() {
        JwtSecretGuard guard = new JwtSecretGuard(JwtSecretGuard.DEV_DEFAULT_SECRET, false);

        IllegalStateException e = assertThrows(IllegalStateException.class, guard::refuseDevSecretInProduction);
        assertTrue(e.getMessage().contains(".secret.jwt"), "error must name the secret file to write");
    }

    @Test
    void rotatedSecret_boots() {
        assertDoesNotThrow(() -> new JwtSecretGuard(ROTATED_SECRET, false).refuseDevSecretInProduction());
    }

    @Test
    void defaultSecretWithExplicitOptOut_boots() {
        // Tests/CI path: src/test/resources/application.yml sets allow-dev-secret: true.
        assertDoesNotThrow(() -> new JwtSecretGuard(JwtSecretGuard.DEV_DEFAULT_SECRET, true).refuseDevSecretInProduction());
    }
}