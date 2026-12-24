import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type { OkouBrowserClient } from "@okouai/browser-extension-client";
import { isAbortError, resetSignal } from "../../utils.ts";
import type { CdpClient } from "../cdp/client.ts";
import { CdpFault } from "../cdp/errors.ts";
import { pageTarget } from "../cdp/targets.ts";
import { CreatedTabFault, createTabCreation } from "../cdp/tabs.ts";
import type { createTargetDiscovery } from "./discovery.ts";
import type { ViewerSignals } from "./model.ts";
import type { ViewerTarget } from "./types.ts";

export interface TabDependencies {
  readonly canRetryDiscovery$: Computed<boolean>;
  readonly retryDiscovery$: Command<Promise<void>, [AbortSignal]>;
  readonly discoveryChanged$: Command<void, [AbortSignal]>;
  readonly discovery$: Computed<ReturnType<
    typeof createTargetDiscovery
  > | null>;
  readonly canCreate$: Computed<boolean>;
  readonly selectTab$: Command<Promise<void>, [string, AbortSignal]>;
  readonly restoreSelection$: Command<Promise<void>, [AbortSignal]>;
}

interface TabContext {
  readonly model: ViewerSignals;
  readonly windowId: number;
  readonly clientState$: State<CdpClient | null>;
  readonly nativeState$: State<OkouBrowserClient | null>;
  readonly available$: Computed<boolean>;
  readonly assertAvailable$: Command<void, [AbortSignal]>;
  readonly targetRevision$: State<number>;
}

interface TabClose {
  // Keep the original neighbors until destruction or a successful close reply.
  readonly preceding: ReadonlySet<string>;
  readonly phase: "checking" | "protecting" | "sent";
}

type ClosingTargets = ReadonlyMap<string, TabClose>;
interface TabOpening {
  readonly candidate$: State<string | undefined>;
  readonly reset$?: ReturnType<typeof resetSignal>;
}

interface TabCreation {
  readonly selection: object;
}

interface PendingCreation {
  readonly request: TabCreation;
  readonly candidate$: State<string | undefined>;
  readonly closeRequests: ReadonlySet<string>;
}

interface TabActions extends TabContext {
  readonly links$: Computed<TabDependencies>;
  readonly creationOwner$: State<PendingCreation | null>;
  readonly isCurrentCreation$: Command<boolean, [TabCreation, string?]>;
  readonly resetSwitch$: ReturnType<typeof resetSignal>;
  readonly resetPreparation$: Computed<ReturnType<typeof resetSignal> | null>;
  readonly cancelSwitch$: Command<void, []>;
  readonly closingTargets$: State<ClosingTargets>;
  readonly tabs: ReturnType<typeof createWindowTabs>;
}

function cancelled(): DOMException {
  return new DOMException("The browser operation was cancelled.", "AbortError");
}

function predecessorsBeforeClose(
  targets: readonly ViewerTarget[],
  targetId: string,
) {
  const preceding = new Set<string>();
  for (const target of targets) {
    if (target.id === targetId) {
      return preceding;
    }
    preceding.add(target.id);
  }
  throw new CdpFault(
    "target-unavailable",
    "The tab is no longer available in this scope.",
  );
}

