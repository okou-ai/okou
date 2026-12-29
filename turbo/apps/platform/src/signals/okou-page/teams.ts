import { command, computed, state } from "ccstate";
import { toast } from "@okouai/ui/components/ui/sonner";
import { teamsConnectContract } from "@okouai/api-contracts/client/teams-connect";
import type { TeamsConnectStatus } from "@okouai/api-contracts/contracts/teams-connect";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { NEVER_RESOLVED_PROMISE, onDomEventFn, resetSignal } from "../utils.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { i18n } from "../../i18n/index.ts";

type TeamsConnectionState = Pick<
  TeamsConnectStatus,
  "isInstalled" | "isConnected"
>;

// Works can paint the last successful status on return. Keep the underlying
// request page-scoped so OAuth and onboarding still await a fresh response.
const teamsSnapshot$ = state<{
  owner: string;
  status: TeamsConnectStatus;
} | null>(null);
export const lastTeamsStatus$ = computed((get) => {
  const snapshot = get(teamsSnapshot$);
  return snapshot?.owner === get(authenticatedSessionKey$)
    ? snapshot.status
    : null;
});

const request$ = state<{
  owner: string | null;
  promise: Promise<TeamsConnectStatus>;
} | null>(null);
const previous$ = state<TeamsConnectionState | null>(null);

export const readTeamsStatus$ = command(
  async ({ get }, signal: AbortSignal) => {
    const { client, assertCurrent } = await get(teamsClient$);
    signal.throwIfAborted();
    assertCurrent();
    const result = await accept(
      client.getStatus({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    assertCurrent();
    return result.body;
  },
);

const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const owner = get(authenticatedSessionKey$);
  const promise = set(readTeamsStatus$, signal);
  set(request$, { owner, promise });
  const next = await promise;
  signal.throwIfAborted();
  if (
    !owner ||
    get(request$)?.promise !== promise ||
    get(authenticatedSessionKey$) !== owner
  ) {
    return false;
  }
  set(teamsSnapshot$, { owner, status: next });
  const previous = get(previous$);
  const current = {
    isInstalled: next.isInstalled,
    isConnected: next.isConnected,
  };
  set(previous$, current);
  if (hasTeamsStatusChanged(previous, current)) {
    toastTeamsStatusChange(previous, current);
  }
  return false;
});

export const teamsClient$ = computed(async (get) => {
  const identity = get(authenticatedSessionKey$);
  const createClient = get(apiClient$);
  const clerk = await get(clerk$);
  const assertCurrent = () => {
    if (
      !identity ||
      !clerk.user ||
      !clerk.organization ||
      !clerk.session ||
      JSON.stringify([
        clerk.organization.id,
        clerk.user.id,
        clerk.session.id,
      ]) !== identity
    ) {
      throw new DOMException("Teams owner changed", "AbortError");
    }
  };
  assertCurrent();
  return {
    assertCurrent,
    identity,
    client: createClient(teamsConnectContract, {
      getTokenGuard: () => {
        assertCurrent();
        return assertCurrent;
      },
    }),
  };
});

export const teamsOrgData$ = computed((get) => {
  const request = get(request$);
  return request?.owner === get(authenticatedSessionKey$)
    ? request.promise
    : NEVER_RESOLVED_PROMISE;
});

export const refreshTeamsOrg$ = command(
  async ({ set }, signal: AbortSignal) => {
    await set(refresh$, signal);
  },
);

function hasTeamsStatusChanged(
  previous: TeamsConnectionState | null,
  next: TeamsConnectionState,
): previous is TeamsConnectionState {
  return (
    previous !== null &&
    (previous.isInstalled !== next.isInstalled ||
      previous.isConnected !== next.isConnected)
  );
}

function toastTeamsStatusChange(
  previous: TeamsConnectionState,
  next: TeamsConnectionState,
): void {
  if (next.isConnected && !previous.isConnected) {
    toast.success(
      i18n.t(($) => {
        return $.connectors.providerSettings.toasts.teamsConnected;
      }),
    );
    return;
  }
  if (next.isInstalled && !previous.isInstalled) {
    toast.success(
      i18n.t(($) => {
        return $.connectors.providerSettings.toasts.teamsInstalled;
      }),
    );
    return;
  }
  if (!next.isInstalled && previous.isInstalled) {
    toast.success(
      i18n.t(($) => {
        return $.connectors.providerSettings.toasts.teamsUninstalled;
      }),
    );
    return;
  }
  if (!next.isConnected && previous.isConnected) {
    toast.success(
      i18n.t(($) => {
        return $.connectors.providerSettings.toasts.teamsDisconnected;
      }),
    );
    return;
  }
  toast.success(
    i18n.t(($) => {
      return $.connectors.providerSettings.toasts.teamsUpdated;
    }),
  );
}

const showTeamsUninstallDialogState$ = state(false);

export const showTeamsUninstallDialog$ = computed((get) => {
  return get(showTeamsUninstallDialogState$);
});

export const setShowTeamsUninstallDialog$ = command(
  ({ set }, show: boolean) => {
    set(showTeamsUninstallDialogState$, show);
  },
);

export const disconnectTeamsOrg$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { client, assertCurrent } = await get(teamsClient$);
    signal.throwIfAborted();
    assertCurrent();
    await accept(
      client.disconnect({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    await set(refreshTeamsOrg$, signal);
  },
);

export const uninstallTeamsOrg$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { client, assertCurrent } = await get(teamsClient$);
    signal.throwIfAborted();
    assertCurrent();
    await accept(
      client.disconnect({
        query: { action: "uninstall" },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    await set(refreshTeamsOrg$, signal);
    signal.throwIfAborted();
    set(showTeamsUninstallDialogState$, false);
  },
);

const restartTeamsWatch$ = resetSignal();

const watchCurrentTeamsConnection$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal = set(restartTeamsWatch$, signal);
    signal.addEventListener(
      "abort",
      () => {
        set(request$, null);
        set(previous$, null);
      },
      { once: true },
    );
    const refresh = onDomEventFn(async () => {
      if (document.visibilityState === "visible") {
        await set(refresh$, signal);
      }
    });
    window.addEventListener("focus", refresh, { signal });
    document.addEventListener("visibilitychange", refresh, { signal });
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "teams:changed",
        loopCommand$: refresh$,
      },
      signal,
    );
    await set(refresh$, signal);
    signal.throwIfAborted();
  },
);

// Auth changes can happen without navigation. Cancel the old owner's HTTP,
// DOM listeners and realtime subscription before starting a new status graph.
export const watchTeamsConnection$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    let owner = get(authenticatedSessionKey$);
    const unsubscribe = clerk.addListener(
      onDomEventFn(async () => {
        signal.throwIfAborted();
        const next = get(authenticatedSessionKey$);
        if (next !== owner) {
          owner = next;
          await set(watchCurrentTeamsConnection$, signal);
        }
      }),
    );
    signal.addEventListener("abort", unsubscribe, { once: true });
    await set(watchCurrentTeamsConnection$, signal);
  },
);
