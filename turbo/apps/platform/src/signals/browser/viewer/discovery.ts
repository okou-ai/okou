import { command, computed, state, type Command, type Computed } from "ccstate";
import { createDeferredPromise } from "../../utils.ts";
import { CdpFault, isRecord, isRecoverableReadFailure } from "../cdp/errors.ts";
import { pageTarget, type TargetDirectory } from "../cdp/targets.ts";
import type { CdpEvent } from "../cdp/client.ts";
import type { ViewerSnapshot, ViewerTarget } from "./types.ts";
import type { ViewerIntent } from "./lifecycle.ts";
import {
  currentObservation,
  currentRound,
  type InventoryEvent,
  type InventoryRound,
  type TargetInventory,
  type TargetObservation,
} from "./target-inventory.ts";

interface DiscoveryModel {
  readonly inventoryState$: Computed<TargetInventory>;
  readonly snapshot$: Computed<ViewerSnapshot>;
  readonly intent$: Computed<ViewerIntent>;
  readonly inventory$: Command<TargetInventory, [InventoryEvent]>;
}
interface DiscoveryOptions {
  readonly preferredTargetId: string | null;
  readonly invalidated$: Command<void, [boolean, AbortSignal]>;
  readonly settleInput$: Command<Promise<void>, [AbortSignal]>;
  readonly targetRemoved$: Command<void, [string]>;
  readonly changed$: Command<void, [AbortSignal]>;
  readonly failed$: Command<void, [unknown, AbortSignal]>;
}

type RefreshScope = "all" | "members";

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.dirty$
function createDiscoveryState(model: DiscoveryModel) {
  const dirty$ = state<ReadonlySet<string>>(new Set());
  const fullWanted$ = state(false);
  const refreshScope$ = state<RefreshScope>("all");
  const running$ = state(false);
  const started$ = state(false);
  const closed$ = state(false);
  const initialized$ = state(false);
  const validating$ = state(true);
  const epoch$ = state<number | null>(null);
  const unwatchAbort$ = state<(() => void) | null>(null);
  const listeners$ = state<
    ReadonlySet<(result: PromiseSettledResult<void>) => void>
  >(new Set());
  const active$ = computed((get) => {
    return (
      get(started$) &&
      !get(closed$) &&
      get(epoch$) === get(model.inventoryState$).epoch
    );
  });
  const readable$ = computed((get) => {
    return get(active$) && !get(model.intent$).paused;
  });
  const admitted$ = computed((get) => {
    return (
      get(active$) &&
      get(model.inventoryState$).coverage !== "pending" &&
      !get(validating$)
    );
  });
  const selectedTargetId$ = computed((get) => {
    const id = get(model.snapshot$).selectedTargetId;
    const inventory = get(model.inventoryState$);
    const membership = id ? inventory.entries.get(id)?.membership : null;
    return get(admitted$) &&
      id &&
      membership?.member &&
      (!inventory.round || membership.order >= inventory.round.order)
      ? id
      : null;
  });
  return {
    dirty$,
    fullWanted$,
    refreshScope$,
    running$,
    started$,
    closed$,
    initialized$,
    validating$,
    epoch$,
    unwatchAbort$,
    listeners$,
    active$,
    readable$,
    admitted$,
    selectedTargetId$,
  };
}
type DiscoveryState = ReturnType<typeof createDiscoveryState>;

