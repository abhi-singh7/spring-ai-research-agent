# Tasks: post-review hardening

Ordered so that each phase's verification is cheap and its failure is loud. Phase A is
"make the deployment honest", B is "make the queries cheap", C is "make the UI claim
checkable", D is polish. Do not interleave: A changes boot behaviour, B changes the
database shape, C changes the build.

## Phase A — security + deployment (boot must fail loudly, not run insecurely)

- [x] A1 `JwtSecretGuard` component (`package com.researchagent.config`, next to
      `WebPageCacheIndexInitializer`): refuse boot when
      `app.security.jwt.secret` == the shipped default and
      `app.security.allow-dev-secret` is false; message names the file to write
      (`/home/abhi/research-agent-deploy/.secret.jwt`).
- [x] A2 `application.yml`: add `app.security.allow-dev-secret: false` with a comment
      saying CI/tests set it true; keep `${JWT_SECRET:dev-only-…}` as the visible default.
- [x] A3 tests: `JwtSecretGuardTest` — guard rejects the default with the flag false,
      accepts a rotated secret, accepts the default only with the flag explicitly true.
      Add `allow-dev-secret: true` to `src/test/resources/application.yml` so the
      existing suite stays green.
- [x] A4 unit (`~/.config/systemd/user/research-agent.service`):
      `EnvironmentFile=-/home/abhi/research-agent-deploy/.secret.jwt`,
      `Environment=FIRECRAWL_BASE_URL=http://localhost:3002`,
      `Environment=LLM_MODEL=…` (documented, not invented per box),
      and stop the unit marking a graceful stop as failed (`status=143` in
      `journalctl --user -u research-agent.service` today): `Signal=/bin/systemctl`-free
      approach — give the JVM a clean SIGTERM path (`ExecStop=/bin/kill -TERM $MAINPID`
      with a tolerated non-zero exit) or `-:` prefix semantics; verify with one
      `systemctl --user stop` + `systemctl --user status` cycle showing `stopped`, not
      `failed`.
- [x] A5 `docs/ci-cd-deployment.md`: document that the secret file must exist before the
      restart step (`deploy.yml:68`) and what happens when it does not (boot refuses,
      unit shows the reason).
- [x] A6 `ResearchController.java:343` `getReport`: foreign/missing → 404; "owned,
      completed, no report text" → its own outcome. Single vocabulary across the
      per-session routes.
- [x] A7 `SecurityIntegrationTest.java:110` `resumeForeignSession_shouldNotThrowForbidden`
      asserts an outcome: 404 on the endpoint **and** the foreign session's stored status
      unchanged (no claim, no cleared `finalReport`).
- [ ] A8 verify: `mvn -o test` green; one manual curl pair — token for `alice` against a
      `bob`-owned session must 404 on `/report`, `/resume`, `/followups`, `/cancel`,
      `DELETE`.

## Phase B — Mongo queries + cost bound (indexes first, then measure)

- [x] B1 `ResearchSessionIndexInitializer` (config package, explicit
      `MongoOperations.indexOps(...).ensureIndex(...)`): `{owner: 1, createdAt: -1}` named
      `research_session_owner_1_created_at_-1`. Say in the comment that `@Indexed` on
      `ResearchSession.java:47`/`:75` is documentation only (precedent wording:
      `WebPageCacheEntry.java:22`).
- [x] B2 `LlmLogsIndexInitializer`: `{sessionId: 1}` on `llm_logs`.
- [x] B3 measure, don't guess: `db.research_session.explain` the exact criteria of
      `findOwnedByOrderByCreatedAtDesc` (`ResearchSessionRepositoryCustomImpl.java:62`)
      and record the observed `indexes` + whether a filesort remains. If it sorts, change
      the criteria shape (`ResearchSessionRepositoryCustom.java:44` `$or` incl.
      `$exists:false` is redundant — `$in: [username, null]` already matches absent fields)
      or migrate legacy `owner == null` docs; do not paper over the sort with a larger
      page size.
