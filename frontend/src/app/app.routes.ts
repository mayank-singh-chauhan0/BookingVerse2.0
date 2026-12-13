import { Routes } from '@angular/router';

import { authGuard } from './core/auth.guard';

/**
 * Every page is lazy-loaded (loadComponent): the browser only downloads a
 * page's code when the user first opens it, which keeps the first load small.
 *
 * Route parameters (:eventId, :showId, :bookingId) arrive as component inputs,
 * thanks to withComponentInputBinding() in app.config.ts.
 */
export const routes: Routes = [
  {
    path: '',
    title: 'FlashSeat',
    loadComponent: () => import('./features/events/event-list.page').then((m) => m.EventListPage),
  },
  {
    path: 'events/:eventId',
    title: 'Event · FlashSeat',
    loadComponent: () => import('./features/events/event-detail.page').then((m) => m.EventDetailPage),
  },
  {
    path: 'events/:eventId/shows/:showId',
    title: 'Seats · FlashSeat',
    loadComponent: () => import('./features/seat-map/seat-map.page').then((m) => m.SeatMapPage),
  },
  {
    path: 'events/:eventId/shows/:showId/queue',
    title: 'Waiting room · FlashSeat',
    canActivate: [authGuard],
    loadComponent: () => import('./features/waiting-room/waiting-room.page').then((m) => m.WaitingRoomPage),
  },
  {
    path: 'bookings/:bookingId',
    title: 'Booking · FlashSeat',
    canActivate: [authGuard],
    loadComponent: () => import('./features/checkout/checkout.page').then((m) => m.CheckoutPage),
  },
  {
    path: 'my-bookings',
    title: 'My bookings · FlashSeat',
    canActivate: [authGuard],
    loadComponent: () => import('./features/my-bookings/my-bookings.page').then((m) => m.MyBookingsPage),
  },
  { path: '**', redirectTo: '' },
];
