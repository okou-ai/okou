import { platformRealtimeTokenContract } from "@okouai/api-contracts/client/realtime";
import {
  foregroundChannelName,
  memberChannelName,
  sessionOutputChannelName,
} from "@okouai/api-contracts/validators/realtime";
import { serviceStatusChannel } from "@okouai/api-contracts/validators/service-status";
import type { ChannelStateChange, InboundMessage, RealtimeChannel } from "ably";
import { command, computed, state, type Command } from "ccstate";
import {
  createAblyAuthCallback,
  matchesRealtimePrefetch,
} from "../lib/ably-auth.ts";
import { createAblyRealtime, type AblyRealtime } from "../lib/ably-realtime.ts";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedIdentity$, authenticatedSessionGuard$ } from "./auth.ts";
import { logger } from "./log.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  detach,
  onDomEventFn,
  Reason,
  throwIfAbort,
} from "./utils.ts";

const L = logger("Realtime");

type RealtimeChannelScope =
  "run-output" | "credential" | "member" | "user" | "org" | "service-status";

interface RealtimeIdentity {
  readonly userId: string;
  readonly orgId: string;
}

interface RealtimeSession {
  readonly ably: AblyRealtime;
  readonly identity: RealtimeIdentity;
  readonly owner: AbortSignal;
}

interface RealtimeMessage {
  readonly data: unknown;
  readonly name: string | null;
}

interface RealtimeSubscribeOptions {
  readonly onSubscribed?: () => void;
}

export type RealtimeInvalidationCommands = readonly [
  Command<void, []>,
  ...Command<void, []>[],
];

interface SetAblyLoopArgs {
  readonly scope: RealtimeChannelScope;
  readonly topic: string;
  readonly loopCommand$: Command<Promise<boolean> | boolean, [AbortSignal]>;
  readonly options?: RealtimeSubscribeOptions;
}

interface SetAblyInvalidationLoopArgs {
  readonly scope: RealtimeChannelScope;
  readonly topic: string;
  readonly invalidations: RealtimeInvalidationCommands;
  readonly options?: RealtimeSubscribeOptions;
}

interface SetAblyPayloadLoopArgs {
  readonly scope: RealtimeChannelScope;
  readonly topic: string | null;
  readonly loopCommand$: Command<
    Promise<boolean> | boolean,
    [unknown, AbortSignal]
  >;
  readonly includeMessage?: boolean;
}

interface SetAblyPresenceLoopArgs {
  readonly channelName: string;
  readonly clientId: string;
  readonly loopCommand$: Command<void, [boolean, AbortSignal]>;
}

const realtimeInitialization$ = state<Promise<RealtimeSession> | null>(null);
export const realtimeStartup$ = computed((get) => {
  return get(realtimeInitialization$);
});
const sessionWaiters$ = state<
  ReadonlySet<DeferredPromise<Promise<RealtimeSession>>>
>(new Set());

function resolveScopeChannel(
  { ably, identity }: RealtimeSession,
  scope: RealtimeChannelScope,
  topic: string | null,
): RealtimeChannel {
  if (scope === "credential") {
    return ably.channels.get(`user-org:${identity.userId}:${identity.orgId}`);
  }
  if (scope === "member") {
    return ably.channels.get(
      memberChannelName(identity.userId, identity.orgId),
    );
  }
  if (scope === "user") {
    return ably.channels.get(`user:${identity.userId}`);
  }
  if (scope === "org") {
    return ably.channels.get(`org:${identity.orgId}`);
  }
  if (scope === "service-status") {
    return ably.channels.get(serviceStatusChannel);
  }
  if (!topic) {
    throw new Error("Session output requires a run ID");
  }
  return ably.channels.get(
    sessionOutputChannelName(identity.userId, identity.orgId, topic),
  );
}

/** Reconcile after an Ably recovery gap (>2m disconnect where resumed=false). */
function onChannelGap(
  channel: RealtimeChannel,
  onGap: () => void,
  signal: AbortSignal,
): void {
  const onState = (change: ChannelStateChange) => {
    if (change.current === "attached" && !change.resumed) {
      onGap();
    }
  };
  channel.on(onState);
  signal.addEventListener(
    "abort",
    () => {
      channel.off(onState);
    },
    { once: true },
  );
}

