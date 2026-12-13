import { provideHttpClient, withFetch, withInterceptors } from '@angular/common/http';
import { ApplicationConfig, inject, provideAppInitializer, provideBrowserGlobalErrorListeners } from '@angular/core';
import { provideRouter, withComponentInputBinding } from '@angular/router';

import { routes } from './app.routes';
import { authInterceptor } from './core/auth.interceptor';
import { AuthService } from './core/auth.service';
import { APP_CONFIG, AppConfig } from './core/config';

/**
 * The app's providers. A function, because the runtime config (from
 * /config.json, loaded in main.ts) must exist before anything else.
 *
 * No zone.js: Angular 22 apps are "zoneless". The screen updates because
 * components keep their state in signals, and changing a signal tells Angular
 * exactly what to re-render.
 */
export function appConfig(config: AppConfig): ApplicationConfig {
  return {
    providers: [
      provideBrowserGlobalErrorListeners(),
      { provide: APP_CONFIG, useValue: config },
      provideRouter(routes, withComponentInputBinding()),
      provideHttpClient(withFetch(), withInterceptors([authInterceptor])),
      // Before the first page renders: find out whether the user is already logged in
      provideAppInitializer(() => inject(AuthService).init()),
    ],
  };
}
