import { InjectionToken } from '@angular/core';

/**
 * Where the backend lives. Read at startup from /config.json (see main.ts), NOT
 * baked in at build time: the same Docker image can then run locally, on k3s
 * (Stage 9) or anywhere else, with only that small file swapped.
 */
export interface AppConfig {
  /** The API gateway, e.g. http://localhost:8080. Every API call goes through it. */
  apiUrl: string;
  keycloak: {
    url: string;
    realm: string;
    /** A PUBLIC client (no secret: a browser can't keep one) using Authorization Code + PKCE. */
    clientId: string;
  };
}

export const APP_CONFIG = new InjectionToken<AppConfig>('APP_CONFIG');
