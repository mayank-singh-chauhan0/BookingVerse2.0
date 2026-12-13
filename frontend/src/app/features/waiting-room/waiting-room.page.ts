import { DatePipe } from '@angular/common';
import { Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Router, RouterLink } from '@angular/router';
import { filter, map, retry } from 'rxjs';

import { AdmissionStore } from '../../core/admission.store';
import { FlashSeatApi } from '../../core/api';
import { AuthService } from '../../core/auth.service';
import { QueueStatus } from '../../core/models';
import { problemMessage } from '../../core/problem';
import { fetchEventStream } from '../../core/sse';

/**
 * The waiting room screen: join the show's queue, watch your position move,
 * and go to the seat map with your admission token when it's your turn.
 *
 * Route: /events/:eventId/shows/:showId/queue (login required).
 *
 * Position updates arrive over SSE (one "status" event per second), read with
 * fetch() because this stream needs the Authorization header. If the
 * connection drops, we reconnect after 2 s. Nothing is lost meanwhile: the
 * place in line lives in Redis, not in this connection.
 */
@Component({
  selector: 'app-waiting-room',
  imports: [RouterLink, DatePipe],
  template: `
    <a class="back" [routerLink]="['/events', eventId()]">← Back to the event</a>
    <section class="card room">
      <h1>Waiting room</h1>
      @if (status(); as s) {
        @switch (s.state) {
          @case ('WAITING') {
            @if (beforeSale()) {
              <p>The sale opens at <strong>{{ s.saleOpensAt | date: 'h:mm:ss a' }}</strong>.</p>
              <p class="muted">Everyone who arrives before then gets a random place in line, so there's no
                need to refresh at the exact second.</p>
            }
            <p class="position">You are <strong>#{{ s.position }}</strong> in line</p>
            <div class="bar"><div [style.width.%]="progress()"></div></div>
            <p class="muted">{{ s.queueSize }} people waiting ·
              about {{ waitText() }} · don't close this tab, we'll take you to the seats.</p>
          }
          @case ('ADMITTED') {
            <p class="position">It's your turn! Taking you to the seats…</p>
          }
          @case ('NOT_IN_QUEUE') {
            <p>You're not in the line any more (your admission may have expired).</p>
            <button type="button" (click)="join()">Join again</button>
          }
          @case ('NOT_REQUIRED') {
            <p>No waiting room for this show. Taking you to the seats…</p>
          }
        }
      } @else {
        <p class="muted">Joining the queue…</p>
      }
      @if (error(); as message) {
        <p class="error">{{ message }}</p>
      }
      @if (status()?.state === 'WAITING') {
        <button type="button" class="secondary" (click)="leave()">Leave the queue</button>
      }
    </section>
  `,
  styles: `
    .room { max-width: 520px; margin: 2rem auto; text-align: center; }
    .position { font-size: 1.4rem; }
    .bar { height: 10px; background: var(--line); border-radius: 5px; overflow: hidden; margin: 1rem 0; }
    .bar div { height: 100%; background: var(--brand); transition: width 0.8s ease; }
  `,
})
export class WaitingRoomPage implements OnInit {
  readonly eventId = input.required<string>();
  readonly showId = input.required<string>();

  private readonly api = inject(FlashSeatApi);
  private readonly auth = inject(AuthService);
  private readonly admissions = inject(AdmissionStore);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);

  protected readonly status = signal<QueueStatus | null>(null);
  protected readonly error = signal<string | null>(null);
  /** Our position when we first saw it: the progress bar is "how much of that is behind us". */
  private readonly startPosition = signal<number | null>(null);

  protected readonly progress = computed(() => {
    const position = this.status()?.position;
    const start = this.startPosition();
    return position && start ? Math.round(100 * (1 - (position - 1) / start)) : 0;
  });
  protected readonly beforeSale = computed(() => {
    const opens = this.status()?.saleOpensAt;
    return opens !== null && opens !== undefined && Date.parse(opens) > Date.now();
  });
  protected readonly waitText = computed(() => {
    const seconds = this.status()?.estimatedWaitSeconds ?? 0;
    return seconds < 60 ? `${seconds} s` : `${Math.ceil(seconds / 60)} min`;
  });

  ngOnInit(): void {
    this.join();
  }

  protected join(): void {
    this.error.set(null);
    // Joining is idempotent: rejoining (e.g. after a reload) keeps your place.
    this.api.joinQueue(this.showId()).subscribe({
      next: (status) => {
        this.update(status);
        if (status.state === 'WAITING') {
          this.follow();
        }
      },
      error: (error) => this.error.set(problemMessage(error)),
    });
  }

  protected leave(): void {
    this.api.leaveQueue(this.showId()).subscribe({
      next: () => void this.router.navigate(['/events', this.eventId()]),
      error: (error) => this.error.set(problemMessage(error)),
    });
  }

  /** Follows the SSE stream; the server ends it once we're ADMITTED. */
  private follow(): void {
    fetchEventStream(this.api.queueStreamUrl(this.showId()), async () => ({
      Authorization: `Bearer ${await this.auth.token()}`, // a fresh token on every (re)connect
    }))
      .pipe(
        filter((message) => message.event === 'status'),
        map((message) => JSON.parse(message.data) as QueueStatus),
        retry({ delay: 2000 }),
        takeUntilDestroyed(this.destroyRef),
      )
      .subscribe((status) => this.update(status));
  }

  private update(status: QueueStatus): void {
    this.status.set(status);
    if (status.position !== null && this.startPosition() === null) {
      this.startPosition.set(status.position);
    }
    if (status.state === 'ADMITTED' && status.admissionToken && status.admissionExpiresAt) {
      this.admissions.save(this.showId(), status.admissionToken, status.admissionExpiresAt);
      this.goToSeats();
    } else if (status.state === 'NOT_REQUIRED') {
      this.goToSeats();
    }
  }

  private goToSeats(): void {
    // replaceUrl: "Back" from the seat map shouldn't land in the queue again
    void this.router.navigate(['/events', this.eventId(), 'shows', this.showId()], { replaceUrl: true });
  }
}