function createWindowTabs(
  model: ViewerSignals,
  creation$: Computed<ReturnType<typeof createTabCreation> | null>,
  closingTargets$: State<ClosingTargets>,
) {
  const openings$ = state<ReadonlyMap<TabOpening, ReadonlySet<string>>>(
    new Map(),
  );
  // The marker can identify a temporary page before native create replies.
  // Until it is unique, only previously known or confirmed pages are safe.
  const selectableTabIds$ = computed((get): ReadonlySet<string> => {
    const openings = [...get(openings$)].map(([{ candidate$ }, known]) => {
      return { candidate: get(candidate$), known };
    });
    const closing = get(closingTargets$);
    const ids = new Set<string>();
    for (const { id } of get(model.targets$)) {
      if (
        closing.get(id)?.phase !== "sent" &&
        openings.every(({ candidate, known }) => {
          return candidate ? id !== candidate : known.has(id);
        })
      ) {
        ids.add(id);
      }
    }
    return ids;
  });
  const firstSelectableTabId$ = computed((get) => {
    return get(selectableTabIds$).values().next().value;
  });
  const selectionAfterLoss$ = command(({ get }, targetId: string) => {
    const close = get(closingTargets$).get(targetId);
    if (!close) {
      return null;
    }
    // Prefer the first surviving right neighbor, then the nearest left one.
    let next = null;
    for (const id of get(selectableTabIds$)) {
      next = id;
      if (!close.preceding.has(id)) {
        break;
      }
    }
    return { next };
  });
  const hasSurvivor$ = command(({ get }, targetId: string) => {
    const closing = get(closingTargets$);
    for (const id of get(selectableTabIds$)) {
      const close = closing.get(id);
      // Only the close responsible for preparing a replacement can keep
      // this window open for a sibling while both checks are pending.
      if (id !== targetId && (!close || close.phase === "protecting")) {
        return true;
      }
    }
    return false;
  });
  const cancelOpenings$ = command(({ get, set }, removedId?: string) => {
    for (const opening of get(openings$).keys()) {
      if (
        opening.reset$ &&
        (removedId === undefined || get(opening.candidate$) === removedId)
      ) {
        set(opening.reset$);
      }
    }
  });
  const open$ = command(
    async ({ get, set }, opening: TabOpening, signal: AbortSignal) => {
      // Known identities predate this opening even before membership settles.
      // Close decisions still require their current authoritative scope proof.
      const existing = get(model.knownTargetIds$);
      set(openings$, new Map(get(openings$)).set(opening, existing));
      let confirmed: string | null = null;
      using _opening = {
        [Symbol.dispose]: () => {
          const openings = new Map(get(openings$));
          openings.delete(opening);
          // Other pending creations can trust this page even without a unique marker.
          if (confirmed) {
            for (const [other, known] of openings) {
              openings.set(other, new Set(known).add(confirmed));
            }
          }
          set(openings$, openings);
        },
      };
      confirmed = await set(
        get(creation$)!.open$,
        (id) => {
          set(opening.candidate$, id);
        },
        opening.reset$ ? set(opening.reset$, signal) : signal,
      );
      return confirmed;
    },
  );
  return {
    open$,
    cancelOpenings$,
    selectableTabIds$,
    firstSelectableTabId$,
    selectionAfterLoss$,
    hasSurvivor$,
  };
}

function createTabPublication(context: TabActions) {
  const {
    links$,
    model,
    clientState$,
    creationOwner$,
    isCurrentCreation$,
    targetRevision$,
  } = context;
  return command(
    async (
      { get, set },
      createdId: string,
      creation: TabCreation,
      signal: AbortSignal,
    ): Promise<string> => {
      const assertCurrent = () => {
        if (!set(isCurrentCreation$, creation, createdId)) {
          throw cancelled();
        }
      };
      signal.throwIfAborted();
      assertCurrent();
      const client = get(clientState$)!;
      const discovery = get(get(links$).discovery$)!;
      const observation = set(discovery.beginCreation$, createdId);
      const [reply] = await Promise.allSettled([
        client.request(
          "Target.getTargetInfo",
          { targetId: createdId },
          undefined,
          undefined,
          signal,
        ),
      ]);
      signal.throwIfAborted();
      assertCurrent();
      if (set(discovery.creationMembership$, observation) === "retired") {
        throw cancelled();
      }
      if (reply.status === "rejected") {
        throw reply.reason;
      }
      const created = pageTarget(reply.value.targetInfo);
      if (
        !created ||
        created.id !== createdId ||
        reply.value.targetInfo.url !== "about:blank"
      ) {
        throw new CdpFault(
          "tab",
          "The new tab is no longer available in this scope.",
        );
      }
      set(discovery.created$, created, observation, client.signal);
      await set(discovery.refresh$, client.signal);
      signal.throwIfAborted();
      assertCurrent();
      let member = set(discovery.creationMembership$, observation);
      if (member === null) {
        // Only an inconclusive background lookup warrants a second read.
        await set(discovery.refreshTarget$, createdId, client.signal);
        signal.throwIfAborted();
        assertCurrent();
        member = set(discovery.creationMembership$, observation);
      }
      if (member !== true) {
        if (member === "retired") {
          throw cancelled();
        }
        if (member === null) {
          throw new CdpFault(
            "scope",
            "Window membership could not be verified for the new tab.",
          );
        }
        throw new CdpFault(
          "target-unavailable",
          "The new tab is no longer available in this scope.",
        );
      }
      // Only a verified handoff takes over from the pending creation.
      set(creationOwner$, null);
      set(targetRevision$, (value) => {
        return value + 1;
      });
      set(model.adoptAddressCreation$, creation, createdId);
      await set(get(links$).selectTab$, createdId, signal);
      return createdId;
    },
  );
}

