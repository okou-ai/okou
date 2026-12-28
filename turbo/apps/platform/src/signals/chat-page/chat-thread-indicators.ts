import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import { sessionTokenExpired } from "../api-client-base.ts";
import { command, computed, state } from "ccstate";

import type { Indicators } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authenticatedSessionKey,
  authenticatedSessionKey$,
  clerk$,
  clerkResourceVersion$,
} from "../auth.ts";

import { rootVersion$ } from "../root-signal.ts";
import { detach, Reason, resetSignal, throttleCommand } from "../utils.ts";
import {
  clearOptimisticReadMark$,
  optimisticReadMarks$,
  recordOptimisticReadMark$,
  reconcileReadMarks$,
} from "./optimistic-chat-thread-read-marks.ts";

const CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS = 1000;
type RefreshSource = "push" | "recovery";

const initialIndicators$ = computed(async (get) => {
  get(rootVersion$);
  const result = await accept(
    get(apiClient$)(chatThreadsContract).indicators(),
    [200],
    undefined,
    {
      onUnauthorized(response) {
        if (sessionTokenExpired(response)) {
          get(clerkResourceVersion$);
        }
      },
    },
  );
  return result.body;
});
const refreshedIndicators$ = state<Indicators | null>(null);

const resetIndicatorRecovery$ = resetSignal();

export const setupChatThreadIndicators$ = command(({ set }) => {
  set(resetIndicatorRecovery$);
  set(refreshedIndicators$, null);
});

// The initial read remains lazy. A failed background request is an error for
// its caller, but cannot establish that any running chat has finished.
export const chatThreadIndicators$ = computed(async (get) => {
  return get(refreshedIndicators$) ?? (await get(initialIndicators$));
});

function activeIds(threads: Indicators["threads"]) {
  return new Set(
    Object.keys(threads).filter((id) => {
      return threads[id] === "active";
    }),
  );
}

const refreshChatThreadIndicators$ = command(
  async (
    { get, set },
    owner: string,
    source: RefreshSource,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (authenticatedSessionKey(clerk) !== owner) {
      return;
    }
    set(resetIndicatorRecovery$);

    // Clerk also emits for profile edits. Keep the last good indicators
    // until the token changes or a newer push supersedes this recovery.
    const waitForRenewal = () => {
      const previous = clerk.session?.lastActiveToken?.getRawString();
      const pending = set(resetIndicatorRecovery$, signal);
      const unsubscribe = clerk.addListener(
        () => {
          if (
            pending.aborted ||
            clerk.user === undefined ||
            clerk.organization === undefined ||
            clerk.session === undefined
          ) {
            return;
          }
          if (authenticatedSessionKey(clerk) !== owner) {
            set(resetIndicatorRecovery$);
            return;
          }
          const current = clerk.session?.lastActiveToken?.getRawString();
          if (!current || current === previous) {
            return;
          }
          set(resetIndicatorRecovery$);
          set(scheduleIndicatorsRefresh$, "recovery", signal);
        },
        { skipInitialEmit: true },
      );
      pending.addEventListener("abort", unsubscribe, { once: true });
    };

    const marks = get(optimisticReadMarks$);
    const { body } = await accept(
      get(apiClient$)(chatThreadsContract).indicators({
        fetchOptions: { signal },
      }),
      [200],
      signal,
      {
        onUnauthorized(response) {
          if (
            source === "push" &&
            sessionTokenExpired(response) &&
            authenticatedSessionKey(clerk) === owner
          ) {
            waitForRenewal();
          }
        },
      },
    );
    signal.throwIfAborted();
    if (authenticatedSessionKey(clerk) !== owner) {
      return;
    }
    set(refreshedIndicators$, body);
    set(reconcileReadMarks$, marks, body.unreadAt);
  },
);

const chatThreadIndicatorsRefreshThrottle$ = computed((get) => {
  get(rootVersion$);
  return throttleCommand(
    refreshChatThreadIndicators$,
    CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS,
  );
});

/**
 * Indicators change only on the server's explicit signals: Run start, Run
 * terminal markers, mute, hide or delete (`chatIndicatorsChanged`), and read
 * cursors (`chatThreadReadCursorUpdated`). Run output does not refetch them.
 * Both topics share this throttle so bursty run/read transitions coalesce.
 */
const scheduleIndicatorsRefresh$ = command(
  ({ get, set }, source: RefreshSource, signal: AbortSignal): void => {
    signal.throwIfAborted();
    const owner = get(authenticatedSessionKey$);
    if (!owner) {
      return;
    }
    detach(
      set(get(chatThreadIndicatorsRefreshThrottle$), owner, source, signal),
      Reason.Daemon,
      "chat thread indicators refresh",
    );
  },
);

export const startChatThreadIndicatorsRefresh$ = command(
  ({ set }, signal: AbortSignal) => {
    set(scheduleIndicatorsRefresh$, "push", signal);
  },
);

export const handleChatThreadReadCursorUpdated$ = command(
  ({ set }, payload: unknown, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (
      typeof payload === "object" &&
      payload !== null &&
      "threadId" in payload &&
      typeof payload.threadId === "string" &&
      "lastReadAt" in payload
    ) {
      if (payload.lastReadAt === null) {
        // Invalidate the previous read before waiting on the shared refresh.
        // Its late receipt must not hide this unread or override a newer read.
        set(clearOptimisticReadMark$, payload.threadId);
      } else if (typeof payload.lastReadAt === "string") {
        const parsed = Date.parse(payload.lastReadAt);
        if (!Number.isNaN(parsed)) {
          set(recordOptimisticReadMark$, payload.threadId, parsed);
        }
      }
    }
    set(startChatThreadIndicatorsRefresh$, signal);
  },
);

export const sidebarActiveThreadIds$ = computed(
  async (get): Promise<ReadonlySet<string>> => {
    const indicators = await get(chatThreadIndicators$);
    return activeIds(indicators.threads);
  },
);
