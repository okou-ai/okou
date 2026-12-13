import type { RemoteDeviceConnectionKind } from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed } from "ccstate";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import {
  setRemoteNetworkPicker$,
  clearRemoteSetupParams,
} from "./remote-control-setup.ts";
import {
  remoteNetworkLocation$,
  clearRemoteNetworkParams,
} from "./remote-network-location.ts";
import {
  closeTailscaleDialog$,
  saveTailscale$,
  tailscaleDialog$,
  tailscaleConfigs$,
} from "./tailscale.ts";
import {
  closeCloudflareAccessDialog$,
  saveCloudflareAccess$,
  cloudflareAccessDialog$,
  cloudflareAccessConfigs$,
} from "./cloudflare-access.ts";

export const privateNetworkDirectorySummary$ = computed(async (get) => {
  const [tailscale, cloudflare] = await Promise.all([
    get(tailscaleConfigs$),
    get(cloudflareAccessConfigs$),
  ]);
  return {
    configuredCount: (tailscale?.length ?? 0) + (cloudflare?.length ?? 0),
  };
});

export type RemoteResourceKind =
  RemoteDeviceConnectionKind | "tailscale" | "cloudflare";
export function remoteResourceSearchParams(
  params: URLSearchParams,
  kind: RemoteResourceKind,
  id: string,
) {
  const next = new URLSearchParams(params);
  const network = kind === "tailscale" || kind === "cloudflare";
  if (!network && params.get("scope") === "private-network") {
    const detail = params.get("remoteResource");
    const usage = params.get("networkConnections");
    if (detail || usage) {
      next.set(
        "returnNetwork",
        `${detail ? "settings" : "connections"}:${detail ?? usage}`,
      );
    }
    next.delete("remoteDevice");
    next.delete("connectionSearch");
  } else {
    next.delete("returnNetwork");
  }
  next.delete("setup");
  clearRemoteSetupParams(next);
  clearRemoteNetworkParams(next);
  next.delete("networkConnections");
  next.set("scope", network ? "private-network" : "remote-control");
  next.set("remoteResource", `${kind}:${id}`);
  return next;
}
export const remoteNetworkConnections$ = computed((get) => {
  const params = get(searchParams$);
  if (params.get("scope") !== "private-network") {
    return null;
  }
  const [kind, id] = (params.get("networkConnections") ?? "").split(":");
  return id && (kind === "cloudflare" || kind === "tailscale")
    ? { kind, id }
    : null;
});
export const closeRemoteNetworkConnections$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.delete("networkConnections");
  set(updateSearchParams$, params);
});
export const remoteResource$ = computed((get) => {
  const params = get(searchParams$);
  const [kind, id] = (params.get("remoteResource") ?? "").split(":");
  const paired = kind === "desktop" || kind === "ios";
  if (
    !id ||
    (paired && !params.has("remoteDevice")) ||
    (!paired && kind !== "tailscale" && kind !== "cloudflare")
  ) {
    return null;
  }
  const network = kind === "tailscale" || kind === "cloudflare";
  if (
    params.get("scope") !== (network ? "private-network" : "remote-control")
  ) {
    return null;
  }
  return { kind, id };
});
export const closeRemoteResource$ = command(({ get, set }) => {
  set(closeTailscaleDialog$);
  set(closeCloudflareAccessDialog$);
  const params = new URLSearchParams(get(searchParams$));
  params.delete("remoteResource");
  const [view, kind, id] = (params.get("returnNetwork") ?? "").split(":");
  params.delete("returnNetwork");
  if (
    (view === "settings" || view === "connections") &&
    (kind === "tailscale" || kind === "cloudflare") &&
    id
  ) {
    params.set("scope", "private-network");
    params.set(
      view === "settings" ? "remoteResource" : "networkConnections",
      `${kind}:${id}`,
    );
  }
  set(updateSearchParams$, params);
});
export const remoteNetworkPage$ = computed((get) => {
  const location = get(remoteNetworkLocation$);
  return location?.provider === "add"
    ? "provider"
    : (location?.provider ?? null);
});
export const closeRemoteNetworkPage$ = command(({ set }) => {
  set(setRemoteNetworkPicker$, false);
  set(closeTailscaleDialog$);
  set(closeCloudflareAccessDialog$);
});

export const backRemoteNetworkPage$ = command(({ get, set }) => {
  const location = get(remoteNetworkLocation$);
  if (
    location &&
    location.provider !== "add" &&
    !location.id &&
    get(searchParams$).get("setup") !== "computer"
  ) {
    set(setRemoteNetworkPicker$, true);
    return;
  }
  set(closeRemoteNetworkPage$);
});

export const saveRemoteTailscale$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const savedId = await set(saveTailscale$, form, signal);
    signal.throwIfAborted();
    const remaining = await get(tailscaleDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteNetworkPage$);
    }
    return savedId;
  },
);
export const saveRemoteCloudflare$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const savedId = await set(saveCloudflareAccess$, form, signal);
    signal.throwIfAborted();
    const remaining = await get(cloudflareAccessDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteNetworkPage$);
    }
    return savedId;
  },
);