function createDiscoveryLifecycle(
  nodes: DiscoveryState,
  model: DiscoveryModel,
  options: DiscoveryOptions,
) {
  const {
    closed$,
    unwatchAbort$,
    dirty$,
    fullWanted$,
    epoch$,
    active$,
    admitted$,
    validating$,
  } = nodes;
  const close$ = command(({ get, set }) => {
    if (get(closed$)) {
      return;
    }
    set(closed$, true);
    get(unwatchAbort$)?.();
    set(unwatchAbort$, null);
    set(dirty$, new Set());
    set(fullWanted$, false);
    if (get(model.inventoryState$).epoch === get(epoch$)) {
      set(model.inventory$, { type: "reset" });
    }
  });
  const fail$ = command(({ get, set }, error: unknown, signal: AbortSignal) => {
    if (!get(active$) || signal.aborted) {
      return;
    }
    if (isRecoverableReadFailure(error)) {
      // Failed proof revokes admission, not the healthy transport or epoch.
      set(model.inventory$, { type: "invalidate-round" });
      set(validating$, true);
      set(nodes.refreshScope$, "all");
    } else {
      set(close$);
    }
    set(options.failed$, error, signal);
  });
  const commit$ = command(
    ({ get, set }, event: InventoryEvent, signal: AbortSignal) => {
      set(model.inventory$, event);
      if (event.type === "retired" || event.type === "closed") {
        set(options.targetRemoved$, event.id);
      }
      if (get(admitted$)) {
        set(options.changed$, signal);
      }
    },
  );
  const observe$ = command(
    ({ get, set }, id: string): TargetObservation | null => {
      if (!get(active$)) {
        return null;
      }
      const inventory = set(model.inventory$, { type: "order" });
      const entry = inventory.entries.get(id);
      return entry
        ? {
            id,
            epoch: inventory.epoch,
            generation: entry.generation,
            order: inventory.sequence,
          }
        : null;
    },
  );
  const accepts$ = command(
    ({ get }, observation: TargetObservation, round: InventoryRound | null) => {
      const inventory = get(model.inventoryState$);
      return (
        get(active$) &&
        (round ? currentRound(inventory, round) : !get(validating$)) &&
        currentObservation(inventory, observation)
      );
    },
  );
  const roundCurrent$ = command(({ get }, round: InventoryRound) => {
    return get(active$) && currentRound(get(model.inventoryState$), round);
  });
  const continueRound$ = command(({ get, set }, round: InventoryRound) => {
    if (!set(roundCurrent$, round)) {
      return false;
    }
    if (!get(nodes.readable$)) {
      set(fullWanted$, true);
      return false;
    }
    return true;
  });
  return {
    close$,
    fail$,
    commit$,
    observe$,
    accepts$,
    roundCurrent$,
    continueRound$,
  };
}
type DiscoveryLifecycle = ReturnType<typeof createDiscoveryLifecycle>;

function createMembershipReader(
  directory: TargetDirectory,
  model: DiscoveryModel,
  lifecycle: DiscoveryLifecycle,
) {
  const { observe$, accepts$, commit$ } = lifecycle;
  return command(
    async (
      { get, set },
      id: string,
      round: InventoryRound | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const observation = set(observe$, id);
      if (!observation) {
        return;
      }
      const selection = get(model.intent$).selection;
      const [result] = await Promise.allSettled([
        set(directory.contains$, id, signal),
      ]);
      signal.throwIfAborted();
      // N2: stale generations/rounds lose all authority before error classification.
      if (!set(accepts$, observation, round)) {
        return;
      }
      if (result.status === "rejected") {
        if (
          !(result.reason instanceof CdpFault) ||
          result.reason.kind !== "scope"
        ) {
          throw result.reason;
        }
        if (get(model.snapshot$).selectedTargetId === id) {
          if (get(model.intent$).selection !== selection) {
            return;
          }
          // A scope fault alone cannot distinguish target loss from request failure.
          const resolution = await set(directory.resolve$, id, signal);
          signal.throwIfAborted();
          if (!set(accepts$, observation, round)) {
            return;
          }
          if (resolution.kind === "window-error") {
            throw resolution.error;
          }
          if (get(model.intent$).selection !== selection) {
            return;
          }
          if (resolution.kind === "inventory-error") {
            throw resolution.error;
          }
          if (resolution.kind === "present") {
            throw result.reason;
          }
        }
      }
      // A failed background proof stays hidden, but must be read again on refresh.
      // Only a successful negative lookup proves that a page is foreign.
      set(
        commit$,
        {
          type: "membership",
          observation,
          member: result.status === "fulfilled" ? result.value : null,
        },
        signal,
      );
    },
  );
}
type MembershipReader = ReturnType<typeof createMembershipReader>;

