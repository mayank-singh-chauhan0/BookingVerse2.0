import { Component, inject } from '@angular/core';
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';

import { AuthService } from './core/auth.service';

/** The shell: header with navigation and login, and the current page below it. */
@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  template: `
    <header>
      <a class="brand" routerLink="/">FlashSeat</a>
      <nav>
        <a routerLink="/" routerLinkActive="active" [routerLinkActiveOptions]="{ exact: true }">Events</a>
        @if (auth.loggedIn()) {
          <a routerLink="/my-bookings" routerLinkActive="active">My bookings</a>
        }
      </nav>
      <div class="user">
        @if (auth.loggedIn()) {
          <span>{{ auth.username() }}</span>
          <button type="button" class="secondary" (click)="auth.logout()">Log out</button>
        } @else {
          <button type="button" (click)="auth.login()">Log in</button>
        }
      </div>
    </header>
    <main>
      <router-outlet />
    </main>
  `,
  styles: `
    header { display: flex; align-items: center; gap: 1.5rem; padding: .75rem 1.5rem; background: #fff;
             border-bottom: 1px solid var(--line); }
    .brand { font-weight: 800; font-size: 1.25rem; color: var(--brand); text-decoration: none; }
    nav { display: flex; gap: 1rem; flex: 1; }
    nav a { color: var(--muted); text-decoration: none; }
    nav a.active { color: var(--text); font-weight: 600; }
    .user { display: flex; align-items: center; gap: .75rem; }
    main { max-width: 1100px; margin: 0 auto; padding: 1.5rem; }
  `,
})
export class App {
  protected readonly auth = inject(AuthService);
}