async function subscribeTopic(
  channel: RealtimeChannel,
  topic: string | null,
  listener: (message: InboundMessage) => void,
  signal: AbortSignal,
): Promise<() => void> {
  signal.throwIfAborted();
  let active = true;
  const unsubscribe = () => {
    if (!active) {
      return;
    }
    active = false;
    signal.removeEventListener("abort", unsubscribe);
    if (topic === null) {
      channel.unsubscribe(listener);
    } else {
      channel.unsubscribe(topic, listener);
    }
  };
  signal.addEventListener("abort", unsubscribe, { once: true });
  await (topic === null
    ? channel.subscribe(listener)
    : channel.subscribe(topic, listener));
  if (signal.aborted) {
    unsubscribe();
    signal.throwIfAborted();
  }
  return unsubscribe;
}

const fetchRealtimeToken$ = command(
  async ({ get }, identity: RealtimeIdentity, signal: AbortSignal) => {
    const assertCurrent = await get(authenticatedSessionGuard$);
    signal.throwIfAborted();
    assertCurrent();
    const client = get(apiClient$)(platformRealtimeTokenContract, {
      acceptBootstrap: (body) => {
        return matchesRealtimePrefetch(body, identity);
      },
      getTokenGuard: () => {
        return assertCurrent;
      },
    });
    const res = await accept(
      client.get({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    assertCurrent();
    return res.body.token;
  },
);

function setupForegroundPresence(
  ably: AblyRealtime,
  { userId, orgId }: RealtimeIdentity,
  signal: AbortSignal,
): void {
  const channel = ably.channels.get(foregroundChannelName(userId, orgId));
  let lastVisible: boolean | undefined;

  const write = async (visible: boolean) => {
    if (visible && channel.state !== "attached") {
      // Ably 2.29 drops the implicit attach promise inside presence.enter().
      await channel.attach().finally(() => {
        if (channel.state !== "attached" && lastVisible === true) {
          lastVisible = undefined;
        }
      });
      signal.throwIfAborted();
      if (document.visibilityState !== "visible") {
        lastVisible = false;
        return;
      }
    }
    const [result] = await Promise.allSettled([
      visible ? channel.presence.enter() : channel.presence.leave(),
    ]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      throwIfAbort(result.reason);
      if (visible && lastVisible === true) {
        lastVisible = undefined;
      }
      L.warn("foreground presence update failed", {
        visible,
        error: result.reason,
      });
    }
  };

  const sync = (visible: boolean) => {
    if (signal.aborted || lastVisible === visible) {
      return;
    }
    lastVisible = visible;
    detach(write(visible), Reason.Daemon, "foreground presence");
  };

  const onVisibility = () => {
    sync(document.visibilityState === "visible");
  };
  const onAttached = (change: ChannelStateChange) => {
    if (
      change.current === "attached" &&
      document.visibilityState === "visible"
    ) {
      sync(true);
    }
  };
  channel.on(onAttached);
  signal.addEventListener(
    "abort",
    () => {
      channel.off(onAttached);
    },
    { once: true },
  );
  document.addEventListener("visibilitychange", onVisibility, { signal });
  window.addEventListener("pageshow", onVisibility, { signal });
  window.addEventListener(
    "pagehide",
    () => {
      sync(false);
    },
    { signal },
  );
  if (document.visibilityState === "visible") {
    sync(true);
  }
}

const initializeRealtime$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<RealtimeSession> => {
    const identity = await get(authenticatedIdentity$);
    signal.throwIfAborted();
    const ably = createAblyRealtime({
      clientId: identity.userId,
      authCallback: createAblyAuthCallback(() => {
        return set(fetchRealtimeToken$, identity, signal);
      }, signal),
      autoConnect: true,
      // A canceled navigation or back/forward cache restore can reuse the
      // page after beforeunload. Let the root signal close the client.
      closeOnUnload: false,
    });
    signal.addEventListener(
      "abort",
      () => {
        ably.close();
      },
      { once: true },
    );

    const ready = createDeferredPromise<void>(signal);
    ably.connection.once("connected", () => {
      if (!ready.settled()) {
        ready.resolve();
      }
    });
    ably.connection.once("failed", (stateChange) => {
      if (!ready.settled()) {
        ready.reject(
          new Error(
            `Ably connection failed: ${stateChange?.reason?.message ?? "unknown"}`,
          ),
        );
      }
    });
    await ready.promise;
    signal.throwIfAborted();

    setupForegroundPresence(ably, identity, signal);
    L.debug(`Realtime connected for user:${ably.auth.clientId}`);
    return { ably, identity, owner: signal };
  },
);

export const setupRealtime$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const initialization = set(initializeRealtime$, signal);
    set(realtimeInitialization$, initialization);
    signal.addEventListener(
      "abort",
      () => {
        if (get(realtimeInitialization$) === initialization) {
          set(realtimeInitialization$, null);
        }
      },
      { once: true },
    );
    const waiters = get(sessionWaiters$);
    if (waiters.size > 0) {
      set(sessionWaiters$, new Set());
      for (const waiter of waiters) {
        if (!waiter.settled()) {
          waiter.resolve(initialization);
        }
      }
    }
    await initialization;
  },
);

