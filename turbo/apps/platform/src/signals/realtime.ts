import { serviceStatusChannel } from "@okouai/api-contracts/validators/service-status";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import {
  foregroundChannelName,
  memberChannelName,
  sessionOutputChannelName,
} from "@okouai/api-contracts/validators/realtime";
import { AGENT_NODE_PRESENCE_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/client/realtime";
import type {
  ChannelOptions,
  ChannelStateChange,
  ConnectionStateChange,
  InboundMessage,
  RealtimeChannel,
} from "ably";
import { createAblyRealtime, type AblyRealtime } from "../lib/ably-realtime.ts";
import { i18n } from "../i18n/index.ts";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedIdentity$, authenticatedSessionGuard$ } from "./auth.ts";
import {
  createAblyAuthCallback,
  hasRealtimeSubscription,
  matchesRealtimePrefetch,
} from "../lib/ably-auth.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  detach,
  onDomEventFn,
  onRejection,
  Reason,
  resetSignal,
  setLoop,
  waitLoopUntil,
  throwIfAbort,
} from "./utils.ts";
import { logger } from "./log.ts";

const L = logger("Realtime");
const CAPABILITY_DENIED = 40_160;
const NOTICE_ID = "realtime-denied";

// The first attachments can finish before the app's toaster mounts.
const toasterReady$ = state(false);
const updatesPaused$ = state(false);
export const realtimeNotice$ = command(
  ({ get, set }, event: "ready" | "denied" | "restored") => {
    const visible = get(toasterReady$) && get(updatesPaused$);
    if (event === "ready") {
      set(toasterReady$, true);
    } else {
      set(updatesPaused$, event === "denied");
    }
    const show = get(toasterReady$) && get(updatesPaused$);
    if (show === visible) {
      return;
    }
    if (!show) {
      toast.dismiss(NOTICE_ID);
      return;
    }
    toast.warning(
      i18n.t(($) => {
        return $.agentContext.liveUpdatesPaused;
      }),
      {
        id: NOTICE_ID,
        duration: Number.POSITIVE_INFINITY,
        closeButton: true,
        action: {
          label: i18n.t(($) => {
            return $.global.sessionChanged.refresh;
          }),
          onClick: () => {
            location.reload();
          },
        },
      },
    );
  },
);

/** Register listeners independently of transport state. The initial explicit
 * attach starts the channel; Ably owns subsequent recovery. */
function realtimeChannelOptions(): ChannelOptions {
  return { attachOnSubscribe: false };
}

interface RealtimeMessage {
  readonly data: unknown;
  readonly name: string | null;
}

type ChannelCallback = (message: RealtimeMessage) => void;

interface RealtimeSubscriptionChannel {
  readonly watchRecovery?: (
    invalidate: () => void,
    signal: AbortSignal,
  ) => void;
  readonly subscribe: (
    topic: string | null,
    callback: ChannelCallback,
    signal: AbortSignal,
  ) => Promise<unknown>;
  readonly unsubscribe: (
    topic: string | null,
    callback: ChannelCallback,
  ) => void | Promise<void>;
}

type RealtimeChannelScope =
  "run-output" | "credential" | "member" | "user" | "org" | "service-status";

interface RealtimeSession {
  readonly channels: Record<RealtimeChannelScope, RealtimeSubscriptionChannel>;
  readonly presence: ReturnType<typeof createPresenceSubscriptions>;
  readonly owner: AbortSignal;
}

const realtimeInitialization$ = state<Promise<RealtimeSession> | null>(null);
export const realtimeStartup$ = computed((get) => {
  return get(realtimeInitialization$);
});
const pendingAblySubscriptions$ = state<
  readonly DeferredPromise<RealtimeSession>[]
>([]);

interface RealtimeSubscribeOptions {
  readonly onSubscribed?: () => void;
}

export type RealtimeInvalidationCommands = readonly [
  Command<void, []>,
  ...Command<void, []>[],
];

type RealtimeLoopAction =
  | {
      readonly kind: "command";
      readonly command$: Command<Promise<boolean> | boolean, [AbortSignal]>;
    }
  | {
      readonly kind: "invalidate";
      readonly invalidations: RealtimeInvalidationCommands;
      readonly reconcile?: boolean;
    };

interface RealtimeLoopArgs {
  readonly channel: RealtimeSubscriptionChannel;
  readonly topic: string;
  readonly action: RealtimeLoopAction;
  readonly options?: RealtimeSubscribeOptions;
}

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
  /** Catch up a snapshot read that can race initial attachment or a delivery gap. */
  readonly reconcile?: boolean;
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