function createMembershipReads(
  directory: TargetDirectory,
  model: DiscoveryModel,
  nodes: DiscoveryState,
  lifecycle: DiscoveryLifecycle,
  options: DiscoveryOptions,
) {
  const readMembership$ = createMembershipReader(directory, model, lifecycle);
  const { initialized$, validating$ } = nodes;
  const { roundCurrent$, continueRound$, commit$ } = lifecycle;
  const readRound$ = command(
    async (
      { get, set },
      round: InventoryRound,
      scope: RefreshScope,
      signal: AbortSignal,
    ): Promise<void> => {
      await set(directory.assertWindow$, signal);
      signal.throwIfAborted();
      if (!set(continueRound$, round)) {
        return;
      }
      if (scope === "members") {
        await set(options.settleInput$, signal);
        signal.throwIfAborted();
        if (!set(continueRound$, round)) {
          return;
        }
      }
      if (!get(initialized$)) {
        const pages = await set(directory.read$, signal);
        signal.throwIfAborted();
        if (!set(continueRound$, round)) {
          return;
        }
        set(commit$, { type: "listed", round, targets: pages }, signal);
        set(initialized$, true);
      }
      const selected =
        get(model.snapshot$).selectedTargetId ?? options.preferredTargetId;
      const ids = [...get(model.inventoryState$).entries]
        .filter(([, entry]) => {
          // Create/remove cannot move a surviving foreign page into this window.
          // Moves/replacements and cold or failed discovery always recheck all.
          return (
            entry && (scope === "all" || entry.membership?.member !== false)
          );
        })
        .map(([id]) => {
          return id;
        })
        .sort((a, b) => {
          return Number(b === selected) - Number(a === selected);
        });
      for (let offset = 0; offset < ids.length;) {
        if (!set(continueRound$, round)) {
          return;
        }
        // An established selection's proof must not wait for a background read.
        const size =
          scope === "members" && offset === 0 && ids[0] === selected ? 1 : 4;
        const batch = ids.slice(offset, offset + size);
        offset += batch.length;
        const results = await Promise.allSettled(
          batch.map((id) => {
            return set(readMembership$, id, round, signal);
          }),
        );
        signal.throwIfAborted();
        if (!set(roundCurrent$, round)) {
          return;
        }
        const rejected = results.find((result) => {
          return result.status === "rejected";
        });
        if (rejected?.status === "rejected") {
          throw rejected.reason;
        }
        if (!set(continueRound$, round)) {
          return;
        }
        const inventory = get(model.inventoryState$);
        if (
          (inventory.coverage === "pending" || scope === "members") &&
          batch.some((id) => {
            const entry = inventory.entries.get(id);
            return (
              entry?.target &&
              entry.membership?.member &&
              entry.membership.order >= round.order &&
              (scope === "all" || !selected || id === selected)
            );
          })
        ) {
          // Admit only proven pages; the same bounded scan fills the remaining tabs.
          set(model.inventory$, { type: "admit-round", round });
          set(validating$, false);
          set(options.changed$, signal);
        }
      }
      if (!set(continueRound$, round)) {
        return;
      }
      set(model.inventory$, { type: "complete-round", round });
      set(validating$, false);
      set(options.changed$, signal);
    },
  );
  const readFull$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const round = set(model.inventory$, { type: "begin-round" }).round!;
      const [result] = await Promise.allSettled([
        set(readRound$, round, get(nodes.refreshScope$), signal),
      ]);
      signal.throwIfAborted();
      // Completion clears the round; only a still-current failed round may fail discovery.
      if (result.status === "rejected" && set(roundCurrent$, round)) {
        throw result.reason;
      }
    },
  );
  return { readMembership$, readFull$ };
}