const realtimeSession$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<RealtimeSession> => {
    signal.throwIfAborted();
    const initialization = get(realtimeInitialization$);
    if (initialization) {
      return await initialization;
    }
    const waiter = createDeferredPromise<Promise<RealtimeSession>>(
      { rejection: "owner" },
      signal,
    );
    set(sessionWaiters$, (prev) => {
      const next = new Set(prev);
      next.add(waiter);
      return next;
    });
    signal.addEventListener(
      "abort",
      () => {
        set(sessionWaiters$, (prev) => {
          if (!prev.has(waiter)) {
            return prev;
          }
          const next = new Set(prev);
          next.delete(waiter);
          return next;
        });
      },
      { once: true },
    );
    const started = await waiter.promise;
    signal.throwIfAborted();
    return await started;
  },
);

/** Run existing synchronous invalidation commands for every notification. */
export const waitAblyInvalidationLoopUntil$ = command(
  async (
    { set },
    { scope, topic, invalidations, options }: SetAblyInvalidationLoopArgs,
    parent: AbortSignal,
  ): Promise<void> => {
    const session = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, session.owner]);
    signal.throwIfAborted();
    const channel = resolveScopeChannel(session, scope, topic);
    const invalidate = () => {
      if (signal.aborted) {
        return;
      }
      for (const invalidation$ of invalidations) {
        set(invalidation$);
      }
    };
    await subscribeTopic(channel, topic, invalidate, signal);
    onChannelGap(channel, invalidate, signal);
    options?.onSubscribed?.();
    await createDeferredPromise<void>(signal).promise;
  },
);

const runAblyLoop$ = command(
  async (
    { set },
    { scope, topic, loopCommand$, options }: SetAblyLoopArgs,
    parent: AbortSignal,
  ): Promise<void> => {
    const session = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, session.owner]);
    signal.throwIfAborted();
    const channel = resolveScopeChannel(session, scope, topic);

    let next = createDeferredPromise<void>(signal);
    const poke = () => {
      if (!signal.aborted && !next.settled()) {
        next.resolve();
      }
    };
    const unsubscribe = await subscribeTopic(channel, topic, poke, signal);
    onChannelGap(channel, poke, signal);
    options?.onSubscribed?.();

    while (!signal.aborted) {
      await next.promise;
      signal.throwIfAborted();
      next = createDeferredPromise<void>(signal);
      // eslint-disable-next-line no-restricted-syntax -- a failed notification is dropped; the loop waits for the next one
      try {
        const done = await set(loopCommand$, signal);
        signal.throwIfAborted();
        if (done) {
          unsubscribe();
          return;
        }
      } catch (error) {
        throwIfAbort(error);
      }
    }
  },
);

interface PayloadQueueRunner {
  readonly queue: unknown[];
  readonly waitNext: (signal: AbortSignal) => Promise<void>;
  readonly loopCommand$: SetAblyPayloadLoopArgs["loopCommand$"];
  readonly unsubscribe: () => void;
}

const drainPayloadQueue$ = command(
  async (
    { set },
    { queue, waitNext, loopCommand$, unsubscribe }: PayloadQueueRunner,
    signal: AbortSignal,
  ): Promise<void> => {
    while (!signal.aborted) {
      if (queue.length === 0) {
        await waitNext(signal);
        signal.throwIfAborted();
        continue;
      }
      const payload = queue.shift();
      // eslint-disable-next-line no-restricted-syntax -- a failed payload is dropped so one poisoned item cannot block the queue
      try {
        const done = await set(loopCommand$, payload, signal);
        signal.throwIfAborted();
        if (done) {
          unsubscribe();
          return;
        }
      } catch (error) {
        throwIfAbort(error);
      }
    }
  },
);

