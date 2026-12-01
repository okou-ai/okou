import type { SshCredentialResponse } from "@okouai/api-contracts/contracts/ssh-credentials";
import type { VncCredentialResponse } from "@okouai/api-contracts/contracts/vnc-credentials";
import {
  closeSshCredentialDialog$,
  openSshCredentialDialog$,
} from "../../ssh.ts";
import { closeVncCredentialDialog$, openVncDialog$ } from "../../vnc.ts";
import { onRef, resetSignal } from "../../utils.ts";
import { mountRemoteControlPanel$ } from "../../remote-management-realtime.ts";
import { connectorsScope$ } from "./connector-directory-route.ts";
import { command, computed } from "ccstate";
import { searchParams$, updateSearchParams$ } from "../../route.ts";

export type RemoteDirectoryType =
  "all" | "ssh" | "vnc" | "cloudflare" | "tailscale";

export const remoteDirectoryType$ = computed((get) => {
  const type = get(searchParams$).get("type");
  return type === "ssh" ||
    type === "vnc" ||
    type === "tailscale" ||
    type === "cloudflare"
    ? type
    : "all";
});

export const setRemoteDirectoryType$ = command(
  ({ get, set }, value: RemoteDirectoryType) => {
    const params = new URLSearchParams(get(searchParams$));
    if (value === "all") {
      params.delete("type");
    } else {
      params.set("type", value);
    }
    params.delete("remoteCredential");
    set(updateSearchParams$, params);
  },
);

export type DirectoryCredential =
  | { readonly protocol: "ssh"; readonly credential: SshCredentialResponse }
  | { readonly protocol: "vnc"; readonly credential: VncCredentialResponse };

type CredentialAction =
  | { readonly kind: "create-credential"; readonly protocol: "ssh" | "vnc" }
  | ({
      readonly kind: "edit-credential" | "delete-credential";
    } & DirectoryCredential);

const resetOpen$ = resetSignal();

export const mountRemoteCredentialDirectory$ = onRef(
  command(({ set }, element: HTMLDivElement, signal: AbortSignal) => {
    const unsubscribe = set(mountRemoteControlPanel$, element);
    signal.addEventListener("abort", () => {
      unsubscribe?.();
      set(resetOpen$);
      set(closeSshCredentialDialog$);
      set(closeVncCredentialDialog$);
    });
  }),
);

export const openDirectoryCredential$ = command(
  async ({ get, set }, action: CredentialAction, lifetime: AbortSignal) => {
    if (get(connectorsScope$) !== "credentials") {
      return;
    }
    const signal = set(resetOpen$, lifetime);
    if (action.protocol === "ssh") {
      set(closeVncCredentialDialog$);
      await set(
        openSshCredentialDialog$,
        action.kind,
        action.kind === "create-credential" ? null : action.credential,
        signal,
      );
    } else {
      set(closeSshCredentialDialog$);
      await set(
        openVncDialog$,
        action.kind,
        action.kind === "create-credential" ? null : action.credential,
        signal,
      );
    }
  },
);

export function credentialDetailsParams(
  current: URLSearchParams,
  record?: DirectoryCredential,
) {
  const params = new URLSearchParams(current);
  if (record) {
    params.set(
      "remoteCredential",
      record.protocol + ":" + record.credential.id,
    );
  } else {
    params.delete("remoteCredential");
  }
  return params;
}
