import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';

import { APP_CONFIG } from '../../core/config';
import { Booking } from '../../core/models';
import { CheckoutPage } from './checkout.page';

describe('CheckoutPage', () => {
  let backend: HttpTestingController;

  function booking(status: Booking['status'], holdSeconds = 300): Booking {
    return {
      id: 'b1', showId: 'show-1', status, seats: [{ seatId: 'seat-1', pricePaise: 40000 }], totalPaise: 40000,
      holdExpiresAt: new Date(Date.now() + holdSeconds * 1000).toISOString(), failureReason: null,
      createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(),
    };
  }

  async function open(): Promise<HTMLElement> {
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: APP_CONFIG, useValue: { apiUrl: 'http://gateway', keycloak: {} } },
      ],
    });
    backend = TestBed.inject(HttpTestingController);
    const fixture = TestBed.createComponent(CheckoutPage);
    fixture.componentRef.setInput('bookingId', 'b1');
    fixture.detectChanges();
    return fixture.nativeElement as HTMLElement;
  }

  afterEach(() => TestBed.resetTestingModule());

  it('shows held seats with their label, the total and the payment form', async () => {
    const page = await open();

    (await vi.waitFor(() => backend.expectOne('http://gateway/api/bookings/b1'))).flush(booking('SEATS_HELD'));
    backend.expectOne('http://gateway/api/shows/show-1/seats').flush({
      showId: 'show-1', available: 0, held: 1, booked: 0,
      seats: [{ seatId: 'seat-1', sectionId: 's', section: 'Gold', row: 'M', number: 7, x: 0, y: 0, pricePaise: 40000, status: 'HELD' }],
    });

    await vi.waitFor(() => expect(page.textContent).toContain('Seats reserved'));
    expect(page.textContent).toContain('Gold M7');
    expect(page.textContent).toContain('₹400.00');
    expect(page.textContent).toMatch(/Seats held for\s+[45]:\d\d/);
    expect(page.querySelector('select')?.options.length).toBe(4);
  });

  it('explains why a booking failed', async () => {
    const page = await open();

    const failed = { ...booking('EXPIRED'), failureReason: 'hold expired' };
    (await vi.waitFor(() => backend.expectOne('http://gateway/api/bookings/b1'))).flush(failed);
    backend.expectOne('http://gateway/api/shows/show-1/seats').flush({ showId: 'show-1', available: 0, held: 0, booked: 0, seats: [] });

    await vi.waitFor(() => expect(page.textContent).toContain('The hold expired before payment'));
    expect(page.textContent).toContain('hold expired');
    expect(page.querySelector('select')).toBeNull();
  });
});
