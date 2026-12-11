import { Injectable, signal, computed, inject, DestroyRef } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { environment } from '../../../environments/environment';
import { Subject, Observable, tap } from 'rxjs';
import * as ResearchModels from '../models/research.model';
import { AuthService } from './auth.service';

@Injectable({ providedIn: 'root' })
export class ResearchService {

  private readonly baseUrl = environment.apiUrl + '/api/research';
  private http = inject(HttpClient);
  private destroyRef = inject(DestroyRef);
  private auth = inject(AuthService);

  // Reactive State via Signals
  /** Currently active research session */
  readonly researchSession = signal<ResearchModels.ResearchSession | null>(null);

  /** List of research steps as received via SSE events */
  private _researchStepsSignal = signal<ResearchModels.ResearchStep[]>([]);
  readonly researchSteps = this._researchStepsSignal.asReadonly();

  /** Whether the SSE connection is live and receiving events */
  readonly isStreaming = signal(false);

  /** Accumulated final report content (built from REPORT_CHUNK events) */
  private _reportContentSignal = signal<string>('');
  readonly reportContent = this._reportContentSignal.asReadonly();

  /** Error notifications - components subscribe to show inline toast notifications */
  private readonly errorSubject = new Subject<string>();
  readonly error$ = this.errorSubject.asObservable();

  /** Whether to display accumulated streaming content before final report is ready */
  readonly shouldDisplayStreamingContent = computed(() => {
    const session = this.researchSession();
    return session !== null && !session.finalReport && session.status === 'PROCESSING';
  });

  // Derived State via Computed Signals
  readonly progressPercent = computed(() => {
    const steps = this.researchSteps();
    if (!steps.length) return 0;
    const completedCount = steps.filter(s => s.status === 'COMPLETED').length;
    const inProgressCount = steps.filter(s => s.status === 'IN_PROGRESS').length;

    // Each COMPLETED step = 1 point, each IN_PROGRESS step = 0.5 points (partial credit)
    const progressPoints = completedCount + (inProgressCount * 0.5);

    // Once the breakdown step reports the planned sub-topic count, use the known final
    // total (breakdown + N sub-topics + report) so the bar moves smoothly instead of
    // jumping as new steps appear; otherwise fall back to the current step count.
    const breakdown = steps.find(s => /^Topic broken down into \d+/.test(s.description ?? ''));
    const expectedTotal = breakdown
      ? Number(breakdown.description!.match(/^Topic broken down into (\d+)/)![1]) + 2
      : steps.length;

    return Math.min(100, Math.round((progressPoints / expectedTotal) * 100));
  });

  readonly activeStepIndex = computed(() => {
    const steps = this.researchSteps();
    const idx = steps.findIndex(s => s.status === 'IN_PROGRESS');
    return idx >= 0 ? idx : -1;
  });

  // SSE Connection (Primary method)
  private sseSource: EventSource | null = null;
  private stallTimer: ReturnType<typeof setTimeout> | null = null;

  /** Reconnect attempts across connection generations — reset on 'open', so backoff actually escalates. */
  private sseReconnectAttempts = 0;

