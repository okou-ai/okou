import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  browseNodeDirectories$,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import { updateRemoteDeviceAccess$ } from "../remote-devices.ts";
import { resetSignal } from "../utils.ts";

export type DesktopFolderPickerStep = "closed" | "devices" | "folders" | "path";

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

export interface DesktopFolderBrowserSignals {
  readonly step$: Computed<DesktopFolderPickerStep>;
  readonly selectedConnectionId$: Computed<string | null>;
  readonly pathDraft$: Computed<string>;
  readonly browse$: Computed<WorkspaceDirectoryBrowseState>;
  readonly reset$: Command<void, []>;
  readonly setStep$: Command<void, [DesktopFolderPickerStep]>;
  readonly selectDevice$: Command<
    Promise<void>,
    [string, string | null, boolean, AbortSignal]
  >;
  readonly browseDirectory$: Command<
    Promise<void>,
    [string, string | null, AbortSignal]
  >;
  readonly allowAccessAndBrowse$: Command<
    Promise<void>,
    [string, string, string | null, AbortSignal]
  >;
  readonly openPathInput$: Command<void, [string]>;
  readonly setPathDraft$: Command<void, [string]>;
}

export const localFolderProjectEnabled$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  return features[FeatureSwitchKey.RemoteDevices];
});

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
    case "timeout": {
      return "timeout";
    }
    case "transport-error": {
      return "failed";
    }
  }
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

function createBrowseDirectoryCommand(
  browseState$: State<WorkspaceDirectoryBrowseState>,
  resetBrowseSignal$: ReturnType<typeof resetSignal>,
) {
  return command(
    async (
      { get, set },
      connectionId: string,
      path: string | null,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      const signal = set(resetBrowseSignal$, parentSignal);
      signal.throwIfAborted();
      const previous = previousListingForConnection(
        get(browseState$),
        connectionId,
      );
      set(browseState$, {
        status: "loading",
        connectionId,
        requestedPath: path,
        previous,
      });

      const tunneled = await set(
        browseNodeDirectories$,
        connectionId,
        path,
        signal,
      );
      signal.throwIfAborted();
      if (tunneled.kind === "ok") {
        set(browseState$, {
          status: "loaded",
          connectionId,
          listing: tunneled.value,
        });
        return;
      }
      set(browseState$, {
        status: "error",
        connectionId,
        requestedPath: path,
        code: mapNodeTunnelBrowseErrorCode(tunneled),
        previous,
      });
    },
  );
}

export function createDesktopFolderBrowserSignals(): DesktopFolderBrowserSignals {
  const stepState$ = state<DesktopFolderPickerStep>("closed");
  const selectedConnectionState$ = state<string | null>(null);
  const pathDraftState$ = state("");
  const browseState$ = state<WorkspaceDirectoryBrowseState>({ status: "idle" });
  const resetBrowseSignal$ = resetSignal();

  const browseDirectory$ = createBrowseDirectoryCommand(
    browseState$,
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
      if (!accessAllowed) {
        set(resetBrowseSignal$);
        set(browseState$, { status: "idle" });
        return;
      }
      await set(browseDirectory$, connectionId, initialPath, parentSignal);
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
      await set(browseDirectory$, connectionId, initialPath, parentSignal);
    },
  );

  return {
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
    reset$: command(({ set }) => {
      set(resetBrowseSignal$);
      set(stepState$, "closed");
      set(selectedConnectionState$, null);
      set(pathDraftState$, "");
      set(browseState$, { status: "idle" });
    }),
    setStep$: command(({ set }, nextStep: DesktopFolderPickerStep) => {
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
