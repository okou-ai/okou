import { chatThreadWorkspaceContract } from "@okouai/api-contracts/client/chat-threads";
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
import { accept } from "../../lib/accept.ts";
import {
  DirectoryPipeSession,
  type DirectoryPipeGrant,
} from "../../lib/pipe-directories.ts";
import { apiClient$ } from "../api-client.ts";
import { browseLocalDirectories$ } from "../desktop-local-transport.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { updateRemoteDeviceAccess$ } from "../remote-devices.ts";
import { resetSignal, waitLoopUntil } from "../utils.ts";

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

async function requestDirectoryPipeWake(
  apiClient: ReturnType<(typeof apiClient$)["read"]>,
  connectionId: string,
  grant: DirectoryPipeGrant,
  signal: AbortSignal,
): Promise<void> {
  await accept(
    apiClient(chatThreadWorkspaceContract).wakeDirectoryPipe({
      body: {
        connectionId,
        pipeId: grant.pipeId,
        port: grant.port,
        exp: grant.exp,
        clientSig: grant.clientSig,
      },
      fetchOptions: { signal },
    }),
    [200, 400, 403, 404, 409, 503],
    signal,
    { showErrorToast: false },
  );
}

type OpenDirectoryPipeResult =
  | { readonly kind: "session"; readonly session: DirectoryPipeSession }
  | { readonly kind: "legacy" }
  | {
      readonly kind: "error";
      readonly code: WorkspaceDirectoryBrowseErrorCode;
    };

async function openDirectoryPipeSession(
  apiClient: ReturnType<(typeof apiClient$)["read"]>,
  connectionId: string,
  signal: AbortSignal,
): Promise<OpenDirectoryPipeResult> {
  const created = await accept(
    apiClient(chatThreadWorkspaceContract).createDirectoryPipe({
      body: { connectionId },
      fetchOptions: { signal },
    }),
    [200, 403, 404, 409, 503],
    signal,
    { showErrorToast: false },
  );
  signal.throwIfAborted();

  if (created.status === 404) {
    // Release 1 rollout fallback (App -> API): older API instances before
    // /workspaces/directories/pipe ships return 404. Remove in Release 2.
    return { kind: "legacy" };
  }
  if (created.status !== 200) {
    return {
      kind: "error",
      code: mapStartBrowseErrorCode(created.status, created.body.error.code),
    };
  }
  if (created.body.mode === "legacy") {
    // Release 1 rollout fallback (App -> Desktop/Gateway): hosts without
    // directories.pipe keep using legacy computer_use_commands until Release 2.
    return { kind: "legacy" };
  }
  return {
    kind: "session",
    session: new DirectoryPipeSession(connectionId, created.body),
  };
}

async function browseDirectoriesLegacy(
  apiClient: ReturnType<(typeof apiClient$)["read"]>,
  connectionId: string,
  path: string | null,
  signal: AbortSignal,
): Promise<PollBrowseOutcome> {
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
    return {
      ok: false,
      code: mapStartBrowseErrorCode(started.status, started.body.error.code),
    };
  }
  return pollDirectoryListing(apiClient, started.body.commandId, signal);
}

type DirectoryPipeBrowseAttempt =
  | { readonly kind: "legacy"; readonly session: null }
  | {
      readonly kind: "outcome";
      readonly outcome: PollBrowseOutcome;
      readonly session: DirectoryPipeSession | null;
    };

