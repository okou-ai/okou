import type {
  RemoteDirectoryDevice,
  RemotePresenceTarget,
} from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed, state, type Command } from "ccstate";
import { setAblyPresenceLoop$ } from "./realtime.ts";
import { panelRouter, panelSearchParams$, syncRoutePanel$ } from "./route.ts";
import { resetSignal } from "./utils.ts";

type PresenceListener = Command<void, [string, boolean | null]>;

const listeners$ = state<ReadonlySet<PresenceListener>>(new Set());

export const registerPresenceListener$ = command(
  ({ get, set }, listener: PresenceListener, signal: AbortSignal) => {
    const next = new Set(get(listeners$));
    next.add(listener);
    set(listeners$, next);
    signal.addEventListener(
      "abort",
      () => {
        const remaining = new Set(get(listeners$));
        if (remaining.delete(listener)) {
          set(listeners$, remaining);
        }
      },
      { once: true },
    );
  },
);

const notifyPresenceChanged$ = command(
  ({ get, set }, deviceId: string, online: boolean | null) => {
    if (
      get(panelRouter.type$) === "node" &&
      get(panelRouter.session$) &&
      get(panelSearchParams$).get("pnl_deviceId") === deviceId
    ) {
      set(syncRoutePanel$);
    }
    for (const listener of get(listeners$)) {
      set(listener, deviceId, online);
    }
  },
);

function sameTarget(
  a: RemotePresenceTarget | null,
  b: RemotePresenceTarget | null,
) {
  if (!a || !b) {
    return a === b;
  }
  return a.channelName === b.channelName && a.clientId === b.clientId;
}

function createPresenceWatcher(
  deviceId: string,
  target: RemotePresenceTarget | null,
) {
  const lifetime$ = resetSignal();
  const value$ = state<boolean | null>(target === null ? false : null);
  const failed$ = state(false);

  const onPresence$ = command(
    ({ get, set }, online: boolean | undefined, signal: AbortSignal) => {
      signal.throwIfAborted();
      const next = online === undefined ? null : online;
      const previous = get(value$);
      set(failed$, online === undefined);
      if (previous !== next) {
        set(value$, next);
        set(notifyPresenceChanged$, deviceId, next);
      }
    },
  );

  const setup$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(lifetime$, parent);
    set(failed$, false);
    if (!target) {
      set(value$, false);
      return;
    }
    set(setAblyPresenceLoop$, { ...target, loopCommand$: onPresence$ }, signal);
  });

  const retryIfFailed$ = command(({ get, set }, parent: AbortSignal) => {
    if (target && get(failed$)) {
      set(setup$, parent);
    }
  });

  const suspend$ = command(({ set }) => {
    set(lifetime$);
  });

  const cleanup$ = command(({ set }) => {
    set(lifetime$);
  });

  return {
    matches(other: RemotePresenceTarget | null) {
      return sameTarget(target, other);
    },
    online$: computed((get) => {
      return get(value$);
    }),
    setup$,
    retryIfFailed$,
    suspend$,
    cleanup$,
  };
}
type PresenceWatcher = ReturnType<typeof createPresenceWatcher>;

const watchers$ = state<ReadonlyMap<string, PresenceWatcher>>(new Map());
const snapshot$ = state<ReadonlyMap<string, RemotePresenceTarget | null>>(
  new Map(),
);
const suspended$ = state(false);

function extractTargets(devices: readonly RemoteDirectoryDevice[]) {
  const targets = new Map<string, RemotePresenceTarget | null>();
  for (const device of devices) {
    if (device.sharedWithMe) {
      continue;
    }
    for (const connection of device.connections) {
      if (connection.presence !== undefined) {
        targets.set(connection.id, connection.presence);
      }
    }
  }
  return targets;
}

const syncWatchers$ = command(
  (
    { get, set },
    targets: ReadonlyMap<string, RemotePresenceTarget | null>,
    parent: AbortSignal,
  ) => {
    const current = get(watchers$);
    const next = new Map(current);
    let changed = false;
    for (const [id, watcher] of current) {
      if (!targets.has(id) || !watcher.matches(targets.get(id) ?? null)) {
        set(watcher.cleanup$);
        next.delete(id);
        changed = true;
      } else {
        set(watcher.retryIfFailed$, parent);
      }
    }
    for (const [id, target] of targets) {
      if (!next.has(id)) {
        const watcher = createPresenceWatcher(id, target);
        next.set(id, watcher);
        set(watcher.setup$, parent);
        changed = true;
      }
    }
    if (changed) {
      set(watchers$, next);
    }
  },
);

export const reconcileComputerPresence$ = command(
  (
    { get, set },
    devices: readonly RemoteDirectoryDevice[],
    parent: AbortSignal,
  ) => {
    const targets = extractTargets(devices);
    set(snapshot$, targets);
    if (get(suspended$) || document.hidden) {
      return;
    }
    set(syncWatchers$, targets, parent);
  },
);

export const suspendComputerPresence$ = command(({ get, set }) => {
  set(suspended$, true);
  for (const watcher of get(watchers$).values()) {
    set(watcher.suspend$);
  }
});

export const resumeComputerPresence$ = command(
  ({ get, set }, parent: AbortSignal) => {
    if (document.hidden) {
      return;
    }
    const wasSuspended = get(suspended$);
    set(suspended$, false);
    const targets = get(snapshot$);
    if (wasSuspended) {
      for (const [id, watcher] of get(watchers$)) {
        if (targets.has(id) && watcher.matches(targets.get(id) ?? null)) {
          set(watcher.setup$, parent);
        }
      }
    }
    set(syncWatchers$, targets, parent);
  },
);

export const clearComputerPresence$ = command(({ get, set }) => {
  set(suspended$, false);
  set(snapshot$, new Map());
  for (const watcher of get(watchers$).values()) {
    set(watcher.cleanup$);
  }
  set(watchers$, new Map());
});

export const computerPresenceWatchers$ = computed((get) => {
  return get(watchers$);
});