  /** Connect to the SSE stream for a given session */
  connectSse(sessionId: string, streamUrl?: string): void {
    this.disconnectSse();

    // EventSource cannot set headers, so the JWT rides the query string (Phase 1 backend contract).
    // Built here — not in components — because reconnects call connectSse(sessionId) without a URL;
    // reading the token at connect time also picks up a fresh login mid-session.
    const base = streamUrl || `${this.baseUrl}/stream/${sessionId}`;
    const token = this.auth.getToken();
    const url = token
      ? `${base}${base.includes('?') ? '&' : '?'}token=${encodeURIComponent(token)}`
      : base;
    this.sseSource = new EventSource(url);
    this.isStreaming.set(true);

    // PROGRESS events - update the active step and progress
    this.sseSource.addEventListener('PROGRESS', (event: unknown) => {
      const data: ResearchModels.ProgressSseEvent = JSON.parse((event as MessageEvent).data);
      this.handleProgress(data);
    });

    // CONTENT events - streaming text content as it arrives
    this.sseSource.addEventListener('CONTENT', (event: unknown) => {
      const data: ResearchModels.ContentSseEvent = JSON.parse((event as MessageEvent).data);
      this.appendContent(data.payload);
    });

    // REPORT_CHUNK events - accumulate the final report and reset stall timer on every chunk
    let lastChunkTime = 0;
    this.sseSource.addEventListener('REPORT_CHUNK', (event: unknown) => {
      const data: ResearchModels.ReportChunkSseEvent = JSON.parse((event as MessageEvent).data);
      console.log('[ResearchService] REPORT_CHUNK received:', data.payload);
      this._reportContentSignal.update(content => content + data.payload);

      // Reset the stall timer on every chunk arrival — LLMs stream slowly on local models
      lastChunkTime = Date.now();
      if (this.stallTimer) {
        clearTimeout(this.stallTimer);
      }
      this.startStallTimer(sessionId);
    });

    // REPORT_DONE events - full report is ready
    this.sseSource.addEventListener('REPORT_DONE', (event: unknown) => {
      const data: ResearchModels.ReportDoneSseEvent = JSON.parse((event as MessageEvent).data);
      console.log('[ResearchService] REPORT_DONE received:', data.payload);
      this._reportContentSignal.set(data.payload);
      this.clearStallTimer();

      // Only update steps if session status hasn't been changed by polling yet
      const currentSessionStatus = this.researchSession()?.status;
      if (!currentSessionStatus || currentSessionStatus === 'PROCESSING') {
        this._researchStepsSignal.update(prev => prev.map(s => ({
          ...s,
          status: (s.status === 'IN_PROGRESS' ? 'COMPLETED' as ResearchModels.ResearchStep['status'] : s.status)
        })));
      }

      // Update session to COMPLETED and persist the final report into it so the report renders immediately —
      // components key off `researchSession().finalReport`, which polling may not have set yet.
      this.researchSession.update(s => s ? ({ ...s, status: 'COMPLETED', finalReport: data.payload }) : null);
      // Stop streaming — report is fully received, no more events expected
      this.isStreaming.set(false);
    });

    // STEP_COMPLETE events - mark a step as complete
    this.sseSource.addEventListener('STEP_COMPLETE', (event: unknown) => {
      const data: ResearchModels.StepCompleteSseEvent = JSON.parse((event as MessageEvent).data);
      this.handleStepComplete(data);
    });

    // ERROR events - handle errors from the backend
    this.sseSource.addEventListener('ERROR', (event: unknown) => {
      const data: ResearchModels.ErrorSseEvent = JSON.parse((event as MessageEvent).data);
      this.errorSubject.next(data.payload);
      this.researchSession.update(s => s ? ({ ...s, status: 'FAILED' }) : null);
    });

    // REPORT_START events - report generation has begun (start stall timer)
    this.sseSource.addEventListener('REPORT_START', (event: unknown) => {
      const data: ResearchModels.ReportStartSseEvent = JSON.parse((event as MessageEvent).data);
      let steps = this.researchSteps();

      if (!steps.some(s => s.name === 'Generating Report')) {
        // First REPORT_START — add "Generating Report" step
        // If there's a dynamic placeholder step but no real sub-topic steps, remove it first
        if (steps.length === 1 && steps[0].name === 'Researching Sub-topics') {
          this._researchStepsSignal.set([]);
          steps = [];
        }

        // Mark any remaining IN_PROGRESS sub-topic steps as COMPLETED before adding report step
        const inProgressSubTopics = steps.filter(s => s.status === 'IN_PROGRESS');
        if (inProgressSubTopics.length > 0) {
          this._researchStepsSignal.update(prev => prev.map((s, i) => ({
            ...s,
            status: (s.status === 'IN_PROGRESS' ? 'COMPLETED' : s.status) as ResearchModels.ResearchStep['status']
          })));
        }

        this._researchStepsSignal.update(prev => [
          ...prev,
          { stepNumber: prev.length + 1, name: 'Generating Report', status: 'IN_PROGRESS' as ResearchModels.ResearchStep['status'] }
        ]);
      } else if (steps.some(s => s.name === 'Generating Report')) {
        // "Generating Report" already exists — ensure IN_PROGRESS
        const idx = steps.findIndex(s => s.name === 'Generating Report');
        if (idx >= 0) {
          this._researchStepsSignal.update(prev => prev.map((s, i) =>
            i === idx ? { ...s, status: 'IN_PROGRESS' as ResearchModels.ResearchStep['status'] } : s
          ));
        }
      }

      // Mark the previous IN_PROGRESS step as COMPLETED (if any exists)
      const updatedSteps = this.researchSteps();
      const prevInProgressIdx = updatedSteps.findIndex(s => s.status === 'IN_PROGRESS' && s.name !== 'Generating Report');
      if (prevInProgressIdx >= 0) {
        this._researchStepsSignal.update(prev => prev.map((s, i) => ({
          ...s,
          status: (i === prevInProgressIdx ? 'COMPLETED' : s.status) as ResearchModels.ResearchStep['status']
        })));
      }

      // Start stall timer — if no REPORT_CHUNK arrives within 30s, force completion via polling
      this.startStallTimer(sessionId);
    });

    // Open event - connection established (also proves a reconnection actually worked → reset the counter)
    this.sseSource.addEventListener('open', () => {
      console.log('[ResearchService] SSE connected for session:', sessionId);
      this.sseReconnectAttempts = 0;
    });

    // Error / reconnect handling with exponential backoff.
    // Attempts are a SERVICE field (not per-connection): each connectSse() builds a fresh EventSource and old
    // closures die, so a closure-local counter could never escalate or reach the polling fallback.
    const maxReconnectAttempts = 3;

    const onError = () => {
      if (this.sseSource && this.sseSource.readyState === EventSource.CLOSED) {
        console.warn('[ResearchService] SSE connection closed for session:', sessionId);
        this.clearStallTimer();
        this.isStreaming.set(false);
        const currentSession = this.researchSession();

        // If we're in a terminal state, no need to reconnect or poll
        if (currentSession && ['COMPLETED', 'FAILED', 'CANCELLED'].includes(currentSession.status)) {
          return;
        }

        // Try reconnection with exponential backoff before falling back to polling
        if (this.sseReconnectAttempts < maxReconnectAttempts) {
          const delay = Math.min(1000 * Math.pow(2, this.sseReconnectAttempts), 8000); // 1s, 2s, 4s, capped at 8s
          console.info(`[ResearchService] Attempting SSE reconnection in ${delay}ms (attempt ${this.sseReconnectAttempts + 1}/${maxReconnectAttempts})...`);

          this.errorSubject.next('Connection lost — reconnecting...');

          this.sseReconnectAttempts++;
          setTimeout(() => {
            if (this.researchSession()?.status === 'PROCESSING') {
              try {
                this.connectSse(sessionId); // attempts reset by the new connection's 'open' event
              } catch {
                // Could not even construct the EventSource — next error advances the counter further.
              }
            } else {
              this.sseReconnectAttempts = 0; // No longer PROCESSING — abandon reconnection
            }
          }, delay);
        } else {
          // Exhausted reconnection attempts — fall back to polling
          console.warn('[ResearchService] Max SSE reconnection attempts reached, falling back to polling.');
          this.errorSubject.next('Connection unstable — switching to background polling.');
          this.startPolling(sessionId);
        }
      } else {
        console.info('[ResearchService] SSE reconnecting...');
      }
    };
    this.sseSource.addEventListener('error', onError);

    // Cleanup on component destroy
    const cleanup = () => this.disconnectSse();
    this.destroyRef.onDestroy(cleanup);
  }

