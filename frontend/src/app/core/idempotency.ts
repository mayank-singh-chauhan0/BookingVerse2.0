/**
 * Idempotency-Key for one user ACTION (one "Book these seats", one "Pay").
 *
 * Rule: a retry of the same action must send the same key, so the backend
 * replays the first answer instead of booking or charging twice. A new action
 * gets a new key. So a component asks for a key, keeps it while the action
 * might still be retried (network error, double click, slow response), and
 * resets it only when the action is finished or changed (e.g. other seats).
 */
export class ActionKey {
  private key: string | null = null;

  /** The current action's key, created on first use. */
  get(): string {
    this.key ??= crypto.randomUUID();
    return this.key;
  }

  /** The action is over (succeeded, or the user changed what they're doing): the next one gets a new key. */
  reset(): void {
    this.key = null;
  }
}
