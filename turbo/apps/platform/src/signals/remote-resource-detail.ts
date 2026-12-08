import type {
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
} from "@okouai/api-contracts/contracts/remote-devices";
import { authenticatedSessionKey$ } from "./auth.ts";
import { moveRemoteDeviceConnection$ } from "./remote-devices.ts";
import { onRef, resetSignal } from "./utils.ts";
import {
  closeSshDialog$,
  openSshDialog$,
  saveSsh$,
  sshConnections$,
  sshDialog$,
} from "./ssh.ts";
import {
  closeVncDialog$,
  openVncDialog$,
  saveVnc$,
  vncConnections$,
  vncDialog$,
} from "./vnc.ts";
import type { SshConnectionResponse } from "@okouai/api-contracts/contracts/ssh-connections";
import type { VncConnectionResponse } from "@okouai/api-contracts/contracts/vnc-connections";
import { command, computed, state } from "ccstate";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import {
  setRemoteNetworkPicker$,
  startComputerSetup$,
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
export type RemoteConnectionEditor =
  | { readonly kind: "ssh"; readonly connection: SshConnectionResponse }
  | { readonly kind: "vnc"; readonly connection: VncConnectionResponse };

const resetRemoteEditorOpen$ = resetSignal();
export const openRemoteConnectionEditor$ = command(
  async ({ set }, resource: RemoteConnectionEditor, lifetime: AbortSignal) => {
    const signal = set(resetRemoteEditorOpen$, lifetime);
    if (resource.kind === "ssh") {
      await set(openSshDialog$, "edit", resource.connection, signal);
    } else {
      await set(openVncDialog$, "edit", resource.connection, signal);
    }
    signal.throwIfAborted();
  },
);
const pendingDeviceConnectionAction$ = state<{
  readonly resource: RemoteConnectionEditor;
  readonly action: "edit" | "delete";
  readonly location: URLSearchParams;
  readonly sessionKey: string;
} | null>(null);

export const openDeviceConnectionAction$ = command(
  (
    { get, set },
    resource: RemoteConnectionEditor,
    action: "edit" | "delete",
  ) => {
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    set(
      updateSearchParams$,
      remoteResourceSearchParams(
        get(searchParams$),
        resource.kind,
        resource.connection.id,
      ),
    );
    set(pendingDeviceConnectionAction$, {
      resource,
      action,
      location: get(searchParams$),
      sessionKey,
    });
  },
);

// The destination dialog owns credential loading. Closing it cancels the
// request even when the user stays on the same /connectors page.
export const mountDeviceConnectionAction$ = onRef(
  command(async ({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(resetRemoteEditorOpen$);
      },
      { once: true },
    );
    const pending = get(pendingDeviceConnectionAction$);
    if (!pending) {
      return;
    }
    if (
      pending.location !== get(searchParams$) ||
      pending.sessionKey !== get(authenticatedSessionKey$)
    ) {
      set(pendingDeviceConnectionAction$, null);
      return;
    }
    const { resource, action } = pending;
    if (resource.kind === "ssh") {
      await set(openSshDialog$, action, resource.connection, signal);
    } else {
      await set(openVncDialog$, action, resource.connection, signal);
    }
    signal.throwIfAborted();
    if (get(pendingDeviceConnectionAction$) === pending) {
      set(pendingDeviceConnectionAction$, null);
    }
  }),
);

