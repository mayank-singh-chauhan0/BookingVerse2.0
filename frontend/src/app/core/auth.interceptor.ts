import { HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { from, switchMap } from 'rxjs';

import { AuthService } from './auth.service';
import { APP_CONFIG } from './config';

/**
 * Adds "Authorization: Bearer <access token>" to calls to OUR gateway, when the
 * user is logged in.
 *
 * Only to our gateway: a token sent to any other host could be stolen and
 * replayed against our API. Public calls (events, seat maps) work without a
 * token, so anonymous users get plain requests.
 */
export const authInterceptor: HttpInterceptorFn = (request, next) => {
  const auth = inject(AuthService);
  const apiUrl = inject(APP_CONFIG).apiUrl;

  if (!request.url.startsWith(apiUrl) || !auth.loggedIn()) {
    return next(request);
  }
  // token() may refresh the token first (a network call), hence the Promise → Observable
  return from(auth.token()).pipe(
    switchMap((token) =>
      next(token ? request.clone({ setHeaders: { Authorization: `Bearer ${token}` } }) : request),
    ),
  );
};
