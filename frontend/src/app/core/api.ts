import { HttpClient, HttpHeaders, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';

import { APP_CONFIG } from './config';
import { Booking, BookingPage, EventCategory, EventDetails, EventSummary, Page, QueueStatus, SeatMap } from './models';

/** The admission header the gateway checks (common-lib WaitingRoomContract.ADMISSION_HEADER). */
export const ADMISSION_HEADER = 'X-Admission-Token';

/**
 * Every backend call the app makes, in one place. All of them go to the API
 * gateway; the auth interceptor adds the Bearer token (see auth.interceptor.ts).
 *
 * Idempotency keys are a PARAMETER, not generated in here: the key must stay
 * the same when the user (or the app) retries the same action, so the caller,
 * which knows what "the same action" is, owns it.
 */
@Injectable({ providedIn: 'root' })
export class FlashSeatApi {
  private readonly http = inject(HttpClient);
  private readonly api = inject(APP_CONFIG).apiUrl;

  // ---- catalog (public)

  events(category?: EventCategory, page = 0): Observable<Page<EventSummary>> {
    let params = new HttpParams().set('page', page).set('size', 20);
    if (category) {
      params = params.set('category', category);
    }
    return this.http.get<Page<EventSummary>>(`${this.api}/api/events`, { params });
  }

  event(eventId: string): Observable<EventDetails> {
    return this.http.get<EventDetails>(`${this.api}/api/events/${eventId}`);
  }

  // ---- inventory (public)

  seatMap(showId: string): Observable<SeatMap> {
    return this.http.get<SeatMap>(`${this.api}/api/shows/${showId}/seats`);
  }

  seatStreamUrl(showId: string): string {
    return `${this.api}/api/shows/${showId}/seats/stream`;
  }

  // ---- waiting room (login required)

  joinQueue(showId: string): Observable<QueueStatus> {
    return this.http.post<QueueStatus>(`${this.api}/api/waiting-room/${showId}/join`, null);
  }

  queueStatus(showId: string): Observable<QueueStatus> {
    return this.http.get<QueueStatus>(`${this.api}/api/waiting-room/${showId}/status`);
  }

  leaveQueue(showId: string): Observable<void> {
    return this.http.delete<void>(`${this.api}/api/waiting-room/${showId}`);
  }

  queueStreamUrl(showId: string): string {
    return `${this.api}/api/waiting-room/${showId}/stream`;
  }

  // ---- bookings (login required)

  createBooking(showId: string, seatIds: string[], idempotencyKey: string,
                admissionToken: string | null): Observable<Booking> {
    let headers = new HttpHeaders({ 'Idempotency-Key': idempotencyKey });
    if (admissionToken) {
      headers = headers.set(ADMISSION_HEADER, admissionToken);
    }
    return this.http.post<Booking>(`${this.api}/api/bookings`, { showId, seatIds }, { headers });
  }

  booking(bookingId: string): Observable<Booking> {
    return this.http.get<Booking>(`${this.api}/api/bookings/${bookingId}`);
  }

  myBookings(page = 0): Observable<BookingPage> {
    const params = new HttpParams().set('page', page).set('size', 20);
    return this.http.get<BookingPage>(`${this.api}/api/bookings/me`, { params });
  }

  pay(bookingId: string, cardToken: string, idempotencyKey: string): Observable<Booking> {
    const headers = new HttpHeaders({ 'Idempotency-Key': idempotencyKey });
    return this.http.post<Booking>(`${this.api}/api/bookings/${bookingId}/pay`, { cardToken }, { headers });
  }

  cancel(bookingId: string): Observable<Booking> {
    return this.http.post<Booking>(`${this.api}/api/bookings/${bookingId}/cancel`, null);
  }
}
