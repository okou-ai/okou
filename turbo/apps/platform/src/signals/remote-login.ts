import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "./auth.ts";
export type RemoteLoginProtocol = "ssh" | "vnc";
export interface SavedLoginRecord {
  readonly id: string;
  readonly name: string;
  readonly revision: number;
  readonly hosts: readonly {
    readonly id: string;
    readonly displayName: string;
  }[];
}

export type SavedLoginAction =
  | { readonly kind: "create" }
  | {
      readonly kind: "rename" | "delete";
      readonly credential: SavedLoginRecord;
    };

export type SavedLoginDraft = SavedLoginAction & {
  readonly instanceId: string;
  readonly sshMethod: "password" | "private_key";
};

interface LoginImpact {
  readonly sessionKey: string | null;
  readonly protocol: RemoteLoginProtocol;
  readonly hosts: readonly {
    readonly id: string;
    readonly displayName: string;
  }[];
}
const picker$ = state<{
  readonly action: SavedLoginDraft | null;
  readonly sessionKey: string | null;
  readonly protocol: RemoteLoginProtocol;
} | null>(null);
const impact$ = state<LoginImpact | null>(null);
const confirmed$ = state<RemoteLoginProtocol | null>(null);
export const remoteLoginPicker$ = computed((get) => {
  const current = get(picker$);
  const sessionKey = get(authenticatedSessionKey$);
  return sessionKey && current?.sessionKey === sessionKey
    ? current.protocol
    : null;
});
export const setRemoteLoginPicker$ = command(
  ({ get, set }, protocol: RemoteLoginProtocol | null) => {
    set(
      picker$,
      protocol
        ? { sessionKey: get(authenticatedSessionKey$), protocol, action: null }
        : null,
    );
  },
);
export const savedLoginAction$ = computed((get) => {
  return get(remoteLoginPicker$) ? (get(picker$)?.action ?? null) : null;
});
export const setSavedLoginAction$ = command(
  ({ get, set }, action: SavedLoginAction | null) => {
    const picker = get(picker$);
    if (
      !picker ||
      !get(remoteLoginPicker$) ||
      (action?.kind === "delete" && action.credential.hosts.length)
    ) {
      return;
    }
    set(picker$, {
      ...picker,
      action: action && {
        ...action,
        instanceId: crypto.randomUUID(),
        sshMethod: "password",
      },
    });
  },
);

export const savedSshLoginEditor$ = computed((get) => {
  return { method: get(savedLoginAction$)?.sshMethod ?? "password" };
});
export const chooseSavedSshMethod$ = command(({ get, set }, method: string) => {
  const picker = get(picker$);
  if (
    picker?.action?.kind === "create" &&
    (method === "password" || method === "private_key")
  ) {
    set(picker$, {
      ...picker,
      action: { ...picker.action, sshMethod: method },
    });
  }
});
export const remoteLoginImpact$ = computed((get) => {
  const current = get(impact$);
  const sessionKey = get(authenticatedSessionKey$);
  return sessionKey && current?.sessionKey === sessionKey ? current : null;
});
export const requestRemoteLoginSave$ = command(
  (
    { get, set },
    protocol: RemoteLoginProtocol,
    hosts: LoginImpact["hosts"],
    changed: boolean,
  ) => {
    if (get(confirmed$) === protocol) {
      set(confirmed$, null);
      return true;
    }
    if (changed && hosts.length > 1) {
      set(impact$, {
        sessionKey: get(authenticatedSessionKey$),
        protocol,
        hosts,
      });
      return false;
    }
    return true;
  },
);
export const confirmRemoteLoginSave$ = command(
  ({ get, set }, protocol: RemoteLoginProtocol) => {
    if (get(remoteLoginImpact$)?.protocol === protocol) {
      set(confirmed$, protocol);
      set(impact$, null);
    }
  },
);
export const cancelRemoteLoginSave$ = command(({ set }) => {
  set(impact$, null);
  set(confirmed$, null);
});
export const resetRemoteLogin$ = command(({ set }) => {
  set(picker$, null);
  set(impact$, null);
  set(confirmed$, null);
});
