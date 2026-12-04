import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { command, computed, state, type Command } from "ccstate";

import {
  observeClientOperation,
  recordClientTelemetry,
  startClientTelemetryMeasurement,
} from "../../lib/client-telemetry.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { clerk$, clerkUser$ } from "../auth.ts";
import { waitForClerkSession } from "../clerk-token.ts";
import type {
  IndexedDbDiagnostics,
  IndexedDbSnapshotMeasurement,
} from "../external/idb-diagnostics-store.ts";
import {
  createDeferredPromise,
  NEVER_RESOLVED_PROMISE,
  resetSignal,
  throttleCommand,
  waitForToken,
} from "../utils.ts";
import { ChatDatabaseRuntime } from "./runtime.ts";
import type {
  ChatDatabaseDataKey,
  ChatDatabaseQuery,
  ChatDatabaseQueryResult,
  ChatEventDataKey,
  ChatThreadEventDataKey,
  ProjectEventDataKey,
} from "./types.ts";

interface ChatDatabaseSetup {
  readonly setup: Promise<boolean>;
  readonly aborted: Promise<never>;
}

type SyncChatEventsCommand = Command<
  Promise<readonly ChatEventRow[]>,
  [ChatEventDataKey, AbortSignal]
>;

interface InstalledChatDatabase {
  readonly runtime: ChatDatabaseRuntime;
  readonly syncChatEvents$: SyncChatEventsCommand;
}

const chatDatabaseRuntimeState$ = state<InstalledChatDatabase | null>(null);
const internalChatDatabaseSetup$ = state<ChatDatabaseSetup>({
  setup: NEVER_RESOLVED_PROMISE,
  aborted: NEVER_RESOLVED_PROMISE,
});
const projectRealtimeReadyState$ = state<Promise<void> | null>(null);
const internalReloadIndexedDbDiagnostics$ = state(0);
const resetChatDatabaseOwner$ = resetSignal();

export const chatDatabaseReady$ = computed(async (get): Promise<void> => {
  const { setup, aborted } = get(internalChatDatabaseSetup$);
  const initialized = await setup;
  if (!initialized) {
    await aborted;
  }
});

const installedChatDatabase$ = computed((get): InstalledChatDatabase => {
  const installed = get(chatDatabaseRuntimeState$);
  if (!installed) {
    throw new Error("Chat database runtime is not initialized");
  }
  return installed;
});

const installedChatDatabaseRuntime$ = computed((get): ChatDatabaseRuntime => {
  return get(installedChatDatabase$).runtime;
});

const executeChatEventSyncRound$ = command(
  async (
    { get },
    dataKey: ChatEventDataKey,
    signal: AbortSignal,
  ): Promise<readonly ChatEventRow[]> => {
    return await get(installedChatDatabaseRuntime$).executeChatEventSyncRound(
      dataKey,
      signal,
    );
  },
);

export const setProjectRealtimeReady$ = command(
  ({ set }, ready: Promise<void>): void => {
    set(projectRealtimeReadyState$, ready);
  },
);

const initializeChatDatabase$ = command(
  async ({ get, set }, parentSignal: AbortSignal): Promise<boolean> => {
    if (get(chatDatabaseRuntimeState$) !== null) {
      return true;
    }
    const clerk = await get(clerk$);
    await Promise.all([
      waitForClerkSession(clerk, parentSignal),
      get(clerkUser$),
    ]);
    parentSignal.throwIfAborted();
    // Read the member and session together after Clerk finishes activation.
    const { user, organization, session } = clerk;
    if (!session || !user || !organization) {
      return false;
    }
    const identity = { userId: user.id, orgId: organization.id };
    const signal = set(resetChatDatabaseOwner$, parentSignal);
    const unsubscribe = clerk.addListener(
      () => {
        // Clerk can temporarily clear resources during a same-member refresh.
        if (
          clerk.session === null ||
          clerk.user === null ||
          (clerk.user && clerk.user.id !== identity.userId) ||
          (clerk.organization && clerk.organization.id !== identity.orgId)
        ) {
          set(resetChatDatabaseOwner$);
        }
      },
      { skipInitialEmit: true },
    );
    signal.addEventListener("abort", unsubscribe, { once: true });

    const baseCreateClient = get(apiClient$);
    const getToken = async (
      requestSignal?: AbortSignal,
    ): Promise<string | null> => {
      const effectiveSignal = requestSignal
        ? AbortSignal.any([signal, requestSignal])
        : signal;
      const requireMemberSession = async () => {
        await waitForClerkSession(clerk, effectiveSignal);
        effectiveSignal.throwIfAborted();
        const { session: activeSession, user: activeUser } = clerk;
        if (
          !activeSession ||
          activeSession.user?.id !== identity.userId ||
          activeUser?.id !== identity.userId
        ) {
          throw new DOMException("Chat database owner changed", "AbortError");
        }
        return activeSession;
      };
      const activeSession = await requireMemberSession();
      // Clerk scopes this token explicitly, even while its active organization is changing.
      const token = await waitForToken(
        activeSession.getToken({ organizationId: identity.orgId }),
        effectiveSignal,
      );
      await requireMemberSession();
      return token;
    };
    const createContractClient: ApiClientFactory = (contract, options) => {
      return baseCreateClient(contract, {
        ...options,
        getToken: options?.getToken ?? getToken,
      });
    };

    const runtime = new ChatDatabaseRuntime(
      {
        identity,
        onVersionChange: () => {
          recordClientTelemetry(
            startClientTelemetryMeasurement(),
            { event_name: "indexeddb.version_changed", database: "chat" },
            "error",
          );
        },
        createContractClient,
      },
      signal,
    );
    const syncChatEvents$ = throttleCommand(
      executeChatEventSyncRound$,
      0,
      (dataKey) => {
        return dataKey.threadId;
      },
      signal,
    );
    set(chatDatabaseRuntimeState$, { runtime, syncChatEvents$ });
    return true;
  },
);