function createCreationResumption(context: TabActions) {
  const { links$, creationOwner$, isCurrentCreation$, clientState$ } = context;
  return command(
    async ({ get, set }, creation: TabCreation, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!set(isCurrentCreation$, creation)) {
        return;
      }
      // A failed open can invalidate the previous page. Refresh on the
      // original wire and restore only if the same user choice still owns it.
      const discovery = get(get(links$).discovery$)!;
      await set(discovery.refresh$, get(clientState$)!.signal);
      signal.throwIfAborted();
      if (set(isCurrentCreation$, creation)) {
        set(creationOwner$, null);
        await set(get(links$).restoreSelection$, signal);
      }
    },
  );
}

function createTabCreationGraph(context: TabActions) {
  const {
    links$,
    model,
    resetSwitch$,
    resetPreparation$,
    clientState$,
    creationOwner$,
    assertAvailable$,
    tabs,
  } = context;
  const publish$ = createTabPublication(context);
  const resume$ = createCreationResumption(context);
  const creatingTab$ = computed((get) => {
    return get(creationOwner$) !== null;
  });
  const createTab$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<string> => {
      set(assertAvailable$, signal);
      if (!get(get(links$).canCreate$)) {
        throw cancelled();
      }
      const client = get(clientState$)!;
      const control = AbortSignal.any([client.signal, signal]);
      const operation = set(resetSwitch$, control);
      // Keep the marker identity through publication, after open$ has settled.
      const candidate$ = state<string | undefined>(undefined);
      const creation = { selection: get(model.intent$).selection };
      set(creationOwner$, {
        request: creation,
        candidate$,
        closeRequests: new Set<string>(),
      });
      set(model.beginAddressCreation$, creation);
      using _creation = {
        [Symbol.dispose]: () => {
          set(model.cancelAddressCreation$, creation);
          const deferred = get(creationOwner$)?.request === creation;
          if (deferred) {
            set(creationOwner$, null);
          }
          // Discovery defers attachment during creation. The selected tab can
          // lose its session without losing its ID, or disappear altogether.
          if (
            (deferred || !get(model.selectedTabId$)) &&
            get(model.inventory$).status === "complete"
          ) {
            set(get(links$).discoveryChanged$, client.signal);
          }
        },
      };
      const [opened] = await Promise.allSettled([
        set(
          tabs.open$,
          { candidate$, reset$: get(resetPreparation$)! },
          control,
        ),
      ]);
      if (signal.aborted) {
        if (opened.status === "fulfilled") {
          throw new CreatedTabFault(opened.value, cancelled());
        }
        throw opened.reason instanceof CreatedTabFault
          ? opened.reason
          : cancelled();
      }
      if (opened.status === "rejected") {
        const [resumed] = await Promise.allSettled([
          set(resume$, creation, signal),
        ]);
        signal.throwIfAborted();
        if (resumed.status === "rejected" && isAbortError(resumed.reason)) {
          throw resumed.reason;
        }
        throw opened.reason;
      }
      // Once the tab exists, an interrupted handoff must preserve its identity.
      const createdId = opened.value;
      const [published] = await Promise.allSettled([
        set(publish$, createdId, creation, operation),
      ]);
      if (signal.aborted) {
        throw new CreatedTabFault(createdId, cancelled());
      }
      if (published.status === "rejected") {
        if (
          isAbortError(published.reason) ||
          published.reason instanceof CreatedTabFault
        ) {
          throw published.reason;
        }
        throw new CreatedTabFault(createdId, published.reason);
      }
      return published.value;
    },
  );
  return { createTab$, creatingTab$ };
}