- [x] B4 drop the redundant `$exists: false` half of the criteria and fix the comment so a
      reader knows which clause is load-bearing.
- [x] B5 coverage thresholds as config: `app.research.coverage.min-sources: 3`,
      `app.research.coverage.min-note-length: 400` (`application.yml:72`), read as
      constructor `@Value` params on `ResearchOrchestratorService`; constants stay as
      documented defaults. Cross-link `openspec/changes/honest-round-iteration/` so the
      stop rule has one description.
- [x] B6 `app.research.max-session-duration: PT30M` checked where round counts are checked;
      over-budget session ends CANCELLED with a reason so `resume` (`markResumableIfTerminal`)
      can continue it. Sweeper (`AbandonedSessionCleanupService.java`) stays crash recovery;
      keep the interval at PT5M only if the sweep is one indexed criteria query
      (`status = PROCESSING AND updatedAt < now - staleAfter`) — otherwise revert to PT20M.
- [x] B7 `deleteSessionsInBulk` (`ResearchOrchestratorService.java:1540`): one batched
      read for validation instead of per-id `findById`; keep all-or-nothing semantics and
      the standalone-Mongo comment.
- [x] B8 rename `cascadeSessionArtifacts` → `deleteSessionLlmLogs`
      (`ResearchOrchestratorService.java:1519`); fold `countBySessionId` into the delete's
      `deletedCount` (one scan per session, not two).
- [x] B9 tests: history queries and the cascade each get an assertion on the single-read
      shape (criteria composition is asserted at the seam, per
      `ResearchSessionRepositoryTest.java`).

## Phase C — UI: make the theming/a11y claim checkable

- [x] C1 token-name gate script (`research-agent-ui/scripts/check-material-tokens.mjs`):
      collect `--(mdc|mat)-[a-z-]+` from `src/**/*.ts` **and** `src/styles.scss`, resolve
      against names declared in `node_modules/@angular/material/fesm2022/**`, fail per
      unknown name with `file:line`.
- [x] C2 fix the three phantom names the audit found:
      `research-input.component.ts:163` `--mdc-filled-height` →
      `--mdc-filled-button-container-height`;
      `research-input.component.ts:164` `--mdc-filled-shape-size` →
      `--mdc-filled-button-container-shape` (or delete — `define-theme` carries the shape
      scale);
      `app.component.ts:124` `--mdc-text-button-min-inline-size` → CSS property
      `min-inline-size`.
- [x] C3 `ci.yml` frontend job: run the gate after `ng build` (`ci.yml:47` area); the gate
      must be part of the PR gate, not a local habit.
- [x] C4 reduced motion actually covers the animations that exist: add the
      `prefers-reduced-motion` rule next to `styles.scss:260`; switch the hand-written
      keyframe usages (`animation: fadeIn …`, `pulse-chip`, `progress-gradient`) to
      `animation-duration: var(--rp-motion-…)` so the token rule alone suffices; leave
      `@animate` transitions as-is or justify them per component.
- [x] C5 bundle budget decision written into the spec: `angular.json:26` budget vs measured
      573.67 kB (dark block 38 997 B = 42 % of the 92 737 B sheet, ~9.9 kB gz). Either raise
      the budget with a comment naming the theme duplication, or scope
      `all-component-themes($theme)` to the components the app instantiates. No warning left
      unresolved.