interface RealtimePayloadLoopState {
  deferred: ReturnType<typeof createDeferredPromise<boolean>>;
  poked: boolean;
  readonly pendingPayloads: unknown[];
}

interface RealtimePayloadLoopIterationArgs {
  readonly state: RealtimePayloadLoopState;
  readonly loopCommand$: Command<
    Promise<boolean> | boolean,
    [unknown, AbortSignal]
  >;
  readonly pokeLoop: () => void;
}

interface SubscribeChannelArgs {
  readonly channel: RealtimeSubscriptionChannel;
  readonly topic: string | null;
  readonly callback: ChannelCallback;
  readonly run: () => Promise<void>;
}

async function subscribeChannel(
  { channel, topic, callback, run }: SubscribeChannelArgs,
  signal: AbortSignal,
): Promise<() => Promise<void>> {
  signal.throwIfAborted();

  const unsubscribeOnAbort = onDomEventFn(() => {
    return channel.unsubscribe(topic, callback);
  });
  signal.addEventListener("abort", unsubscribeOnAbort, { once: true });
  await channel.subscribe(topic, callback, signal);
  signal.throwIfAborted();
  return async () => {
    signal.throwIfAborted();
    await run();
    signal.throwIfAborted();
    signal.removeEventListener("abort", unsubscribeOnAbort);
    await channel.unsubscribe(topic, callback);
  };
}

const runWithChannel$ = command(
  async (
    { set },
    { channel, topic, action, options }: RealtimeLoopArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    let deferred = createDeferredPromise(signal);
    let poked = false;

    const pokeLoop = () => {
      if (signal.aborted || poked || deferred.settled()) {
        return;
      }
      poked = true;
      deferred.resolve(true);
    };
    const callback = (message: RealtimeMessage) => {
      if (signal.aborted) {
        return;
      }
      L.debug("got message from topic", topic, message);
      pokeLoop();
    };
    const listen = await subscribeChannel(
      {
        channel,
        topic,
        callback,
        run: async () => {
          if (action.kind === "invalidate" && action.reconcile) {
            channel.watchRecovery?.(pokeLoop, signal);
            pokeLoop();
          }
          options?.onSubscribed?.();
          L.debug("subscribed to topic: " + topic);

          await waitLoopUntil(
            async (loopSignal) => {
              await deferred.promise;
              loopSignal.throwIfAborted();
              deferred = createDeferredPromise(loopSignal);
              poked = false;
              // eslint-disable-next-line no-restricted-syntax -- a failed notification is dropped; the loop waits for the next one
              try {
                let done = false;
                if (action.kind === "command") {
                  done = await set(action.command$, loopSignal);
                } else {
                  for (const invalidation$ of action.invalidations) {
                    set(invalidation$);
                  }
                }
                loopSignal.throwIfAborted();
                if (done) {
                  return true;
                }
              } catch (error) {
                throwIfAbort(error);
                return false;
              }
              return false;
            },
            0,
            signal,
          );
        },
      },
      signal,
    );
    await listen();
  },
);

const runPayloadLoopIteration$ = command(
  async (
    { set },
    { state, loopCommand$, pokeLoop }: RealtimePayloadLoopIterationArgs,
    signal: AbortSignal,
  ): Promise<boolean> => {
    await state.deferred.promise;
    signal.throwIfAborted();
    state.deferred = createDeferredPromise(signal);
    state.poked = false;

    if (state.pendingPayloads.length === 0) {
      return false;
    }

    const payload = state.pendingPayloads[0];
    let done = false;
    // eslint-disable-next-line no-restricted-syntax -- a failed payload must be dequeued so one poisoned item cannot block the queue
    try {
      done = await set(loopCommand$, payload, signal);
      signal.throwIfAborted();
    } catch (error) {
      throwIfAbort(error);
      signal.throwIfAborted();
      // Without this dequeue, the same payload would stay at the head and block
      // every later payload until the next poke.
      state.pendingPayloads.shift();
      if (state.pendingPayloads.length > 0) {
        pokeLoop();
      }
      return false;
    }
    state.pendingPayloads.shift();
    if (done) {
      return true;
    }
    if (state.pendingPayloads.length > 0) {
      pokeLoop();
    }
    return false;
  },
);

