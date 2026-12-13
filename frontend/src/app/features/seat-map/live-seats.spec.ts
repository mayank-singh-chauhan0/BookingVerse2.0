import { Seat, SeatMap, SeatStatus } from '../../core/models';
import { LiveSeats } from './live-seats';

function seat(id: string, status: SeatStatus = 'AVAILABLE'): Seat {
  return { seatId: id, sectionId: 's', section: 'Gold', row: 'A', number: 1, x: 0, y: 0, pricePaise: 100, status };
}

function map(...seats: Seat[]): SeatMap {
  return { showId: 'show', available: 0, held: 0, booked: 0, seats };
}

/** A load() we finish by hand, to test what happens WHILE a snapshot is loading. */
function deferredLoads() {
  const pending: ((value: SeatMap) => void)[] = [];
  const load = () => new Promise<SeatMap>((resolve) => pending.push(resolve));
  return { load, pending };
}

describe('LiveSeats', () => {
  it('loads the snapshot on refresh, then applies live changes on top', async () => {
    const live = new LiveSeats(async () => map(seat('a'), seat('b')));
    await live.refresh();

    live.apply({ showId: 'show', seatIds: ['a'], status: 'HELD' });

    expect(live.seats().map((s) => s.status)).toEqual(['HELD', 'AVAILABLE']);
    expect(live.available()).toBe(1);
  });

  it('reloads when a change has no status ("several things changed")', async () => {
    let version = 0;
    const live = new LiveSeats(async () => map(seat('a', ++version === 1 ? 'AVAILABLE' : 'BOOKED')));
    await live.refresh();

    live.apply({ showId: 'show', seatIds: ['a'], status: null });
    await vi.waitFor(() => expect(live.seats()[0].status).toBe('BOOKED'));
  });

  it('loads again when a change arrives while a snapshot is loading', async () => {
    const { load, pending } = deferredLoads();
    const live = new LiveSeats(load);

    const done = live.refresh();
    live.apply({ showId: 'show', seatIds: ['a'], status: 'HELD' }); // may or may not be in that snapshot
    pending[0](map(seat('a')));                                     // the (possibly older) snapshot
    await vi.waitFor(() => expect(pending).toHaveLength(2));
    pending[1](map(seat('a', 'HELD')));                            // the fresh one wins
    await done;

    expect(live.seats()[0].status).toBe('HELD');
    expect(live.loaded()).toBe(true);
  });

  it('shows an error when the snapshot cannot be loaded', async () => {
    const live = new LiveSeats(() => Promise.reject(new Error('down')));

    await live.refresh();

    expect(live.error()).toBeTruthy();
    expect(live.loaded()).toBe(false);
  });
});