  /** Stop all in-flight streaming/polling and reset session state (logout / session expiry). */
  clearActiveWork(): void {
    this.disconnectSse();
    this.stopPolling();
    this._researchStepsSignal.set([]);
    this._reportContentSignal.set('');
    this.researchSession.set(null);
  }

  /** Disconnect the current SSE connection */
  disconnectSse(): void {
    this.clearStallTimer();
    this.sseReconnectAttempts = 0;
    if (this.sseSource) {
      this.sseSource.close();
      this.sseSource = null;
      this.isStreaming.set(false);
    }
  }

  // ---------- a11y contract (post-review-hardening C6) ----------

  /**
   * One vocabulary for live-region labels, shared by the DOM containers (step list, report
   * host, progress placeholder) so the a11y contract has a single source of truth instead
   * of hand-written strings scattered across templates.
   */
  ariaLabelFor(kind: 'steps' | 'report' | 'progress'): string {
    return {
      steps: 'Research steps',
      report: 'Research report',
      progress: 'Research progress'
    }[kind];
  }

  /**
   * Hover affordance for a session status chip: what the user can actually do with the
   * session in this state. One vocabulary shared by the active-research and history-detail
   * views (and asserted for every ResearchStatus the backend can emit — C8).
   */
  statusHint(status: string): string {
    const hints: Record<string, string> = {
      PENDING: 'Queued — the pipeline has not started yet',
      PROCESSING: 'Research running — steps and live report appear below',
      COMPLETED: 'Report available',
      FAILED: 'Failed — resume this session to run it again',
      CANCELLED: 'Cancelled — resume this session to run it again'
    };
    return hints[status] || status;
  }