function createReplacementGraph(context: TabActions) {
  const { links$, assertAvailable$, clientState$, model, tabs } = context;
  // A failed background lookup hides the blank. Reuse it on the next close
  // instead of opening a second one while its membership is still unknown.
  const replacement$ = state<string | null>(null);
  const unverified$ = computed((get) => {
    const id = get(replacement$);
    return id &&
      get(model.inventoryState$).entries.get(id)?.membership?.member === null
      ? id
      : null;
  });
  const confirmReplacement$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      const id = get(unverified$);
      if (!id) {
        return;
      }
      set(assertAvailable$, signal);
      const discovery = get(get(links$).discovery$)!;
      await set(discovery.refreshTarget$, id, get(clientState$)!.signal);
      signal.throwIfAborted();
      if (get(unverified$) === id) {
        throw new CdpFault(
          "scope",
          "Window membership could not be verified for the new tab.",
        );
      }
    },
  );
  const openReplacement$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      const discovery = get(get(links$).discovery$)!;
      const client = get(clientState$)!;
      const candidate$ = state<string | undefined>(undefined);
      const id = await set(tabs.open$, { candidate$ }, signal);
      set(replacement$, id);
      // The inventory is shared even if this close loses control.
      await set(discovery.refresh$, client.signal);
      signal.throwIfAborted();
      await set(confirmReplacement$, signal);
    },
  );
  return { confirmReplacement$, openReplacement$ };
}

function createCloseDispatch(context: TabActions) {
  const { links$, model, clientState$, targetRevision$, assertAvailable$ } =
    context;
  return command(
    async (
      { get, set },
      targetId: string,
      generation: number,
      signal: AbortSignal,
    ) => {
      const client = get(clientState$)!;
      const discovery = get(get(links$).discovery$)!;
      const [receipt] = await Promise.allSettled([
        client.request(
          "Target.closeTarget",
          { targetId },
          undefined,
          undefined,
          signal,
        ),
      ]);
      signal.throwIfAborted();
      // Destruction can settle the close before either wire reply.
      if (
        get(model.inventoryState$).entries.get(targetId)?.generation !==
        generation
      ) {
        set(assertAvailable$, signal);
        return;
      }
      if (receipt.status === "rejected") {
        throw receipt.reason;
      }
      if (!receipt.value.success) {
        throw new CdpFault("tab", "The browser did not close the tab.");
      }
      // Like targetDestroyed, a confirmed close updates discovery even while paused.
      set(targetRevision$, (value) => {
        return value + 1;
      });
      set(discovery.removed$, targetId, "closed", client.signal);
      set(assertAvailable$, signal);
    },
  );
}

function createCloseChecks(context: TabActions) {
  const { clientState$, closingTargets$, assertAvailable$ } = context;
  // Concurrent closes share the same control lifetime until dispatch.
  const resetChecks$ = resetSignal();
  const checks$ = state<{ client: CdpClient; signal: AbortSignal } | null>(
    null,
  );
  const beginChecks$ = command(({ get, set }, signal: AbortSignal) => {
    set(assertAvailable$, signal);
    const client = get(clientState$)!;
    let checks = get(checks$);
    if (checks?.client !== client) {
      checks = { client, signal: set(resetChecks$, client.signal) };
      set(checks$, checks);
    }
    return AbortSignal.any([checks.signal, signal]);
  });
  const cancelChecks$ = command(({ get, set }) => {
    if (!get(checks$)) {
      return;
    }
    set(checks$, null);
    set(resetChecks$);
    // Native creation can still be awaiting its cleanup receipt.
    const closing = get(closingTargets$);
    const sent = [...closing].filter(([, close]) => {
      return close.phase === "sent";
    });
    if (sent.length !== closing.size) {
      set(closingTargets$, new Map(sent));
    }
  });
  return { beginChecks$, cancelChecks$ };
}

