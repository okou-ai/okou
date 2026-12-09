import { chatThreadWorkspaceContract } from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatThreadWorkspace,
  WorkspaceDirectoryListing,
} from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  registerOptimisticChatThreadEvent$,
  threadMeta,
} from "../chat-page/chat-thread-event-sourcing.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { browseLocalDirectories$ } from "../desktop-local-transport.ts";
import { updateRemoteDeviceAccess$ } from "../remote-devices.ts";
import {
  invalidateWorkspaces$,
  upsertWorkspace$,
  workspaces$,
} from "../workspaces.ts";
import { resetSignal, waitLoopUntil } from "../utils.ts";

export type WorkspacePopoverStep = "bound" | "devices" | "folders" | "path";

export type WorkspaceDirectoryBrowseErrorCode =
  | "access-required"
  | "offline"
  | "unsupported"
  | "permission-denied"
  | "not-found"
  | "timeout"
  | "failed";

export type WorkspaceDirectoryBrowseState =
  | { readonly status: "idle" }
  | {
      readonly status: "loading";
      readonly connectionId: string;
      readonly requestedPath: string | null;
      readonly previous: WorkspaceDirectoryListing | null;
    }
  | {
      readonly status: "loaded";
      readonly connectionId: string;
      readonly listing: WorkspaceDirectoryListing;
    }
  | {
      readonly status: "error";
      readonly connectionId: string;
      readonly requestedPath: string | null;
      readonly code: WorkspaceDirectoryBrowseErrorCode;
      readonly previous: WorkspaceDirectoryListing | null;
    };

export interface ComposerWorkspaceUiSignals {
  readonly open$: Computed<boolean>;
  readonly step$: Computed<WorkspacePopoverStep>;
  readonly selectedConnectionId$: Computed<string | null>;
  readonly pathDraft$: Computed<string>;
  readonly browse$: Computed<WorkspaceDirectoryBrowseState>;
  readonly drilledIn$: Computed<boolean>;
  readonly setOpen$: Command<void, [boolean, ChatThreadWorkspace | null]>;
  readonly setStep$: Command<void, [WorkspacePopoverStep]>;
  readonly selectDevice$: Command<
    Promise<void>,
    [string, string | null, boolean, AbortSignal]
  >;
  readonly browseDirectory$: Command<
    Promise<void>,
    [string, string | null, boolean, AbortSignal]
  >;
  readonly allowAccessAndBrowse$: Command<
    Promise<void>,
    [string, string, string | null, AbortSignal]
  >;
  readonly openPathInput$: Command<void, [string]>;
  readonly setPathDraft$: Command<void, [string]>;
}

export interface ComposerWorkspaceSignals {
  readonly workspace$: Computed<ChatThreadWorkspace | null>;
  readonly setWorkspace$: Command<
    Promise<void>,
    [ChatThreadWorkspace | null, AbortSignal]
  >;
  readonly resetDraft$?: Command<void, []>;
  readonly ui: ComposerWorkspaceUiSignals;
}

export const threadWorkspaceEnabled$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  return features[FeatureSwitchKey.RemoteDevices];
});

const recentRevision$ = state(0);

const invalidateRecentWorkspaces$ = command(({ set }) => {
  set(recentRevision$, (current) => {
    return current + 1;
  });
  set(invalidateWorkspaces$);
});

export const recentWorkspaces$ = computed(
  async (get): Promise<readonly ChatThreadWorkspace[]> => {
    const session = get(authenticatedSessionKey$);
    get(recentRevision$);
    if (!session || !(await get(threadWorkspaceEnabled$))) {
      return [];
    }
    const managed = await get(workspaces$);
    if (managed.length > 0) {
      return managed.map((item) => {
        return { connectionId: item.connectionId, path: item.path };
      });
    }
    const { body } = await accept(
      get(apiClient$)(chatThreadWorkspaceContract).recent(),
      [200],
    );
    return body.workspaces;
  },
);

const BROWSE_POLL_INTERVAL_MS = 250;
const BROWSE_POLL_DEADLINE_MS = 16_000;

function mapDesktopBrowseErrorCode(
  code: string,
): WorkspaceDirectoryBrowseErrorCode {
  if (code === "permission_denied") {
    return "permission-denied";
  }
  if (code === "invalid_arguments") {
    return "not-found";
  }
  if (code === "command_timeout" || code === "timeout") {
    return "timeout";
  }
  return "failed";
}