async function browseDirectoriesOverPipe(
  apiClient: ReturnType<(typeof apiClient$)["read"]>,
  existingSession: DirectoryPipeSession | null,
  connectionId: string,
  path: string | null,
  signal: AbortSignal,
): Promise<DirectoryPipeBrowseAttempt> {
  let session: DirectoryPipeSession | null = null;
  let reusedSession = false;

  if (
    existingSession &&
    existingSession.connectionId === connectionId &&
    existingSession.isReusable()
  ) {
    session = existingSession;
    reusedSession = true;
  } else {
    existingSession?.close();
  }

  for (let attempt = 0; attempt < 2; attempt += 1) {
    if (!session) {
      const opened = await openDirectoryPipeSession(
        apiClient,
        connectionId,
        signal,
      );
      signal.throwIfAborted();
      if (opened.kind === "legacy") {
        return { kind: "legacy", session: null };
      }
      if (opened.kind === "error") {
        return {
          kind: "outcome",
          outcome: { ok: false, code: opened.code },
          session: null,
        };
      }
      session = opened.session;
    }

    const currentSession = session;
    const outcome = await currentSession.list(path, signal, (retrySignal) => {
      return requestDirectoryPipeWake(
        apiClient,
        connectionId,
        currentSession.grant,
        retrySignal,
      );
    });
    signal.throwIfAborted();

    if (outcome.ok) {
      return { kind: "outcome", outcome, session: currentSession };
    }
    if (outcome.transportFailed) {
      currentSession.close();
      session = null;
      if (reusedSession && attempt === 0) {
        reusedSession = false;
        continue;
      }
      return {
        kind: "outcome",
        outcome: { ok: false, code: outcome.code },
        session: null,
      };
    }
    return {
      kind: "outcome",
      outcome: { ok: false, code: outcome.code },
      session: currentSession,
    };
  }

  return {
    kind: "outcome",
    outcome: { ok: false, code: "failed" },
    session: null,
  };
}

function createBrowseDirectoryCommand(
  browseState$: State<WorkspaceDirectoryBrowseState>,
  pipeSessionState$: State<DirectoryPipeSession | null>,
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
      const piped = await browseDirectoriesOverPipe(
        apiClient,
        get(pipeSessionState$),
        connectionId,
        path,
        signal,
      );
      signal.throwIfAborted();
      set(pipeSessionState$, piped.session);

      const outcome =
        piped.kind === "legacy"
          ? await browseDirectoriesLegacy(apiClient, connectionId, path, signal)
          : piped.outcome;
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

export function createDesktopFolderBrowserSignals(): DesktopFolderBrowserSignals {
  const stepState$ = state<DesktopFolderPickerStep>("closed");
  const selectedConnectionState$ = state<string | null>(null);
  const pathDraftState$ = state("");
  const browseState$ = state<WorkspaceDirectoryBrowseState>({ status: "idle" });
  const pipeSessionState$ = state<DirectoryPipeSession | null>(null);
  const resetBrowseSignal$ = resetSignal();

  const browseDirectory$ = createBrowseDirectoryCommand(
    browseState$,
    pipeSessionState$,
    resetBrowseSignal$,
  );

  const selectDevice$ = command(
    async (
      { get, set },
      connectionId: string,
      initialPath: string | null,
      accessAllowed: boolean,
      parentSignal: AbortSignal,
    ): Promise<void> => {
      const activeSession = get(pipeSessionState$);
      if (
        activeSession &&
        (!accessAllowed || activeSession.connectionId !== connectionId)
      ) {
        activeSession.close();
        set(pipeSessionState$, null);
      }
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
    reset$: command(({ get, set }) => {
      set(resetBrowseSignal$);
      get(pipeSessionState$)?.close();
      set(pipeSessionState$, null);
      set(stepState$, "closed");
      set(selectedConnectionState$, null);
      set(pathDraftState$, "");
      set(browseState$, { status: "idle" });
    }),
    setStep$: command(({ get, set }, nextStep: DesktopFolderPickerStep) => {
      if (nextStep !== "folders") {
        set(resetBrowseSignal$);
        get(pipeSessionState$)?.close();
        set(pipeSessionState$, null);
      }
      set(stepState$, nextStep);
    }),
    selectDevice$,
    browseDirectory$,
    allowAccessAndBrowse$,
    openPathInput$: command(({ get, set }, initialPath: string) => {
      set(resetBrowseSignal$);
      get(pipeSessionState$)?.close();
      set(pipeSessionState$, null);
      set(pathDraftState$, initialPath);
      set(stepState$, "path");
    }),
    setPathDraft$: command(({ set }, nextPath: string) => {
      set(pathDraftState$, nextPath);
    }),
  };
}
