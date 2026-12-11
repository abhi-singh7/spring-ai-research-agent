# Design: post-review hardening

## Decisions

### 1. JWT secret: refuse, don't warn

`JwtService.java:35` length guard stays (a short secret is always a bug). Add a *second*,
separate guard at the config seam, not inside `JwtService`: a `config/JwtSecretGuard`
component (`@PostConstruct`, order after `JwtService`) that fails boot when
`app.security.jwt.secret` equals the shipped default **and**
`app.security.allow-dev-secret` is false. Rationale: `JwtService` answers "is this key
long enough"; "may this key be the publicly-known one" is a deployment policy, and putting
it in the service would couple an auth primitive to a deployment flag. A component owns
when it exists, so the guard belongs in `config/` like
`WebPageCacheIndexInitializer`.

Deploy side: the user unit (`~/.config/systemd/user/research-agent.service`) sets **no**
env, so today's jar provably runs on the dev secret. The unit gains
`Environment=JWT_SECRET=…` — read from `/home/abhi/research-agent-deploy/.secret.jwt`
(`0600`, `EnvironmentFile=-…`) so the secret never lives in a world-readable unit file,
and `deploy.yml` documents that the file must exist before the restart step (`deploy.yml:68`).

Failure mode to preserve: `Restart=on-failure` + `RestartSec=5` means a refused boot would
spin every 5 s. Set the guard to log the reason once per boot and exit non-zero; systemd
gives up after repeated fast failures. Keep the message actionable:
`JWT_SECRET missing — write /home/abhi/research-agent-deploy/.secret.jwt`.

### 2. Status codes: one vocabulary

`ResearchController.java:343` currently collapses three cases into one 400: foreign
owner, missing session, and "completed but no report text". Split them: foreign/missing
→ 404 (same as every other per-session route), "exists-and-owned but no report yet" →
204 or 404 with a distinct body — decide once and make `getStepName`-style vocabulary
visible in the UI test too. The rule the ownership change set is *invisible, never
forbidden*: never let a status code reveal that a foreign session exists.

### 3. Indexes: explicit, measured, scoped

Follow the established idiom (`WebPageCacheIndexInitializer.java`): one initializer
component per feature that owns its collection's indexes, run at startup with
`MongoOperations.indexOps(...).ensureIndex(...)`. Add `{owner: 1, createdAt: -1}` for
`research_session` and `{sessionId: 1}` for `llm_logs`, named so a rename is a
deliberate act. Keep the `@Indexed` annotations as documentation and say so in the
comment (precedent comment exists on `WebPageCacheEntry.java:22`).

Do **not** flip global `spring.data.mongodb.auto-index-creation` to true: it would make
index creation an invisible side effect of model annotations, i.e. every future field
annotation silently mutates the deployed database. Feature-scoped explicit creation keeps
"which indexes exist" a readable fact.

Verify with `db.research_session.explain(...)` on the actual `$or` criteria and record the
observed `indexes`/`usedImplicit` in the task; `$in: [username, null]` + sort may still
filesort. If it does, the fix is the criteria shape, not the index: `$in` on the leading
indexed field with a single value, or migrate legacy `owner == null` docs so the
`$exists:false` half of the criteria disappears.

### 4. Coverage thresholds become config

`app.research.coverage.min-sources: 3` and `app.research.coverage.min-note-length: 400`
in `application.yml:72` next to `default-max-iterations`, read as `@Value` constructor
params on the orchestrator (constructor injection convention), with the constants kept as
the documented defaults. This is where the honest-round-iteration stop rule reads its
numbers, so the config seam and the stop rule must sit together — one place decides
"covered", never two.

Then the round iteration rule reads: covered = `sources ≥ min-sources AND length ≥
min-note-length`, and gaps = open-questions non-empty. Config makes both dials visible to
a self-hosted operator without a rebuild, which is the point of the change.

### 5. Wall-clock budget for a session

`maxRounds` and `subTopicCount` bound *steps*, not *time*: each round is a tool-calling
exchange that can take minutes on the local model. Add
`app.research.max-session-duration` (default `PT30M`); the pipeline checks elapsed time at
the same place it checks round counts, and a session that exceeds it ends as
CANCELLED-with-a-reason (resumable) rather than running for hours. The abandoned-session
sweeper (`app.cleanup.stale-after: PT45M`) stays as crash recovery — the two must not be
confused: the budget is the bound, the sweeper is the recovery from a crash. Keep sweeper
interval at PT5M only if the sweep is a single indexed criteria query
(`status = PROCESSING AND updatedAt < now - staleAfter`); otherwise a five-minute
redundant full scan of `research_session` is worse than the old PT20M.

### 6. Aria contract placement: transport + DOM

