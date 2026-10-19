# Tasks: post-review hardening

Ordered so that each phase's verification is cheap and its failure is loud. Phase A is
"make the deployment honest", B is "make the queries cheap", C is "make the UI claim
checkable", D is polish. Do not interleave: A changes boot behaviour, B changes the
database shape, C changes the build.

## Phase A — security + deployment (boot must fail loudly, not run insecurely)

- [ ] A1 `JwtSecretGuard` component (`package com.researchagent.config`, next to
      `WebPageCacheIndexInitializer`): refuse boot when
      `app.security.jwt.secret` == the shipped default and
      `app.security.allow-dev-secret` is false; message names the file to write
      (`/home/abhi/research-agent-deploy/.secret.jwt`).
- [ ] A2 `application.yml`: add `app.security.allow-dev-secret: false` with a comment
      saying CI/tests set it true; keep `${JWT_SECRET:dev-only-…}` as the visible default.
- [ ] A3 tests: `JwtSecretGuardTest` — guard rejects the default with the flag false,
      accepts a rotated secret, accepts the default only with the flag explicitly true.
      Add `allow-dev-secret: true` to `src/test/resources/application.yml` so the
      existing suite stays green.
- [ ] A4 unit (`~/.config/systemd/user/research-agent.service`):
      `EnvironmentFile=-/home/abhi/research-agent-deploy/.secret.jwt`,
      `Environment=FIRECRAWL_BASE_URL=http://localhost:3002`,
      `Environment=LLM_MODEL=…` (documented, not invented per box),
      and stop the unit marking a graceful stop as failed (`status=143` in
      `journalctl --user -u research-agent.service` today): `Signal=/bin/systemctl`-free
      approach — give the JVM a clean SIGTERM path (`ExecStop=/bin/kill -TERM $MAINPID`
      with a tolerated non-zero exit) or `-:` prefix semantics; verify with one
      `systemctl --user stop` + `systemctl --user status` cycle showing `stopped`, not
      `failed`.
- [ ] A5 `docs/ci-cd-deployment.md`: document that the secret file must exist before the
      restart step (`deploy.yml:68`) and what happens when it does not (boot refuses,
      unit shows the reason).
- [ ] A6 `ResearchController.java:343` `getReport`: foreign/missing → 404; "owned,
      completed, no report text" → its own outcome. Single vocabulary across the
      per-session routes.
- [ ] A7 `SecurityIntegrationTest.java:110` `resumeForeignSession_shouldNotThrowForbidden`
      asserts an outcome: 404 on the endpoint **and** the foreign session's stored status
      unchanged (no claim, no cleared `finalReport`).
- [ ] A8 verify: `mvn -o test` green; one manual curl pair — token for `alice` against a
      `bob`-owned session must 404 on `/report`, `/resume`, `/followups`, `/cancel`,
      `DELETE`.

## Phase B — Mongo queries + cost bound (indexes first, then measure)

- [ ] B1 `ResearchSessionIndexInitializer` (config package, explicit
      `MongoOperations.indexOps(...).ensureIndex(...)`): `{owner: 1, createdAt: -1}` named
      `research_session_owner_1_created_at_-1`. Say in the comment that `@Indexed` on
      `ResearchSession.java:47`/`:75` is documentation only (precedent wording:
      `WebPageCacheEntry.java:22`).
- [ ] B2 `LlmLogsIndexInitializer`: `{sessionId: 1}` on `llm_logs`.
- [ ] B3 measure, don't guess: `db.research_session.explain` the exact criteria of
      `findOwnedByOrderByCreatedAtDesc` (`ResearchSessionRepositoryCustomImpl.java:62`)
      and record the observed `indexes` + whether a filesort remains. If it sorts, change
      the criteria shape (`ResearchSessionRepositoryCustom.java:44` `$or` incl.
      `$exists:false` is redundant — `$in: [username, null]` already matches absent fields)
      or migrate legacy `owner == null` docs; do not paper over the sort with a larger
      page size.
- [ ] B4 drop the redundant `$exists: false` half of the criteria and fix the comment so a
      reader knows which clause is load-bearing.
- [ ] B5 coverage thresholds as config: `app.research.coverage.min-sources: 3`,
      `app.research.coverage.min-note-length: 400` (`application.yml:72`), read as
      constructor `@Value` params on `ResearchOrchestratorService`; constants stay as
      documented defaults. Cross-link `openspec/changes/honest-round-iteration/` so the
      stop rule has one description.
- [ ] B6 `app.research.max-session-duration: PT30M` checked where round counts are checked;
      over-budget session ends CANCELLED with a reason so `resume` (`markResumableIfTerminal`)
      can continue it. Sweeper (`AbandonedSessionCleanupService.java`) stays crash recovery;
      keep the interval at PT5M only if the sweep is one indexed criteria query
      (`status = PROCESSING AND updatedAt < now - staleAfter`) — otherwise revert to PT20M.
- [ ] B7 `deleteSessionsInBulk` (`ResearchOrchestratorService.java:1540`): one batched
      read for validation instead of per-id `findById`; keep all-or-nothing semantics and
      the standalone-Mongo comment.