function createTabClosingGraph(context: TabActions) {
  const { links$, model, clientState$, closingTargets$, assertAvailable$ } =
    context;
  const sendClose$ = createCloseDispatch(context);
  const { beginChecks$, cancelChecks$ } = createCloseChecks(context);
  const { confirmReplacement$, openReplacement$ } =
    createReplacementGraph(context);
  const closeTab$ = command(
    async (
      { get, set },
      targetId: string,
      viewSignal: AbortSignal,
    ): Promise<void> => {
      const checking = set(beginChecks$, viewSignal);
      const target = get(model.inventoryState$).entries.get(targetId);
      if (!target) {
        throw cancelled();
      }
      // A close can start and even be refused before New tab learns its ID.
      // Record the user's choice before waiting for the window inventory.
      const creation = get(context.creationOwner$);
      if (creation && get(creation.candidate$) === targetId) {
        // A refusal must leave a usable blank. Only abandon the switch here.
        set(context.cancelSwitch$);
      } else if (creation) {
        set(context.creationOwner$, {
          ...creation,
          closeRequests: new Set(creation.closeRequests).add(targetId),
        });
      }
      const assertCurrent = () => {
        set(assertAvailable$, checking);
        const current = get(model.inventoryState$).entries.get(targetId);
        if (
          current?.generation !== target.generation ||
          !current.membership?.member
        ) {
          throw cancelled();
        }
      };
      // Input can be ready before the inventory is complete. Revalidate a failed
      // read or join the current scan before counting survivors for a close.
      const discovery = get(get(links$).discovery$)!;
      const client = get(clientState$)!;
      if (get(get(links$).canRetryDiscovery$)) {
        await set(get(links$).retryDiscovery$, client.signal);
        checking.throwIfAborted();
      }
      // A sibling can invalidate the inventory as a scan finishes. Count and
      // act in the same turn, whether reserving, opening or sending the close.
      const withWindow = async <T>(decide: (hasSurvivor: boolean) => T) => {
        while (get(model.inventory$).status !== "complete") {
          await set(discovery.readComplete$, checking);
        }
        assertCurrent();
        return decide(set(context.tabs.hasSurvivor$, targetId));
      };
      const verify = async () => {
        assertCurrent();
        const [proof] = await Promise.allSettled([
          set(discovery.assertTabMember$, targetId, checking),
        ]);
        // Removal or loss of control supersedes a failed lookup too.
        assertCurrent();
        if (proof.status === "rejected") {
          throw proof.reason;
        }
      };
      const reserve = (close: TabClose) => {
        set(
          closingTargets$,
          new Map(get(closingTargets$)).set(targetId, close),
        );
        return close;
      };
      let reservation = await withWindow((hasSurvivor) => {
        // A tab can disappear and regain window membership before the wire
        // replies. Never let another close replace its reservation.
        if (get(closingTargets$).has(targetId)) {
          throw cancelled();
        }
        return reserve({
          preceding: predecessorsBeforeClose(get(model.targets$), targetId),
          phase: hasSurvivor ? "checking" : "protecting",
        });
      });
      using _closing = {
        [Symbol.dispose]: () => {
          // A refresh can defer the removal event. Resolve its neighbor while
          // the close still owns the order. On refusal, first restore input.
          const removed = !get(model.inventoryState$).entries.get(targetId);
          const changed$ = get(links$).discoveryChanged$;
          if (removed) {
            set(changed$, client.signal);
          }
          // Cleanup can make a page selectable even after cancellation.
          // Reconcile it without releasing a newer close on the same tab.
          const closing = get(closingTargets$);
          if (closing.get(targetId) === reservation) {
            const remaining = new Map(closing);
            remaining.delete(targetId);
            set(closingTargets$, remaining);
          }
          if (!removed) {
            set(changed$, client.signal);
          }
        },
      };
      await verify();
      if (reservation.phase === "protecting") {
        await set(confirmReplacement$, checking);
        await withWindow((hasSurvivor) => {
          return hasSurvivor ? undefined : set(openReplacement$, checking);
        });
        await verify();
      }
      await withWindow((hasSurvivor) => {
        if (!hasSurvivor) {
          throw cancelled();
        }
        // From dispatch onward only the original view owns the receipt.
        reservation = reserve({ ...reservation, phase: "sent" });
        return set(sendClose$, targetId, target.generation, viewSignal);
      });
    },
  );
  return { closeTab$, cancelChecks$ };
}