function mapStartBrowseErrorCode(
  status: 403 | 404 | 409 | 503,
  code: string | undefined,
): WorkspaceDirectoryBrowseErrorCode {
  if (status === 403 || code === "REMOTE_DEVICE_ACCESS_REQUIRED") {
    return "access-required";
  }
  if (code === "HOST_OFFLINE") {
    return "offline";
  }
  if (code === "HOST_UNSUPPORTED") {
    return "unsupported";
  }
  return "failed";
}

function previousListingForConnection(
  current: WorkspaceDirectoryBrowseState,
  connectionId: string,
): WorkspaceDirectoryListing | null {
  if (current.status === "idle" || current.connectionId !== connectionId) {
    return null;
  }
  if (current.status === "loaded") {
    return current.listing;
  }
  return current.previous;
}

type PollBrowseOutcome =
  | { readonly ok: true; readonly listing: WorkspaceDirectoryListing }
  | { readonly ok: false; readonly code: WorkspaceDirectoryBrowseErrorCode };

async function pollDirectoryListing(
  client: ReturnType<(typeof apiClient$)["read"]>,
  commandId: string,
  signal: AbortSignal,
): Promise<PollBrowseOutcome> {
  const deadline = performance.now() + BROWSE_POLL_DEADLINE_MS;
  let outcome: PollBrowseOutcome = { ok: false, code: "timeout" };

  await waitLoopUntil(
    async (loopSignal) => {
      const polled = await accept(
        client(chatThreadWorkspaceContract).getDirectoryListing({
          params: { commandId },
          fetchOptions: { signal: loopSignal },
        }),
        [200, 403, 404],
        loopSignal,
        { showErrorToast: false },
      );
      loopSignal.throwIfAborted();

      if (polled.status !== 200) {
        outcome = {
          ok: false,
          code: polled.status === 403 ? "access-required" : "failed",
        };
        return true;
      }
      if (polled.body.status === "succeeded") {
        outcome = { ok: true, listing: polled.body.listing };
        return true;
      }
      if (polled.body.status === "failed") {
        outcome = {
          ok: false,
          code: mapDesktopBrowseErrorCode(polled.body.error.code),
        };
        return true;
      }
      if (performance.now() >= deadline) {
        outcome = { ok: false, code: "timeout" };
        return true;
      }
      return false;
    },
    BROWSE_POLL_INTERVAL_MS,
    signal,
  );

  return outcome;
}

