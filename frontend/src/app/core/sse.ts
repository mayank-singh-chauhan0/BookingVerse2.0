import { Observable } from 'rxjs';

/** One Server-Sent Event: its name ("event:" line) and its payload ("data:" lines). */
export interface SseMessage {
  event: string;
  data: string;
}

/**
 * Public streams (the seat map): the browser's built-in EventSource.
 *
 * EventSource reconnects by itself when the connection drops. It reports that
 * through "error", which we pass on as an event named "error" so the page can
 * say "reconnecting...". The server then sends "ready" again on the new
 * connection, and the page reloads its snapshot (see live-seats.ts).
 *
 * Its one limitation: EventSource can't send headers, so no Authorization
 * header. That's fine here, because the seat stream is public.
 */
export function eventSource(url: string, eventNames: string[]): Observable<SseMessage> {
  return new Observable<SseMessage>((subscriber) => {
    const source = new EventSource(url);
    for (const name of eventNames) {
      source.addEventListener(name, (message) => subscriber.next({ event: name, data: (message as MessageEvent).data }));
    }
    source.onerror = () => subscriber.next({ event: 'error', data: '' });
    return () => source.close(); // unsubscribing (leaving the page) closes the connection
  });
}

/**
 * Authenticated streams (the waiting room): fetch() + a stream reader, because
 * fetch CAN send the Authorization header. We read the response body as it
 * arrives and parse the SSE text format ourselves (SseParser below).
 *
 * Unlike EventSource there's no automatic reconnect: the stream completes or
 * errors, and the caller decides what to do (the waiting room retries).
 */
export function fetchEventStream(url: string, headers: () => Promise<Record<string, string>>): Observable<SseMessage> {
  return new Observable<SseMessage>((subscriber) => {
    const abort = new AbortController();
    (async () => {
      const response = await fetch(url, {
        headers: { ...(await headers()), Accept: 'text/event-stream' },
        signal: abort.signal,
      });
      if (!response.ok || !response.body) {
        throw new Error(`Stream failed: HTTP ${response.status}`);
      }
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      const parser = new SseParser();
      for (;;) {
        const { value, done } = await reader.read();
        if (done) {
          break;
        }
        parser.push(value).forEach((message) => subscriber.next(message));
      }
      subscriber.complete();
    })().catch((error) => {
      if (!abort.signal.aborted) {
        subscriber.error(error);
      }
    });
    return () => abort.abort(); // leaving the page cancels the request
  });
}

/**
 * The SSE wire format, e.g. what Spring's SseEmitter writes:
 *
 *     event:status
 *     data:{"state":"WAITING","position":12}
 *     (empty line = end of this event)
 *     :keep-alive          (a line starting with ":" is a comment)
 *
 * Network chunks don't respect line boundaries (one chunk may end in the
 * middle of a line), so unfinished text waits in a buffer for the next chunk.
 */
export class SseParser {
  private buffer = '';
  private event = '';
  private data: string[] = [];

  push(chunk: string): SseMessage[] {
    this.buffer += chunk;
    const messages: SseMessage[] = [];
    let newline: number;
    while ((newline = this.buffer.indexOf('\n')) >= 0) {
      const line = this.buffer.slice(0, newline).replace(/\r$/, '');
      this.buffer = this.buffer.slice(newline + 1);
      const message = this.line(line);
      if (message) {
        messages.push(message);
      }
    }
    return messages;
  }

  private line(line: string): SseMessage | null {
    if (line === '') {
      // Blank line: the event is complete (if it had any data)
      const message = this.data.length > 0 ? { event: this.event || 'message', data: this.data.join('\n') } : null;
      this.event = '';
      this.data = [];
      return message;
    }
    if (line.startsWith(':')) {
      return null; // comment / keep-alive
    }
    const colon = line.indexOf(':');
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) {
      value = value.slice(1); // "data: x" and "data:x" mean the same
    }
    if (field === 'event') {
      this.event = value;
    } else if (field === 'data') {
      this.data.push(value);
    }
    return null; // "id" and "retry" aren't used by our streams
  }
}