- [ ] B8 rename `cascadeSessionArtifacts` → `deleteSessionLlmLogs`
      (`ResearchOrchestratorService.java:1519`); fold `countBySessionId` into the delete's
      `deletedCount` (one scan per session, not two).
- [ ] B9 tests: history queries and the cascade each get an assertion on the single-read
      shape (criteria composition is asserted at the seam, per
      `ResearchSessionRepositoryTest.java`).

## Phase C — UI: make the theming/a11y claim checkable

- [ ] C1 token-name gate script (`research-agent-ui/scripts/check-material-tokens.mjs`):
      collect `--(mdc|mat)-[a-z-]+` from `src/**/*.ts` **and** `src/styles.scss`, resolve
      against names declared in `node_modules/@angular/material/fesm2022/**`, fail per
      unknown name with `file:line`.
- [ ] C2 fix the three phantom names the audit found:
      `research-input.component.ts:163` `--mdc-filled-height` →
      `--mdc-filled-button-container-height`;
      `research-input.component.ts:164` `--mdc-filled-shape-size` →
      `--mdc-filled-button-container-shape` (or delete — `define-theme` carries the shape
      scale);
      `app.component.ts:124` `--mdc-text-button-min-inline-size` → CSS property
      `min-inline-size`.
- [ ] C3 `ci.yml` frontend job: run the gate after `ng build` (`ci.yml:47` area); the gate
      must be part of the PR gate, not a local habit.
- [ ] C4 reduced motion actually covers the animations that exist: add the
      `prefers-reduced-motion` rule next to `styles.scss:260`; switch the hand-written
      keyframe usages (`animation: fadeIn …`, `pulse-chip`, `progress-gradient`) to
      `animation-duration: var(--rp-motion-…)` so the token rule alone suffices; leave
      `@animate` transitions as-is or justify them per component.
- [ ] C5 bundle budget decision written into the spec: `angular.json:26` budget vs measured
      573.67 kB (dark block 38 997 B = 42 % of the 92 737 B sheet, ~9.9 kB gz). Either raise
      the budget with a comment naming the theme duplication, or scope
      `all-component-themes($theme)` to the components the app instantiates. No warning left
      unresolved.
- [ ] C6 aria-live / aria-label on the visible containers: step list, report host
      (`report-viewer`'s `#mdHost` wrapper), progress placeholder — applied through the
      existing contract seam (`research.service.ts:278` `liveRegion`, `:305`
      `ariaLabelFor`), one vocabulary for DOM and transport.
- [ ] C7 resume step identity: key `upsertSubTopicStep` (`research.service.ts:558`) on step
      id; keep the title match as fallback for legacy rows. Fixes the duplicate row per
      resumed sub-topic (rows seeded `Sub-topic N`, `active-research.component.ts:261`).
- [ ] C8 ship the karma runner: `research-agent-ui/scripts/angular-run-tests.mjs`, `npm run
      test`, and the assertions `openspec/changes/add-ui-tests/tasks.md` still leaves
      unchecked — at minimum: step labels cover every emitted `StepType`, status hint copy,
      aria contract, resume does not duplicate rows.
- [ ] C9 theme control cascade: make `mat-toolbar .theme-selected` specificity explicit
      (`styles.scss:146`) so a Material brand class cannot un-paint the selected segment;
      comment states why the extra selector is needed.
- [ ] C10 dialog override: replace `!important` on `.mat-dialog-container`
      (`research-history.component.ts:52`) with the token path
      (`--mdc-elevated-card-container-shape`, precedent
      `followup-thread.component.ts:78`); find why `overflow: visible` was needed and fix
      that contract instead of un-clipping Material's surface.

## Phase D — repo/docs residue

- [ ] D1 `CHANGELOG.md` — create it, entries for PR #16 and this change; the repo rule that
      demands a changelog update per change currently has nothing to update.
- [ ] D2 `CLAUDE.md` becomes a pointer to `AGENTS.md` (it restates it and is stale: "Angular
      18+", PG-schema framing, no ownership/theming vocabulary).
- [ ] D3 model-tag policy: the uncommitted `application.yml` drift (`LLM_MODEL` default)
      becomes an env knob in the unit, not a committed tag; `docs/` throughput numbers
      (16 618 108 KiB RAM / 22 threads / 37 sessions in 55 min) get re-measured against the
      running model and re-stated, since they describe a different model than the default.
- [ ] D4 quality-gate calibration from evidence: read the `QUALITY_EVAL` score distribution
      out of `llm_logs` (`LlmLogRepository.findBySessionIdOrderByCreatedAtAsc`) and set
      `app.research.quality-eval.min-score` (`application.yml:76`) from the measured
      distribution; log the table in this change so the number has a reason.

## Verify

- [ ] `mvn -o test` (baseline 222 tests green on `5b5af8b7`) after Phase A and B.
- [ ] `npm run build` in `research-agent-ui` (baseline: EXIT=0 with the budget WARNING that
      Phase C5 resolves).
- [ ] One full research session on the deployed box: history loads in one DB read
      (`explain` recorded), the UI shows `Round 2 of 3` when gaps remain, resume shows one
      row per sub-topic, and the app refuses to boot with no `JWT_SECRET` written.
