import { command, state } from "ccstate";
import { syncFrontierContract } from "@okouai/api-contracts/client/sync-frontier";
import type { SyncFrontierResponse } from "@okouai/api-contracts/contracts/sync-frontier";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import {
  applyArtifactFrontier$,
  failArtifactInitialRead$,
  openArtifactDirectory$,
  retireArtifactDirectory$,
} from "./artifacts-page/owned-artifacts.ts";
import { chatDatabaseReady$ } from "./chat-database/signals.ts";
import { startChatEventWarming$ } from "./chat-database/realtime.ts";
import {
  catchUpChatThreadEventSourceWithFrontier$,
  hydrateChatThreadEventCache$,
  initializeChatThreadEventSourceWithFrontier$,
} from "./chat-page/chat-thread-event-sourcing.ts";
import {
  applyConnectorFrontier$,
  openConnectorDirectory$,
  retireConnectorDirectory$,
} from "./connector-directory.ts";
import {
  applyComputersFrontier$,
  failComputersInitialRead$,
  openComputers$,
  retireComputers$,
} from "./owned-computers.ts";
import {
  hydrateProjectEventCache$,
  initializeProjectEventSourceWithFrontier$,
  syncProjectsWithFrontier$,
} from "./projects/projects.ts";
import {
  detach,
  onDomEventFn,
  Reason,
  resetSignal,
  throwIfAbort,
} from "./utils.ts";

interface FrontierCursors {
  readonly chatThreads?: number;
  readonly projects?: number;
  readonly artifacts?: number;
  readonly artifactFavorites?: number;
  readonly connectorAccounts?: number;
  readonly connectorPermissions?: number;
  readonly devices?: number;
}

function buildFrontierQuery(cursors: FrontierCursors) {
  return {
    ...(cursors.chatThreads !== undefined
      ? { chatThreads: cursors.chatThreads }
      : {}),
    ...(cursors.projects !== undefined ? { projects: cursors.projects } : {}),
    ...(cursors.artifacts !== undefined
      ? { artifacts: cursors.artifacts }
      : {}),
    ...(cursors.artifactFavorites !== undefined
      ? { artifactFavorites: cursors.artifactFavorites }
      : {}),
    ...(cursors.connectorAccounts !== undefined
      ? { connectorAccounts: cursors.connectorAccounts }
      : {}),
    ...(cursors.connectorPermissions !== undefined
      ? { connectorPermissions: cursors.connectorPermissions }
      : {}),
    ...(cursors.devices !== undefined ? { devices: cursors.devices } : {}),
  };
}

const activeStartupFrontier$ = state<Promise<void> | null>(null);
const resetOnlineRecheck$ = resetSignal();

interface ReadCursorsResult {
  readonly cursors: FrontierCursors;
  readonly computersReady: boolean;
}

const readCursors$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<ReadCursorsResult> => {
    await get(chatDatabaseReady$);
    signal.throwIfAborted();
    const [chatThreads, projects, artifacts, connectors, computers] =
      await Promise.allSettled([
        set(hydrateChatThreadEventCache$, signal),
        set(hydrateProjectEventCache$, signal),
        set(openArtifactDirectory$, signal),
        set(openConnectorDirectory$, signal),
        set(openComputers$, signal),
      ]);
    signal.throwIfAborted();
    const artifactCursors =
      artifacts.status === "fulfilled" ? artifacts.value : {};
    const connectorCursors =
      connectors.status === "fulfilled" ? connectors.value : {};
    const computerCursors =
      computers.status === "fulfilled" ? computers.value : {};
    return {
      cursors: {
        chatThreads:
          chatThreads.status === "fulfilled" ? chatThreads.value : undefined,
        projects: projects.status === "fulfilled" ? projects.value : undefined,
        artifacts: artifactCursors.artifacts,
        artifactFavorites: artifactCursors.artifactFavorites,
        connectorAccounts: connectorCursors.connectorAccounts,
        connectorPermissions: connectorCursors.connectorPermissions,
        devices: computerCursors.devices,
      },
      computersReady: computers.status === "fulfilled",
    };
  },
);

