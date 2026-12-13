/**
 * TypeScript mirrors of the backend's JSON (the Java records in each service).
 * Money is always integer paise, as in the backend, and only turned into rupees
 * for display (see shared/paise.pipe.ts). Instants arrive as ISO-8601 strings.
 */

export type EventCategory = 'MOVIE' | 'CONCERT' | 'COMEDY' | 'SPORTS' | 'THEATRE';

/** catalog: PageResponse<EventSummary> */
export interface Page<T> {
  content: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface EventSummary {
  id: string;
  title: string;
  category: EventCategory;
  posterUrl: string | null;
  createdAt: string;
}

export interface EventDetails extends EventSummary {
  description: string | null;
  shows: Show[];
}

export interface Show {
  id: string;
  eventId: string;
  venue: { id: string; name: string; city: string };
  startsAt: string;
  saleOpensAt: string;
  saleClosesAt: string;
  status: 'SCHEDULED' | 'CANCELLED';
  /** true = booking goes through the waiting room */
  highDemand: boolean;
  admitRatePerSec: number | null;
  prices: { sectionId: string; sectionName: string; pricePaise: number }[];
}

export type SeatStatus = 'AVAILABLE' | 'HELD' | 'BOOKED';

/** inventory: SeatMapResponse.SeatView. x = column, y = row index across the whole hall. */
export interface Seat {
  seatId: string;
  sectionId: string;
  section: string;
  row: string;
  number: number;
  x: number;
  y: number;
  pricePaise: number;
  status: SeatStatus;
}

export interface SeatMap {
  showId: string;
  available: number;
  held: number;
  booked: number;
  seats: Seat[];
}

/** inventory's live stream, event "seats". status null = "several things changed: reload the map". */
export interface SeatChange {
  showId: string;
  seatIds: string[];
  status: SeatStatus | null;
}

export type BookingStatus =
  | 'PENDING'
  | 'SEATS_HELD'
  | 'PAYMENT_PENDING'
  | 'CONFIRMING'
  | 'CONFIRMED'
  | 'REFUND_PENDING'
  | 'REFUNDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'EXPIRED';

export interface Booking {
  id: string;
  showId: string;
  status: BookingStatus;
  seats: { seatId: string; pricePaise: number | null }[];
  totalPaise: number | null;
  holdExpiresAt: string | null;
  failureReason: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface BookingPage {
  items: Booking[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export type QueueState = 'NOT_REQUIRED' | 'NOT_IN_QUEUE' | 'WAITING' | 'ADMITTED';

/** waiting-room: QueueStatus */
export interface QueueStatus {
  showId: string;
  state: QueueState;
  position: number | null;
  queueSize: number;
  estimatedWaitSeconds: number | null;
  saleOpensAt: string | null;
  admissionToken: string | null;
  admissionExpiresAt: string | null;
}
