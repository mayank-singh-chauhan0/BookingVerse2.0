import { HttpErrorResponse } from '@angular/common/http';

/**
 * Turns any failed call into a sentence for the user.
 *
 * Every FlashSeat service (and the gateway's waiting-room filter) answers
 * errors as RFC 7807 Problem Details: {type, title, status, detail}. The
 * "detail" is written for humans, so we show it as is. A few errors have no
 * body (network down, the gateway's 429) and get a message of our own.
 */
export function problemMessage(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    const detail = isProblem(error.error) ? error.error.detail : undefined;
    if (detail) {
      return detail;
    }
    if (error.status === 0) {
      return 'Cannot reach FlashSeat. Check your connection and try again.';
    }
    if (error.status === 429) {
      return 'Too many requests. Wait a moment and try again.';
    }
    return `Request failed (${error.status} ${error.statusText}).`;
  }
  return 'Something went wrong. Please try again.';
}

/**
 * The machine-readable part: the last segment of the "type" URI, e.g.
 * "admission-required" for https://flashseat.dev/errors/admission-required.
 * The app branches on this, never on the human text.
 */
export function problemType(error: unknown): string | undefined {
  if (error instanceof HttpErrorResponse && isProblem(error.error) && error.error.type) {
    return error.error.type.substring(error.error.type.lastIndexOf('/') + 1);
  }
  return undefined;
}

interface Problem {
  type?: string;
  detail?: string;
}

function isProblem(body: unknown): body is Problem {
  return typeof body === 'object' && body !== null;
}
