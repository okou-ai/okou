import { state } from "ccstate";

export interface ChatInputEnqueueCommit {
  readonly eventId: string;
  /** Request-local observation immediately after the enqueue commit resolves. */
  readonly committedAt: number;
  readonly requestReceivedAt?: number;
}

/**
 * The admitting request passes only the exact event receipt to its consumer.
 * Only the exact event may use its observation. A cron or another request has
 * no receipt, so it cannot report an enqueue-commit-to-consume duration.
 * Updates replace the map; the empty default is never mutated.
 */
export const chatInputEnqueueCommits$ = state<
  ReadonlyMap<string, ChatInputEnqueueCommit>
>(new Map());