const openAblyPayloadSubscription$ = command(
  async (
    { set },
    { scope, topic, loopCommand$, includeMessage }: SetAblyPayloadLoopArgs,
    parent: AbortSignal,
  ) => {
    const { channels, owner } = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, owner]);
    signal.throwIfAborted();
    const channel = channels[scope];
    const subscriptionLabel = topic ?? "channel";
    const state: RealtimePayloadLoopState = {
      deferred: createDeferredPromise(signal),
      poked: false,
      pendingPayloads: [],
    };

    const pokeLoop = () => {
      if (signal.aborted || state.poked || state.deferred.settled()) {
        return;
      }
      state.poked = true;
      state.deferred.resolve(true);
    };

    const callback = (message: RealtimeMessage) => {
      if (signal.aborted) {
        return;
      }
      L.debug("got queued message from topic", subscriptionLabel, message);
      state.pendingPayloads.push(includeMessage ? message : message.data);
      pokeLoop();
    };
    return subscribeChannel(
      {
        channel,
        topic,
        callback,
        run: async () => {
          L.debug("subscribed to payload topic: " + subscriptionLabel);

          await waitLoopUntil(
            async (loopSignal) => {
              return await set(
                runPayloadLoopIteration$,
                {
                  state,
                  loopCommand$,
                  pokeLoop,
                },
                loopSignal,
              );
            },
            0,
            signal,
          );
        },
      },
      signal,
    );
  },
);

interface ActiveChannelSubscription {
  readonly topic: string | null;
  readonly ablyCallback: (message: InboundMessage) => void;
}

function subscribeToRealtimeChannel(
  channel: RealtimeChannel,
  subscription: ActiveChannelSubscription,
): Promise<unknown> {
  if (subscription.topic === null) {
    return channel.subscribe(subscription.ablyCallback);
  }
  return channel.subscribe(subscription.topic, subscription.ablyCallback);
}

function unsubscribeFromRealtimeChannel(
  channel: RealtimeChannel,
  subscription: ActiveChannelSubscription,
): void {
  if (subscription.topic === null) {
    channel.unsubscribe(subscription.ablyCallback);
    return;
  }
  channel.unsubscribe(subscription.topic, subscription.ablyCallback);
}

function createRealtimeSubscriptionChannel(
  channel: RealtimeChannel,
): RealtimeSubscriptionChannel {
  const subscriptions = new Map<ChannelCallback, ActiveChannelSubscription>();
  return {
    subscribe: async (topic, callback, subscriptionSignal) => {
      // Ably rejects subscribe() on a failed channel before adding the
      // listener. Wait for the session's shared reattach instead.
      if (channel.state === "failed") {
        await whenChannelAttached(channel, subscriptionSignal, true);
        subscriptionSignal.throwIfAborted();
      }
      const subscription: ActiveChannelSubscription = {
        topic,
        ablyCallback: (message) => {
          callback({ data: message.data, name: message.name ?? null });
        },
      };
      subscriptions.set(callback, subscription);
      await subscribeToRealtimeChannel(channel, subscription);
      await whenChannelAttached(channel, subscriptionSignal, true);
      if (subscriptions.get(callback) !== subscription) {
        unsubscribeFromRealtimeChannel(channel, subscription);
      }
    },
    unsubscribe: (_topic, callback) => {
      const subscription = subscriptions.get(callback);
      if (subscription) {
        subscriptions.delete(callback);
        unsubscribeFromRealtimeChannel(channel, subscription);
      }
    },
  };
}

function createRecoverableChannel(
  ably: AblyRealtime,
  channel: RealtimeChannel,
) {
  return {
    ...createRealtimeSubscriptionChannel(channel),
    watchRecovery(
      invalidate: () => void,
      signal: AbortSignal,
      attach?: () => void,
    ) {
      const onChannel = (change: ChannelStateChange) => {
        if (change.current === "attached" && !change.resumed) {
          invalidate();
        }
      };
      const onConnection = (change: ConnectionStateChange) => {
        if (change.current !== "connected" || change.previous === "connected") {
          return;
        }
        attach?.();
        if (channel.state === "attached") {
          invalidate();
        }
      };
      channel.on(onChannel);
      ably.connection.on(onConnection);
      signal.addEventListener(
        "abort",
        () => {
          channel.off(onChannel);
          ably.connection.off(onConnection);
        },
        { once: true },
      );
    },
  };
}

