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
  readonly generation: number;
  // Keep the original neighbors until destruction or a successful close reply.
  readonly preceding: ReadonlySet<string>;
  readonly phase: "checking" | "protecting" | "sent";
}

type ClosingTargets = ReadonlyMap<string, TabClose>;

interface TabCreation {
  readonly selection: object;
}

interface TabActions extends TabContext {
  readonly links$: Computed<TabDependencies>;
  readonly creationOwner$: State<TabCreation | null>;
  readonly currentCreation$: Computed<TabCreation | null>;
  readonly resetCreate$: ReturnType<typeof resetSignal>;
  readonly tabAdmission$: State<ReturnType<typeof createTabAdmission>>;
  readonly assertTabCurrent$: Command<void, [object, AbortSignal]>;
  readonly closingTargets$: State<ClosingTargets>;
  readonly tabs: ReturnType<typeof createWindowTabs>;
}

function cancelled(): DOMException {
  return new DOMException("The browser operation was cancelled.", "AbortError");
}

function createTabAdmission() {
  const listeners = new Set<() => void>();
  return {
    onRevoked(listener: () => void) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    revoke() {
      for (const listener of listeners) {
        listener();
      }
      listeners.clear();
    },
  };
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
  const openings$ = state<ReadonlyMap<object, ReadonlySet<string>>>(new Map());
  // Discovery can see a tab before the native create receipt, or after
  // close dispatch. Only a confirmed tab with no sent close can take input.
  const selectableTabIds$ = computed((get): ReadonlySet<string> => {
    const openings = [...get(openings$).values()];
    const closing = get(closingTargets$);
    const ids = new Set<string>();
    for (const { id } of get(model.targets$)) {
      if (
        closing.get(id)?.phase !== "sent" &&
        openings.every((known) => {
          return known.has(id);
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
  const open$ = command(async ({ get, set }, signal: AbortSignal) => {
    const opening = {};
    // Known identities predate this opening even before membership settles.
    // Close decisions still require their current authoritative scope proof.
    const existing = get(model.knownTargetIds$);
    set(openings$, new Map(get(openings$)).set(opening, existing));
    using _opening = {
      [Symbol.dispose]: () => {
        const openings = new Map(get(openings$));
        openings.delete(opening);
        set(openings$, openings);
      },
    };
    // New candidates cannot keep a window alive until preparation or cleanup ends.
    const targetId = await set(get(creation$)!.open$, signal);
    // A confirmed tab is a keeper for every concurrent native opening.
    set(
      openings$,
      new Map(
        [...get(openings$)].map(([owner, keepers]) => {
          return [owner, new Set(keepers).add(targetId)];
        }),
      ),
    );
    return targetId;
  });
  return {
    open$,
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
    currentCreation$,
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
        if (get(currentCreation$) !== creation) {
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
      // Hand off to selection before it retires the previous session.
      set(creationOwner$, null);
      if (member !== true) {
        // Discovery deferred restoring the previous page while creation was pending.
        set(get(links$).discoveryChanged$, client.signal);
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
  const { links$, creationOwner$, currentCreation$, clientState$ } = context;
  return command(
    async ({ get, set }, creation: TabCreation, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (get(currentCreation$) !== creation) {
        return;
      }
      // A failed open can invalidate the previous page. Refresh on the
      // original wire and restore only if the same user choice still owns it.
      const discovery = get(get(links$).discovery$)!;
      await set(discovery.refresh$, get(clientState$)!.signal);
      signal.throwIfAborted();
      if (get(currentCreation$) === creation) {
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
    resetCreate$,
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
      const operation = set(resetCreate$, client.signal, signal);
      const creation = { selection: get(model.intent$).selection };
      set(creationOwner$, creation);
      set(model.beginAddressCreation$, creation);
      using _creation = {
        [Symbol.dispose]: () => {
          set(model.cancelAddressCreation$, creation);
          if (get(creationOwner$) === creation) {
            set(creationOwner$, null);
          }
          // A page can become eligible without a new browser event when
          // cleanup leaves it in the window and the old selection is gone.
          if (
            !get(model.selectedTabId$) &&
            get(model.inventory$).status === "complete"
          ) {
            set(get(links$).discoveryChanged$, client.signal);
          }
        },
      };
      const [opened] = await Promise.allSettled([set(tabs.open$, operation)]);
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
  const { links$, assertTabCurrent$, model, tabs } = context;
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
    async ({ get, set }, admission: object, signal: AbortSignal) => {
      const id = get(unverified$);
      if (!id) {
        return;
      }
      set(assertTabCurrent$, admission, signal);
      await set(get(get(links$).discovery$)!.refreshTarget$, id, signal);
      set(assertTabCurrent$, admission, signal);
      if (get(unverified$) === id) {
        throw new CdpFault(
          "scope",
          "Window membership could not be verified for the new tab.",
        );
      }
    },
  );
  const openReplacement$ = command(
    async ({ get, set }, admission: object, signal: AbortSignal) => {
      const discovery = get(get(links$).discovery$)!;
      const id = await set(tabs.open$, signal);
      set(replacement$, id);
      await set(discovery.refresh$, signal);
      await set(confirmReplacement$, admission, signal);
    },
  );
  return { confirmReplacement$, openReplacement$ };
}

function createCloseDispatch(context: TabActions) {
  const {
    links$,
    model,
    clientState$,
    closingTargets$,
    targetRevision$,
    assertAvailable$,
  } = context;
  return command(
    async ({ get, set }, targetId: string, signal: AbortSignal) => {
      const client = get(clientState$)!;
      const discovery = get(get(links$).discovery$)!;
      const closing = get(closingTargets$);
      const close = closing.get(targetId)!;
      // Commit the change in eligibility in the same turn as the wire request.
      set(
        closingTargets$,
        new Map(closing).set(targetId, { ...close, phase: "sent" }),
      );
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
        close.generation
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

function createTabClosingGraph(context: TabActions) {
  const { links$, model, clientState$, closingTargets$, assertAvailable$ } =
    context;
  const sendClose$ = createCloseDispatch(context);
  const { confirmReplacement$, openReplacement$ } =
    createReplacementGraph(context);
  const closeTab$ = command(
    async (
      { get, set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<void> => {
      set(assertAvailable$, signal);
      const admission = get(context.tabAdmission$);
      const target = get(model.inventoryState$).entries.get(targetId);
      if (!target) {
        throw cancelled();
      }
      const assertCurrent = (owner: AbortSignal) => {
        set(context.assertTabCurrent$, admission, owner);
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
      if (get(get(links$).canRetryDiscovery$)) {
        await set(get(links$).retryDiscovery$, signal);
      }
      const discovery = get(get(links$).discovery$)!;
      const client = get(clientState$)!;
      // A sibling can invalidate the inventory as a scan finishes. Count and
      // act in the same turn, whether reserving, opening or sending the close.
      const withWindow = async <T>(
        decide: (hasSurvivor: boolean) => T,
        owner: AbortSignal,
      ) => {
        while (get(model.inventory$).status !== "complete") {
          await set(discovery.readComplete$, owner);
        }
        assertCurrent(owner);
        return decide(set(context.tabs.hasSurvivor$, targetId));
      };
      const verify = async (owner: AbortSignal) => {
        assertCurrent(owner);
        const [proof] = await Promise.allSettled([
          set(discovery.assertTabMember$, targetId, owner),
        ]);
        // Removal or loss of control supersedes a failed lookup too.
        assertCurrent(owner);
        if (proof.status === "rejected") {
          throw proof.reason;
        }
      };
      const needsReplacement = await withWindow((hasSurvivor) => {
        // A tab can disappear and regain window membership before the wire
        // replies. Never let another close replace its reservation.
        if (get(closingTargets$).has(targetId)) {
          throw cancelled();
        }
        const close: TabClose = {
          generation: target.generation,
          preceding: predecessorsBeforeClose(get(model.targets$), targetId),
          phase: hasSurvivor ? "checking" : "protecting",
        };
        set(
          closingTargets$,
          new Map(get(closingTargets$)).set(targetId, close),
        );
        return !hasSurvivor;
      }, signal);
      using _closing = {
        [Symbol.dispose]: () => {
          // A refresh can defer the removal event. Resolve its neighbor while
          // the close still owns the order. On refusal, first restore input.
          const removed = !get(model.inventoryState$).entries.get(targetId);
          const changed$ = get(links$).discoveryChanged$;
          if (removed) {
            set(changed$, client.signal);
          }
          const closing = new Map(get(closingTargets$));
          closing.delete(targetId);
          set(closingTargets$, closing);
          if (!removed) {
            set(changed$, client.signal);
          }
        },
      };
      await verify(signal);
      if (needsReplacement) {
        await set(confirmReplacement$, admission, signal);
        await withWindow((hasSurvivor) => {
          return hasSurvivor
            ? undefined
            : set(openReplacement$, admission, signal);
        }, signal);
        await verify(signal);
      }
      await withWindow((hasSurvivor) => {
        if (!hasSurvivor) {
          throw cancelled();
        }
        return set(sendClose$, targetId, signal);
      }, signal);
    },
  );
  return { closeTab$ };
}

export function createTabLifecycle(
  context: TabContext,
  links$: Computed<TabDependencies>,
) {
  const { model, clientState$, nativeState$, assertAvailable$, windowId } =
    context;
  const closingTargets$ = state<ClosingTargets>(new Map());
  const creationOwner$ = state<TabCreation | null>(null);
  const currentCreation$ = computed((get) => {
    const creation = get(creationOwner$);
    return creation &&
      get(context.available$) &&
      creation.selection === get(model.intent$).selection
      ? creation
      : null;
  });
  const resetCreate$ = resetSignal();
  const cancelCreation$ = command(({ get, set }) => {
    const creation = get(creationOwner$);
    if (creation) {
      set(resetCreate$);
      set(creationOwner$, null);
      set(model.cancelAddressCreation$, creation);
    }
  });
  // Concurrent tab actions share admission. Restoring control cannot revive old work.
  const admissionState$ = state(createTabAdmission());
  const revokeTabAdmission$ = command(({ get, set }) => {
    const admission = get(admissionState$);
    set(admissionState$, createTabAdmission());
    // Only sent closes survive revocation. All other tabs can keep the
    // window open on resume without waiting for cancelled lookups.
    const closing = get(closingTargets$);
    const sent = [...closing].filter(([, close]) => {
      return close.phase === "sent";
    });
    if (sent.length !== closing.size) {
      set(closingTargets$, new Map(sent));
    }
    admission.revoke();
    set(cancelCreation$);
  });
  const assertTabCurrent$ = command(
    ({ get, set }, admission: object, signal: AbortSignal) => {
      set(assertAvailable$, signal);
      if (get(admissionState$) !== admission) {
        throw cancelled();
      }
    },
  );
  const creation$ = computed((get) => {
    const client = get(clientState$);
    const discovery = get(get(links$).discovery$);
    const native = get(nativeState$);
    return client && discovery && native
      ? createTabCreation(client, {
          native,
          windowId,
          admission: get(admissionState$),
          isClosed$: discovery.isClosed$,
          assertCurrent$: assertTabCurrent$,
          assertMember$: discovery.assertTabMember$,
        })
      : null;
  });
  const tabs = createWindowTabs(model, creation$, closingTargets$);
  const actions: TabActions = {
    ...context,
    links$,
    resetCreate$,
    creationOwner$,
    currentCreation$,
    tabAdmission$: admissionState$,
    assertTabCurrent$,
    closingTargets$,
    tabs,
  };
  const isClosing$ = command(({ get }, targetId: string) => {
    return get(closingTargets$).has(targetId);
  });
  return {
    ...createTabCreationGraph(actions),
    ...createTabClosingGraph(actions),
    cancelCreation$,
    revokeTabAdmission$,
    isClosing$,
    selectableTabIds$: tabs.selectableTabIds$,
    firstSelectableTabId$: tabs.firstSelectableTabId$,
    selectionAfterLoss$: tabs.selectionAfterLoss$,
  };
}
