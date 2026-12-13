import { computed, signal } from '@angular/core';

import { problemMessage } from '../../core/problem';
import { Seat, SeatChange, SeatMap } from '../../core/models';

/**
 * Keeps a seat map up to date from a snapshot (GET /seats) plus live changes
 * (the SSE stream). Plain class, no Angular component, so it's easy to test.
 *
 * The recipe, and why it doesn't miss changes:
 *   1. Open the stream FIRST and wait for its "ready" event.
 *   2. THEN load the snapshot (refresh()).
 *   3. Apply each change on top of the snapshot.
 * Any change committed after step 1 arrives on the stream. Load the snapshot
 * first instead, and a change made between "snapshot taken" and "stream open"
 * would be lost forever.
 *
 * One subtle case: a change that arrives WHILE the snapshot is loading. It may
 * or may not already be in that snapshot, and applying it blindly could undo a
 * newer state. So we don't guess: we simply load the snapshot again once the
 * current load finishes. Same for a change with status null ("reload").
 */
export class LiveSeats {
  readonly seats = signal<Seat[]>([]);
  readonly loaded = signal(false);
  readonly error = signal<string | null>(null);

  readonly available = computed(() => this.seats().filter((seat) => seat.status === 'AVAILABLE').length);

  private loading = false;
  private stale = false;

  constructor(private readonly load: () => Promise<SeatMap>) {}

  /** Load the snapshot. Called on every "ready" (first connect AND each reconnect). */
  async refresh(): Promise<void> {
    if (this.loading) {
      this.stale = true; // a load is running: do one more after it
      return;
    }
    this.loading = true;
    try {
      do {
        this.stale = false;
        const map = await this.load();
        this.seats.set(map.seats);
      } while (this.stale);
      this.loaded.set(true);
      this.error.set(null);
    } catch (error) {
      this.error.set(problemMessage(error));
    } finally {
      this.loading = false;
    }
  }

  /** One "seats" event from the stream. */
  apply(change: SeatChange): void {
    if (change.status === null || this.loading) {
      void this.refresh();
      return;
    }
    const status = change.status;
    const changed = new Set(change.seatIds);
    this.seats.update((seats) => seats.map((seat) => (changed.has(seat.seatId) ? { ...seat, status } : seat)));
  }
}