// Optional public notifications attach on subscription, outside the channels
// that must be ready before chat can start. Reconcile after any delivery gap.
function createServiceStatusChannel(
  ably: AblyRealtime,
  channel: RealtimeChannel,
): RealtimeSubscriptionChannel {
  const base = createRecoverableChannel(ably, channel);
  return {
    ...base,
    async subscribe(topic, callback, signal) {
      let subscribed = false;
      const invalidate = () => {
        if (subscribed) {
          callback({ name: topic, data: null });
        }
      };
      // A connection suspended before the first attach leaves the channel
      // initialized. Start it when connected so Ably can own later recovery.
      const attach = () => {
        if (
          channel.state === "initialized" &&
          ably.connection.state === "connected"
        ) {
          detach(channel.attach(), Reason.Daemon, "service status attach");
        }
      };
      base.watchRecovery(invalidate, signal, attach);
      attach();
      await base.subscribe(topic, callback, signal);
      signal.throwIfAborted();
      subscribed = true;
    },
  };
}

/** Dynamic channels share the authenticated connection and release their Ably
 * attachment when the final local subscriber leaves. */
// Run output and Presence both acquire channels dynamically. A new reader
// may arrive while the previous reader is still detaching.
function createDynamicChannels(ably: AblyRealtime) {
  interface Entry {
    channel: RealtimeChannel;
    users: number;
    detaching?: Promise<void>;
  }
  const entries = new Map<string, Entry>();
  return {
    acquire(name: string) {
      let entry = entries.get(name);
      if (!entry) {
        entry = { channel: ably.channels.get(name), users: 0 };
        entries.set(name, entry);
      }
      entry.users++;
      return entry;
    },
    async release(name: string) {
      const entry = entries.get(name);
      if (!entry) {
        return;
      }
      entry.users--;
      // Detaching during attach rejects subscribe() with Ably 90000. Wait for
      // the next channel state so a returning reader can reuse the attachment.
      if (entry.users === 0 && entry.channel.state === "attaching") {
        await entry.channel.once();
      }
      if (entry.users > 0 || entries.get(name) !== entry) {
        return;
      }
      // FAILED channels can be released directly. Ably rejects detach()
      // on them with a second, misleading invalid-state error.
      if (entry.channel.state !== "failed") {
        entry.detaching ??= entry.channel.detach();
        await entry.detaching;
        entry.detaching = undefined;
      }
      if (entry.users === 0 && entries.get(name) === entry) {
        ably.channels.release(name);
        entries.delete(name);
      }
    },
  };
}

function createSessionOutputSubscriptionChannel(
  ably: AblyRealtime,
  identity: { userId: string; orgId: string },
): RealtimeSubscriptionChannel {
  const pool = createDynamicChannels(ably);
  const subscriptions = new Map<
    ChannelCallback,
    {
      channel: RealtimeChannel;
      listener: (message: InboundMessage) => void;
    }
  >();
  return {
    async subscribe(topic, callback, signal) {
      if (!topic) {
        throw new Error("Session output requires a run ID");
      }
      const name = sessionOutputChannelName(
        identity.userId,
        identity.orgId,
        topic,
      );
      const entry = pool.acquire(name);
      const listener = (message: InboundMessage) => {
        callback({ name: message.name ?? null, data: message.data });
      };
      subscriptions.set(callback, { channel: entry.channel, listener });
      await entry.detaching;
      signal.throwIfAborted();
      await entry.channel.subscribe(topic, listener);
      await whenChannelAttached(entry.channel, signal);
    },
    async unsubscribe(topic, callback) {
      const subscription = subscriptions.get(callback);
      if (!subscription || !topic) {
        return;
      }
      subscriptions.delete(callback);
      subscription.channel.unsubscribe(topic, subscription.listener);
      await pool.release(subscription.channel.name);
    },
  };
}

interface PresenceTarget {
  readonly channelName: string;
  readonly clientId: string;
}

function createPresenceSubscriptions({
  ably,
  authorizePresence,
}: ConnectedRealtimeClient) {
  const pool = createDynamicChannels(ably);
  return async (
    { channelName, clientId }: PresenceTarget,
    publish: (online: boolean) => void,
    signal: AbortSignal,
  ) => {
    await authorizePresence(channelName);
    signal.throwIfAborted();
    const entry = pool.acquire(channelName);
    const { channel } = entry;
    // Read the synchronized local set, including all connections for this
    // client. A leave from a replaced connection need not mean offline.
    let revision = 0;
    let online: boolean | undefined;
    const read = async () => {
      const current = ++revision;
      const members = await channel.presence.get({ clientId });
      const present = members.length > 0;
      if (!signal.aborted && current === revision && online !== present) {
        online = present;
        publish(present);
      }
    };
    const refresh: () => void = onDomEventFn<void>(read);
    signal.addEventListener(
      "abort",
      onDomEventFn(async () => {
        channel.presence.unsubscribe(refresh);
        await pool.release(channelName);
      }),
      { once: true },
    );
    await entry.detaching;
    signal.throwIfAborted();
    await channel.presence.subscribe(refresh);
    signal.throwIfAborted();
    createRecoverableChannel(ably, channel).watchRecovery(refresh, signal);
    await read();
  };
}

