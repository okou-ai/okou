import { command, computed, state } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { closeRemoteNetworkEditor$ } from "./remote-network-location.ts";
import { onRef, resetSignal } from "./utils.ts";
import {
  startTailscaleCreation$,
  tailscaleDialog$,
  chooseTailscaleScope$,
  closeTailscaleDialog$,
  saveTailscale$,
  tailscaleScope$,
} from "./tailscale.ts";
import {
  startCloudflareAccessCreation$,
  cloudflareAccessDialog$,
  chooseCloudflareAccessScope$,
  closeCloudflareAccessDialog$,
  saveCloudflareAccess$,
  cloudflareAccessCreateScope$,
} from "./cloudflare-access.ts";
import type { NetworkGuideProvider } from "./remote-network-guide.ts";

export const privateNetworkDialogEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.PrivateNetworkDialog];
});
const provider$ = state<NetworkGuideProvider>("tailscale");
const help$ = state(false);
const tags$ = state("tag:okou");
const dirty$ = state(false);
const discard$ = state(false);
const saved$ = state<{
  readonly sessionKey: string;
  readonly id: string;
  readonly name: string;
  readonly provider: NetworkGuideProvider;
  readonly scope: "personal" | "organization";
} | null>(null);

export const privateNetworkProvider$ = computed((get) => {
  return get(provider$);
});
export const privateNetworkHelp$ = computed((get) => {
  return {
    open: get(help$),
    tags: get(tags$),
  };
});
export const privateNetworkDiscard$ = computed((get) => {
  return get(discard$);
});
export const privateNetworkSaved$ = computed((get) => {
  const saved = get(saved$);
  return saved?.sessionKey === get(authenticatedSessionKey$) ? saved : null;
});
const resetPrivateNetworkDialog$ = command(({ set }) => {
  set(provider$, "tailscale");
  set(help$, false);
  set(tags$, "tag:okou");
  set(dirty$, false);
  set(discard$, false);
  set(saved$, null);
});
const initialization$ = state<Promise<void> | null>(null);
const resetInitialization$ = resetSignal();
export const privateNetworkInitialization$ = computed((get) => {
  return get(initialization$);
});
const initializePrivateNetworkDialog$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!(await get(privateNetworkDialogEnabled$))) {
      return;
    }
    signal.throwIfAborted();
    await set(startTailscaleCreation$, signal);
    await set(startCloudflareAccessCreation$, signal);
    signal.throwIfAborted();
    if (
      !(await get(tailscaleDialog$)) ||
      !(await get(cloudflareAccessDialog$))
    ) {
      throw new Error("Private network editor is unavailable");
    }
  },
);
export const startPrivateNetworkDialog$ = command(
  ({ set }, signal: AbortSignal) => {
    set(resetPrivateNetworkDialog$);
    const result = set(
      initializePrivateNetworkDialog$,
      set(resetInitialization$, signal),
    );
    set(initialization$, result);
    return Promise.allSettled([result]);
  },
);
export const closePrivateNetworkDialog$ = command(({ set }) => {
  set(resetInitialization$);
  set(closeTailscaleDialog$, true);
  set(closeCloudflareAccessDialog$, true);
  set(closeRemoteNetworkEditor$);
});
export const choosePrivateNetworkProvider$ = command(
  async ({ get, set }, provider: NetworkGuideProvider, signal: AbortSignal) => {
    const scope =
      get(provider$) === "tailscale"
        ? get(tailscaleScope$)
        : get(cloudflareAccessCreateScope$);
    await set(
      provider === "tailscale"
        ? chooseTailscaleScope$
        : chooseCloudflareAccessScope$,
      scope,
      signal,
    );
    signal.throwIfAborted();
    set(provider$, provider);
  },
);
export const togglePrivateNetworkHelp$ = command(({ get, set }) => {
  set(help$, !get(help$));
});
export const updatePrivateNetworkTags$ = command(({ set }, tags: string) => {
  set(tags$, tags);
});
export const markPrivateNetworkDirty$ = command(({ set }) => {
  return set(dirty$, true);
});
export const requestPrivateNetworkClose$ = command(({ get, set }) => {
  if (get(dirty$) && !get(privateNetworkSaved$)) {
    set(discard$, true);
  } else {
    set(closePrivateNetworkDialog$);
  }
});
export const keepPrivateNetworkEditing$ = command(({ set }) => {
  return set(discard$, false);
});
export const discardPrivateNetwork$ = command(({ set }) => {
  set(discard$, false);
  set(closePrivateNetworkDialog$);
});

// Credentials stay in the mounted form, never in signal state or the URL.
export const mountPrivateNetworkForm$ = onRef(
  command((_context, form: HTMLFormElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        form.reset();
      },
      { once: true },
    );
  }),
);
export const savePrivateNetwork$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    const provider = get(provider$);
    const input = form.elements.namedItem(
      provider === "tailscale" ? "tailscaleName" : "accessName",
    );
    if (!(input instanceof HTMLInputElement)) {
      throw new Error("Missing network name");
    }
    const name = input.value.trim();
    const scope =
      provider === "tailscale"
        ? get(tailscaleScope$)
        : get(cloudflareAccessCreateScope$);
    const id = await set(
      provider === "tailscale" ? saveTailscale$ : saveCloudflareAccess$,
      form,
      signal,
    );
    signal.throwIfAborted();
    if (id && sessionKey === get(authenticatedSessionKey$)) {
      set(saved$, { sessionKey, id, name, provider, scope });
      set(dirty$, false);
      set(help$, false);
    }
  },
);
