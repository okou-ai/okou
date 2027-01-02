import type {
  RemoteDirectoryDevice,
  RemotePresenceTarget,
} from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed, state, type Command } from "ccstate";
import { delay } from "signal-timers";
import { setAblyPresenceLoop$ } from "./realtime.ts";
import { registerOwnedComputersListener$ } from "./owned-computers.ts";
import { detach, onDomEventFn, Reason, resetSignal } from "./utils.ts";

function sameTarget(
  a: RemotePresenceTarget | null,
  b: RemotePresenceTarget | null,
) {
  if (!a || !b) {
    return a === b;
  }
  return a.channelName === b.channelName && a.clientId === b.clientId;
}

function createPresenceWatcher(target: RemotePresenceTarget | null) {
  const lifetime$ = resetSignal();
  const value$ = state<boolean | null>(target === null ? false : null);

  const onPresence$ = command(
    ({ get, set }, online: boolean, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (get(value$) !== online) {
        set(value$, online);
      }
    },
  );

  const setup$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(lifetime$, parent);
    if (!target) {
      set(value$, false);
      return;
    }
    set(setAblyPresenceLoop$, { ...target, loopCommand$: onPresence$ }, signal);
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
    /** Presence has given its first answer. */
    settled$: computed((get) => {
      return get(value$) !== null;
    }),
    setup$,
    cleanup$,
  };
}

type PresenceWatcher = ReturnType<typeof createPresenceWatcher>;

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

function findDevicePresenceTarget(
  devices: readonly RemoteDirectoryDevice[],
  id: string,
) {
  const device = devices.find((item) => {
    return !item.sharedWithMe && item.id === id;
  });
  return device?.connections.find((connection) => {
    return connection.id === id;
  })?.presence;
}

function createPresenceSettleDeadline(
  waitMs: number | undefined,
  snapshot$: ReturnType<
    typeof state<ReadonlyMap<string, RemotePresenceTarget | null>>
  >,
  watchers$: ReturnType<typeof state<ReadonlyMap<string, PresenceWatcher>>>,
) {
  const overdue$ = state(false);
  const wait$ = command(
    async ({ set }, ms: number, signal: AbortSignal): Promise<void> => {
      set(overdue$, false);
      await delay(ms, { signal });
      signal.throwIfAborted();
      set(overdue$, true);
    },
  );
  const start$ = command(({ set }, signal: AbortSignal) => {
    if (waitMs !== undefined) {
      detach(set(wait$, waitMs, signal), Reason.Daemon, "presence settle wait");
    }
  });
  const reset$ = command(({ set }) => {
    set(overdue$, false);
  });
  const settled$ = computed((get) => {
    if (get(overdue$)) {
      return true;
    }
    const watchers = get(watchers$);
    return [...get(snapshot$).keys()].every((id) => {
      const watcher = watchers.get(id);
      return watcher !== undefined && get(watcher.settled$);
    });
  });
  return { settled$, start$, reset$ };
}

/**
 * Independent Ably Presence pool owned by one device list surface (e.g. the
 * Device sidebar, Computers page, or Computers panel). Subscribes only while
 * that surface is active and releases every channel immediately on exit.
 */
