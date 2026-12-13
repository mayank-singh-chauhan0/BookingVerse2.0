import { computed, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';

import { App } from './app';
import { AuthService } from './core/auth.service';

describe('App shell', () => {
  const user = signal<string | null>(null);

  async function render(): Promise<HTMLElement> {
    await TestBed.configureTestingModule({
      imports: [App],
      providers: [
        provideRouter([]),
        {
          provide: AuthService,
          useValue: { loggedIn: computed(() => user() !== null), username: user, login: vi.fn(), logout: vi.fn() },
        },
      ],
    }).compileComponents();
    const fixture = TestBed.createComponent(App);
    await fixture.whenStable();
    return fixture.nativeElement as HTMLElement;
  }

  it('offers to log in when nobody is logged in', async () => {
    user.set(null);
    const page = await render();

    expect(page.querySelector('header button')?.textContent).toContain('Log in');
    expect(page.textContent).not.toContain('My bookings');
  });

  it('shows the user and their bookings link when logged in', async () => {
    user.set('user1');
    const page = await render();

    expect(page.textContent).toContain('user1');
    expect(page.textContent).toContain('My bookings');
  });
});