function createBrowseDirectoryCommand(
  browseState$: State<WorkspaceDirectoryBrowseState>,
  drilledInState$: State<boolean>,
  resetBrowseSignal$: ReturnType<typeof resetSignal>,
) {
  return command(
    async (
      { get, set },
      connectionId: string,
      path: string | null,
      drilledIn: boolean,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      const signal = set(resetBrowseSignal$, parentSignal);
      signal.throwIfAborted();
      const previous = previousListingForConnection(
        get(browseState$),
        connectionId,
      );
      if (drilledIn) {
        set(drilledInState$, true);
      }
      set(browseState$, {
        status: "loading",
        connectionId,
        requestedPath: path,
        previous,
      });

      const localListing = await set(
        browseLocalDirectories$,
        connectionId,
        path,
        signal,
      );
      signal.throwIfAborted();
      if (localListing) {
        set(browseState$, {
          status: "loaded",
          connectionId,
          listing: localListing,
        });
        return;
      }

      const apiClient = get(apiClient$);
      const started = await accept(
        apiClient(chatThreadWorkspaceContract).browseDirectories({
          body: {
            connectionId,
            ...(path ? { path } : {}),
          },
          fetchOptions: { signal },
        }),
        [200, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();

      if (started.status !== 200) {
        set(browseState$, {
          status: "error",
          connectionId,
          requestedPath: path,
          code: mapStartBrowseErrorCode(
            started.status,
            started.body.error.code,
          ),
          previous,
        });
        return;
      }

      const outcome = await pollDirectoryListing(
        apiClient,
        started.body.commandId,
        signal,
      );
      signal.throwIfAborted();
      set(
        browseState$,
        outcome.ok
          ? { status: "loaded", connectionId, listing: outcome.listing }
          : {
              status: "error",
              connectionId,
              requestedPath: path,
              code: outcome.code,
              previous,
            },
      );
    },
  );
}

function createWorkspaceUiSignals(): ComposerWorkspaceUiSignals {
  const openState$ = state(false);
  const stepState$ = state<WorkspacePopoverStep>("devices");
  const selectedConnectionState$ = state<string | null>(null);
  const pathDraftState$ = state("");
  const browseState$ = state<WorkspaceDirectoryBrowseState>({ status: "idle" });
  const drilledInState$ = state(false);
  const resetBrowseSignal$ = resetSignal();

  const browseDirectory$ = createBrowseDirectoryCommand(
    browseState$,
    drilledInState$,
    resetBrowseSignal$,
  );

  const selectDevice$ = command(
    async (
      { set },
      connectionId: string,
      initialPath: string | null,
      accessAllowed: boolean,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      set(selectedConnectionState$, connectionId);
      set(stepState$, "folders");
      set(drilledInState$, false);
      if (!accessAllowed) {
        set(resetBrowseSignal$);
        set(browseState$, { status: "idle" });
        return;
      }
      await set(
        browseDirectory$,
        connectionId,
        initialPath,
        false,
        parentSignal,
      );
    },
  );

  const allowAccessAndBrowse$ = command(
    async (
      { set },
      deviceId: string,
      connectionId: string,
      initialPath: string | null,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      await set(
        updateRemoteDeviceAccess$,
        deviceId,
        { mode: "for", hours: 1 },
        parentSignal,
      );
      parentSignal.throwIfAborted();
      await set(
        browseDirectory$,
        connectionId,
        initialPath,
        false,
        parentSignal,
      );
    },
  );

  return {
    open$: computed((get) => {
      return get(openState$);
    }),
    step$: computed((get) => {
      return get(stepState$);
    }),
    selectedConnectionId$: computed((get) => {
      return get(selectedConnectionState$);
    }),
    pathDraft$: computed((get) => {
      return get(pathDraftState$);
    }),
    browse$: computed((get) => {
      return get(browseState$);
    }),
    drilledIn$: computed((get) => {
      return get(drilledInState$);
    }),
    setOpen$: command(
      ({ set }, nextOpen: boolean, current: ChatThreadWorkspace | null) => {
        set(openState$, nextOpen);
        set(resetBrowseSignal$);
        set(browseState$, { status: "idle" });
        set(drilledInState$, false);
        if (nextOpen) {
          set(selectedConnectionState$, current?.connectionId ?? null);
          set(stepState$, current ? "bound" : "devices");
          set(pathDraftState$, "");
        }
      },
    ),
    setStep$: command(({ set }, nextStep: WorkspacePopoverStep) => {
      if (nextStep !== "folders") {
        set(resetBrowseSignal$);
      }
      set(stepState$, nextStep);
    }),
    selectDevice$,
    browseDirectory$,
    allowAccessAndBrowse$,
    openPathInput$: command(({ set }, initialPath: string) => {
      set(resetBrowseSignal$);
      set(pathDraftState$, initialPath);
      set(stepState$, "path");
    }),
    setPathDraft$: command(({ set }, nextPath: string) => {
      set(pathDraftState$, nextPath);
    }),
  };
}

export function createNewThreadWorkspaceSignals(): ComposerWorkspaceSignals {
  const draft$ = state<ChatThreadWorkspace | null>(null);
  const ui = createWorkspaceUiSignals();
  const workspace$ = computed((get): ChatThreadWorkspace | null => {
    return get(draft$);
  });
  const setWorkspace$ = command(
    async (
      { set },
      workspace: ChatThreadWorkspace | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      set(draft$, workspace);
      if (workspace !== null) {
        await set(
          upsertWorkspace$,
          {
            connectionId: workspace.connectionId,
            path: workspace.path,
          },
          signal,
        );
      }
    },
  );
  const resetDraft$ = command(({ set }) => {
    set(draft$, null);
  });
  return {
    workspace$,
    setWorkspace$,
    resetDraft$,
    ui,
  };
}

export function createThreadWorkspaceSignals(
  threadId: string,
): ComposerWorkspaceSignals {
  const ui = createWorkspaceUiSignals();
  const meta$ = threadMeta(threadId);
  const workspace$ = computed((get): ChatThreadWorkspace | null => {
    return get(meta$)?.workspace ?? null;
  });

  const setWorkspace$ = command(
    async (
      { get, set },
      workspace: ChatThreadWorkspace | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const eventId = crypto.randomUUID();
      const { body } = await accept(
        get(apiClient$)(chatThreadWorkspaceContract).update({
          params: { id: threadId },
          body: { workspace, eventId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "sort_touched",
        chatThreadId: threadId,
        workspace: body.workspace,
      });
      set(invalidateRecentWorkspaces$);
    },
  );

  return {
    workspace$,
    setWorkspace$,
    ui,
  };
}