export function sshCloudflareConfigId(
  connection: SshConnectionResponse,
): string | null {
  return "transport" in connection &&
    connection.transport.type === "cloudflare_access" &&
    "configId" in connection.transport
    ? connection.transport.configId
    : null;
}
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
    (!paired &&
      kind !== "ssh" &&
      kind !== "vnc" &&
      kind !== "tailscale" &&
      kind !== "cloudflare")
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
  set(pendingDeviceConnectionAction$, null);
  set(directConnectionEditorRequest$, null);
  set(closeSshDialog$);
  set(closeVncDialog$);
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
export const moveRemoteResourceConnection$ = command(
  async (
    { get, set },
    connection: Pick<RemoteDeviceConnection, "id" | "kind">,
    sourceId: string,
    deviceId: string,
    signal: AbortSignal,
  ) => {
    const before = get(searchParams$);
    await set(
      moveRemoteDeviceConnection$,
      connection,
      sourceId,
      deviceId,
      signal,
    );
    signal.throwIfAborted();
    if (get(searchParams$) !== before && !get(remoteResource$)) {
      set(pendingDeviceConnectionAction$, null);
      set(directConnectionEditorRequest$, null);
      set(closeSshDialog$);
      set(closeVncDialog$);
    }
  },
);
export const remoteNetworkPage$ = computed((get) => {
  const location = get(remoteNetworkLocation$);
  return location?.provider === "add"
    ? "provider"
    : (location?.provider ?? null);
});
export const closeRemoteNetworkPage$ = command(({ get, set }) => {
  set(setRemoteNetworkPicker$, false);
  set(closeTailscaleDialog$);
  set(closeCloudflareAccessDialog$);
  if (get(searchParams$).get("setup") === "computer") {
    set(startComputerSetup$);
  }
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

const openDirectSshEditor$ = command(
  async ({ get, set }, id: string, sessionKey: string, signal: AbortSignal) => {
    const current = await get(sshDialog$);
    signal.throwIfAborted();
    if (current?.sessionKey === sessionKey && current.connection?.id === id) {
      return;
    }
    const hosts = await get(sshConnections$);
    signal.throwIfAborted();
    const host = hosts?.find((item) => {
      return item.id === id;
    });
    if (host) {
      await set(openSshDialog$, "edit", host, signal);
    }
  },
);

const openDirectVncEditor$ = command(
  async ({ get, set }, id: string, sessionKey: string, signal: AbortSignal) => {
    const current = await get(vncDialog$);
    signal.throwIfAborted();
    if (current?.sessionKey === sessionKey && current.connection?.id === id) {
      return;
    }
    const hosts = await get(vncConnections$);
    signal.throwIfAborted();
    const host = hosts?.find((item) => {
      return item.id === id;
    });
    if (host) {
      await set(openVncDialog$, "edit", host, signal);
    }
  },
);

const directConnectionEditorRequest$ = state<Promise<void> | null>(null);
export const directConnectionEditorStatus$ = computed((get) => {
  return get(directConnectionEditorRequest$);
});

export const mountDirectConnectionEditor$ = onRef(
  command(async ({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(resetRemoteEditorOpen$);
      },
      { once: true },
    );
    const resource = get(remoteResource$);
    if (!resource || (resource.kind !== "ssh" && resource.kind !== "vnc")) {
      return;
    }
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    const pending = get(pendingDeviceConnectionAction$);
    if (
      pending &&
      pending.location === get(searchParams$) &&
      pending.sessionKey === sessionKey
    ) {
      return;
    }
    const task =
      resource.kind === "ssh"
        ? set(openDirectSshEditor$, resource.id, sessionKey, signal)
        : set(openDirectVncEditor$, resource.id, sessionKey, signal);
    set(directConnectionEditorRequest$, task);
    signal.addEventListener(
      "abort",
      () => {
        if (get(directConnectionEditorRequest$) === task) {
          set(directConnectionEditorRequest$, null);
        }
      },
      { once: true },
    );
    await task;
    signal.throwIfAborted();
  }),
);

export const saveRemoteSshConnection$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const before = await get(sshDialog$);
    signal.throwIfAborted();
    const kind = before?.kind;
    const savedId = await set(saveSsh$, form, signal);
    signal.throwIfAborted();
    const remaining = await get(sshDialog$);
    signal.throwIfAborted();
    if (!remaining && kind !== "reset") {
      set(closeRemoteResource$);
    }
    return savedId;
  },
);

export const saveRemoteVncConnection$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const savedId = await set(saveVnc$, form, signal);
    signal.throwIfAborted();
    const remaining = await get(vncDialog$);
    signal.throwIfAborted();
    if (!remaining) {
      set(closeRemoteResource$);
    }
    return savedId;
  },
);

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
