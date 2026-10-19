# Proposal: post-review hardening (follow-ups to PR #16)

PR #16 (`Feature/production-readiness-fixes`, merged at `34f2c0fa`) built the ownership
gate, the bounded-research clamps, the history summary DTO, honest round iteration and the
class-scoped Material theming. Its review left a set of findings that are *around* those
good cores rather than inside them. This change schedules that residue, ordered by the cost
of being wrong in a self-hosted deployment.

## Motivation (measured, not assumed)

| Evidence | What it proves |
|---|---|
| `~/.config/systemd/user/research-agent.service` has **no `Environment=` line at all** while `application.yml` templates `${JWT_SECRET:…}`, `${LLM_MODEL:…}`, `${FIRECRAWL_BASE_URL:…}` | the deployed jar *always* signs with the shipped dev default secret |
| `JwtService.java:35` only refuses secrets `< 32` bytes; the default at `application.yml:69` is 46 bytes | a forgeable HS256 key boots without complaint — every minted `{"sub":"alice"}` token passes the ownership gate |
| `application.yml` has no `spring.data.mongodb.auto-index-creation` and Spring Data MongoDB 5.x defaults it `false` (see `WebPageCacheIndexInitializer.java:14`) | `@Indexed` on `owner` (`ResearchSession.java:47`) and `createdAt` (`:75`) create nothing; `findOwnedByOrderByCreatedAtDesc` (`ResearchSessionRepositoryCustomImpl.java:62`) scans + filesorts per history page |
| `MIN_SOURCES_FOR_COVERAGE = 3` / `MIN_NOTE_LENGTH_FOR_COVERAGE = 400` are `static final` (`ResearchOrchestratorService.java:59`, `:60`) | the coverage heuristic that now decides round iteration cannot be tuned from the deployment |
| `git diff` audit: `--mdc-filled-height`, `--mdc-filled-shape-size`, `--mdc-text-button-min-inline-size` are used but exist in no `@angular/material` release | three token names are silent no-ops; the token-name discipline the theming work claims was never machine-checked |
| `@keyframes fadeIn` / `pulse-chip` / `progress-gradient` and `@animate` transitions persist in 4 components | `--rp-motion-*` zeroing (`styles.scss:260`) does not stop them — "one rule for reduced motion" is false today |
| `angular.json` budget `520kb` vs built `573.67 kB`; the dark block is 38 997 B ≈ 42 % of the 92.7 kB sheet | the theming work is what blew the bundle budget |
| `openspec/changes/add-ui-tests/tasks.md` all unchecked, `angular-run-tests.mjs` absent, `npm run test` exits 1 | the a11y/aria contract (`research.service.ts:278` `liveRegion`, `:305` `ariaLabelFor`) is asserted nowhere, and the visible DOM containers carry no `aria-live`/`aria-label` |
| `SecurityIntegrationTest.java:110` `resumeForeignSession_shouldNotThrowForbidden` has no assertion | a security test that cannot fail |
| `ResearchController.java:343` `getReport` → 400 for a foreign session | breaks the invisible-not-forbidden contract the ownership change established elsewhere (`:320` `ownResearch` → 404) |
| `ResearchController.java:1540` `deleteSessionsInBulk` + `ResearchOrchestratorService.java:1519` `cascadeSessionArtifacts` | 2 `findById` reads per selected id (controller ownership pre-check + orchestrator validation) plus `countBy` + `delete` = 2 scans per session |
| `research.service.ts:558` `upsertSubTopicStep` matches on `title.toLowerCase()`; resume seeds rows named `Sub-topic N` (`active-research.component.ts:261`) | every resume appends a duplicate step row — user-visible |
| `journalctl --user -u research-agent.service` → `Main process exited, code=exited, status=143/n/a` after `GracefulShutdown`, unit `Active: failed` | a normal stop marks the unit failed (exit 143 = JVM killed by SIGTERM), so the deploy health gate (`deploy.yml:76`) reads a stop as a crash |
| no `CHANGELOG.md` exists; `CLAUDE.md` (9261 B, 127 lines) is stale vs the rewritten `AGENTS.md` | the repo's own doc rules have nothing to update and two sources of truth drift |

## What changes (capabilities touched)

1. **security** — boot guard for the JWT secret; uniform 404 for foreign sessions; make the
   foreign-resume test assert an outcome.
2. **research cost bound** — coverage thresholds become config, per-session wall-clock budget,
   bulk-delete batching, rename the log cascade to what it is.
3. **mongo storage** — explicit index creation for the query dimensions the ownership change
   introduced (`{owner, createdAt}`) and `llm_logs.sessionId`.
4. **ui theming / a11y** — token-name validation in CI, fix the three phantom tokens, make
   reduced motion actually cover the app, decide the bundle budget, put the aria-live/aria-label
   contract on the DOM containers.
5. **ui research view** — key resume step upserts on step id, not title.
6. **deployment** — env surface in the systemd unit (model, JWT secret, Firecrawl base URL) and
   a unit that does not mark a graceful stop as failed.
7. **docs** — one `CHANGELOG.md`, and `CLAUDE.md` points at `AGENTS.md` instead of restating it.

## Out of scope (deliberate)

- Provider-native structured output (local OpenAI-compatible endpoint; the prompt-based
  `BeanOutputConverter` path is a kept decision, see `openspec/changes/use-spring-ai-structured-output/`).
- Splitting the dark theme into a second stylesheet (the class-scoped single sheet is a kept
  decision — `styles.scss:18-30`).
- The uncommitted model-tag drift in `application.yml` (`unsloth/LFM2.5-24B-A2B-GGUF:UD-Q3_K_XL`)
  stays a working-tree knob; `LLM_MODEL` env is the right lever, not a committed tag.
