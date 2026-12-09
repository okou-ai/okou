import { command, computed, state } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  ScopedCloudflareAccessConfig,
  CloudflareAccessImpactPreview,
} from "@okouai/api-contracts/contracts/cloudflare-access";
import type { TailscaleConfig } from "@okouai/api-contracts/contracts/tailscale";
import { featureSwitches$ } from "./external/feature-switch.ts";
import {
  closeCloudflareAccessDialog$,
  cloudflareAccessConfigs$,
  cloudflareAccessDialog$,
  cloudflareAccessDeletionDialog$,
  confirmCloudflareAccessDeletion$,
  replaceCloudflareAccessToken$,
  cloudflareAccessReplaceToken$,
  mountCloudflareAccessForm$,
  openCloudflareAccessDialog$,
  openCloudflareAccessDeletion$,
  saveCloudflareAccess$,
} from "./cloudflare-access.ts";
import {
  closeTailscaleDialog$,
  tailscaleConfigs$,
  tailscaleDialog$,
  tailscaleReplaceCredentials$,
  replaceTailscaleCredentials$,
  mountTailscaleForm$,
  openTailscaleDialog$,
  saveTailscale$,
} from "./tailscale.ts";
import {
  remoteNetworkScopeDraft$,
  resetRemoteNetworkScope$,
} from "./remote-network-scope.ts";
import {
  closeRemoteResource$,
  closeRemoteNetworkPage$,
  remoteResource$,
} from "./remote-resource-detail.ts";
import { remoteNetworkLocation$ } from "./remote-network-location.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

export const privateNetworkSettingsEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.PrivateNetworkSettings];
});

// Route setup and explicit Back actions share the provider's permission checks
// and editor initialization. Rendering the loading state never starts navigation.
export const setupPrivateNetworkSettings$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (get(remoteNetworkLocation$)) {
      return;
    }
    const resource = get(remoteResource$);
    if (resource?.kind !== "cloudflare" && resource?.kind !== "tailscale") {
      return;
    }
    const enabled = await get(privateNetworkSettingsEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      return;
    }
    if (resource?.kind === "cloudflare") {
      const configs = await get(cloudflareAccessConfigs$);
      signal.throwIfAborted();
      const config = configs?.find((item) => {
        return item.id === resource.id;
      });
      if (config && get(remoteResource$) === resource) {
        await set(openCloudflareAccessDialog$, "edit", config, signal);
      }
    } else if (resource?.kind === "tailscale") {
      const configs = await get(tailscaleConfigs$);
      signal.throwIfAborted();
      const config = configs?.find((item) => {
        return item.id === resource.id;
      });
      if (config && get(remoteResource$) === resource) {
        await set(openTailscaleDialog$, "edit", config, signal);
      }
    }
  },
);

export const backPrivateNetworkConnection$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(closeRemoteResource$);
    await set(setupPrivateNetworkSettings$, signal);
  },
);

export const cancelPrivateNetworkDeletion$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(closeRemoteNetworkPage$);
    await set(setupPrivateNetworkSettings$, signal);
  },
);

type SettingsExit =
  | { readonly type: "close" }
  | { readonly type: "connection"; readonly params: URLSearchParams }
  | {
      readonly type: "delete";
      readonly provider: "cloudflare";
      readonly config: ScopedCloudflareAccessConfig;
    }
  | {
      readonly type: "delete";
      readonly provider: "tailscale";
      readonly config: TailscaleConfig;
    };

const form$ = state<HTMLFormElement | null>(null);
const inputStatus$ = state({
  dirty: false,
  valid: true,
  credentialsValid: false,
});
const pendingExit$ = state<SettingsExit | null>(null);
export const privateNetworkSettingsExit$ = computed((get) => {
  return get(pendingExit$);
});

export const privateNetworkSettingsStatus$ = computed((get) => {
  const form = get(form$);
  const inputs = get(inputStatus$);
  if (!form) {
    return { dirty: false, valid: true, credentialsValid: false };
  }
  const provider = form?.dataset.networkProvider;
  const replacement =
    provider === "tailscale"
      ? get(tailscaleReplaceCredentials$)
      : get(cloudflareAccessReplaceToken$);
  const draft = get(remoteNetworkScopeDraft$);
  const scopeChanged =
    !!draft &&
    draft.provider === provider &&
    draft.configId === form?.dataset.networkId &&
    draft.scope !== form.dataset.networkScope;
  return {
    dirty: inputs.dirty || replacement || scopeChanged,
    valid: inputs.valid && (!replacement || inputs.credentialsValid),
  };
});