export function createTabLifecycle(
  context: TabContext,
  links$: Computed<TabDependencies>,
) {
  const { model, clientState$, nativeState$, assertAvailable$, windowId } =
    context;
  const closingTargets$ = state<ClosingTargets>(new Map());
  const creationOwner$ = state<PendingCreation | null>(null);
  // A refused close can leave the blank preparing after its switch ends.
  // Give each request its own lifetime, including across another New tab.
  const request$ = computed((get) => {
    return get(creationOwner$)?.request;
  });
  const resetPreparation$ = computed((get) => {
    return get(request$) ? resetSignal() : null;
  });
  const isCurrentCreation$ = command(
    ({ get }, request: TabCreation, createdId?: string) => {
      const current = get(creationOwner$);
      return (
        current?.request === request &&
        get(context.available$) &&
        request.selection === get(model.intent$).selection &&
        (createdId === undefined || !current.closeRequests.has(createdId))
      );
    },
  );
  const resetSwitch$ = resetSignal();
  const cancelSwitch$ = command(({ get, set }) => {
    const creation = get(creationOwner$)?.request;
    if (!creation) {
      return;
    }
    set(resetSwitch$);
    set(creationOwner$, null);
    set(model.cancelAddressCreation$, creation);
  });
  const creation$ = computed((get) => {
    const client = get(clientState$);
    const discovery = get(get(links$).discovery$);
    const native = get(nativeState$);
    return client && discovery && native
      ? createTabCreation(client, {
          native,
          windowId,
          isClosed$: discovery.isClosed$,
          assertAvailable$,
          assertMember$: discovery.assertTabMember$,
        })
      : null;
  });
  const tabs = createWindowTabs(model, creation$, closingTargets$);
  const cancelCreation$ = command(({ get, set }, removedId?: string) => {
    const creation = get(creationOwner$);
    if (removedId !== undefined) {
      set(tabs.cancelOpenings$, removedId);
      if (!creation || get(creation.candidate$) !== removedId) {
        return;
      }
    } else if (creation) {
      set(get(resetPreparation$)!);
    }
    set(cancelSwitch$);
  });
  const actions: TabActions = {
    ...context,
    links$,
    resetSwitch$,
    resetPreparation$,
    cancelSwitch$,
    creationOwner$,
    isCurrentCreation$,
    closingTargets$,
    tabs,
  };
  const { closeTab$, cancelChecks$ } = createTabClosingGraph(actions);
  const revokeTabAdmission$ = command(({ set }) => {
    set(cancelChecks$);
    set(tabs.cancelOpenings$);
    set(cancelSwitch$);
  });
  const isCloseSent$ = command(({ get }, targetId: string) => {
    return get(closingTargets$).get(targetId)?.phase === "sent";
  });
  return {
    ...createTabCreationGraph(actions),
    closeTab$,
    cancelCreation$,
    revokeTabAdmission$,
    isCloseSent$,
    selectableTabIds$: tabs.selectableTabIds$,
    firstSelectableTabId$: tabs.firstSelectableTabId$,
    selectionAfterLoss$: tabs.selectionAfterLoss$,
  };
}
