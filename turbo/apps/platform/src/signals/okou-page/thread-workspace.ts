import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import {
  browseNodeDirectories$,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import { resetSignal } from "../utils.ts";

export type DesktopFolderPickerStep = "closed" | "devices" | "folders";

export type WorkspaceDirectoryBrowseErrorCode =
  "offline" | "unsupported" | "permission-denied" | "not-found" | "failed";

export type WorkspaceDirectoryBrowseState =
  | { readonly status: "idle" }
  | {
      readonly status: "loading";
      readonly deviceId: string;
      readonly requestedPath: string | null;
      readonly previous: WorkspaceDirectoryListing | null;
    }
  | {
      readonly status: "loaded";
      readonly deviceId: string;
      readonly listing: WorkspaceDirectoryListing;
    }
  | {
      readonly status: "error";
      readonly deviceId: string;
      readonly requestedPath: string | null;
      readonly code: WorkspaceDirectoryBrowseErrorCode;
      readonly previous: WorkspaceDirectoryListing | null;
    };

export interface DesktopFolderBrowserSignals {
  readonly search$: Computed<string>;
  readonly setSearch$: Command<void, [string]>;
  readonly step$: Computed<DesktopFolderPickerStep>;
  readonly selectedDeviceId$: Computed<string | null>;
  readonly pathEditing$: Computed<boolean>;
  readonly pathDraft$: Computed<string>;
  readonly browse$: Computed<WorkspaceDirectoryBrowseState>;
  readonly reset$: Command<void, []>;
  readonly setStep$: Command<void, [DesktopFolderPickerStep]>;
  readonly selectDevice$: Command<
    Promise<void>,
    [string, string | null, AbortSignal]
  >;
  readonly browseDirectory$: Command<
    Promise<void>,
    [string, string | null, AbortSignal]
  >;
  readonly startPathEdit$: Command<void, [string]>;
  readonly cancelPathEdit$: Command<void, []>;
  readonly setPathDraft$: Command<void, [string]>;
}

function mapStartBrowseErrorCode(
  status: 403 | 404 | 409 | 503,
  code: string | undefined,
): WorkspaceDirectoryBrowseErrorCode {
  if (status === 403 || code === "REMOTE_DEVICE_ACCESS_REQUIRED") {
    return "permission-denied";
  }
  if (code === "HOST_OFFLINE") {
    return "offline";
  }
  if (code === "HOST_UNSUPPORTED") {
    return "unsupported";
  }
  return "failed";
}

function mapNodeTunnelBrowseErrorCode(
  outcome: Exclude<
    NodeTunnelOutcome<WorkspaceDirectoryListing>,
    { readonly kind: "ok" }
  >,
): WorkspaceDirectoryBrowseErrorCode {
  switch (outcome.kind) {
    case "api-error": {
      return outcome.status === 400
        ? "failed"
        : mapStartBrowseErrorCode(outcome.status, outcome.code);
    }
    case "node-error": {
      if (outcome.code === "permission_denied") {
        return "permission-denied";
      }
      return outcome.code === "invalid_arguments" ||
        outcome.code === "not_found"
        ? "not-found"
        : "failed";
    }
    case "transport-error": {
      return "failed";
    }
  }
}

function previousListingForConnection(
  current: WorkspaceDirectoryBrowseState,
  deviceId: string,
): WorkspaceDirectoryListing | null {
  if (current.status === "idle" || current.deviceId !== deviceId) {
    return null;
  }
  if (current.status === "loaded") {
    return current.listing;
  }
  return current.previous;
}

function createBrowseDirectoryCommand(
  browseState$: State<WorkspaceDirectoryBrowseState>,
  resetBrowseSignal$: ReturnType<typeof resetSignal>,
  finishPathEdit$: Command<void, []>,
) {
  return command(
    async (
      { get, set },
      deviceId: string,
      path: string | null,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      const signal = set(resetBrowseSignal$, parentSignal);
      signal.throwIfAborted();
      const previous = previousListingForConnection(
        get(browseState$),
        deviceId,
      );
      set(browseState$, {
        status: "loading",
        deviceId,
        requestedPath: path,
        previous,
      });

      const tunneled = await set(
        browseNodeDirectories$,
        deviceId,
        path,
        signal,
      );
      signal.throwIfAborted();
      if (tunneled.kind === "ok") {
        set(finishPathEdit$);
        set(browseState$, {
          status: "loaded",
          deviceId,
          listing: tunneled.value,
        });
        return;
      }
      set(browseState$, {
        status: "error",
        deviceId,
        requestedPath: path,
        code: mapNodeTunnelBrowseErrorCode(tunneled),
        previous,
      });
    },
  );
}

function restoreLoadedOrIdle(
  current: WorkspaceDirectoryBrowseState,
): WorkspaceDirectoryBrowseState {
  return current.status === "loading" && current.previous
    ? {
        status: "loaded",
        deviceId: current.deviceId,
        listing: current.previous,
      }
    : { status: "idle" };
}

export function createDesktopFolderBrowserSignals(): DesktopFolderBrowserSignals {
  const search$ = state("");
  const stepState$ = state<DesktopFolderPickerStep>("closed");
  const selectedConnectionState$ = state<string | null>(null);
  const pathEditingState$ = state(false);
  const pathDraftState$ = state("");
  const browseState$ = state<WorkspaceDirectoryBrowseState>({ status: "idle" });
  const resetBrowseSignal$ = resetSignal();

  const finishPathEdit$ = command(({ set }) => {
    set(pathEditingState$, false);
    set(pathDraftState$, "");
  });
  const browseDirectory$ = createBrowseDirectoryCommand(
    browseState$,
    resetBrowseSignal$,
    finishPathEdit$,
  );

  const selectDevice$ = command(
    async (
      { set },
      deviceId: string,
      initialPath: string | null,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      set(selectedConnectionState$, deviceId);
      set(finishPathEdit$);
      set(stepState$, "folders");
      await set(browseDirectory$, deviceId, initialPath, parentSignal);
    },
  );

  return {
    search$: computed((get) => {
      return get(search$);
    }),
    setSearch$: command(({ set }, query: string) => {
      set(search$, query);
    }),
    step$: computed((get) => {
      return get(stepState$);
    }),
    selectedDeviceId$: computed((get) => {
      return get(selectedConnectionState$);
    }),
    pathEditing$: computed((get) => {
      return get(pathEditingState$);
    }),
    pathDraft$: computed((get) => {
      return get(pathDraftState$);
    }),
    browse$: computed((get) => {
      return get(browseState$);
    }),
    reset$: command(({ set }) => {
      set(resetBrowseSignal$);
      set(stepState$, "closed");
      set(search$, "");
      set(selectedConnectionState$, null);
      set(finishPathEdit$);
      set(browseState$, { status: "idle" });
    }),
    setStep$: command(({ set }, nextStep: DesktopFolderPickerStep) => {
      if (nextStep !== "folders") {
        set(resetBrowseSignal$);
        set(finishPathEdit$);
      }
      set(stepState$, nextStep);
    }),
    selectDevice$,
    browseDirectory$,
    startPathEdit$: command(({ get, set }, initialPath: string) => {
      set(resetBrowseSignal$);
      const current = get(browseState$);
      if (current.status === "loading") {
        set(browseState$, restoreLoadedOrIdle(current));
      }
      set(pathDraftState$, initialPath);
      set(pathEditingState$, true);
    }),
    cancelPathEdit$: command(({ get, set }) => {
      set(finishPathEdit$);
      const current = get(browseState$);
      if (current.status === "error" && current.previous) {
        set(browseState$, {
          status: "loaded",
          deviceId: current.deviceId,
          listing: current.previous,
        });
      }
    }),
    setPathDraft$: command(({ set }, nextPath: string) => {
      set(pathDraftState$, nextPath);
    }),
  };
}