function createDrainObservation(nodes: DiscoveryState) {
  const { running$, listeners$ } = nodes;
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    if (!get(running$)) {
      return;
    }
    const event = createDeferredPromise<void>(signal);
    const listener = (result: PromiseSettledResult<void>) => {
      if (event.settled()) {
        return;
      }
      if (result.status === "fulfilled") {
        event.resolve();
      } else {
        event.reject(result.reason);
      }
    };
    set(listeners$, new Set(get(listeners$)).add(listener));
    using _listener = {
      [Symbol.dispose]: () => {
        const listeners = new Set(get(listeners$));
        listeners.delete(listener);
        set(listeners$, listeners);
      },
    };
    await event.promise;
    signal.throwIfAborted();
  });
}

function createDiscoveryDrain(
  nodes: DiscoveryState,
  lifecycle: DiscoveryLifecycle,
  readFull$: Command<Promise<void>, [AbortSignal]>,
  readMembership$: MembershipReader,
  waitForDrain$: Command<Promise<void>, [AbortSignal]>,
) {
  const { readable$, fullWanted$, dirty$, running$, listeners$ } = nodes;
  const readWanted$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      while (get(readable$) && (get(fullWanted$) || get(dirty$).size)) {
        signal.throwIfAborted();
        if (get(fullWanted$)) {
          set(fullWanted$, false);
          await set(readFull$, signal);
        } else {
          const dirty = new Set(get(dirty$));
          const ids = [...dirty].slice(0, 4);
          for (const id of ids) {
            dirty.delete(id);
          }
          set(dirty$, dirty);
          await Promise.all(
            ids.map((id) => {
              return set(readMembership$, id, null, signal);
            }),
          );
          signal.throwIfAborted();
        }
      }
    },
  );
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    if (!get(readable$)) {
      return;
    }
    while (get(running$)) {
      await set(waitForDrain$, signal);
      signal.throwIfAborted();
    }
    if (!get(readable$)) {
      return;
    }
    set(running$, true);
    let result: PromiseSettledResult<void> | null = null;
    using _drain = {
      [Symbol.dispose]: () => {
        // Settle original-wire observers even when cancellation exits this command.
        set(running$, false);
        const listeners = get(listeners$);
        set(listeners$, new Set());
        const completion: PromiseSettledResult<void> = result ?? {
          status: "rejected",
          reason: signal.reason,
        };
        for (const listener of listeners) {
          listener(completion);
        }
      },
    };
    [result] = await Promise.allSettled([set(readWanted$, signal)]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      set(lifecycle.fail$, result.reason, signal);
      throw result.reason;
    }
  });
}

function createDiscoveryRefresh(
  nodes: DiscoveryState,
  model: DiscoveryModel,
  options: DiscoveryOptions,
  drain$: Command<Promise<void>, [AbortSignal]>,
  scope: RefreshScope,
) {
  const { active$, validating$, fullWanted$, refreshScope$ } = nodes;
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    if (!get(active$)) {
      return;
    }
    // A weaker notification cannot downgrade an unfinished full proof.
    const narrow =
      scope === "members" &&
      (get(model.inventoryState$).coverage === "complete" ||
        get(refreshScope$) === "members");
    set(refreshScope$, narrow ? "members" : "all");
    set(model.inventory$, { type: "invalidate-round" });
    set(validating$, true);
    set(options.invalidated$, narrow, signal);
    if (!get(active$)) {
      return;
    }
    set(fullWanted$, true);
    await set(drain$, signal);
  });
}

function createDiscoveryStart(
  nodes: DiscoveryState,
  model: DiscoveryModel,
  lifecycle: DiscoveryLifecycle,
  refresh$: Command<Promise<void>, [AbortSignal]>,
  waitForDrain$: Command<Promise<void>, [AbortSignal]>,
) {
  const { closed$, started$, epoch$, unwatchAbort$ } = nodes;
  return command(async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    if (get(closed$)) {
      throw new CdpFault("connection", "Target discovery is closed.");
    }
    if (get(started$)) {
      await set(waitForDrain$, signal);
      return;
    }
    set(started$, true);
    set(epoch$, set(model.inventory$, { type: "reset" }).epoch);
    const abort = () => {
      set(lifecycle.close$);
    };
    signal.addEventListener("abort", abort, { once: true });
    set(unwatchAbort$, () => {
      return () => {
        signal.removeEventListener("abort", abort);
      };
    });
    await set(refresh$, signal);
  });
}

