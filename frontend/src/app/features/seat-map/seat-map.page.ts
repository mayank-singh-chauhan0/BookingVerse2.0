import { DatePipe } from '@angular/common';
import { Component, DestroyRef, OnInit, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Router, RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';

import { AdmissionStore } from '../../core/admission.store';
import { FlashSeatApi } from '../../core/api';
import { AuthService } from '../../core/auth.service';
import { ActionKey } from '../../core/idempotency';
import { EventDetails, Seat, SeatChange } from '../../core/models';
import { problemMessage, problemType } from '../../core/problem';
import { eventSource } from '../../core/sse';
import { PaisePipe } from '../../shared/paise.pipe';
import { LiveSeats } from './live-seats';

/** Same limit as booking-service (FLASHSEAT_MAX_SEATS_PER_BOOKING); the server enforces it, this is for the UX. */
const MAX_SEATS = 6;
/** SVG geometry, in viewBox units: one grid cell per seat, room on the left for row letters and on top for the screen. */
const CELL = 26;
const SEAT = 20;
const LEFT = 34;
const TOP = 56;

/**
 * The seat map: an SVG drawn from the seats' grid positions (x = column,
 * y = row), kept live by the SSE stream, where the user picks seats and books.
 *
 * Route: /events/:eventId/shows/:showId (public; booking needs login, and for a
 * high-demand show, an admission from the waiting room).
 */
@Component({
  selector: 'app-seat-map',
  imports: [RouterLink, DatePipe, PaisePipe],
  template: `
    @if (event(); as ev) {
      <a class="back" [routerLink]="['/events', eventId()]">← {{ ev.title }}</a>
      @if (show(); as s) {
        <h1>{{ s.venue.name }}</h1>
        <p class="muted">{{ s.startsAt | date: 'EEE d MMM, h:mm a' }} · {{ s.venue.city }}</p>
      }
    }

    @if (show()?.highDemand) {
      @if (admission()) {
        <p class="banner ok">You're in! Pick your seats and book before your admission runs out.</p>
      } @else {
        <p class="banner">
          High-demand show: seats can be booked once the waiting room lets you in.
          <a class="button" [routerLink]="['/events', eventId(), 'shows', showId(), 'queue']">Join the queue</a>
        </p>
      }
    }

    <p class="status">
      <span class="dot" [attr.data-state]="connection()"></span>
      {{ connection() === 'live' ? 'Live' : connection() === 'reconnecting' ? 'Reconnecting…' : 'Connecting…' }}
      @if (live.loaded()) {
        · {{ live.available() }} of {{ live.seats().length }} seats available
      }
    </p>
    @if (live.error(); as message) {
      <p class="error">{{ message }}</p>
    }

    <div class="layout">
      <svg class="hall" [attr.viewBox]="'0 0 ' + geometry().width + ' ' + geometry().height" role="img"
           aria-label="Seat map">
        <rect class="screen" [attr.x]="LEFT" y="8" [attr.width]="geometry().width - LEFT - 8" height="8" rx="4" />
        <text class="screen-label" [attr.x]="LEFT + (geometry().width - LEFT - 8) / 2" y="34">SCREEN</text>
        @for (row of geometry().rows; track row.y) {
          <text class="row-label" x="12" [attr.y]="TOP + row.y * CELL + 15">{{ row.label }}</text>
        }
        @for (seat of live.seats(); track seat.seatId) {
          <rect class="seat" rx="4" [attr.width]="SEAT" [attr.height]="SEAT"
                [attr.x]="LEFT + seat.x * CELL" [attr.y]="TOP + seat.y * CELL"
                [attr.data-status]="seat.status" [attr.data-section]="sectionIndex().get(seat.sectionId)"
                [class.selected]="selected().has(seat.seatId)" [class.locked]="!canSelect()"
                (click)="toggle(seat)">
            <title>{{ seat.section }} {{ seat.row }}{{ seat.number }} · {{ seat.pricePaise | paise }} · {{ seat.status }}</title>
          </rect>
        }
      </svg>

      <aside class="card">
        <h2>Your seats</h2>
        <ul class="legend">
          @for (price of show()?.prices ?? []; track price.sectionId; let i = $index) {
            <li><span class="swatch" [attr.data-section]="i"></span>{{ price.sectionName }} {{ price.pricePaise | paise }}</li>
          }
          <li><span class="swatch held"></span>Held</li>
          <li><span class="swatch booked"></span>Booked</li>
        </ul>
        @if (selectedSeats().length === 0) {
          <p class="muted">Click free seats to select them (up to {{ MAX_SEATS }}).</p>
        } @else {
          <ul class="picked">
            @for (seat of selectedSeats(); track seat.seatId) {
              <li>{{ seat.section }} {{ seat.row }}{{ seat.number }} <span>{{ seat.pricePaise | paise }}</span></li>
            }
          </ul>
          <p class="total">Total <strong>{{ total() | paise }}</strong></p>
        }
        @if (notice(); as message) {
          <p class="notice">{{ message }}</p>
        }
        @if (error(); as message) {
          <p class="error">{{ message }}</p>
        }
        @if (auth.loggedIn()) {
          <button type="button" [disabled]="selectedSeats().length === 0 || booking() || !canSelect()" (click)="book()">
            {{ booking() ? 'Booking…' : 'Book ' + selectedSeats().length + ' seat(s)' }}
          </button>
        } @else {
          <button type="button" (click)="auth.login()">Log in to book</button>
        }
      </aside>
    </div>
  `,
  styles: `
    .layout { display: grid; grid-template-columns: minmax(0, 1fr) 260px; gap: 1.5rem; align-items: start; }
    @media (max-width: 800px) { .layout { grid-template-columns: 1fr; } }
    .hall { width: 100%; background: #fff; border-radius: 8px; border: 1px solid var(--line); }
    .screen { fill: #c7d2fe; }
    .screen-label { font-size: 10px; fill: var(--muted); text-anchor: middle; letter-spacing: 4px; }
    .row-label { font-size: 11px; fill: var(--muted); }
    .seat { cursor: pointer; stroke: transparent; stroke-width: 2; }
    .seat[data-status='AVAILABLE'][data-section='0'], .swatch[data-section='0'] { fill: #86efac; background: #86efac; }
    .seat[data-status='AVAILABLE'][data-section='1'], .swatch[data-section='1'] { fill: #fcd34d; background: #fcd34d; }
    .seat[data-status='AVAILABLE'][data-section='2'], .swatch[data-section='2'] { fill: #f9a8d4; background: #f9a8d4; }
    .seat[data-status='HELD'], .swatch.held { fill: #fdba74; background: #fdba74; cursor: not-allowed; }
    .seat[data-status='BOOKED'], .swatch.booked { fill: #d1d5db; background: #d1d5db; cursor: not-allowed; }
    .seat.selected { fill: var(--brand) !important; stroke: #1e1b4b; }
    .seat.locked { cursor: default; }
    .legend, .picked { list-style: none; padding: 0; margin: 0 0 1rem; }
    .legend li { display: flex; align-items: center; gap: .5rem; font-size: .9rem; }
    .swatch { width: 14px; height: 14px; border-radius: 3px; display: inline-block; }
    .picked li { display: flex; justify-content: space-between; }
    .total { display: flex; justify-content: space-between; border-top: 1px solid var(--line); padding-top: .5rem; }
    .status { display: flex; align-items: center; gap: .4rem; color: var(--muted); }
    .dot { width: 8px; height: 8px; border-radius: 50%; background: #f59e0b; }
    .dot[data-state='live'] { background: #16a34a; }
    button { width: 100%; }
  `,
})
export class SeatMapPage implements OnInit {
  readonly eventId = input.required<string>();   // from the route (withComponentInputBinding)
  readonly showId = input.required<string>();

  protected readonly auth = inject(AuthService);
  private readonly api = inject(FlashSeatApi);
  private readonly admissions = inject(AdmissionStore);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);

  protected readonly MAX_SEATS = MAX_SEATS;
  protected readonly CELL = CELL;
  protected readonly SEAT = SEAT;
  protected readonly LEFT = LEFT;
  protected readonly TOP = TOP;

  /** The snapshot + live changes. The loader reads showId lazily: inputs are only set before ngOnInit. */
  protected readonly live = new LiveSeats(() => firstValueFrom(this.api.seatMap(this.showId())));
  protected readonly event = signal<EventDetails | null>(null);
  protected readonly show = computed(() => this.event()?.shows.find((s) => s.id === this.showId()) ?? null);
  protected readonly admission = signal<string | null>(null);
  protected readonly connection = signal<'connecting' | 'live' | 'reconnecting'>('connecting');
  protected readonly selected = signal<ReadonlySet<string>>(new Set());
  protected readonly booking = signal(false);
  protected readonly notice = signal<string | null>(null);
  protected readonly error = signal<string | null>(null);

  /** One key per "book these seats" action: a retry after a network error reuses it, other seats get a new one. */
  private readonly bookKey = new ActionKey();

  /** A high-demand show can only be booked with an admission. */
  protected readonly canSelect = computed(() => !this.show()?.highDemand || this.admission() !== null);
  protected readonly selectedSeats = computed(() => this.live.seats().filter((seat) => this.selected().has(seat.seatId)));
  protected readonly total = computed(() => this.selectedSeats().reduce((sum, seat) => sum + seat.pricePaise, 0));
  /** Section id → colour index, in the venue's order (front to back), matching the legend. */
  protected readonly sectionIndex = computed(
    () => new Map((this.show()?.prices ?? []).map((price, index) => [price.sectionId, index % 3])),
  );
  protected readonly geometry = computed(() => {
    const seats = this.live.seats();
    const columns = Math.max(0, ...seats.map((seat) => seat.x)) + 1;
    const rows = Math.max(0, ...seats.map((seat) => seat.y)) + 1;
    const labels = new Map(seats.map((seat) => [seat.y, seat.row]));
    return {
      width: LEFT + columns * CELL + 8,
      height: TOP + rows * CELL + 8,
      rows: [...labels].map(([y, label]) => ({ y, label })),
    };
  });

  constructor() {
    // A seat I picked was just taken by someone else (the stream told us): unselect it and say so.
    effect(() => {
      const seats = this.live.seats();
      const picked = untracked(this.selected);
      const taken = seats.filter((seat) => picked.has(seat.seatId) && seat.status !== 'AVAILABLE');
      if (taken.length > 0) {
        const left = new Set(picked);
        taken.forEach((seat) => left.delete(seat.seatId));
        this.selected.set(left);
        this.bookKey.reset();
        this.notice.set(`Just taken by someone else: ${taken.map((s) => s.row + s.number).join(', ')}`);
      }
    });
  }

  ngOnInit(): void {
    this.api.event(this.eventId()).subscribe({
      next: (event) => this.event.set(event),
      error: (error) => this.error.set(problemMessage(error)),
    });
    this.admission.set(this.admissions.get(this.showId()));

    // Stream first, snapshot on "ready" (see LiveSeats). Leaving the page closes the stream.
    eventSource(this.api.seatStreamUrl(this.showId()), ['ready', 'seats'])
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe((message) => {
        if (message.event === 'ready') {
          this.connection.set('live');
          void this.live.refresh();
        } else if (message.event === 'seats') {
          this.live.apply(JSON.parse(message.data) as SeatChange);
        } else {
          this.connection.set('reconnecting'); // EventSource retries by itself; "ready" comes again
        }
      });
  }

  protected toggle(seat: Seat): void {
    if (seat.status !== 'AVAILABLE' || !this.canSelect()) {
      return;
    }
    const picked = new Set(this.selected());
    if (picked.has(seat.seatId)) {
      picked.delete(seat.seatId);
    } else if (picked.size >= MAX_SEATS) {
      this.notice.set(`You can book up to ${MAX_SEATS} seats at once.`);
      return;
    } else {
      picked.add(seat.seatId);
    }
    this.selected.set(picked);
    this.bookKey.reset(); // different seats = a different booking
    this.notice.set(null);
    this.error.set(null);
  }

  protected book(): void {
    const showId = this.showId();
    const admission = this.show()?.highDemand ? this.admissions.get(showId) : null;
    if (this.show()?.highDemand && !admission) {
      this.admission.set(null); // it expired meanwhile
      void this.router.navigate(['/events', this.eventId(), 'shows', showId, 'queue']);
      return;
    }
    this.booking.set(true);
    this.error.set(null);
    this.api.createBooking(showId, [...this.selected()], this.bookKey.get(), admission).subscribe({
      // 202 Accepted: the booking exists, holding the seats happens next (saga). Follow it on the checkout page.
      next: (booking) => {
        this.bookKey.reset();
        void this.router.navigate(['/bookings', booking.id]);
      },
      error: (error) => {
        this.booking.set(false);
        const type = problemType(error);
        if (type === 'admission-required' || type === 'admission-invalid') {
          this.admissions.clear(showId); // expired or not ours anymore: the banner offers the queue again
          this.admission.set(null);
        }
        this.error.set(problemMessage(error));
      },
    });
  }
}
