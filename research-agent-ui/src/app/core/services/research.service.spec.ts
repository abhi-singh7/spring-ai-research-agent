import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { ResearchService } from './research.service';
import { AuthService } from './auth.service';

/**
 * Vocabulary + step-state contract tests (openspec/changes/post-review-hardening C8,
 * building on add-ui-tests / step-label-vocabulary / boot-session-restore).
 *
 * These guard the seams whose drift caused real user-visible bugs:
 *  - getStepName used to render raw enum tokens (QUALITY_EVAL shipped unlabelled);
 *  - resume used to append a DUPLICATE step row per re-researched sub-topic.
 */
describe('ResearchService (vocabulary contracts)', () => {
  let service: ResearchService;

  /** Every value of the backend StepType enum (model/enums/StepType.java) — keep in sync. */
  const BACKEND_STEP_TYPES = [
    'BREAKDOWN', 'SEARCH', 'READ', 'SYNTHESIS', 'SUBTOPIC', 'QUALITY_EVAL', 'FINAL_REPORT'
  ];

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        // The service only reads auth.getToken() when connecting; none of these tests hit the wire.
        { provide: AuthService, useValue: { getToken: () => null } }
      ]
    });
    service = TestBed.inject(ResearchService);
  });

  // ---------- step labels cover every emitted StepType (step-label-vocabulary regression) ----------

  it('getStepName labels every backend StepType — never leaks a raw enum token', () => {
    for (const type of BACKEND_STEP_TYPES) {
      const label = service.getStepName(type);
      expect(label).toBeTruthy();       // empty label = missing map entry
      expect(label).not.toBe(type);     // raw enum token = missing map entry
    }
  });

  it('QUALITY_EVAL renders as a human label (regression: raw QUALITY_EVAL in the UI)', () => {
    expect(service.getStepName('QUALITY_EVAL')).toBe('Quality Check');
  });

  it('getStepName numbers sub-topics after the existing rows', () => {
    expect(service.getStepName('SUBTOPIC')).toBe('Sub-topic 1'); // nothing seeded yet
    service.setStepsFromHistory([
      { orderIndex: 0, type: 'BREAKDOWN', status: 'COMPLETED' },
      { orderIndex: 1, type: 'SUBTOPIC', status: 'COMPLETED' },
      { orderIndex: 2, type: 'SUBTOPIC', status: 'COMPLETED' }
    ]);
    expect(service.getStepName('SUBTOPIC')).toBe('Sub-topic 3');
  });

  // ---------- status hint copy covers every ResearchStatus ----------

  it('statusHint has copy for every ResearchStatus the backend can emit', () => {
    for (const status of ['PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'CANCELLED']) {
      const hint = service.statusHint(status);
      expect(hint).toBeTruthy();  // unknown statuses fall through to the raw token
      expect(hint).not.toBe(status);
    }
  });

  it('terminal statuses tell the user resume exists (resume UX contract)', () => {
    expect(service.statusHint('FAILED')).toContain('resume');
    expect(service.statusHint('CANCELLED')).toContain('resume');
  });

  // ---------- aria contract (post-review-hardening C6) ----------

  it('ariaLabelFor labels every live-region kind', () => {
    for (const kind of ['steps', 'report', 'progress'] as const) {
      expect(service.ariaLabelFor(kind)).toBeTruthy();
    }
  });

  // ---------- resume step identity (post-review-hardening C7: no duplicate rows) ----------

  it('upsertSubTopicStep consumes a seeded placeholder instead of appending a duplicate row', () => {
    // Resume seeds generic "Sub-topic N" rows from stored steps (active-research loadSession);
    // the SSE events only carry the sub-topic title. Regression: every re-researched sub-topic
    // appended a NEW row next to its seeded one.
    service.setStepsFromHistory([
      { orderIndex: 0, type: 'BREAKDOWN', status: 'COMPLETED' },
      { orderIndex: 1, type: 'SUBTOPIC', status: 'FAILED' },          // will be re-researched
      { orderIndex: 2, type: 'SUBTOPIC', status: 'COMPLETED', content: 'done earlier' } // reused as-is
    ]);

    const upsert = (service as unknown as {
      upsertSubTopicStep: (title: string, status: string, description?: string) => void;
    }).upsertSubTopicStep.bind(service);

    upsert('Alpha sub-topic', 'IN_PROGRESS');

    const steps = service.researchSteps();
    expect(steps.length).toBe(3); // NO duplicate row appended
    expect(steps.some(s => s.name === 'Alpha sub-topic')).toBeTrue();
    // The reused COMPLETED row is untouched (names are whatever the history seeding produced).
    expect(steps.some(s => s.status === 'COMPLETED' && s.description === 'done earlier')).toBeTrue();

    // A later round for the same sub-topic updates the SAME row (exact-title match).
    upsert('Alpha sub-topic', 'IN_PROGRESS', 'round 2');
    const alphaRows = service.researchSteps().filter(s => s.name === 'Alpha sub-topic');
    expect(alphaRows.length).toBe(1);
    expect(alphaRows[0].description).toBe('round 2');
  });

  it('upsertSubTopicStep appends when no placeholder exists (fresh run)', () => {
    service.setStepsFromHistory([{ orderIndex: 0, type: 'BREAKDOWN', status: 'COMPLETED' }]);
    const upsert = (service as unknown as {
      upsertSubTopicStep: (title: string, status: string, description?: string) => void;
    }).upsertSubTopicStep.bind(service);

    upsert('Fresh sub-topic', 'IN_PROGRESS');
    expect(service.researchSteps().length).toBe(2);
    expect(service.researchSteps()[1].name).toBe('Fresh sub-topic');
  });
});