interface ConnectedRealtimeChannels {
  readonly credential: RealtimeChannel;
  readonly member: RealtimeChannel;
  readonly user: RealtimeChannel;
  readonly org: RealtimeChannel;
}

function connectedRealtimeChannels(
  ably: AblyRealtime,
  userId: string,
  orgId: string,
): ConnectedRealtimeChannels {
  return {
    credential: ably.channels.get(
      `user-org:${userId}:${orgId}`,
      realtimeChannelOptions(),
    ),
    member: ably.channels.get(
      memberChannelName(userId, orgId),
      realtimeChannelOptions(),
    ),
    user: ably.channels.get(`user:${userId}`, realtimeChannelOptions()),
    org: ably.channels.get(`org:${orgId}`, realtimeChannelOptions()),
  };
}

function realtimeChannelList(
  channels: ConnectedRealtimeChannels,
): readonly RealtimeChannel[] {
  return [channels.credential, channels.member, channels.user, channels.org];
}

function isDenied(channel: RealtimeChannel): boolean {
  return (
    channel.state === "failed" &&
    channel.errorReason?.code === CAPABILITY_DENIED
  );
}

/**
 * Hand every channel to Ably's own reattachment, once.
 *
 * The caller runs this while the connection is `connected`, which is the one
 * moment an attach is guaranteed to be accepted. Reaching `attaching` is all
 * that is required: from there `Channels.onTransportActive()` reattaches the
 * channel after every later drop, and a channel that drops is `suspended`
 * rather than `initialized`, so it never falls out of that set again.
 */
async function attachRealtimeChannels(
  channels: readonly RealtimeChannel[],
): Promise<void> {
  await Promise.all(
    channels.map((channel) => {
      return channel.attach();
    }),
  );
}

/**
 * Resolve once the channel carries messages. Callers rely on this ordering:
 * subscription initialization and catch-up must not run against a channel that
 * is not attached yet, or they would leave a gap for the events in between.
 */
function whenChannelAttached(
  channel: RealtimeChannel,
  signal: AbortSignal,
  waitForGrant = false,
): Promise<void> {
  signal.throwIfAborted();
  if (channel.state === "attached") {
    return Promise.resolve();
  }
  if (channel.state === "failed" && !(waitForGrant && isDenied(channel))) {
    return Promise.reject(
      channel.errorReason ?? new Error("Realtime channel attach failed"),
    );
  }
  const deferred = createDeferredPromise<void>({ rejection: "owner" }, signal);
  const handleStateChange = (stateChange: ChannelStateChange): void => {
    const attached = stateChange.current === "attached";
    const failed =
      stateChange.current === "failed" &&
      !(waitForGrant && stateChange.reason?.code === CAPABILITY_DENIED);
    if (!attached && !failed) {
      return;
    }
    // The reader may have left while this shared channel was attaching.
    channel.off(handleStateChange);
    if (deferred.settled()) {
      return;
    }
    if (attached) {
      deferred.resolve(undefined);
      return;
    }
    deferred.reject(
      stateChange.reason ?? new Error("Realtime channel attach failed"),
    );
  };
  channel.on(handleStateChange);
  return deferred.promise;
}

interface ConnectedRealtimeClient {
  readonly identity: { userId: string; orgId: string };
  readonly ably: AblyRealtime;
  readonly authorizePresence: (channelName: string) => Promise<void>;
  readonly channels: ConnectedRealtimeChannels;
  readonly foreground: RealtimeChannel;
  readonly serviceStatus: RealtimeChannel;
}

