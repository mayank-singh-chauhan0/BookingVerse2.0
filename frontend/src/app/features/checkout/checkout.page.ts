import { DatePipe } from '@angular/common';
import { Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { RouterLink } from '@angular/router';
import { Subscription, interval, switchMap, takeWhile, timer } from 'rxjs';

import { FlashSeatApi } from '../../core/api';
import { ActionKey } from '../../core/idempotency';
import { Booking, BookingStatus } from '../../core/models';
import { problemMessage } from '../../core/problem';
import { PaisePipe } from '../../shared/paise.pipe';

/** mock-bank's test cards (see CLAUDE.md / docs/stages/04-payments.md). Never real card numbers. */
export const TEST_CARDS = [
  { token: '4111111111111111', label: '4111 1111 1111 1111 · always succeeds' },
  { token: '4000000000000002', label: '4000 0000 0000 0002 · declined' },
  { token: '4000000000000119', label: '4000 0000 0000 0119 · slow bank (5 s)' },
  { token: '4000000000000341', label: '4000 0000 0000 0341 · charged, answer lost' },
];

/** What each saga state means to the customer. */
export const STATUS_TEXT: Record<BookingStatus, string> = {
  PENDING: 'Reserving your seats…',
  SEATS_HELD: 'Seats reserved. Pay before the timer runs out.',
  PAYMENT_PENDING: 'Processing your payment…',
  CONFIRMING: 'Payment received. Confirming your seats…',
  CONFIRMED: 'Booked! Enjoy the show.',
  REFUND_PENDING: 'Cancelled. Your refund is on its way…',
  REFUNDED: 'Cancelled and refunded.',
  FAILED: 'This booking failed.',
  CANCELLED: 'This booking was cancelled.',
  EXPIRED: 'The hold expired before payment. The seats were released.',
};

/** States that won't change unless the user acts, so we can stop asking the server. */
const SETTLED: ReadonlySet<BookingStatus> = new Set(['CONFIRMED', 'REFUNDED', 'FAILED', 'CANCELLED', 'EXPIRED']);

/**
 * Follows one booking through the saga, with the hold countdown and payment.
 *
 * Route: /bookings/:bookingId (login required).
 *
 * The booking API is asynchronous (202 Accepted): the seats are held, charged
 * and confirmed by Kafka-driven steps after the request returns. So this page
 * POLLS the booking every 1.5 s until it reaches a settled state. Polling is
 * simple, survives reloads, and at one small GET per user per 1.5 s it's cheap.
 */
@Component({
  selector: 'app-checkout',
  imports: [RouterLink, DatePipe, PaisePipe],
  template: `
    <a class="back" routerLink="/my-bookings">← My bookings</a>
    @if (booking(); as b) {
      <section class="card checkout">
        <h1>Booking</h1>
        <p class="state" [attr.data-status]="b.status">{{ statusText[b.status] }}</p>
        @if (b.failureReason) {
          <p class="muted">Reason: {{ b.failureReason }}</p>
        }

        <ul class="seats">
          @for (seat of b.seats; track seat.seatId) {
            <li>{{ labels().get(seat.seatId) ?? 'Seat' }} <span>{{ seat.pricePaise | paise }}</span></li>
          }
        </ul>
        <p class="total">Total <strong>{{ b.totalPaise | paise }}</strong></p>

        @if (b.status === 'SEATS_HELD') {
          <p class="timer" [class.urgent]="(secondsLeft() ?? 0) < 60">
            Seats held for <strong>{{ countdown() }}</strong>
          </p>
          <label for="card">Test card</label>
          <select id="card" #cardSelect (change)="card.set(cardSelect.value)">
            @for (c of cards; track c.token) {
              <option [value]="c.token">{{ c.label }}</option>
            }
          </select>
          <div class="actions">
            <button type="button" [disabled]="busy() || secondsLeft() === 0" (click)="pay()">
              Pay {{ b.totalPaise | paise }}
            </button>
            <button type="button" class="secondary" [disabled]="busy()" (click)="cancel()">Cancel</button>
          </div>
        }
        @if (b.status === 'CONFIRMED') {
          <button type="button" class="secondary" [disabled]="busy()" (click)="cancel()">Cancel and refund</button>
        }
        @if (error(); as message) {
          <p class="error">{{ message }}</p>
        }
        <p class="muted small">Booking {{ b.id }} · created {{ b.createdAt | date: 'medium' }}</p>
      </section>
    } @else if (error(); as message) {
      <p class="error">{{ message }}</p>
    } @else {
      <p class="muted">Loading…</p>
    }
  `,
  styles: `
    .checkout { max-width: 520px; margin: 1rem auto; }
    .state { font-size: 1.2rem; font-weight: 600; }
    .state[data-status='CONFIRMED'] { color: #15803d; }
    .state[data-status='FAILED'], .state[data-status='EXPIRED'], .state[data-status='CANCELLED'] { color: #b91c1c; }
    .seats { list-style: none; padding: 0; }
    .seats li, .total { display: flex; justify-content: space-between; }
    .total { border-top: 1px solid var(--line); padding-top: .5rem; }
    .timer.urgent { color: #b91c1c; }
    select { width: 100%; margin: .25rem 0 1rem; padding: .5rem; }
    .actions { display: flex; gap: .5rem; }
    .small { font-size: .8rem; margin-top: 1.5rem; }
  `,
})
export class CheckoutPage implements OnInit {
  readonly bookingId = input.required<string>();

  private readonly api = inject(FlashSeatApi);
  private readonly destroyRef = inject(DestroyRef);

  protected readonly cards = TEST_CARDS;
  protected readonly statusText = STATUS_TEXT;
  protected readonly booking = signal<Booking | null>(null);
  protected readonly labels = signal<Map<string, string>>(new Map());
  protected readonly card = signal(TEST_CARDS[0].token);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  /** Ticks every second, only to drive the countdown. */
  private readonly now = signal(Date.now());

  /** One key per "Pay" action: a double click or a retry can't charge twice. */
  private readonly payKey = new ActionKey();
  private polling?: Subscription;

  protected readonly secondsLeft = computed(() => {
    const expiresAt = this.booking()?.holdExpiresAt;
    return expiresAt ? Math.max(0, Math.floor((Date.parse(expiresAt) - this.now()) / 1000)) : null;
  });
  protected readonly countdown = computed(() => {
    const seconds = this.secondsLeft() ?? 0;
    return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
  });

  ngOnInit(): void {
    this.poll();
    interval(1000)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe(() => this.now.set(Date.now()));
  }

  protected pay(): void {
    this.act(this.api.pay(this.bookingId(), this.card(), this.payKey.get()), () => this.payKey.reset());
  }

  protected cancel(): void {
    this.act(this.api.cancel(this.bookingId()));
  }

  private act(request: ReturnType<FlashSeatApi['cancel']>, onSuccess?: () => void): void {
    this.busy.set(true);
    this.error.set(null);
    request.subscribe({
      next: (booking) => {
        onSuccess?.();
        this.busy.set(false);
        this.show(booking);
        this.poll(); // the saga moves on from here: follow it
      },
      error: (error) => {
        this.busy.set(false);
        this.error.set(problemMessage(error));
      },
    });
  }

  /** GET the booking now and every 1.5 s, until it settles. A new poll replaces a running one. */
  private poll(): void {
    this.polling?.unsubscribe();
    this.polling = timer(0, 1500)
      .pipe(
        switchMap(() => this.api.booking(this.bookingId())),
        takeWhile((booking) => !SETTLED.has(booking.status), true), // true: also emit the settled one
        takeUntilDestroyed(this.destroyRef),
      )
      .subscribe({
        next: (booking) => this.show(booking),
        error: (error) => this.error.set(problemMessage(error)),
      });
  }

  private show(booking: Booking): void {
    const first = this.booking() === null;
    this.booking.set(booking);
    if (first) {
      // Seat labels ("M7") come from the seat map; the booking only has ids. Once is enough.
      this.api.seatMap(booking.showId).subscribe((map) =>
        this.labels.set(new Map(map.seats.map((seat) => [seat.seatId, `${seat.section} ${seat.row}${seat.number}`]))),
      );
    }
  }
}
