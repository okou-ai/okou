import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "./auth.ts";
import { installDevice$ } from "./okou-page/computer-use-hosts.ts";
import { computerRows$ } from "./owned-computers.ts";
import { ownedLiveById$ } from "./remote-device-directory.ts";

export type SetupSystem = "mac" | "linux";

/** The surface that renders the dialog, so nested dialogs stay nested. */
export type DeviceSetupSurface = "page" | "launcher";

const openSurface$ = state<DeviceSetupSurface | null>(null);
const systemChoice$ = state<SetupSystem | null>(null);
const installStarted$ = state(false);
/** The member's computers before this setup, or null while they are unread. */
const earlier$ = state<{
  readonly session: string | null;
  readonly ids: ReadonlySet<string>;
} | null>(null);

const recordEarlierComputers$ = command(({ get, set }) => {
  const rows = get(computerRows$);
  set(
    earlier$,
    rows
      ? {
          session: get(authenticatedSessionKey$),
          ids: new Set(
            rows.map((row) => {
              return row.id;
            }),
          ),
        }
      : null,
  );
});

export const beginDeviceSetup$ = command(({ set }) => {
  set(systemChoice$, null);
  set(installStarted$, false);
  set(recordEarlierComputers$);
});

export const deviceSetupSurface$ = computed((get) => {
  return get(openSurface$);
});

export const openDeviceSetup$ = command(
  ({ set }, surface: DeviceSetupSurface) => {
    set(beginDeviceSetup$);
    set(openSurface$, surface);
  },
);

export const closeDeviceSetup$ = command(({ set }) => {
  set(openSurface$, null);
});

export const setupSystem$ = computed<SetupSystem>((get) => {
  return (
    get(systemChoice$) ?? (get(installDevice$) === "linux" ? "linux" : "mac")
  );
});

export const selectSetupSystem$ = command(({ set }, system: SetupSystem) => {
  set(systemChoice$, system);
  set(installStarted$, false);
});

export const startDeviceInstall$ = command(({ get, set }) => {
  set(installStarted$, true);
  if (!get(earlier$)) {
    set(recordEarlierComputers$);
  }
});

/** The computer that joined the account since this setup began. */
export const connectedComputer$ = computed((get) => {
  const earlier = get(earlier$);
  if (!earlier || earlier.session !== get(authenticatedSessionKey$)) {
    return undefined;
  }
  return get(computerRows$)?.find((row) => {
    return row.hostKind !== "android" && !earlier.ids.has(row.id);
  });
});

/** `true` online, `false` offline, `null` while its presence is unknown. */
export const connectedComputerOnline$ = computed(async (get) => {
  const id = get(connectedComputer$)?.id;
  const live = id ? (await get(ownedLiveById$))?.get(id) : undefined;
  const presence = live?.connections.find((connection) => {
    return connection.id === id;
  })?.presence;
  return presence === undefined ? null : presence !== null;
});

export const deviceSetupPhase$ = computed((get) => {
  if (get(connectedComputer$)) {
    return "connected";
  }
  return get(installStarted$) ? "waiting" : "install";
});
