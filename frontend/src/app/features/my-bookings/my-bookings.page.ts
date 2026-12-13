import { DatePipe } from '@angular/common';
import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';

import { FlashSeatApi } from '../../core/api';
import { Booking } from '../../core/models';
import { problemMessage } from '../../core/problem';
import { PaisePipe } from '../../shared/paise.pipe';

/** Route /my-bookings (login required): the user's bookings, newest first (GET /api/bookings/me). */
@Component({
  selector: 'app-my-bookings',
  imports: [RouterLink, DatePipe, PaisePipe],
  template: `
    <h1>My bookings</h1>
    @if (error(); as message) {
      <p class="error">{{ message }}</p>
    }
    @if (bookings(); as list) {
      @for (b of list; track b.id) {
        <a class="card row" [routerLink]="['/bookings', b.id]">
          <span class="badge" [attr.data-status]="b.status">{{ b.status }}</span>
          <span>{{ b.seats.length }} seat(s)</span>
          <span>{{ b.totalPaise | paise }}</span>
          <span class="muted">{{ b.createdAt | date: 'd MMM, h:mm a' }}</span>
        </a>
      } @empty {
        <p class="muted">No bookings yet. <a routerLink="/">Find an event</a>.</p>
      }
    } @else {
      <p class="muted">Loading…</p>
    }
  `,
  styles: `
    .row { display: grid; grid-template-columns: 150px 1fr 1fr 1fr; align-items: center; margin-bottom: .5rem;
           color: inherit; text-decoration: none; }
    .row:hover { border-color: var(--brand); }
  `,
})
export class MyBookingsPage implements OnInit {
  private readonly api = inject(FlashSeatApi);

  protected readonly bookings = signal<Booking[] | null>(null);
  protected readonly error = signal<string | null>(null);

  ngOnInit(): void {
    this.api.myBookings().subscribe({
      next: (page) => this.bookings.set(page.items),
      error: (error) => this.error.set(problemMessage(error)),
    });
  }
}
