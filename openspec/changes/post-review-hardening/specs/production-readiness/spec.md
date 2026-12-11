# Spec delta: production readiness (post-review hardening)

## ADDED Requirements

### Requirement: Deployment signing key is never the shipped default
The system MUST refuse to boot when the JWT signing secret equals the value shipped in
`application.yml` unless `app.security.allow-dev-secret` is explicitly true.
Reason: an HS256 key that is public in a public repository lets any caller mint a token
with any `sub`, and `sub` is the sole input to the per-session ownership gate
(`ResearchController.java:320` `ownResearch`).

#### Scenario: no JWT_SECRET in the environment
- **Given** a box whose service environment exports no `JWT_SECRET`
- **When** the app boots
- **Then** boot fails with a message naming the file to write
- **And** no endpoint is reachable

#### Scenario: test environment opts in
- **Given** `app.security.allow-dev-secret: true` (test/CI config)
- **When** the app boots with the default secret
- **Then** boot succeeds

### Requirement: Foreign sessions are invisible at every per-session route
Every per-session route MUST answer 404 for a session the caller does not own, including
the report route. A status code MUST NOT reveal that a foreign session exists.

#### Scenario: report of a foreign session
- **Given** a token whose `sub` is not the session's `owner`
- **When** `GET /api/research/{id}/report`
- **Then** the response is 404 with the same body as for a nonexistent id

### Requirement: Coverage heuristic is operator-tunable
`min-sources` and `min-note-length` that decide "covered" MUST be config keys in
`application.yml`, not compile-time constants, because they are the dial that decides
whether research iterates.

#### Scenario: lower the bar without a rebuild
- **Given** `app.research.coverage.min-sources: 2`
- **When** the pipeline evaluates a sub-topic note citing 2 URLs
- **Then** coverage is satisfied for that session without recompiling

### Requirement: A session has a wall-clock budget
A research session MUST end as CANCELLED-with-reason once its elapsed time exceeds
`app.research.max-session-duration`, so a resumed session can continue it. The abandoned
session sweeper is crash recovery, not the bound.

#### Scenario: budget exceeded mid-iteration
- **Given** a PROCESSING session older than the budget
- **When** the pipeline checks its next round
- **Then** the session ends CANCELLED with a reason and remains resumable

### Requirement: Deployed queries name their indexes
`research_session` MUST carry `{owner, createdAt}` and `llm_logs` MUST carry `{sessionId}`
created explicitly at startup. Model `@Indexed` annotations are documentation;
`spring.data.mongodb.auto-index-creation` stays at its Spring Data 5.x default (false).

#### Scenario: history page for one owner
- **Given** the criteria of `findOwnedByOrderByCreatedAtDesc`
- **When** explained against the deployed collection
- **Then** the `{owner, createdAt}` index is used and the observed explain output is recorded
  in the change that introduced the query

### Requirement: Material token names are validated in CI
The frontend build MUST fail on any `--mdc-*`/`--mat-*` custom property used in app source
that `@angular/material` does not declare.

#### Scenario: a phantom token lands
- **Given** `--mdc-filled-height` used at `research-input.component.ts:163`
- **When** CI runs the token gate
- **Then** the frontend job fails citing that file and line

### Requirement: Reduced motion covers every animation the app ships
`prefers-reduced-motion` MUST neutralise the hand-written keyframe animations and the
progress spinner motion, not only the `--rp-motion-*` durations.

#### Scenario: OS prefers reduced motion
- **Given** a user whose system prefers reduced motion
- **When** a session is PROCESSING
- **Then** no keyframe animation runs (chip pulse, gradient sweep, row fadeIn)
- **And** indeterminate progress is still communicated without motion

### Requirement: Resume does not duplicate step rows
The live step list MUST key its upsert on the step id, so a resumed session renders one row
per sub-topic.

#### Scenario: resume of a two-sub-topic session
- **Given** a FAILED session with two completed sub-topic steps
- **When** the user resumes and watches the live view
- **Then** exactly two sub-topic rows are present, named consistently with the plan
