import { HttpErrorResponse } from '@angular/common/http';

import { problemMessage, problemType } from './problem';

describe('problem details', () => {
  it('shows the server detail and exposes the type for code to branch on', () => {
    const error = new HttpErrorResponse({
      status: 403,
      error: { type: 'https://flashseat.dev/errors/admission-required', title: 'Forbidden', detail: 'Join the queue.' },
    });

    expect(problemMessage(error)).toBe('Join the queue.');
    expect(problemType(error)).toBe('admission-required');
  });

  it('has its own words for errors without a body', () => {
    expect(problemMessage(new HttpErrorResponse({ status: 0 }))).toContain('Cannot reach');
    expect(problemMessage(new HttpErrorResponse({ status: 429 }))).toContain('Too many requests');
    expect(problemType(new HttpErrorResponse({ status: 429 }))).toBeUndefined();
  });
});
