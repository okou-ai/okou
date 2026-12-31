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
import { sessionTokenReader$, waitForClerkSession } from "../clerk-token.ts";
import { threadRecentsEnabled$ } from "../external/feature-switch.ts";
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

const indicatorQuery$ = computed((get) => {
  return get(threadRecentsEnabled$) ? { includeRecents: "true" } : {};
});

const initialIndicators$ = computed(async (get) => {
  get(rootVersion$);
  const result = await accept(
    get(apiClient$)(chatThreadsContract).indicators({
      query: get(indicatorQuery$),
    }),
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
const refreshedIndicators$ = state<{
  query: ReturnType<typeof indicatorQuery$.read>;
  body: Indicators;
} | null>(null);

const resetIndicatorRecovery$ = resetSignal();
const suspendedIndicatorOwner$ = state<string | null>(null);

export const setupChatThreadIndicators$ = command(({ set }) => {
  set(resetIndicatorRecovery$);
  set(refreshedIndicators$, null);
});

// The initial read remains lazy. A failed background request is an error for
// its caller, but cannot establish that any running chat has finished.
export const chatThreadIndicators$ = computed(async (get) => {
  const refreshed = get(refreshedIndicators$);
  // A Lab toggle changes which windows the next response must include.
  return refreshed?.query === get(indicatorQuery$)
    ? refreshed.body
    : await get(initialIndicators$);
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
    if (clerk.session === undefined) {
      await waitForClerkSession(clerk, signal);
      signal.throwIfAborted();
    }
    // A trailing push can be queued before the leading request is denied.
    if (
      authenticatedSessionKey(clerk) !== owner ||
      get(suspendedIndicatorOwner$) === owner
    ) {
      return;
    }
    set(resetIndicatorRecovery$);

    const initial = clerk.session?.lastActiveToken?.getRawString();
    let attempted: string | null = null;
    // An ordinary denial cannot force a token refresh. Keep the last good
    // indicators and ignore pushes until Clerk supplies a new credential.
    const waitForRenewal = (suspend: boolean) => {
      const renewed = () => {
        const current = clerk.session?.lastActiveToken?.getRawString();
        return current && current !== initial && current !== attempted;
      };
      // A late denial belongs to the old credential. Leave the next push
      // free to use the new one without replaying the denied request.
      if (renewed()) {
        return;
      }
      const pending = set(resetIndicatorRecovery$, signal);
      if (suspend) {
        set(suspendedIndicatorOwner$, owner);
      }
      const resume = () => {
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
        if (!renewed()) {
          return;
        }
        set(resetIndicatorRecovery$);
        if (source === "push") {
          set(scheduleIndicatorsRefresh$, "recovery", signal);
        }
      };
      const unsubscribe = clerk.addListener(resume, { skipInitialEmit: true });
      pending.addEventListener(
        "abort",
        () => {
          unsubscribe();
          set(suspendedIndicatorOwner$, null);
        },
        { once: true },
      );
    };

    // Track the credential actually sent, including an explicit expiry replay.
    // The SDK's last active token may still describe the previous request.
    const readToken = get(sessionTokenReader$);
    const organizationId = clerk.organization?.id;
    const readCredential = async (refreshOwner?: string) => {
      const token = await readToken(clerk, signal, {
        organizationId,
        refreshOwner,
      });
      signal.throwIfAborted();
      if (authenticatedSessionKey(clerk) !== owner) {
        throw new DOMException("Authenticated session changed", "AbortError");
      }
      if (!token && !attempted) {
        waitForRenewal(true);
        throw new DOMException("Session token unavailable", "AbortError");
      }
      if (token) {
        attempted = token;
      }
      return token;
    };
    const marks = get(optimisticReadMarks$);
    const query = get(indicatorQuery$);
    const { body } = await accept(
      get(apiClient$)(chatThreadsContract, {
        getToken: () => {
          return readCredential();
        },
        refreshToken: readCredential,
      }).indicators({
        query,
        fetchOptions: { signal },
      }),
      [200],
      signal,
      {
        onUnauthorized(response) {
          const suspend = !sessionTokenExpired(response);
          if (
            (source === "push" || suspend) &&
            authenticatedSessionKey(clerk) === owner
          ) {
            waitForRenewal(suspend);
          }
        },
      },
    );
    signal.throwIfAborted();
    if (authenticatedSessionKey(clerk) !== owner) {
      return;
    }
    set(refreshedIndicators$, { query, body });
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
    if (!owner || get(suspendedIndicatorOwner$) === owner) {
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
          set(recordOptimisticReadMark$, payload.threadId, {
            at: parsed,
            confirmed: true,
          });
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