export const setupChatDatabase$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const aborted = createDeferredPromise<never>(
      { rejection: "owner" },
      signal,
    );
    const setup = set(initializeChatDatabase$, signal);
    set(internalChatDatabaseSetup$, { setup, aborted: aborted.promise });
    await setup;
    signal.throwIfAborted();
  },
);

export const reloadIndexedDbDiagnostics$ = command(({ set }): void => {
  set(internalReloadIndexedDbDiagnostics$, (value) => {
    return value + 1;
  });
});

export const indexedDbDiagnostics$ = computed(
  async (get): Promise<IndexedDbDiagnostics> => {
    get(internalReloadIndexedDbDiagnostics$);
    return await get(installedChatDatabaseRuntime$).getIndexedDbDiagnostics();
  },
);

export const measureIndexedDbSnapshot$ = command(
  async (
    { get },
    signal: AbortSignal,
  ): Promise<IndexedDbSnapshotMeasurement | null> => {
    return await get(installedChatDatabaseRuntime$).measureIndexedDbSnapshot(
      signal,
    );
  },
);

export const catchUpChatEventsInDatabase$ = command(
  async (
    { get },
    threadIds: readonly string[],
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    return await get(installedChatDatabaseRuntime$).catchUpChatEvents(
      threadIds,
      signal,
    );
  },
);

type QueryChatEventDatabaseCommand = Command<
  Promise<ChatDatabaseQueryResult<ChatEventDataKey>>,
  [ChatDatabaseQuery<ChatEventDataKey>, AbortSignal]
>;

type QueryChatThreadEventDatabaseCommand = Command<
  Promise<ChatDatabaseQueryResult<ChatThreadEventDataKey>>,
  [ChatDatabaseQuery<ChatThreadEventDataKey>, AbortSignal]
>;

type QueryProjectEventDatabaseCommand = Command<
  Promise<ChatDatabaseQueryResult<ProjectEventDataKey>>,
  [ChatDatabaseQuery<ProjectEventDataKey>, AbortSignal]
>;

const queryChatDatabaseCommand$ = command(
  async (
    { get, set },
    query: ChatDatabaseQuery<ChatDatabaseDataKey>,
    signal: AbortSignal,
  ): Promise<ChatDatabaseQueryResult<ChatDatabaseDataKey>> => {
    signal.throwIfAborted();
    return await observeClientOperation(
      {
        event_name: "chat_database.query",
        // Dataset kind and consistency are the complete low-cardinality query
        // shape; cursor and entity identifiers are intentionally omitted.
        template: `${query.dataKey.kind}.${query.consistency}`,
      },
      async () => {
        if (
          query.dataKey.kind === "project-event" &&
          query.consistency === "catch-up"
        ) {
          const projectRealtimeReady = get(projectRealtimeReadyState$);
          if (!projectRealtimeReady) {
            throw new Error("Chat database realtime is not initialized");
          }
          // The only baseline must follow the subscription that carries its
          // invalidations, including when realtime connects after the page.
          await projectRealtimeReady;
          signal.throwIfAborted();
        }
        const { runtime, syncChatEvents$ } = get(installedChatDatabase$);
        return await runtime.query(query, signal, (dataKey, syncSignal) => {
          return set(syncChatEvents$, dataKey, syncSignal);
        });
      },
    );
  },
);

export const queryChatEventDatabase$ =
  queryChatDatabaseCommand$ as QueryChatEventDatabaseCommand;
export const queryChatThreadEventDatabase$ =
  queryChatDatabaseCommand$ as QueryChatThreadEventDatabaseCommand;
export const queryProjectEventDatabase$ =
  queryChatDatabaseCommand$ as QueryProjectEventDatabaseCommand;