const fetchFrontier$ = command(
  async (
    { get },
    cursors: FrontierCursors,
    signal: AbortSignal,
  ): Promise<SyncFrontierResponse | null> => {
    const response = await accept(
      get(apiClient$)(syncFrontierContract).read({
        query: buildFrontierQuery(cursors),
        fetchOptions: { signal },
      }),
      [200, 401, 403],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    return response.status === 200 ? response.body : null;
  },
);

const applyFrontier$ = command(
  async (
    { set },
    frontier: SyncFrontierResponse,
    mode: "initial" | "recheck",
    computersReady: boolean,
    signal: AbortSignal,
  ): Promise<void> => {
    const chatSync =
      mode === "initial"
        ? set(
            initializeChatThreadEventSourceWithFrontier$,
            frontier.chatThreads,
            signal,
          )
        : set(
            catchUpChatThreadEventSourceWithFrontier$,
            frontier.chatThreads,
            signal,
          );
    const projectSync =
      mode === "initial"
        ? set(
            initializeProjectEventSourceWithFrontier$,
            frontier.projects,
            signal,
          )
        : set(syncProjectsWithFrontier$, frontier.projects, signal);
    set(applyConnectorFrontier$, {
      accounts: frontier.connectorAccounts,
      permissions: frontier.connectorPermissions,
    });
    if (computersReady) {
      set(applyComputersFrontier$, frontier.devices);
    }
    await Promise.all([
      chatSync,
      projectSync,
      set(
        applyArtifactFrontier$,
        {
          artifacts: frontier.artifacts,
          artifactFavorites: frontier.artifactFavorites,
        },
        signal,
      ),
    ]);
    signal.throwIfAborted();
  },
);

const recheckSyncFrontier$ = command(
  async ({ set }, parent: AbortSignal): Promise<void> => {
    const signal = set(resetOnlineRecheck$, parent);
    const { cursors, computersReady } = await set(readCursors$, signal);
    signal.throwIfAborted();
    const frontier = await set(fetchFrontier$, cursors, signal);
    signal.throwIfAborted();
    if (!frontier) {
      return;
    }
    await set(applyFrontier$, frontier, "recheck", computersReady, signal);
  },
);

export const runSyncFrontier$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const { cursors, computersReady } = await set(readCursors$, signal);
    signal.throwIfAborted();
    let frontier: SyncFrontierResponse | null;
    // eslint-disable-next-line no-restricted-syntax -- settle pending initial reads on frontier failure
    try {
      frontier = await set(fetchFrontier$, cursors, signal);
    } catch (error) {
      throwIfAbort(error);
      set(failArtifactInitialRead$, error);
      set(failComputersInitialRead$, error);
      throw error;
    }
    signal.throwIfAborted();
    if (!frontier) {
      set(retireConnectorDirectory$);
      set(retireArtifactDirectory$);
      set(retireComputers$);
      return;
    }
    await set(applyFrontier$, frontier, "initial", computersReady, signal);
    signal.throwIfAborted();
    set(startChatEventWarming$, signal);
  },
);

/** Run one unified startup sync frontier check and recheck on browser reconnect. */
export const startSyncFrontier$ = command(
  ({ set }, member: Promise<boolean>, signal: AbortSignal): Promise<void> => {
    const run = (async (): Promise<void> => {
      const authenticated = await member;
      signal.throwIfAborted();
      if (!authenticated) {
        set(retireConnectorDirectory$);
        return;
      }
      await set(runSyncFrontier$, signal);
      signal.throwIfAborted();
      window.addEventListener(
        "online",
        onDomEventFn(() => {
          detach(
            set(recheckSyncFrontier$, signal),
            Reason.Daemon,
            "sync frontier reconnect",
          );
        }),
        { signal },
      );
    })();
    set(activeStartupFrontier$, run);
    signal.addEventListener(
      "abort",
      () => {
        set(activeStartupFrontier$, null);
      },
      { once: true },
    );
    return run;
  },
);

/** Await the active member sync frontier or run one if bootstrap ran standalone. */
export const awaitSyncFrontier$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const active = get(activeStartupFrontier$);
    if (active) {
      await active;
      signal.throwIfAborted();
      return;
    }
    await set(runSyncFrontier$, signal);
  },
);
