import { AdmissionStore } from './admission.store';

describe('AdmissionStore', () => {
  const store = new AdmissionStore();
  const expiresAt = '2026-12-11T10:10:00Z';
  const tenMinutesBefore = Date.parse('2026-12-11T10:00:00Z');

  beforeEach(() => sessionStorage.clear());

  it('returns the token of that show while it is valid', () => {
    store.save('show-1', 'token-1', expiresAt);

    expect(store.get('show-1', tenMinutesBefore)).toBe('token-1');
    expect(store.get('show-2', tenMinutesBefore)).toBeNull();
  });

  it('forgets a token that is (almost) expired', () => {
    store.save('show-1', 'token-1', expiresAt);
    const justInsideTheMargin = Date.parse(expiresAt) - AdmissionStore.SAFETY_MARGIN_MS + 1;

    expect(store.get('show-1', justInsideTheMargin)).toBeNull();
    expect(sessionStorage.length).toBe(0);
  });
});
