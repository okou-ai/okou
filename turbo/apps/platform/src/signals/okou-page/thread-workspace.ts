import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { command, computed, state } from "ccstate";
import {
  browseNodeDirectories$,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import { resetSignal } from "../utils.ts";

export type WorkspaceDirectoryBrowseErrorCode =
  "offline" | "unsupported" | "permission-denied" | "not-found" | "failed";

export interface DirectoryFailure {
  readonly requestedPath: string | null;
  readonly code: WorkspaceDirectoryBrowseErrorCode;
}

export interface Directory {
  readonly deviceId: string;
  readonly listing: WorkspaceDirectoryListing | null;
  readonly failure?: DirectoryFailure;
}

export type DesktopFolderBrowserSignals = ReturnType<
  typeof createDesktopFolderBrowserSignals
>;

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

export function createDesktopFolderBrowserSignals() {
  const selection$ = state<"closed" | "devices" | Directory>("closed");
  const draft$ = state<string | null>(null);
  const resetBrowse$ = resetSignal();
  const directory$ = computed((get) => {
    const selection = get(selection$);
    return typeof selection === "string" ? null : selection;
  });
  const setStep$ = command(({ set }, step: "closed" | "devices") => {
    set(resetBrowse$);
    set(draft$, null);
    set(selection$, step);
  });

  return {
    step$: computed((get) => {
      const selection = get(selection$);
      return typeof selection === "string" ? selection : "folders";
    }),
    directory$,
    pathEditing$: computed((get) => {
      return get(draft$) !== null;
    }),
    pathDraft$: computed((get) => {
      return get(draft$) ?? "";
    }),
    reset$: command(({ set }) => {
      set(setStep$, "closed");
    }),
    setStep$,
    browseDirectory$: command(
      async (
        { get, set },
        deviceId: string,
        path: string | null,
        parent: AbortSignal,
      ) => {
        parent.throwIfAborted();
        const signal = set(resetBrowse$, parent);
        const current = get(directory$);
        const listing = current?.deviceId === deviceId ? current.listing : null;
        set(selection$, { deviceId, listing });
        const outcome = await set(
          browseNodeDirectories$,
          deviceId,
          path,
          signal,
        );
        signal.throwIfAborted();
        if (outcome.kind === "ok") {
          set(draft$, null);
          set(selection$, { deviceId, listing: outcome.value });
        } else {
          // A rejected path can be retried, or cancelled back to this directory.
          set(selection$, {
            deviceId,
            listing,
            failure: {
              requestedPath: path,
              code: mapNodeTunnelBrowseErrorCode(outcome),
            },
          });
        }
      },
    ),
    startPathEdit$: command(({ set }, initialPath: string) => {
      set(resetBrowse$);
      set(draft$, initialPath);
    }),
    cancelPathEdit$: command(({ get, set }) => {
      set(resetBrowse$);
      set(draft$, null);
      const current = get(directory$);
      if (current?.failure && current.listing) {
        set(selection$, {
          deviceId: current.deviceId,
          listing: current.listing,
        });
      }
    }),
    setPathDraft$: command(({ set }, path: string) => {
      set(draft$, path);
    }),
  };
}