// A FAILED channel is excluded from Ably's automatic reconnect. Retry only
// those channels, once the connection acknowledges a different credential.
function watchChannelGrants(
  client: ConnectedRealtimeClient,
  issuedToken: () => string | undefined,
  notify: (event: "denied" | "restored") => void,
  signal: AbortSignal,
): void {
  const { ably, channels, foreground, serviceStatus } = client;
  const denied = new Set<RealtimeChannel>();
  let connectedToken = issuedToken();
  for (const channel of [
    ...realtimeChannelList(channels),
    foreground,
    serviceStatus,
  ]) {
    const onChannel = (change: ChannelStateChange) => {
      if (
        change.current === "failed" &&
        change.reason?.code === CAPABILITY_DENIED
      ) {
        if (denied.size === 0) {
          L.warn("realtime channel attach failed", {
            channelState: change.current,
            error: change.reason,
          });
          notify("denied");
        }
        denied.add(channel);
      } else if (
        change.current === "attached" &&
        denied.delete(channel) &&
        denied.size === 0
      ) {
        notify("restored");
      }
    };
    channel.on(onChannel);
    signal.addEventListener(
      "abort",
      () => {
        channel.off(onChannel);
      },
      { once: true },
    );
  }
  const onConnection = onDomEventFn<ConnectionStateChange>(async (change) => {
    if (
      change.current !== "connected" ||
      signal.aborted ||
      connectedToken === issuedToken()
    ) {
      return;
    }
    connectedToken = issuedToken();
    await attachRealtimeChannels([...denied].filter(isDenied));
  });
  ably.connection.on(onConnection);
  signal.addEventListener(
    "abort",
    () => {
      ably.connection.off(onConnection);
      if (denied.size > 0) {
        notify("restored");
      }
    },
    { once: true },
  );
}

