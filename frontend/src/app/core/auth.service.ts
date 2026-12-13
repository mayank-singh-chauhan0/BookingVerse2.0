import { Injectable, computed, inject, signal } from '@angular/core';
import Keycloak from 'keycloak-js';

import { APP_CONFIG } from './config';

/**
 * Login through Keycloak, using keycloak-js (Keycloak's own browser library)
 * directly. It's a thin wrapper: no extra Angular library to keep in step with
 * Angular versions.
 *
 * The flow is OAuth2 Authorization Code + PKCE:
 *  1. login() sends the browser to Keycloak's login page with a random
 *     "code challenge".
 *  2. Keycloak redirects back with a one-time code.
 *  3. keycloak-js swaps the code (plus the secret "code verifier" that matches
 *     the challenge) for tokens.
 * PKCE is what makes this safe for a public client: a stolen code is useless
 * without the verifier, which never left this tab.
 *
 * Tokens live in memory only (not localStorage), so a malicious script can't
 * read them from storage. A reload gets them back through the silent check-sso
 * iframe (public/silent-check-sso.html), because the Keycloak session cookie is
 * still there.
 */
@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly config = inject(APP_CONFIG);
  private keycloak?: Keycloak;

  private readonly state = signal<{ userId: string; username: string } | null>(null);

  readonly loggedIn = computed(() => this.state() !== null);
  /** Keycloak "sub": the id the backend knows the user by (and the waiting room binds tokens to). */
  readonly userId = computed(() => this.state()?.userId ?? null);
  readonly username = computed(() => this.state()?.username ?? null);

  /** Runs once before the app starts (see app.config.ts). Never throws: without Keycloak, you browse anonymously. */
  async init(): Promise<void> {
    const keycloak = new Keycloak(this.config.keycloak);
    try {
      const authenticated = await keycloak.init({
        onLoad: 'check-sso',          // "are you already logged in?", without forcing a login
        pkceMethod: 'S256',
        silentCheckSsoRedirectUri: `${window.location.origin}/silent-check-sso.html`,
        checkLoginIframe: false,      // no polling iframe; we refresh tokens when we need them
      });
      this.keycloak = keycloak;
      if (authenticated) {
        this.updateState();
      }
      // Access tokens last minutes. If refreshing fails (session ended), we're logged out.
      keycloak.onAuthRefreshError = () => this.state.set(null);
    } catch (error) {
      console.warn('Keycloak is unreachable; continuing without login.', error);
    }
  }

  /** Sends the browser to Keycloak's login page; it comes back to `returnTo`. */
  login(returnTo: string = window.location.href): void {
    void this.keycloak?.login({ redirectUri: returnTo });
  }

  logout(): void {
    sessionStorage.clear();   // admission tokens belong to this user (see admission.store.ts)
    void this.keycloak?.logout({ redirectUri: window.location.origin });
  }

  /**
   * A valid access token, refreshed first if it expires within 30 s. A token
   * that is about to expire could die between here and the gateway.
   */
  async token(): Promise<string | undefined> {
    if (!this.keycloak?.authenticated) {
      return undefined;
    }
    try {
      await this.keycloak.updateToken(30);
      return this.keycloak.token;
    } catch {
      this.state.set(null);
      return undefined;
    }
  }

  private updateState(): void {
    const claims = this.keycloak?.tokenParsed;
    if (claims?.sub) {
      this.state.set({ userId: claims.sub, username: (claims['preferred_username'] as string) ?? claims.sub });
    }
  }
}