  // Stall detection: if no REPORT_CHUNK arrives within 90s of report start, force completion via polling
  private startStallTimer(sessionId: string): void {
    this.clearStallTimer();
    this.stallTimer = setTimeout(() => {
      console.warn('[ResearchService] Report generation stalled — forcing completion via polling.');
      this.errorSubject.next('Report generation is taking longer than expected. Checking status in background...');
      this.startPolling(sessionId);
    }, 90000);
  }

  private clearStallTimer(): void {
    if (this.stallTimer) {
      clearTimeout(this.stallTimer);
      this.stallTimer = null;
    }
  }

  // Polling Fallback
  private pollingTimer: ReturnType<typeof setInterval> | null = null;

  startPolling(sessionId: string): void {
    if (this.pollingTimer) return;
    this.pollStatus(sessionId);
    this.pollingTimer = setInterval(() => this.pollStatus(sessionId), 5000);
  }

  stopPolling(): void {
    this.clearStallTimer();
    if (this.pollingTimer) {
      clearInterval(this.pollingTimer);
      this.pollingTimer = null;
    }
  }

  private pollStatus(sessionId: string): void {
    this.getStatus(sessionId).subscribe({
      next: (session) => {
        const wasTerminal = ['COMPLETED', 'FAILED', 'CANCELLED'].includes(this.researchSession()?.status ?? '');

        // Sync steps from backend when session is in terminal state and wasn't already
        if (['COMPLETED', 'FAILED', 'CANCELLED'].includes(session.status) && !wasTerminal) {
          const newSteps = (session as any).steps?.map((step: any, i: number) => ({
            stepNumber: step.orderIndex + 1,
            name: this.getStepName(step.type),
            status: step.status as ResearchModels.ResearchStep['status'],
            description: step.content || ''
          })) ?? [];
          if (newSteps.length > 0) {
            this._researchStepsSignal.set(newSteps);
          } else {
            // No steps from backend — clear dangling frontend-only steps (e.g., stuck "Generating Report")
            this._researchStepsSignal.set([]);
          }

          // If session is COMPLETED and has a final report, sync it into the signal too
          if ((session as any).finalReport) {
            this._reportContentSignal.set((session as any).finalReport);
          }
        }

        this.researchSession.set(session);
        if (['COMPLETED', 'FAILED', 'CANCELLED'].includes(session.status)) {
          this.stopPolling();
          this.isStreaming.set(false);
        }
      },
      error: () => {}  // Ignore transient polling errors — next poll will retry
    });
  }

  /** Convert backend step type to human-readable name */
  getStepName(type?: string): string {
    const nameMap: Record<string, string> = {
      BREAKDOWN: 'Breakdown',
      SUBTOPIC: 'Sub-topic',
      SEARCH: 'Search',
      READ: 'Read URL',
      SYNTHESIS: 'Synthesis',
      QUALITY_EVAL: 'Quality Check',
      FINAL_REPORT: 'Generating Report'
    };
    const baseName = type ? nameMap[type] || type : '';
    // Append step number for sub-topics to avoid duplicate names
    if (type === 'SUBTOPIC') {
      return `${baseName} ${this.researchSteps().filter(s => s.name.startsWith('Sub-topic')).length + 1}`;
    }
    return baseName || type || '';
  }

