import { inject } from '@angular/core';
import { CanActivateFn } from '@angular/router';

import { AuthService } from './auth.service';

/**
 * Pages that need a user (queue, checkout, my bookings): if nobody is logged
 * in, go to Keycloak and come back to the same page afterwards.
 *
 * This is for convenience, not security: the gateway and every service check
 * the token on each call anyway.
 */
export const authGuard: CanActivateFn = (_route, state) => {
  const auth = inject(AuthService);
  if (auth.loggedIn()) {
    return true;
  }
  auth.login(window.location.origin + state.url);
  return false;
};
