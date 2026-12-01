import type { SshCredentialResponse } from "@okouai/api-contracts/contracts/ssh-credentials";
import type { VncCredentialResponse } from "@okouai/api-contracts/contracts/vnc-credentials";
import {
  closeSshCredentialDialog$,
  openSshCredentialDialog$,
  saveSsh$,
  sshDialog$,
} from "../../ssh.ts";
import {
  closeVncCredentialDialog$,
  openVncDialog$,
  saveVnc$,
  vncDialog$,
} from "../../vnc.ts";
import { onRef, resetSignal } from "../../utils.ts";
import { mountRemoteControlPanel$ } from "../../remote-management-realtime.ts";
import { connectorsScope$ } from "./connector-directory-route.ts";
import { command, computed, state } from "ccstate";

export type DirectoryCredential =
  | { readonly protocol: "ssh"; readonly credential: SshCredentialResponse }
  | { readonly protocol: "vnc"; readonly credential: VncCredentialResponse };

type CredentialAction =
  | { readonly kind: "create-credential"; readonly protocol: "ssh" | "vnc" }
  | ({
      readonly kind: "edit-credential" | "delete-credential";
    } & DirectoryCredential);

const resetOpen$ = resetSignal();

const creating$ = state<DirectoryCredential["protocol"] | null>(null);
export const directoryCredentialCreation$ = computed((get) => {
  return get(creating$);
});

export const closeDirectoryCredential$ = command(({ set }) => {
  set(resetOpen$);
  set(creating$, null);
  set(closeSshCredentialDialog$);
  set(closeVncCredentialDialog$);
});

export const mountRemoteCredentialDirectory$ = onRef(
  command(({ set }, element: HTMLDivElement, signal: AbortSignal) => {
    const unsubscribe = set(mountRemoteControlPanel$, element);
    signal.addEventListener("abort", () => {
      unsubscribe?.();
      set(closeDirectoryCredential$);
    });
  }),
);

export const openDirectoryCredential$ = command(
  async ({ get, set }, action: CredentialAction, lifetime: AbortSignal) => {
    if (get(connectorsScope$) !== "credentials") {
      return;
    }
    const creating = action.kind === "create-credential";
    if (!creating) {
      set(closeDirectoryCredential$);
    }
    const signal = set(resetOpen$, lifetime);
    const readEditor = () => {
      return action.protocol === "ssh" ? get(sshDialog$) : get(vncDialog$);
    };
    const current = await readEditor();
    signal.throwIfAborted();
    if (!creating || current?.kind !== "create-credential") {
      if (action.protocol === "ssh") {
        await set(
          openSshCredentialDialog$,
          action.kind,
          creating ? null : action.credential,
          signal,
        );
      } else {
        await set(
          openVncDialog$,
          action.kind,
          creating ? null : action.credential,
          signal,
        );
      }
      signal.throwIfAborted();
    }
    if (creating && (await readEditor())?.kind === "create-credential") {
      signal.throwIfAborted();
      set(creating$, action.protocol);
    }
  },
);

export const saveDirectoryCredential$ = command(
  async ({ get, set }, form: HTMLFormElement, signal: AbortSignal) => {
    const protocol = get(creating$);
    if (!protocol) {
      return;
    }
    set(resetOpen$);
    const save = protocol === "ssh" ? saveSsh$ : saveVnc$;
    await set(save, form, signal);
    signal.throwIfAborted();
    const remaining = await (protocol === "ssh"
      ? get(sshDialog$)
      : get(vncDialog$));
    signal.throwIfAborted();
    if (!remaining && get(creating$) === protocol) {
      set(closeDirectoryCredential$);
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