  // REST API Methods
  startResearch(request: ResearchModels.ResearchStartRequest): Observable<ResearchModels.ResearchSession> {
    return new Observable(observer => {
      console.log('[ResearchService] POST /api/research payload:', JSON.stringify(request));
      const headers = new HttpHeaders({ 'Content-Type': 'application/json' });
      this.http.post<ResearchModels.ResearchSession>(this.baseUrl, request, { headers }).subscribe({
        next: session => {
          // Try SSE first; fall back to polling if connection fails
          try {
            this.connectSse(session.id);
          } catch {
            this.startPolling(session.id);
          }
          observer.next(session);
        },
        error: err => {
          console.error('[ResearchService] POST /api/research failed:', JSON.stringify(err));
          observer.error(err)
        }
      });
    });
  }

  getStatus(sessionId: string): Observable<ResearchModels.ResearchSession> {
    return this.http.get<ResearchModels.ResearchSession>(`${this.baseUrl}/${sessionId}`);
  }

  cancelResearch(sessionId: string): Observable<void> {
    return new Observable(observer => {
      this.http.delete<void>(`${this.baseUrl}/${sessionId}`).subscribe({
        next: () => {
          // Close SSE and let polling take over status. The first poll finds CANCELLED in the DB, renders the
          // chip + persisted steps + final report ("Cancelled by user"), then stops itself automatically.
          this.disconnectSse();
          this.startPolling(sessionId);
          observer.next(undefined as void);
        },
        error: err => observer.error(err)
      });
    });
  }

  /** Convert backend HistoryDetailStep[] to frontend ResearchStep[] and sync into signal */
  setStepsFromHistory(steps: Array<{ orderIndex: number; type?: string; status: string; content?: string }>): void {
    if (!steps || steps.length === 0) return;
    const newSteps = steps.map((step, i) => ({
      stepNumber: step.orderIndex + 1,
      name: this.getStepName(step.type),
      status: step.status as ResearchModels.ResearchStep['status'],
      description: step.content || ''
    }));
    this._researchStepsSignal.set(newSteps);
  }

  getHistoricalSession(sessionId: string): Observable<ResearchModels.ResearchSession> {
    return new Observable(observer => {
      this.http.get<any>(`${this.baseUrl}/history/${sessionId}`).subscribe({
        next: (session) => {
          observer.next(session as ResearchModels.ResearchSession);
        },
        error: err => observer.error(err)
      });
    });
  }

  /**
   * Submit a follow-up question. The server answers from the full conversation context
   * (topic + report + prior Q&A), persists the exchange on the session and returns it.
   */
  submitFollowUp(sessionId: string, question: string): Observable<ResearchModels.FollowUpExchange> {
    const request: ResearchModels.FollowUpRequest = { question };
    return this.http.post<ResearchModels.FollowUpExchange>(`${this.baseUrl}/${sessionId}/followup`, request);
  }

  /** Clear transient streaming state (used when resuming a failed session in place). */
  resetStreamingState(): void {
    this._researchStepsSignal.set([]);
    this._reportContentSignal.set('');
    this.isStreaming.set(false);
  }

  /**
   * Resume a FAILED/CANCELLED session. The server atomically flips it back to PROCESSING and
   * continues the pipeline from its stored steps. On success the transient streaming state is
   * reset and the SSE stream (re)connects so progress renders exactly like a fresh run.
   */
  resumeAndConnect(sessionId: string): Observable<ResearchModels.ResearchSession> {
    return this.http.post<ResearchModels.ResearchSession>(`${this.baseUrl}/${sessionId}/resume`, null).pipe(
      tap(() => {
        this.resetStreamingState();
        try {
          this.connectSse(sessionId);
        } catch {
          this.startPolling(sessionId);
        }
      })
    );
  }

  /** Get the stored follow-up thread for a session (chronological). */
  getFollowUps(sessionId: string): Observable<ResearchModels.FollowUpExchange[]> {
    return this.http.get<ResearchModels.FollowUpExchange[]>(`${this.baseUrl}/${sessionId}/followups`);
  }

  // SSE Event Handlers (private)

