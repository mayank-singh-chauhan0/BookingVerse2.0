import { SseParser } from './sse';

describe('SseParser', () => {
  it('reads events exactly as Spring SseEmitter writes them', () => {
    const parser = new SseParser();

    const messages = parser.push('event:status\ndata:{"state":"WAITING"}\n\n');

    expect(messages).toEqual([{ event: 'status', data: '{"state":"WAITING"}' }]);
  });

  it('keeps an unfinished event until the rest arrives in a later chunk', () => {
    const parser = new SseParser();

    expect(parser.push('event:sta')).toEqual([]);
    expect(parser.push('tus\ndata:{"pos')).toEqual([]);
    expect(parser.push('ition":3}\n\n')).toEqual([{ event: 'status', data: '{"position":3}' }]);
  });

  it('skips comments (keep-alives) and joins multi-line data', () => {
    const parser = new SseParser();

    const messages = parser.push(':keep-alive\n\ndata: line 1\ndata: line 2\n\n');

    expect(messages).toEqual([{ event: 'message', data: 'line 1\nline 2' }]);
  });

  it('accepts Windows line endings and several events in one chunk', () => {
    const parser = new SseParser();

    const messages = parser.push('event:a\r\ndata:1\r\n\r\nevent:b\r\ndata:2\r\n\r\n');

    expect(messages.map((m) => m.event + '=' + m.data)).toEqual(['a=1', 'b=2']);
  });
});