export function createDevicePresenceScope(options?: {
  readonly settleTimeoutMs?: number;
}) {
  const watchers$ = state<ReadonlyMap<string, PresenceWatcher>>(new Map());
  const snapshot$ = state<ReadonlyMap<string, RemotePresenceTarget | null>>(
    new Map(),
  );
  const suspended$ = state(false);
  const deadline = createPresenceSettleDeadline(
    options?.settleTimeoutMs,
    snapshot$,
    watchers$,
  );

  const syncWatchers$ = command(
    (
      { get, set },
      targets: ReadonlyMap<string, RemotePresenceTarget | null>,
      parent: AbortSignal,
    ) => {
      if (parent.aborted) {
        return;
      }
      const current = get(watchers$);
      const next = new Map(current);
      let changed = false;
      for (const [id, watcher] of current) {
        if (!targets.has(id) || !watcher.matches(targets.get(id) ?? null)) {
          set(watcher.cleanup$);
          next.delete(id);
          changed = true;
        }
      }
      for (const [id, target] of targets) {
        if (!next.has(id)) {
          const watcher = createPresenceWatcher(target);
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

  const reconcile$ = command(
    (
      { get, set },
      devices: readonly RemoteDirectoryDevice[],
      parent: AbortSignal,
    ) => {
      if (parent.aborted) {
        return;
      }
      const targets = extractTargets(devices);
      set(snapshot$, targets);
      if (!get(suspended$) && !document.hidden) {
        set(syncWatchers$, targets, parent);
      }
    },
  );

  const onVisibility$ = command(({ get, set }, parent: AbortSignal) => {
    if (document.hidden) {
      set(suspended$, true);
      for (const watcher of get(watchers$).values()) {
        set(watcher.cleanup$);
      }
      return;
    }
    if (parent.aborted) {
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
  });

  const clear$ = command(({ get, set }) => {
    set(suspended$, false);
    set(deadline.reset$);
    set(snapshot$, new Map());
    for (const watcher of get(watchers$).values()) {
      set(watcher.cleanup$);
    }
    set(watchers$, new Map());
  });

  const start$ = command(({ set }, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(suspended$, document.hidden);
    set(deadline.start$, signal);
    signal.addEventListener(
      "abort",
      () => {
        set(clear$);
      },
      { once: true },
    );
    document.addEventListener(
      "visibilitychange",
      onDomEventFn(() => {
        set(onVisibility$, signal);
      }),
      { signal },
    );
    set(registerOwnedComputersListener$, reconcile$, signal);
  });

  const onlineMap$ = computed((get): ReadonlyMap<string, boolean | null> => {
    const map = new Map<string, boolean | null>();
    for (const [id, watcher] of get(watchers$)) {
      map.set(id, get(watcher.online$));
    }
    return map;
  });

  return { onlineMap$, settled$: deadline.settled$, start$ };
}

function createSingleDeviceChannel(onOnline$: Command<void, [boolean | null]>) {
  const channelScope$ = resetSignal();
  const target$ = state<RemotePresenceTarget | null | undefined>(undefined);
  const subscribed$ = state(false);

  const onPresence$ = command(
    ({ set }, online: boolean, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(onOnline$, online);
    },
  );

  const suspend$ = command(({ set }) => {
    set(channelScope$);
    set(subscribed$, false);
  });

  const apply$ = command(
    (
      { get, set },
      target: RemotePresenceTarget | null | undefined,
      parent: AbortSignal,
    ) => {
      if (parent.aborted) {
        return;
      }
      const prev = get(target$);
      const unchanged =
        prev !== undefined && target !== undefined && sameTarget(prev, target);
      set(target$, target);
      if (!target || document.hidden) {
        set(suspend$);
        if (target === null) {
          set(onOnline$, false);
        }
        return;
      }
      if (unchanged && get(subscribed$)) {
        return;
      }
      const signal = set(channelScope$, parent);
      set(subscribed$, true);
      set(
        setAblyPresenceLoop$,
        { ...target, loopCommand$: onPresence$ },
        signal,
      );
    },
  );

  const resume$ = command(({ get, set }, signal: AbortSignal) => {
    const currentTarget = get(target$);
    if (currentTarget) {
      set(apply$, currentTarget, signal);
    }
  });

  const reset$ = command(({ set }) => {
    set(suspend$);
    set(target$, undefined);
  });

  return { apply$, suspend$, resume$, reset$ };
}

/**
 * Independent Ably Presence subscription for a single owned device (e.g. an
 * open Node panel, resource monitor, or standalone viewer).
 */
export function createSingleDevicePresence(
  onChanged$?: Command<void, [string, boolean | null]>,
) {
  const watchScope$ = resetSignal();
  const deviceId$ = state<string | undefined>(undefined);
  const value$ = state<boolean | null>(null);
  const watching$ = state(false);

  const emit$ = command(({ get, set }, next: boolean | null) => {
    if (get(value$) === next) {
      return;
    }
    set(value$, next);
    const id = get(deviceId$);
    if (id && onChanged$) {
      set(onChanged$, id, next);
    }
  });

  const channel = createSingleDeviceChannel(emit$);

  const reconcile$ = command(
    (
      { get, set },
      devices: readonly RemoteDirectoryDevice[],
      parent: AbortSignal,
    ) => {
      const id = get(deviceId$);
      if (!id || parent.aborted) {
        return;
      }
      const target = findDevicePresenceTarget(devices, id);
      if (target === undefined) {
        set(channel.reset$);
        set(value$, null);
        return;
      }
      set(channel.apply$, target, parent);
    },
  );

  const resetState$ = command(({ set }) => {
    set(channel.reset$);
    set(deviceId$, undefined);
    set(watching$, false);
    set(value$, null);
  });

  const clear$ = command(({ set }) => {
    set(watchScope$);
    set(resetState$);
  });

  const watch$ = command(
    ({ get, set }, deviceId: string | undefined, parent: AbortSignal) => {
      if (!deviceId || parent.aborted) {
        set(clear$);
        return;
      }
      if (get(watching$) && get(deviceId$) === deviceId) {
        return;
      }
      const signal = set(watchScope$, parent);
      set(resetState$);
      set(deviceId$, deviceId);
      set(watching$, true);
      signal.addEventListener(
        "abort",
        () => {
          if (get(deviceId$) === deviceId) {
            set(resetState$);
          }
        },
        { once: true },
      );
      document.addEventListener(
        "visibilitychange",
        onDomEventFn(() => {
          if (document.hidden) {
            set(channel.suspend$);
          } else {
            set(channel.resume$, signal);
          }
        }),
        { signal },
      );
      set(registerOwnedComputersListener$, reconcile$, signal);
    },
  );

  return {
    online$: computed((get) => {
      return get(value$);
    }),
    watch$,
    clear$,
  };
}