`research.service.ts:278` `liveRegion` / `:305` `ariaLabelFor` apply the contract to the
SSE `EventSource`. The screen-reader announcement must also exist on what the eye reads:
the step list container, the report host, and the progress placeholder gain `aria-live`
(polite for steps, polite for report body) and `aria-label` naming the region
("Research steps", "Report"). Keep the contract in one helper so the DOM and the transport
share one vocabulary — the existing service seam is the place, not the components
(components read what the service says).

### 7. Token names: a CI gate, not a manual audit

A script (Node, next to the Angular build) scans `src/app/**/*.ts` for
`--(mdc|mat)-[a-z-]+`, resolves the set against the token names declared in
`node_modules/@angular/material/fesm2022/**`, and fails on unknown names. That converts a
class of silent styling rot into a red build and makes "colour is theme-driven because it
goes through Material tokens" a checked claim. Add it to `ci.yml` frontend job after the
build; keep it unambiguous when it fails (file:line per unknown name).

### 8. Reduced motion: cover the animations that exist

`styles.scss:260-277` zeroes `--rp-motion-*`, which the transition rules honour, but
keyframe animations and Angular `@animate` transitions ignore tokens. Add
`@media (prefers-reduced-motion: reduce) { *, *::before, *::after { animation-duration: 0.01ms !important; animation-iteration-count: 1 !important; transition-duration: 0.01ms !important; } }`.
Do not remove the animations: the spinner communicates indeterminate progress, and hiding
it removes information. The Angular `@animate` transitions remain visible-motion; the media
rule covers them only if the elements carry the animated class — verify per component and
prefer the token path (`animation-duration: var(--rp-motion-slow)`) for the hand-written
keyframes so the token rule alone suffices.

### 9. Bundle budget: state the cost

`angular.json:26` `maximumWarning: 520kb` is exceeded by 41.19 kB (total 573.67 kB); the
dark-scheme duplication is 38 997 raw bytes of the 92 737-byte sheet. The transferred
sheet is ~9.9 kB gz, so the failure is a raw-size budget artifact, not a transfer problem.
Decide and write the reason in `angular.json` comment-side documentation (a comment in
JSON is not legal → document it in `docs/firecrawl-self-hosted.md` companion or the
spec's tasks): raise the budget to the measured ceiling, or restrict
`all-component-themes($theme)` to the components the app instantiates (buttons, cards,
chips, dialogs, toolbar, spinner, icons) rather than Material's whole catalogue. A
warning left in a "production readiness" build is an unresolved decision.

### 10. Naming

`cascadeSessionArtifacts` (`ResearchOrchestratorService.java:1519`) is a foreign-key
cleanup on session deletion, not a cascade: `deleteSessionLlmLogs` states it. Fold
`countBySessionId` into the delete's `deletedCount` — the delete already knows.

### 11. Resume step identity

`research.service.ts:558` `upsertSubTopicStep` matches on title; resume rows are seeded
`Sub-topic N` (`active-research.component.ts:261`) while progress names by title →
duplicate row per resumed sub-topic. Key the upsert on the step id (ids are on the wire
and history rows carry `stepCount`), keep the title match as a fallback for legacy rows
without ids.

### 12. Docs: one changelog, one agent file

Create `CHANGELOG.md` (first entries: PR #16 and this change), and make `CLAUDE.md` a
pointer to `AGENTS.md` rather than a 127-line restatement — one source of truth, no drift.
Correct the review's earlier claim in passing: the *old* unit text that documented
`APP_RESEARCH_MIN_SOURCES`-style knobs is gone; the current unit exports no environment at
all, which is a stronger version of the same finding (the deployment has no tuning surface
and `JWT_SECRET`/`LLM_MODEL`/`FIRECRAWL_BASE_URL` always take their defaults).

### Quality-gate calibration (D4) — measured, decision: keep `min-score: 6`

`llm_logs` (prod DB, at implementation time) contains 5 QUALITY_EVAL round responses.
Extracted `overallScore` distribution:

| scores | min | median | max | below current threshold (6) |
|--------|-----|--------|-----|------------------------------|
| 8, 9, 9, 9, 9 | 8.0 | 9.0 | 9.0 | 0 / 5 |

Decision: **keep 6**. Rationale: n=5 is too thin to raise a threshold on a model that
grades its own reports (a local model scoring its own synthesis 8–9 tells us little about
what a *bad* report scores), and raising it on self-praising scores risks turning the
supplementary-research loop into a near-perpetual re-run. The measured cluster does prove
the current threshold is not a false-positive machine. Revisit when n ≥ 20 with at least
one observed sub-8 session to characterize the low tail.

## Consequences

- Boot can now fail loudly where it previously ran insecurely; the deploy workflow must
  create the secret file before restart, and the CI env (no JWT_SECRET) must keep
  `allow-dev-secret: true` or the new tests break.
- Explicit indexes make the deployed database's shape a reviewed artifact; an index rename
  or removal becomes an act, not an annotation side effect.
- Config-driven coverage thresholds make round iteration reproducible from the
  deployment: `openspec/changes/honest-round-iteration/` must be re-read alongside this
  change so the two specs describe one rule.
