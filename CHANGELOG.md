# Changelog

All notable changes to this project are documented here.
Format loosely follows [Keep a Changelog](https://keepachangelog.com/); the repo has no
semantic-release automation, so entries are written per merged change (OpenSpec change
id in parentheses).

## [Unreleased]

### Security & deployment (post-review-hardening)
- **JWT boot guard**: the app now REFUSES to boot with the shipped dev-only default secret
  unless `app.security.allow-dev-secret: true` (tests/CI). `JwtSecretGuard` names the
  secret file (`/home/abhi/research-agent-deploy/.secret.jwt`) in the error.
- **systemd unit**: `EnvironmentFile=-…/.secret.jwt` + `FIRECRAWL_BASE_URL` / `LLM_MODEL`
  env knobs; `SuccessExitStatus=143 TERM` so a graceful stop is no longer recorded as a
  failed unit.
- **Uniform 404 vocabulary**: `GET /{id}/report` and `DELETE /{id}` now answer 404 for
  missing/foreign sessions like every other per-session route (previously 400, which
  confirmed existence). Owned-but-wrong-state keeps its own outcome (400).

### Research pipeline
- **Coverage thresholds are config**: `app.research.coverage.min-sources` /
  `min-note-length` (defaults 3 / 400) replace hard-coded constants.
- **Wall-clock budget**: `app.research.max-session-duration` (default PT30M) — an
  over-budget run ends as a resumable CANCELLED (not FAILED) so `resume` continues it.
- **Mongo indexes are explicit**: `{owner, createdAt}`, `{status, createdAt}` on
  `research_session` and `{sessionId}` on `llm_logs` created at startup (Spring Data
  MongoDB 5.x does not auto-create). Measured history query: `SORT+COLLSCAN` →
  `SORT_MERGE+IXSCAN`.
- **Cheaper deletes**: bulk delete validates with one batched read (was 2×N `findById`);
  the llm_logs cascade deletes via the delete's own count (was count + delete).

### UI
- **Material token gate** (`scripts/check-material-tokens.mjs`, runs in CI): invented
  `--mdc-*`/`--mat-*` token names fail the build; the three phantom tokens from PR #16
  are fixed.
- **Resume step identity**: re-researched sub-topics consume their seeded placeholder
  row instead of appending a duplicate.
- **a11y contract on the DOM**: polite live region on the step list and progress
  placeholder, named region on the report host — region labels come from the shared
  `ResearchService.ariaLabelFor` seam (liveness attributes are per-container:
  the step list is non-atomic, the placeholder atomic).
- **Reduced motion is now honest**: the `prefers-reduced-motion` block also clamps
  hand-written CSS animations; the history fade reads the motion token.
- **Bundle budget** raised 520kb → 600kb with the theme-duplication rationale documented
  (measured: 574kB initial).
- **Karma runner shipped**: `npm run test` (headless Chrome) + the first real specs —
  step-label vocabulary, status hints, aria contract, resume identity.
- Dialog surface shape via Material tokens (no `!important` overrides); theme-switch
  selected-segment specificity pinned.

## [0.0.1] — 2026-10-19 (PR #16: production-readiness fixes)
- Per-session ownership gate (`owner` on sessions; foreign ids are invisible — 404, never
  403) + JWT auth on `/api/research/**`.
- Bounded research params (`@Max` on `maxIterations`/`subTopicCount` + service clamps).
- History rows ship as `ResearchSessionSummaryDTO` instead of full entities.
- Honest round iteration: coverage alone no longer ends iteration — open questions decide.
- Class-scoped dark Material theme, user-selectable via the toolbar scheme switch.
- Boot session restore (`/api/auth/me` validation; transport failure ≠ expiry) and the
  step-label vocabulary fix (`QUALITY_EVAL`).

([post-review-hardening](openspec/changes/post-review-hardening/),
[session-ownership](openspec/changes/session-ownership/),
[history-summary-payload](openspec/changes/history-summary-payload/),
[honest-round-iteration](openspec/changes/honest-round-iteration/),
[boot-session-restore](openspec/changes/boot-session-restore/))