const refreshSettingsStatus$ = command(({ get, set }) => {
  const form = get(form$);
  if (!form) {
    return;
  }
  const inputs = [
    ...form.querySelectorAll<HTMLInputElement>("input[name]"),
  ].filter((input) => {
    return (
      input.type !== "hidden" &&
      input.type !== "radio" &&
      input.type !== "checkbox"
    );
  });
  const metadata = inputs.filter((input) => {
    return ["accessName", "tailscaleName", "tailscaleTags"].includes(
      input.name,
    );
  });
  const credentials = inputs.filter((input) => {
    return !metadata.includes(input);
  });
  set(inputStatus$, {
    dirty: metadata.some((input) => {
      return input.value !== input.defaultValue;
    }),
    valid: metadata.every((input) => {
      return input.validity.valid;
    }),
    credentialsValid:
      credentials.length === 2 &&
      credentials.every((input) => {
        return input.validity.valid;
      }),
  });
});

export const mountPrivateNetworkSettingsForm$ = onRef(
  command(({ set }, form: HTMLFormElement, signal: AbortSignal) => {
    const cleanup =
      form.dataset.networkProvider === "tailscale"
        ? set(mountTailscaleForm$, form)
        : set(mountCloudflareAccessForm$, form);
    set(form$, form);
    set(pendingExit$, null);
    const refresh = () => {
      return set(refreshSettingsStatus$);
    };
    form.addEventListener("input", refresh, { signal });
    form.addEventListener("change", refresh, { signal });
    refresh();
    signal.addEventListener(
      "abort",
      () => {
        cleanup?.();
        set(form$, null);
        set(inputStatus$, {
          dirty: false,
          valid: true,
          credentialsValid: false,
        });
        set(pendingExit$, null);
      },
      { once: true },
    );
  }),
);

const performSettingsExit$ = command(
  async ({ set }, action: SettingsExit, signal: AbortSignal) => {
    if (action.type === "close") {
      set(closeRemoteResource$);
    } else if (action.type === "connection") {
      set(closeCloudflareAccessDialog$);
      set(closeTailscaleDialog$);
      set(updateSearchParams$, action.params);
    } else if (action.provider === "tailscale") {
      await set(openTailscaleDialog$, "delete", action.config, signal);
    } else if (action.config.scope === "organization") {
      await set(openCloudflareAccessDeletion$, action.config, signal);
    } else {
      await set(openCloudflareAccessDialog$, "delete", action.config, signal);
    }
  },
);

export const requestPrivateNetworkSettingsExit$ = command(
  async ({ get, set }, action: SettingsExit, signal: AbortSignal) => {
    if (get(form$)?.getAttribute("aria-busy") === "true") {
      return;
    }
    if (get(privateNetworkSettingsStatus$).dirty) {
      set(pendingExit$, action);
      return;
    }
    await set(performSettingsExit$, action, signal);
  },
);

export const cancelPrivateNetworkSettingsExit$ = command(({ set }) => {
  set(pendingExit$, null);
});

export const discardPrivateNetworkSettings$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const pending = get(pendingExit$);
    set(pendingExit$, null);
    if (pending) {
      get(form$)?.reset();
      set(replaceCloudflareAccessToken$, false);
      set(replaceTailscaleCredentials$, false);
      set(resetRemoteNetworkScope$);
      set(refreshSettingsStatus$);
      await set(performSettingsExit$, pending, signal);
    }
  },
);

export const savePrivateNetworkCloudflare$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const id = await set(saveCloudflareAccess$, form, signal);
    const remaining = await get(cloudflareAccessDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteResource$);
    }
    return id;
  },
);

export const savePrivateNetworkTailscale$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const id = await set(saveTailscale$, form, signal);
    const remaining = await get(tailscaleDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteResource$);
    }
    return id;
  },
);

export const mountPrivateNetworkSettingsCredentials$ = onRef(
  command(({ set }, _element: HTMLElement, _signal: AbortSignal) => {
    set(refreshSettingsStatus$);
  }),
);

// Back follows returnNetwork; dismissal leaves the whole settings flow.
export const closePrivateNetworkConnection$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.delete("returnNetwork");
  params.set("scope", "private-network");
  set(updateSearchParams$, params);
  set(closeRemoteResource$);
});

export const deletePrivateNetworkCloudflare$ = command(
  async (
    { get, set },
    preview: CloudflareAccessImpactPreview,
    signal: AbortSignal,
  ) => {
    await set(confirmCloudflareAccessDeletion$, preview, signal);
    const remaining = await get(cloudflareAccessDeletionDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteResource$);
    }
  },
);