function createDiscoveryTargets(
  nodes: DiscoveryState,
  model: DiscoveryModel,
  lifecycle: DiscoveryLifecycle,
) {
  const { active$, dirty$, validating$, fullWanted$ } = nodes;
  const removed$ = command(
    (
      { get, set },
      id: string,
      type: "closed" | "retired",
      signal: AbortSignal,
    ): void => {
      signal.throwIfAborted();
      if (!get(active$)) {
        return;
      }
      const dirty = new Set(get(dirty$));
      dirty.delete(id);
      set(dirty$, dirty);
      set(lifecycle.commit$, { type, id }, signal);
    },
  );
  const isClosed$ = command(({ get }, id: string) => {
    return get(active$) && get(model.inventoryState$).entries.get(id) === null;
  });
  const beginCreation$ = command(
    ({ get, set }, id: string): TargetObservation => {
      if (!get(active$)) {
        throw new CdpFault("tab", "The tab action is no longer current.");
      }
      if (set(isClosed$, id)) {
        throw new DOMException("The browser target was removed.", "AbortError");
      }
      const inventory = set(model.inventory$, { type: "begin-creation", id });
      return {
        id,
        epoch: inventory.epoch,
        generation: inventory.entries.get(id)!.generation,
        order: inventory.sequence,
      };
    },
  );
  const creationMembership$ = command(
    ({ get }, observation: TargetObservation) => {
      const inventory = get(model.inventoryState$);
      const entry = inventory.entries.get(observation.id);
      if (
        inventory.epoch !== observation.epoch ||
        entry?.generation !== observation.generation
      ) {
        return "retired";
      }
      return entry.membership?.member ?? null;
    },
  );
  const created$ = command(
    (
      { get, set },
      target: ViewerTarget,
      observation: TargetObservation,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (
        !get(active$) ||
        set(creationMembership$, observation) === "retired"
      ) {
        return;
      }
      const dirty = new Set(get(dirty$));
      dirty.delete(target.id);
      set(dirty$, dirty);
      const scanning = get(model.inventoryState$).round !== null;
      set(lifecycle.commit$, { type: "created", target, observation }, signal);
      if (get(validating$) || scanning) {
        set(fullWanted$, true);
      }
    },
  );
  return { removed$, isClosed$, beginCreation$, created$, creationMembership$ };
}

function createDiscoveryEvents(
  nodes: DiscoveryState,
  model: DiscoveryModel,
  lifecycle: DiscoveryLifecycle,
  removed$: ReturnType<typeof createDiscoveryTargets>["removed$"],
  drain$: Command<Promise<void>, [AbortSignal]>,
) {
  const { active$, dirty$ } = nodes;
  const refreshTarget$ = command(
    async ({ get, set }, id: string, signal: AbortSignal) => {
      set(dirty$, new Set(get(dirty$)).add(id));
      await set(drain$, signal);
    },
  );
  const event$ = command(
    async (
      { get, set },
      event: CdpEvent,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (!get(active$) || event.sessionId !== undefined) {
        return;
      }
      const info = event.params.targetInfo;
      const id =
        event.method === "Target.targetDestroyed"
          ? event.params.targetId
          : isRecord(info)
            ? info.targetId
            : undefined;
      if (typeof id !== "string" || !id) {
        return;
      }
      const target =
        event.method === "Target.targetDestroyed" ? null : pageTarget(info);
      const inventory = get(model.inventoryState$);
      const entry = inventory.entries.get(id);
      if (entry === null && event.method !== "Target.targetDestroyed") {
        return;
      }
      if (!target) {
        if (entry === undefined && !inventory.round) {
          return;
        }
        set(removed$, id, "retired", signal);
      } else {
        set(lifecycle.commit$, { type: "metadata", target }, signal);
        if (!entry) {
          await set(refreshTarget$, id, signal);
        }
      }
    },
  );
  return { event$, refreshTarget$ };
}

