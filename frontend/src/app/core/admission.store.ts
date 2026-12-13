import { Injectable } from '@angular/core';

interface StoredAdmission {
  token: string;
  expiresAt: number; // epoch ms
}

/**
 * Remembers the waiting room's admission token per show until it expires.
 *
 * Why sessionStorage and not just memory: the user may be sent to Keycloak to
 * log in (a full page reload) between being admitted and booking. Why not
 * localStorage: the token is short-lived and personal, so it should die with the
 * tab. Logging out clears it (AuthService.logout).
 *
 * The token itself is safe to keep here: the gateway checks it belongs to the
 * logged-in user and this show, so it's useless to anyone else.
 */
@Injectable({ providedIn: 'root' })
export class AdmissionStore {
  /** Treat a token as expired a little early: it must survive the trip to the gateway. */
  static readonly SAFETY_MARGIN_MS = 5_000;

  get(showId: string, now: number = Date.now()): string | null {
    const raw = sessionStorage.getItem(AdmissionStore.key(showId));
    if (!raw) {
      return null;
    }
    const stored = JSON.parse(raw) as StoredAdmission;
    if (now >= stored.expiresAt - AdmissionStore.SAFETY_MARGIN_MS) {
      this.clear(showId);
      return null;
    }
    return stored.token;
  }

  save(showId: string, token: string, expiresAt: string): void {
    const stored: StoredAdmission = { token, expiresAt: Date.parse(expiresAt) };
    sessionStorage.setItem(AdmissionStore.key(showId), JSON.stringify(stored));
  }

  clear(showId: string): void {
    sessionStorage.removeItem(AdmissionStore.key(showId));
  }

  private static key(showId: string): string {
    return `flashseat.admission.${showId}`;
  }
}