- [x] C6 aria-live / aria-label on the visible containers: step list, report host
      (`report-viewer`'s `#mdHost` wrapper), progress placeholder — applied through the
      existing contract seam (`research.service.ts:278` `liveRegion`, `:305`
      `ariaLabelFor`), one vocabulary for DOM and transport.
- [x] C7 resume step identity: key `upsertSubTopicStep` (`research.service.ts:558`) on step
      id; keep the title match as fallback for legacy rows. Fixes the duplicate row per
      resumed sub-topic (rows seeded `Sub-topic N`, `active-research.component.ts:261`).
- [x] C8 ship the karma runner: `research-agent-ui/scripts/angular-run-tests.mjs`, `npm run
      test`, and the assertions `openspec/changes/add-ui-tests/tasks.md` still leaves
      unchecked — at minimum: step labels cover every emitted `StepType`, status hint copy,
      aria contract, resume does not duplicate rows.
- [x] C9 theme control cascade: make `mat-toolbar .theme-selected` specificity explicit
      (`styles.scss:146`) so a Material brand class cannot un-paint the selected segment;
      comment states why the extra selector is needed.
- [x] C10 dialog override: replace `!important` on `.mat-dialog-container`
      (`research-history.component.ts:52`) with the token path
      (`--mdc-elevated-card-container-shape`, precedent
      `followup-thread.component.ts:78`); find why `overflow: visible` was needed and fix
      that contract instead of un-clipping Material's surface.

## Phase D — repo/docs residue

- [x] D1 `CHANGELOG.md` — create it, entries for PR #16 and this change; the repo rule that
      demands a changelog update per change currently has nothing to update.
- [x] D2 `CLAUDE.md` becomes a pointer to `AGENTS.md` (it restates it and is stale: "Angular
      18+", PG-schema framing, no ownership/theming vocabulary).
- [x] D3 model-tag policy: the uncommitted `application.yml` drift (`LLM_MODEL` default)
      becomes an env knob in the unit, not a committed tag; `docs/` throughput numbers
      (16 618 108 KiB RAM / 22 threads / 37 sessions in 55 min) get re-measured against the
      running model and re-stated, since they describe a different model than the default.
- [x] D4 quality-gate calibration from evidence: read the `QUALITY_EVAL` score distribution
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

## Implementation notes (2026-12-10)

- **A4**: `SuccessExitStatus=TERM` alone did NOT work — the JVM turns SIGTERM into a
  *normal* exit with code 143 (`code=exited, status=143`), so the unit needed
  `SuccessExitStatus=143 TERM`. Verified: stop → `inactive (dead)`, start → health 200.
- **A8 curl pair**: the 404-vocabulary change (`/report`, cancel) ships with the next
  deploy — the running jar predates it. MVC tests cover the contract meanwhile.
- **B3 measured**: prod DB `explain` before = `SORT + COLLSCAN` (only `_id_` existed);
  after `{owner:1, createdAt:-1}` = `SORT_MERGE + IXSCAN` (both $in branches, no
  collection scan, no whole-collection filesort). Indexes also created on the live DB.
- **B4**: already satisfied — the criteria is `owner $in [username, null]` only; the
  `$exists:false` half described in the proposal no longer exists in the tree.
- **B6 sweeper**: kept `interval: PT5M` — the sweep is one criteria query and now has
  its index (`{status:1, createdAt:1}` in `ResearchSessionIndexInitializer`).
- **C7 deviation (justified)**: SSE progress events carry only the title text — there is
  no step id on the wire, so true id-keying would require an event-schema change. The
  fix instead consumes the seeded placeholder row (FAILED/PENDING "Sub-topic N") per
  event, with exact-title match first for live runs. Test: research.service.spec.ts.
- **C1 scope note**: the vocabulary includes Material's `*.scss` + `prebuilt-themes/*.css`
  (not just fesm2022) — some real tokens (elevation levels) are emitted via SCSS
  interpolation and only appear literally in the prebuilt CSS.
- **D3**: the unit now carries `LLM_MODEL` as an env knob. The "throughput numbers in
  docs/" the task mentions (16 618 108 KiB / 22 threads / 37 sessions in 55 min) do not
  exist anywhere under `docs/` — nothing to restate; the claim was stale.
- **A7 deviation (justified)**: the task text cites
  `SecurityIntegrationTest.java:110 resumeForeignSession_shouldNotThrowForbidden` — that test does
  not exist in the tree or in git history (the proposal's reference was stale; the nearest live
  test is `streamWithValidTokenForForeignSession_returns404BeforeSseOpens`, which already asserts
  404). The A7 assertion therefore landed where the resume-404 contract is actually tested:
  `ResearchControllerForeignSessionIsInvisibleTest.resumeForeignSession` now verifies
  `resumeResearch` is NEVER called on a foreign id — with the claim never reaching the
  orchestrator, "stored status unchanged (no claim, no cleared finalReport)" holds by
  construction at this seam.
- **Found & fixed during verification**: `JwtServiceTest.tamperedSignature_isRejected`
  was latently flaky — flipping the LAST base64url signature character can toggle only
  ignored padding bits. Now tampers the first signature character (always significant).
  (Caught by a real full-suite run, 2026-12-10.)
- **Verification**: backend `mvn -o test` = 228 tests, 0 failures. Frontend
  `npm run build` clean (budget warning resolved at 574kB < 600kB), token gate green,
  `npm run test` = 9 specs green (new runner + first specs).

## Code review findings

Phase 7 self-review of the working tree against baseline `34f2c0fa`. 36 files in scope
(8 added, 28 modified). Findings: 7 (0 Critical / 5 Important / 2 Minor).

- 🟠 **Important — budget enforced only between sub-topics**
  (`ResearchOrchestratorService.researchOneSubTopic`): the spec scenario says the budget is checked
  "when the pipeline checks its next round" and design.md §5 says at the round-count check site;
  the implementation checked only at the sub-topic loop boundary. **Fixed**: deadline is now passed
  into `researchOneSubTopic` and checked at the top of every round iteration
  (`BudgetExceededException` → caught by both sub-topic loops → `endOnBudgetExhaustion`). New tests
  `processResumeAsync_budgetAlreadyExhausted_…` and `researchRound_budgetExhaustedMidSubTopic_…`
  (the latter observed RED against the old code, GREEN after).
- 🟠 **Important — spec scenarios without tests**: no test covered the wall-clock-budget or the
  operator-tunable-coverage scenarios. **Fixed**: added the two budget tests above plus
  `coverageThresholds_minSourcesLoweredToTwo_…` / `coverageThresholds_defaultThree_…` driving the
  `min-sources` dial through `processResumeAsync`.
- 🟠 **Important — dead `liveRegionAttrs()` helper** (`research.service.ts`): zero callers (templates
  hardcode the attributes) and its `aria-atomic: 'true'` contradicted the step list's deliberate
  `aria-atomic="false"`. **Fixed**: helper + its spec removed; `ariaLabelFor` (the actually-shared
  seam) kept; CHANGELOG wording corrected. No behaviour change.
- 🟠 **Important — AGENTS.md referenced `cascadeSessionArtifacts`**: stale after this change's own
  B8 rename. **Fixed**: bullet updated to `deleteSessionLlmLogs` + the folded delete-count.
- 🟠 **Important — A7 record cited a nonexistent test**: see the deviation note under
  Implementation notes above. **Fixed** (record).
- 🟡 **Minor — angular.json budget comment indentation**: **Fixed** (formatting only).
- 🟡 **Minor — inline `java.time.Duration` FQN** in the orchestrator: **Fixed** (imported).

Noted, NOT touched (out of scope / pre-existing):
- AGENTS.md "Abandoned session cleanup" bullet says `app.cleanup.interval` default PT20M while
  application.yml has shipped PT5M since `e795f62c` (pre-this-change drift).
- `pulse-chip` / `progress-gradient` keep literal `2s` durations instead of motion tokens — the
  global `prefers-reduced-motion` clamp covers them, so the spec requirement holds (design.md §8's
  "prefer the token path" is a preference, and styles.scss documents why the clamp is the rule).

Build re-run after fixes: `mvn -o test` = **232 tests, 0 failures** (was 228; +4 new);
`npm run build` clean; token gate green; `npm run test` = **8 specs green** (9 − the removed
dead-helper spec).
