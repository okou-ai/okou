export type ChatRunReference = {
  readonly threadId: string;
  readonly titleSnapshot: string;
  readonly runId: string;
} & (
  | { readonly type: "chat_thread" }
  | { readonly type: "chat_fork"; readonly eventId: string }
);

/** A server-verified origin run or a fork at a particular output of that run. */
export function isChatRunReference(part: {
  readonly type: string;
  readonly runId?: string;
}): part is ChatRunReference {
  return (
    part.type === "chat_fork" ||
    (part.type === "chat_thread" && part.runId !== undefined)
  );
}

export function chatRunReferenceHash(part: ChatRunReference): string {
  return part.type === "chat_fork"
    ? `event-${part.eventId}`
    : `run-${part.runId}`;
}