const openAblyPayloadSubscription$ = command(
  async (
    { set },
    { scope, topic, loopCommand$, includeMessage }: SetAblyPayloadLoopArgs,
    parent: AbortSignal,
  ): Promise<{
    readonly runner: PayloadQueueRunner;
    readonly signal: AbortSignal;
  }> => {
    const session = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, session.owner]);
    signal.throwIfAborted();
    const channel = resolveScopeChannel(session, scope, topic);
    const queue: unknown[] = [];
    let next = createDeferredPromise<void>(signal);

    const onMessage = (message: InboundMessage) => {
      if (signal.aborted) {
        return;
      }
      const normalized: RealtimeMessage = {
        data: message.data,
        name: message.name ?? null,
      };
      queue.push(includeMessage ? normalized : normalized.data);
      if (!next.settled()) {
        next.resolve();
      }
    };
    const unsubscribe = await subscribeTopic(channel, topic, onMessage, signal);

    return {
      signal,
      runner: {
        queue,
        loopCommand$,
        unsubscribe,
        waitNext: async (waitSignal) => {
          await next.promise;
          waitSignal.throwIfAborted();
          next = createDeferredPromise<void>(waitSignal);
        },
      },
    };
  },
);

const subscribePresence$ = command(
  async (
    { set },
    { channelName, clientId, loopCommand$ }: SetAblyPresenceLoopArgs,
    parent: AbortSignal,
  ): Promise<void> => {
    const { ably, owner } = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, owner]);
    signal.throwIfAborted();
    const channel = ably.channels.get(channelName);
    let revision = 0;
    let online: boolean | undefined;

    const read = async () => {
      const current = ++revision;
      const members = await channel.presence.get({ clientId });
      const present = members.length > 0;
      if (!signal.aborted && current === revision && online !== present) {
        online = present;
        set(loopCommand$, present, signal);
      }
    };
    const refresh: () => void = onDomEventFn<void>(read);
    const unsubscribe = () => {
      channel.presence.unsubscribe(refresh);
    };
    signal.addEventListener("abort", unsubscribe, { once: true });
    await channel.presence.subscribe(refresh);
    if (signal.aborted) {
      unsubscribe();
      signal.throwIfAborted();
    }
    await read();
    signal.throwIfAborted();
    onChannelGap(channel, refresh, signal);
  },
);

/** Observe one client's initial membership, changes and recovery until abort. */
export const setAblyPresenceLoop$ = command(
  ({ set }, args: SetAblyPresenceLoopArgs, signal: AbortSignal) => {
    detach(
      set(subscribePresence$, args, signal),
      Reason.Daemon,
      "ably presence",
    );
  },
);

/** Start a subscription owned by signal and return immediately. */
export const setAblyLoop$ = command(
  ({ set }, args: SetAblyLoopArgs, signal: AbortSignal): void => {
    detach(set(runAblyLoop$, args, signal), Reason.Daemon, "ably subscription");
  },
);

/** Start a subscription owned by signal and return immediately. */
export const setAblyInvalidationLoop$ = command(
  ({ set }, args: SetAblyInvalidationLoopArgs, signal: AbortSignal): void => {
    detach(
      set(waitAblyInvalidationLoopUntil$, args, signal),
      Reason.Daemon,
      "ably subscription",
    );
  },
);

/** Wait until the subscription finishes, fails, or is cancelled. */
export const waitAblyPayloadLoopUntil$ = command(
  async ({ set }, args: SetAblyPayloadLoopArgs, parent: AbortSignal) => {
    const { runner, signal } = await set(
      openAblyPayloadSubscription$,
      args,
      parent,
    );
    await set(drainPayloadQueue$, runner, signal);
  },
);

/** Start a subscription owned by signal and return immediately. */
export const setAblyPayloadLoop$ = command(
  ({ set }, args: SetAblyPayloadLoopArgs, signal: AbortSignal): void => {
    detach(
      set(waitAblyPayloadLoopUntil$, args, signal),
      Reason.Daemon,
      "ably subscription",
    );
  },
);

/** Wait for registration before reading a snapshot. Delivery runs in the background. */
export const subscribeAblyPayload$ = command(
  async ({ set }, args: SetAblyPayloadLoopArgs, parent: AbortSignal) => {
    const { runner, signal } = await set(
      openAblyPayloadSubscription$,
      args,
      parent,
    );
    signal.throwIfAborted();
    detach(
      set(drainPayloadQueue$, runner, signal),
      Reason.Daemon,
      "ably subscription",
    );
  },
);
