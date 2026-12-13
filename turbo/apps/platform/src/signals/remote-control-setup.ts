import { openRemoteNetworkGuide$ } from "./remote-network-guide.ts";
import {
  openRemoteNetworkEditor$,
  closeRemoteNetworkEditor$,
} from "./remote-network-location.ts";
import { command } from "ccstate";
import { resetSignal, detach, Reason } from "./utils.ts";
import { pageSignal$ } from "./page-signal.ts";
import { startPrivateNetworkDialog$ } from "./private-network-dialog.ts";
import { openTailscaleDialog$, tailscaleDialog$ } from "./tailscale.ts";
import {
  openCloudflareAccessDialog$,
  cloudflareAccessDialog$,
} from "./cloudflare-access.ts";

const resetSetupOperation$ = resetSignal();
export function clearRemoteSetupParams(params: URLSearchParams) {
  for (const key of [
    "step",
    "setupNetwork",
    "fromComputer",
    "savedConnection",
    "vncProfile",
    "vncRoute",
    "vncNetwork",
    "vncSsh",
    "computerUseStep",
  ]) {
    params.delete(key);
  }
}

export const setRemoteNetworkPicker$ = command(
  ({ get, set }, open: boolean) => {
    if (open) {
      set(openRemoteNetworkEditor$, "add");
      detach(
        set(startPrivateNetworkDialog$, get(pageSignal$)),
        Reason.DomCallback,
      );
    } else {
      set(closeRemoteNetworkEditor$);
    }
  },
);
export const chooseRemoteNetworkProvider$ = command(
  async (
    { get, set },
    kind: "tailscale" | "cloudflare_access",
    tags: string,
    parentSignal: AbortSignal,
  ) => {
    const signal = set(resetSetupOperation$, parentSignal);
    if (kind === "tailscale") {
      const existing = await get(tailscaleDialog$);
      signal.throwIfAborted();
      if (existing?.kind !== "create") {
        await set(openTailscaleDialog$, "create", null, signal);
      }
    } else {
      const existing = await get(cloudflareAccessDialog$);
      signal.throwIfAborted();
      if (existing?.kind !== "create") {
        await set(openCloudflareAccessDialog$, "create", null, signal);
      }
    }
    signal.throwIfAborted();
    set(
      openRemoteNetworkGuide$,
      kind === "tailscale" ? "tailscale" : "cloudflare",
      kind === "tailscale" ? tags : "",
      true,
    );
  },
);
