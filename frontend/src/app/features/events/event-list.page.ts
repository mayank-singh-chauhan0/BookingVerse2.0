import { Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';

import { FlashSeatApi } from '../../core/api';
import { EventCategory, EventSummary } from '../../core/models';
import { problemMessage } from '../../core/problem';

const CATEGORIES: EventCategory[] = ['MOVIE', 'CONCERT', 'COMEDY', 'SPORTS', 'THEATRE'];

/** Home page (/): events, newest first, filterable by category. Public. */
@Component({
  selector: 'app-event-list',
  imports: [RouterLink],
  template: `
    <h1>What's on</h1>
    <nav class="filters">
      <button type="button" [class.secondary]="category() !== null" (click)="select(null)">All</button>
      @for (c of categories; track c) {
        <button type="button" [class.secondary]="category() !== c" (click)="select(c)">{{ c }}</button>
      }
    </nav>
    @if (error(); as message) {
      <p class="error">{{ message }}</p>
    }
    <div class="grid">
      @for (event of events(); track event.id) {
        <a class="card event" [routerLink]="['/events', event.id]">
          <span class="badge">{{ event.category }}</span>
          <h2>{{ event.title }}</h2>
        </a>
      } @empty {
        <p class="muted">No events yet. Create one with <code>.\\scripts\\dev.ps1 seed</code>.</p>
      }
    </div>
  `,
  styles: `
    .filters { display: flex; flex-wrap: wrap; gap: .5rem; margin-bottom: 1.5rem; }
    .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 1rem; }
    .event { color: inherit; text-decoration: none; min-height: 110px; }
    .event:hover { border-color: var(--brand); }
    .event h2 { font-size: 1.1rem; }
  `,
})
export class EventListPage implements OnInit {
  private readonly api = inject(FlashSeatApi);

  protected readonly categories = CATEGORIES;
  protected readonly category = signal<EventCategory | null>(null);
  protected readonly events = signal<EventSummary[]>([]);
  protected readonly error = signal<string | null>(null);

  ngOnInit(): void {
    this.load();
  }

  protected select(category: EventCategory | null): void {
    this.category.set(category);
    this.load();
  }

  private load(): void {
    this.api.events(this.category() ?? undefined).subscribe({
      next: (page) => {
        this.events.set(page.content);
        this.error.set(null);
      },
      error: (error) => this.error.set(problemMessage(error)),
    });
  }
}
