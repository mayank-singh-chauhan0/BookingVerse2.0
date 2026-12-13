import { HttpClient, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';

import { authInterceptor } from './auth.interceptor';
import { AuthService } from './auth.service';
import { APP_CONFIG } from './config';

describe('authInterceptor', () => {
  const loggedIn = signal(true);
  let http: HttpClient;
  let backend: HttpTestingController;

  beforeEach(() => {
    loggedIn.set(true);
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(withInterceptors([authInterceptor])),
        provideHttpClientTesting(),
        { provide: APP_CONFIG, useValue: { apiUrl: 'http://gateway', keycloak: {} } },
        // A stand-in for Keycloak: only what the interceptor uses
        { provide: AuthService, useValue: { loggedIn, token: async () => 'access-token' } },
      ],
    });
    http = TestBed.inject(HttpClient);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('adds the Bearer token to calls to our gateway', async () => {
    http.get('http://gateway/api/bookings/me').subscribe();

    const request = await vi.waitFor(() => backend.expectOne('http://gateway/api/bookings/me'));
    expect(request.request.headers.get('Authorization')).toBe('Bearer access-token');
    request.flush({});
  });

  it('never sends the token to another host', () => {
    http.get('https://somewhere-else.example/data').subscribe();

    const request = backend.expectOne('https://somewhere-else.example/data');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush({});
  });

  it('sends anonymous requests when nobody is logged in', () => {
    loggedIn.set(false);
    http.get('http://gateway/api/events').subscribe();

    const request = backend.expectOne('http://gateway/api/events');
    expect(request.request.headers.has('Authorization')).toBe(false);
    request.flush({});
  });
});