  /**
   * Maps backend PROGRESS messages onto per-step UI state. The orchestrator emits, in order:
   *   "Topic broken down into N sub-topics"
   *   "Researching: <title> (round r/max)"      — once per research round of each sub-topic
   *   "Completed research on: <title>"          — once per finished sub-topic
   *   "Research on '<title>' failed after retries" — for a sub-topic that exhausted its retries
   *   "Research complete!" / "Research cancelled by user"
   *
   * Each sub-topic gets its own list entry (IN_PROGRESS → COMPLETED/FAILED) and the round
   * counter is shown in the step description, so the step list and progress bar track real work.
   */
  private handleProgress(event: ResearchModels.ProgressSseEvent): void {
    const payloadStr = typeof event.payload === 'string' ? event.payload : JSON.stringify(event.payload);
    console.log('[ResearchService] PROGRESS event received:', payloadStr, 'Current steps:', this.researchSteps());

    // Breakdown finished — ensure a completed Breakdown step exists. Steps may be empty (fresh live
    // session) or already seeded from history after a page refresh mid-run.
    if (payloadStr.startsWith('Topic broken down into')) {
      if (this.researchSteps().length === 0) {
        this._researchStepsSignal.set([{
          stepNumber: 1,
          name: 'Breakdown',
          status: 'COMPLETED' as ResearchModels.ResearchStep['status'],
          description: payloadStr
        }]);
      } else {
        this._researchStepsSignal.update(prev => prev.map((s, i) =>
          i === 0 ? { ...s, status: 'COMPLETED' as ResearchModels.ResearchStep['status'] } : s
        ));
      }
      return;
    }

    // "Researching: <title> (round r/max)" — upsert the sub-topic's own step; round shown in description.
    const researching = payloadStr.match(/^Researching:\s*(.+?)(?:\s*\(round (\d+)\/(\d+)\))?$/);
    if (researching) {
      const roundText = researching[2] ? `Round ${researching[2]} of ${researching[3]}` : '';
      this.upsertSubTopicStep(researching[1].trim(), 'IN_PROGRESS', roundText || undefined);
      return;
    }

    // "Completed research on: <title>"
    if (payloadStr.startsWith('Completed research on:')) {
      this.upsertSubTopicStep(payloadStr.slice('Completed research on:'.length).trim(), 'COMPLETED');
      return;
    }

    // "Research on '<title>' failed after retries"
    const failed = payloadStr.match(/^Research on '(.+)' failed/);
    if (failed) {
      this.upsertSubTopicStep(failed[1].trim(), 'FAILED', payloadStr);
      return;
    }

    // "Research complete!" — everything is done; make sure no step is left spinning.
    if (payloadStr.startsWith('Research complete!')) {
      this._researchStepsSignal.update(prev => prev.map(s => ({
        ...s,
        status: 'COMPLETED' as ResearchModels.ResearchStep['status']
      })));
      return;
    }

    // Fallback (e.g. "Research cancelled by user"): surface the message on the active step if any.
    const steps = this.researchSteps();
    const inProgressIdx = steps.findIndex(s => s.status === 'IN_PROGRESS');
    if (inProgressIdx >= 0) {
      this._researchStepsSignal.update(prev => prev.map((s, i) =>
        i === inProgressIdx ? { ...s, description: payloadStr } : s
      ));
    } else if (!steps.length) {
      this._researchStepsSignal.set([{
        stepNumber: 1,
        name: payloadStr,
        status: 'COMPLETED' as ResearchModels.ResearchStep['status'],
        description: payloadStr
      }]);
    }
  }

  /**
   * Create or update the per-sub-topic step for {@code title} (post-review-hardening C7).
   *
   * <p>Identity order: (1) exact title match (case-insensitive) — covers live runs where the row was
   * created from an earlier "Researching:" event for the same sub-topic; (2) an unused
   * <em>placeholder</em> row (a seeded "Sub-topic N" whose status is FAILED/PENDING) — resume seeds
   * generic rows from the stored steps and the SSE events only carry the title text (no step id on
   * the wire), so the placeholder being re-researched is the stable identity; consuming exactly one
   * placeholder per event keeps the row count at the planned sub-topic count. (3) append — fresh runs.
   * Regression this fixes: every resumed sub-topic appended a DUPLICATE row next to its seeded one.</p>
   */
  private upsertSubTopicStep(title: string, status: ResearchModels.ResearchStep['status'], description?: string): void {
    const steps = this.researchSteps();
    const idx = steps.findIndex(s => s.name.trim().toLowerCase() === title.toLowerCase());
    if (idx >= 0) {
      this._researchStepsSignal.update(prev => prev.map((s, i) =>
        i === idx ? { ...s, status, description: description ?? s.description } : s
      ));
      return;
    }
    const placeholderIdx = steps.findIndex(s =>
      /^Sub-topic(?: \d+)?$/.test(s.name.trim()) && (s.status === 'FAILED' || s.status === 'PENDING'));
    if (placeholderIdx >= 0) {
      this._researchStepsSignal.update(prev => prev.map((s, i) =>
        i === placeholderIdx ? { ...s, name: title, status, description: description ?? '' } : s
      ));
      return;
    }
    this._researchStepsSignal.update(prev => [
      ...prev,
      { stepNumber: prev.length + 1, name: title, status, description: description ?? '' }
    ]);
  }

