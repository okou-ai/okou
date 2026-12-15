import type { browserChatSessions } from "@okouai/db/schema/browser-chat-session";

type BrowserChatSession = typeof browserChatSessions.$inferSelect;
type Binding = Pick<
  BrowserChatSession,
  "chatThreadId" | "instanceId" | "state" | "primaryWindowId" | "expiresAt"
>;
export type BrowserChatWindow = Binding & {
  readonly instanceId: string;
  readonly state: "active" | "closing";
  readonly primaryWindowId: number;
  readonly expiresAt: Date;
};

export function browserChatWindowColumns<
  T extends {
    readonly chatThreadId: unknown;
    readonly instanceId: unknown;
    readonly state: unknown;
    readonly primaryWindowId: unknown;
    readonly expiresAt: unknown;
  },
>(
  source: T,
): Pick<
  T,
  "chatThreadId" | "instanceId" | "state" | "primaryWindowId" | "expiresAt"
> {
  return {
    chatThreadId: source.chatThreadId,
    instanceId: source.instanceId,
    state: source.state,
    primaryWindowId: source.primaryWindowId,
    expiresAt: source.expiresAt,
  };
}

export function clearedBrowserWindowValues(updatedAt: Date) {
  return {
    instanceId: null,
    state: null,
    primaryWindowId: null,
    expiresAt: null,
    updatedAt,
  };
}

/** The database permits an absent binding, never a partially initialized one. */
export function browserChatWindow(chat: Binding): BrowserChatWindow | null {
  if (chat.state === null) {
    return null;
  }
  const { instanceId, primaryWindowId, expiresAt } = chat;
  if (instanceId === null || primaryWindowId === null || expiresAt === null) {
    throw new Error("Browser chat has an incomplete live binding");
  }
  return { ...chat, instanceId, primaryWindowId, expiresAt, state: chat.state };
}