/** One cold snapshot, owning target events, and bounded native invalidations. */
export function createTargetDiscovery(
  directory: TargetDirectory,
  model: DiscoveryModel,
  options: DiscoveryOptions,
) {
  const nodes = createDiscoveryState(model);
  const lifecycle = createDiscoveryLifecycle(nodes, model, options);
  const { readMembership$, readFull$ } = createMembershipReads(
    directory,
    model,
    nodes,
    lifecycle,
    options,
  );
  const waitForDrain$ = createDrainObservation(nodes);
  const drain$ = createDiscoveryDrain(
    nodes,
    lifecycle,
    readFull$,
    readMembership$,
    waitForDrain$,
  );
  const refresh$ = createDiscoveryRefresh(nodes, model, options, drain$, "all");
  const refreshMembers$ = createDiscoveryRefresh(
    nodes,
    model,
    options,
    drain$,
    "members",
  );
  const start$ = createDiscoveryStart(
    nodes,
    model,
    lifecycle,
    refresh$,
    waitForDrain$,
  );
  const readComplete$ = command(async ({ get, set }, signal: AbortSignal) => {
    await set(start$, signal);
    // A concurrent invalidation can start another drain before an observer resumes.
    while (get(nodes.running$)) {
      await set(waitForDrain$, signal);
    }
    signal.throwIfAborted();
    if (get(model.intent$).paused) {
      throw new DOMException(
        "The browser operation was cancelled.",
        "AbortError",
      );
    }
    const snapshot = get(model.snapshot$);
    const inventory = snapshot.inventory;
    if (!get(nodes.admitted$) || inventory.status !== "complete") {
      throw new CdpFault(
        "protocol",
        "Browser target inventory is not complete.",
      );
    }
    return { ...snapshot, inventory };
  });
  const targets = createDiscoveryTargets(nodes, model, lifecycle);
  const events = createDiscoveryEvents(
    nodes,
    model,
    lifecycle,
    targets.removed$,
    drain$,
  );
  // When a second notification overtakes the foreground read, the latest
  // discovery round already covers it and any further window changes.
  const currentMember$ = command(
    async ({ get, set }, id: string, signal: AbortSignal) => {
      await set(readComplete$, signal);
      const entry = get(model.inventoryState$).entries.get(id);
      if (!entry) {
        throw new DOMException("The browser target was removed.", "AbortError");
      }
      const member = entry.membership?.member;
      if (typeof member !== "boolean") {
        throw new CdpFault("scope", "Window membership could not be verified.");
      }
      return member;
    },
  );
  // A foreground lookup must not hide the tab (and its error) on failure.
  const renewMember$ = command(
    ({ get, set }, targetId: string, signal: AbortSignal) => {
      if (!get(model.inventoryState$).entries.get(targetId)) {
        throw new DOMException("The browser target was removed.", "AbortError");
      }
      return set(
        directory.contains$,
        { targetId, onChange: currentMember$ },
        signal,
      );
    },
  );
  const assertTabMember$ = command(
    ({ set }, targetId: string, signal: AbortSignal) => {
      return set(
        directory.assertMember$,
        { targetId, onChange: renewMember$ },
        signal,
      );
    },
  );
  return {
    active$: nodes.active$,
    admitted$: nodes.admitted$,
    assertTabMember$,
    selectedTargetId$: nodes.selectedTargetId$,
    start$,
    readComplete$,
    refresh$,
    refreshMembers$,
    resume$: drain$,
    ...targets,
    ...events,
    close$: lifecycle.close$,
  };
}