// One client per app. A retry replaces a stalled read, including any token
// exchange that would otherwise start when an uncancellable Clerk read returns.
const resetTokenRequest$ = resetSignal();
const fetchRealtimeToken$ = command(
  async (
    { get, set },
    identity: ConnectedRealtimeClient["identity"],
    agentNodes: boolean,
    owner: AbortSignal,
  ) => {
    const signal = set(resetTokenRequest$, owner);
    const assertCurrent = await get(authenticatedSessionGuard$);
    signal.throwIfAborted();
    assertCurrent();
    const client = get(apiClient$)(platformRealtimeTokenContract, {
      acceptBootstrap: (body) => {
        return !agentNodes && matchesRealtimePrefetch(body, identity);
      },
      getTokenGuard: () => {
        return assertCurrent;
      },
    });
    const res = await accept(
      client.get({
        extraHeaders: agentNodes
          ? { [AGENT_NODE_PRESENCE_HEADER]: "1" }
          : undefined,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    assertCurrent();
    return res.body.token;
  },
);

// A token renewal rotates the private answer namespace. Never open a second
// realtime connection or wait for the first connection on the tunnel path.
const connectRealtimeClient$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<ConnectedRealtimeClient> => {
    const identity = await get(authenticatedIdentity$);
    signal.throwIfAborted();
    let issuedToken: string | undefined;
    let agentNodes = false;
    let authorizing: Promise<unknown> | undefined;
    const ably: AblyRealtime = createAblyRealtime({
      clientId: identity.userId,
      authCallback: createAblyAuthCallback(async () => {
        const token = await set(
          fetchRealtimeToken$,
          identity,
          agentNodes,
          signal,
        );
        signal.throwIfAborted();
        issuedToken = token;
        return token;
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

    const deferred = createDeferredPromise(signal);
    ably.connection.once("connected", () => {
      if (!deferred.settled()) {
        deferred.resolve(true);
      }
    });
    ably.connection.once("failed", (stateChange) => {
      if (!deferred.settled()) {
        deferred.reject(
          new Error(
            `Ably connection failed: ${stateChange?.reason?.message ?? "unknown"}`,
          ),
        );
      }
    });

    await deferred.promise;
    signal.throwIfAborted();

    const channels = connectedRealtimeChannels(
      ably,
      identity.userId,
      identity.orgId,
    );
    const client = {
      ably,
      // Desktop channels are covered by the member wildcard. Request the
      // standalone grants only when needed, sharing one renewal per batch.
      async authorizePresence(channelName: string) {
        if (
          !channelName.startsWith("computer-use-node:") ||
          hasRealtimeSubscription(
            { token: issuedToken },
            identity.userId,
            channelName,
          )
        ) {
          return;
        }
        if (authorizing) {
          await authorizing;
          return;
        }
        agentNodes = true;
        using _renewal = {
          [Symbol.dispose]() {
            authorizing = undefined;
          },
        };
        authorizing = ably.auth.authorize();
        await authorizing;
      },
      channels,
      identity,
      foreground: ably.channels.get(
        foregroundChannelName(identity.userId, identity.orgId),
      ),
      serviceStatus: ably.channels.get(
        serviceStatusChannel,
        realtimeChannelOptions(),
      ),
    };
    await attachRealtimeChannels(realtimeChannelList(channels));
    signal.throwIfAborted();
    watchChannelGrants(
      client,
      () => {
        return issuedToken;
      },
      (event) => {
        set(realtimeNotice$, event);
      },
      signal,
    );
    return client;
  },
);

/**
 * Initialize the Ably realtime client and its user and active-org channels.
 * Call once during app bootstrap, after Clerk auth is ready.
 */
const initializeRealtime$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<RealtimeSession> => {
    const rejectPendingSubscriptions = (reason?: unknown) => {
      const pendingSubscriptions = get(pendingAblySubscriptions$);
      if (pendingSubscriptions.length === 0) {
        return;
      }
      for (const pendingSubscription of pendingSubscriptions) {
        if (!pendingSubscription.settled()) {
          pendingSubscription.reject(reason);
        }
      }
      set(pendingAblySubscriptions$, []);
    };

    signal.addEventListener(
      "abort",
      () => {
        rejectPendingSubscriptions(signal.reason);
      },
      { once: true },
    );

    // eslint-disable-next-line ccstate/no-on-rejection -- 存量 2026/10/21: reject subscribers waiting for a failed connection.
    const connected = await onRejection(
      set(connectRealtimeClient$, signal),
      rejectPendingSubscriptions,
    );
    signal.throwIfAborted();
    setupForegroundPresence(connected, signal);
    const channels: RealtimeSession["channels"] = {
      "service-status": createServiceStatusChannel(
        connected.ably,
        connected.serviceStatus,
      ),
      "run-output": createSessionOutputSubscriptionChannel(
        connected.ably,
        connected.identity,
      ),
      credential: createRealtimeSubscriptionChannel(
        connected.channels.credential,
      ),
      member: createRecoverableChannel(
        connected.ably,
        connected.channels.member,
      ),
      user: createRecoverableChannel(connected.ably, connected.channels.user),
      org: createRealtimeSubscriptionChannel(connected.channels.org),
    };
    const session = {
      channels,
      owner: signal,
      presence: createPresenceSubscriptions(connected),
    };

    const pendingSubscriptions = get(pendingAblySubscriptions$);
    if (pendingSubscriptions.length > 0) {
      L.debug(
        `Realtime connected, starting ${pendingSubscriptions.length} pending subscriber(s)`,
      );
      for (const pendingSubscription of pendingSubscriptions) {
        if (!pendingSubscription.settled()) {
          pendingSubscription.resolve(session);
        }
      }
      set(pendingAblySubscriptions$, []);
    }

    L.debug(`Realtime connected for user:${connected.ably.auth.clientId}`);
    return session;
  },
);

export const setupRealtime$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const initialization = set(initializeRealtime$, signal);
    // Preserve the actual outcome for subscribers arriving after startup fails.
    set(realtimeInitialization$, initialization);
    await initialization;
  },
);

function setupForegroundPresence(
  { ably, foreground: channel }: ConnectedRealtimeClient,
  signal: AbortSignal,
): void {
  let desiredVisible = document.visibilityState === "visible";
  let lastRequestedVisible = false;
  let change = createDeferredPromise<void>(signal);
  const wake = () => {
    if (!change.settled()) {
      change.resolve();
    }
  };
  const updateVisibility = () => {
    desiredVisible = document.visibilityState === "visible";
    wake();
  };
  document.addEventListener("visibilitychange", updateVisibility, { signal });
  window.addEventListener("pageshow", updateVisibility, { signal });
  window.addEventListener(
    "pagehide",
    () => {
      desiredVisible = false;
      wake();
    },
    { signal },
  );

  const onReady = (event: ChannelStateChange | ConnectionStateChange) => {
    if (event.current === "failed") {
      lastRequestedVisible = false;
    }
    if (event.current === "attached" || event.current === "connected") {
      wake();
    }
  };
  channel.on(onReady);
  ably.connection.on(onReady);
  signal.addEventListener(
    "abort",
    () => {
      channel.off(onReady);
      ably.connection.off(onReady);
    },
    { once: true },
  );

  async function writePresence(visible: boolean, owner: AbortSignal) {
    const [result] = await Promise.allSettled([
      visible ? channel.presence.enter() : channel.presence.leave(),
    ]);
    owner.throwIfAborted();
    if (result.status === "rejected") {
      throwIfAbort(result.reason);
      if (isDenied(channel)) {
        return;
      }
      L.warn("foreground presence update failed", {
        visible,
        error: result.reason,
      });
    }
  }

  setLoop(
    async (loopSignal) => {
      // Ably 2.29 drops the implicit attach promise inside presence.enter().
      // Own the first attach and let Ably retry suspended channels.
      if (
        desiredVisible &&
        ably.connection.state === "connected" &&
        (channel.state === "initialized" || channel.state === "detached")
      ) {
        await channel.attach();
        loopSignal.throwIfAborted();
      }
      // Visibility may have changed while the channel was attaching.
      if (
        channel.state === "attached" &&
        lastRequestedVisible !== desiredVisible
      ) {
        lastRequestedVisible = desiredVisible;
        await writePresence(lastRequestedVisible, loopSignal);
        loopSignal.throwIfAborted();
      }
      await change.promise;
      loopSignal.throwIfAborted();
      change = createDeferredPromise<void>(loopSignal);
      return false;
    },
    0,
    signal,
  );
}

// Route subscriptions can outlive their member during a workspace switch.
// Bind them to the same owner as the connection, including startup waiters.
const realtimeSession$ = command(
  ({ get, set }, signal: AbortSignal): Promise<RealtimeSession> => {
    signal.throwIfAborted();

    const initialization = get(realtimeInitialization$);
    if (initialization) {
      return initialization;
    }

    const pendingSubscription = createDeferredPromise<RealtimeSession>(
      { rejection: "owner" },
      signal,
    );
    set(pendingAblySubscriptions$, (prev) => {
      return [...prev, pendingSubscription];
    });

    return pendingSubscription.promise;
  },
);

const internalSetAblyLoop$ = command(
  async (
    { set },
    { scope, topic, loopCommand$, options }: SetAblyLoopArgs,
    signal: AbortSignal,
  ) => {
    const { channels, owner } = await set(realtimeSession$, signal);
    signal.throwIfAborted();
    await set(
      runWithChannel$,
      {
        channel: channels[scope],
        topic,
        action: { kind: "command", command$: loopCommand$ },
        options,
      },
      AbortSignal.any([signal, owner]),
    );
    signal.throwIfAborted();
  },
);

/** Run existing synchronous invalidation commands for every notification. */
export const waitAblyInvalidationLoopUntil$ = command(
  async (
    { set },
    {
      scope,
      topic,
      invalidations,
      reconcile,
      options,
    }: SetAblyInvalidationLoopArgs,
    signal: AbortSignal,
  ) => {
    if (reconcile) {
      // These also work if Ably cannot start.
      const invalidate = () => {
        for (const invalidation$ of invalidations) {
          set(invalidation$);
        }
      };
      window.addEventListener("online", invalidate, { signal });
      document.addEventListener(
        "visibilitychange",
        () => {
          if (document.visibilityState === "visible") {
            invalidate();
          }
        },
        { signal },
      );
    }
    const { channels, owner } = await set(realtimeSession$, signal);
    signal.throwIfAborted();
    await set(
      runWithChannel$,
      {
        channel: channels[scope],
        topic,
        action: { kind: "invalidate", invalidations, reconcile },
        options,
      },
      AbortSignal.any([signal, owner]),
    );
    signal.throwIfAborted();
  },
);

interface SetAblyPresenceLoopArgs extends PresenceTarget {
  readonly loopCommand$: Command<void, [boolean | undefined, AbortSignal]>;
}

const subscribePresence$ = command(
  async ({ set }, args: SetAblyPresenceLoopArgs, parent: AbortSignal) => {
    let subscribed = false;
    using _setup = {
      [Symbol.dispose]() {
        // Unknown is distinct from an empty, synchronized presence set.
        if (!subscribed && !parent.aborted) {
          set(args.loopCommand$, undefined, parent);
        }
      },
    };
    const { presence, owner } = await set(realtimeSession$, parent);
    const signal = AbortSignal.any([parent, owner]);
    signal.throwIfAborted();
    await presence(
      args,
      (online) => {
        set(args.loopCommand$, online, signal);
      },
      signal,
    );
    signal.throwIfAborted();
    subscribed = true;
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
    detach(
      set(internalSetAblyLoop$, args, signal),
      Reason.Daemon,
      "ably subscription",
    );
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
  async ({ set }, args: SetAblyPayloadLoopArgs, signal: AbortSignal) => {
    const listen = await set(openAblyPayloadSubscription$, args, signal);
    await listen();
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
  async ({ set }, args: SetAblyPayloadLoopArgs, signal: AbortSignal) => {
    const listen = await set(openAblyPayloadSubscription$, args, signal);
    signal.throwIfAborted();
    detach(listen(), Reason.Daemon, "ably subscription");
  },
);
