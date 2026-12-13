import { DatePipe } from '@angular/common';
import { Component, OnInit, inject, input, signal } from '@angular/core';
import { RouterLink } from '@angular/router';

import { FlashSeatApi } from '../../core/api';
import { EventDetails, Show } from '../../core/models';
import { problemMessage } from '../../core/problem';
import { PaisePipe } from '../../shared/paise.pipe';

/**
 * Route /events/:eventId (public): one event and its shows.
 *
 * A high-demand show sends the user to the waiting room first; a normal show
 * goes straight to the seat map.
 */
@Component({
  selector: 'app-event-detail',
  imports: [RouterLink, DatePipe, PaisePipe],
  template: `
    <a class="back" routerLink="/">← All events</a>
    @if (event(); as ev) {
      <span class="badge">{{ ev.category }}</span>
      <h1>{{ ev.title }}</h1>
      @if (ev.description) {
        <p>{{ ev.description }}</p>
      }
      <h2>Shows</h2>
      @for (show of ev.shows; track show.id) {
        <div class="card show">
          <div>
            <strong>{{ show.startsAt | date: 'EEE d MMM, h:mm a' }}</strong>
            <div class="muted">{{ show.venue.name }}, {{ show.venue.city }}</div>
            <div class="muted small">Sale {{ show.saleOpensAt | date: 'd MMM h:mm a' }}
              – {{ show.saleClosesAt | date: 'd MMM h:mm a' }}</div>
            <div class="prices">
              @for (price of show.prices; track price.sectionId) {
                <span>{{ price.sectionName }} {{ price.pricePaise | paise }}</span>
              }
            </div>
          </div>
          <div class="go">
            @if (show.highDemand) {
              <span class="badge hot">High demand · waiting room</span>
            }
            @if (show.status === 'CANCELLED') {
              <span class="badge">Cancelled</span>
            } @else {
              <a class="button" [routerLink]="link(show)">{{ show.highDemand ? 'Join the queue' : 'Choose seats' }}</a>
            }
          </div>
        </div>
      } @empty {
        <p class="muted">No shows scheduled yet.</p>
      }
    } @else if (error(); as message) {
      <p class="error">{{ message }}</p>
    }
  `,
  styles: `
    .show { display: flex; justify-content: space-between; gap: 1rem; margin-bottom: .75rem; flex-wrap: wrap; }
    .prices { display: flex; gap: 1rem; margin-top: .5rem; font-size: .9rem; }
    .go { display: flex; flex-direction: column; align-items: flex-end; gap: .5rem; }
    .hot { background: #fee2e2; color: #991b1b; }
    .small { font-size: .8rem; }
  `,
})
export class EventDetailPage implements OnInit {
  readonly eventId = input.required<string>();

  private readonly api = inject(FlashSeatApi);

  protected readonly event = signal<EventDetails | null>(null);
  protected readonly error = signal<string | null>(null);

  ngOnInit(): void {
    this.api.event(this.eventId()).subscribe({
      next: (event) => this.event.set(event),
      error: (error) => this.error.set(problemMessage(error)),
    });
  }

  protected link(show: Show): string[] {
    const seats = ['/events', this.eventId(), 'shows', show.id];
    return show.highDemand ? [...seats, 'queue'] : seats;
  }
}