  private handleStepComplete(event: ResearchModels.StepCompleteSseEvent): void {
    const steps = this.researchSteps();

    // Strategy 1: If payload is a string, try to match against step names
    if (typeof event.payload === 'string') {
      const idx = steps.findIndex(s => s.name.toLowerCase().includes((event.payload as unknown as string).toLowerCase()));
      if (idx >= 0) {
        this._researchStepsSignal.update(prev => prev.map((s, i) =>
          i === idx ? { ...s, status: 'COMPLETED' as const } : s
        ));
        return;
      }
    }

    // Strategy 2: If payload is a number, treat it as an index or stepNumber
    if (typeof event.payload === 'number') {
      let matchedIdx = -1;
      if ((event.payload as unknown as number) >= 0 && (event.payload as unknown as number) < steps.length) {
        matchedIdx = event.payload as unknown as number;
      } else {
        const idx2 = steps.findIndex(s => s.stepNumber === (event.payload as unknown as number));
        if (idx2 >= 0) matchedIdx = idx2;
      }
      if (matchedIdx >= 0) {
        this._researchStepsSignal.update(prev => prev.map((s, i) =>
          i === matchedIdx ? { ...s, status: 'COMPLETED' as const } : s
        ));
        return;
      }
    }

    // Strategy 3: If payload is an object with a recognizable key (stepName, name, or index)
    if (typeof event.payload === 'object') {
      const obj = event.payload as Record<string, unknown>;
      let matchedIdx = -1;

      // Try matching by stepName field in the payload object
      const stepNameVal = obj['stepName'];
      if (typeof stepNameVal === 'string') {
        const idx3 = steps.findIndex(s => s.name.toLowerCase().includes(stepNameVal.toLowerCase()));
        if (idx3 >= 0) matchedIdx = idx3;
      }

      // Try matching by name field in the payload object (fallback)
      if (matchedIdx < 0) {
        const nameVal = obj['name'];
        if (typeof nameVal === 'string') {
          const idx4 = steps.findIndex(s => s.name.toLowerCase().includes(nameVal.toLowerCase()));
          if (idx4 >= 0) matchedIdx = idx4;
        }
      }

      // Try matching by index field in the payload object
      if (matchedIdx < 0) {
        const indexVal = obj['index'];
        if (typeof indexVal === 'number') {
          const idx5 = steps.findIndex(s => s.stepNumber === indexVal);
          if (idx5 >= 0) matchedIdx = idx5;
        }
      }

      // Try matching by stepNumber field in the payload object
      if (matchedIdx < 0) {
        const snVal = obj['stepNumber'];
        if (typeof snVal === 'number') {
          const idx6 = steps.findIndex(s => s.stepNumber === snVal);
          if (idx6 >= 0) matchedIdx = idx6;
        }
      }

      if (matchedIdx >= 0) {
        this._researchStepsSignal.update(prev => prev.map((s, i) =>
          i === matchedIdx ? { ...s, status: 'COMPLETED' as const } : s
        ));
        return;
      }
    }

    // Strategy 4: Fallback — mark the last IN_PROGRESS step as COMPLETED
    const inProgressIdx = steps.findIndex(s => s.status === 'IN_PROGRESS');
    if (inProgressIdx >= 0) {
      this._researchStepsSignal.update(prev => prev.map((s, i) =>
        i === inProgressIdx ? { ...s, status: 'COMPLETED' as const } : s
      ));
    }
  }

  private appendContent(content: string): void {
    this._reportContentSignal.update(r => r + content);
  }
}
