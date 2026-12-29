import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { restoreChatLayoutScroll$ } from "../chat-page/chat-layout.ts";
import {
  onDomEventFn,
  onRef,
  resetSignal,
  waitForBrowserPaint,
} from "../utils.ts";
import type { ComposerTask } from "./composer-task-chips.ts";
import type { CapabilitySurface } from "../../lib/posthog.ts";
import { updateWithViewTransition } from "../../lib/view-transition.ts";
import { createCapabilityCards } from "./capability-card-telemetry.ts";
import type {
  WorkflowRecommendationActions,
  WorkflowRecommendationDraft,
} from "./composer-workflow-recommendations.ts";

export type HomeWorkflowKind = "scheduled" | "triggers" | "advanced";
export type HomeExploreCard = "search" | "research";
export type HomeExploreKind = HomeExploreCard | "earlyUsers";
export type HomeCapability = HomeExploreCard | "create" | "workflow";
type HomeCapabilityTarget = HomeCapability | Exclude<ComposerTask, "workflow">;

/**
 * What a capability card or the tray's close control swaps the home to. A
 * card opened as a whole offers its capability's kinds as the tray's tabs;
 * one of its choices opens that kind on its own.
 */
export type HomeSwap = (
  | { readonly kind: "find-people" }
  | {
      readonly kind: "explore";
      readonly explore: HomeExploreCard;
      readonly cover?: boolean;
    }
  | {
      readonly kind: "task";
      readonly task: Exclude<ComposerTask, "workflow">;
      readonly cover?: boolean;
    }
  | {
      readonly kind: "workflow";
      readonly workflow: HomeWorkflowKind;
      readonly cover?: boolean;
    }
  | { readonly kind: "close" }
) & {
  /**
   * Run the cards-to-tray view transition when supported. Full-page surfaces
   * that replace the greeting skip it so the old greeting and cards do not
   * cross-fade over the new page.
   */
  readonly transition?: boolean;
};

/** The view transition type the home's cards-to-tray swap runs under. */
const HOME_SWAP_TRANSITION = "capability-home";

/** A source action waits for its own mounted composer before restoring reading intent. */
function createCapabilityLayoutSignals() {
  const root$ = state<{
    readonly element: HTMLElement;
    readonly signal: AbortSignal;
  } | null>(null);
  const resetPaint$ = resetSignal();
  const mount$ = command(
    ({ get, set }, element: HTMLElement, signal: AbortSignal) => {
      const root = { element, signal };
      set(root$, root);
      signal.addEventListener(
        "abort",
        () => {
          if (get(root$) === root) {
            set(root$, null);
          }
        },
        { once: true },
      );
    },
  );
  const sync$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const root = get(root$);
    if (!root?.element.isConnected) {
      return;
    }
    const paintSignal = set(resetPaint$, signal, root.signal);
    // Unmount and supersession release the initiating action normally; only
    // that action's own cancellation must reject its continuation.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    if (get(root$) === root && !paintSignal.aborted) {
      await set(restoreChatLayoutScroll$, signal);
    }
  });
  return { mount$, sync$ };
}

function createPrepareWorkflowCommand(actions: WorkflowRecommendationActions) {
  return command(
    async (
      { set },
      draft: WorkflowRecommendationDraft,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (draft.template) {
        set(
          actions.insertTemplate$,
          {
            type: "workflow",
            selection: { workflowTemplateId: draft.template.id },
          },
          {
            type: "workflow",
            title: draft.template.title,
            category: "workflow",
          },
        );
      }
      set(actions.insertPrompt$, draft.prompt);
      set(actions.focusEditor$);
      await set(actions.saveDraft$, signal);
    },
  );
}

function createPromptActions(
  exploreKind$: State<HomeExploreKind | null>,
  clearTask$: Command<boolean, []>,
  actions: WorkflowRecommendationActions,
) {
  const preparePrompt$ = command(
    async ({ get, set }, prompt: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      const kind = get(exploreKind$);
      set(clearTask$);
      set(exploreKind$, kind);
      set(actions.insertPrompt$, prompt);
      set(actions.focusEditor$);
      await set(actions.saveDraft$, signal);
    },
  );
  // A route can keep the current composer and gallery. Rebind the frame
  // to the new owner even when React keeps the same element mounted.
  const cardOwner$ = state<{
    createRef(): ReturnType<typeof createHolidayCardRef>;
  } | null>(null);
  return {
    prepareExplore$: preparePrompt$,
    setupHolidayCards$: command(({ set }, signal: AbortSignal) => {
      set(cardOwner$, {
        createRef() {
          return createHolidayCardRef(preparePrompt$, signal);
        },
      });
    }),
    bindHolidayCard$: computed((get) => {
      const owner = get(cardOwner$);
      if (!owner) {
        throw new Error("Holiday cards require composer setup");
      }
      return owner.createRef();
    }),
  };
}

function createHolidayCardRef(
  preparePrompt$: Command<Promise<void>, [string, AbortSignal]>,
  composerSignal: AbortSignal,
) {
  return onRef(
    command(({ set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const origin = new URL(frame.src).origin;
      window.addEventListener(
        "message",
        onDomEventFn((event: MessageEvent<unknown>) => {
          // The editor can only request the prompt supplied by the host.
          // Photos and edited text stay in the frame.
          if (
            composerSignal.aborted ||
            event.data !== "holiday-card.customize" ||
            event.origin !== origin ||
            !frame.contentWindow ||
            event.source !== frame.contentWindow ||
            !frame.dataset.cardPrompt
          ) {
            return;
          }
          // Applying the prompt closes the iframe before the draft is saved.
          return set(preparePrompt$, frame.dataset.cardPrompt, composerSignal);
        }),
        { signal },
      );
    }),
  );
}

/**
 * The capability cards and the tray replace each other in one column, and the
 * greeting moves between two rows when they do. Where the browser can, the
 * swap runs as one view transition: the column cross-fades while the
 * greeting, the one thing on both sides, glides to its new row instead of
 * jumping there. Only the state change runs inside the transition; closing
 * still finishes its layout and draft work after the new page is captured.
 */
function createHomeSwapCommand(
  cards: ReturnType<typeof createCapabilityCards>,
  home: {
    readonly openExplore$: Command<void, [HomeExploreKind]>;
    readonly openWorkflow$: Command<void, [HomeWorkflowKind]>;
    readonly offerKinds$: Command<void, [boolean]>;
    readonly close$: Command<Promise<void>, [AbortSignal]>;
  },
  openTask$: Command<void, [ComposerTask]>,
) {
  return command(async ({ set }, change: HomeSwap, signal: AbortSignal) => {
    signal.throwIfAborted();
    let closing: Promise<void> | undefined;
    const update = () => {
      signal.throwIfAborted();
      switch (change.kind) {
        case "find-people": {
          set(cards.research.click$, "find_people");
          set(home.openExplore$, "earlyUsers");
          break;
        }
        case "explore": {
          set(cards[change.explore].click$, change.cover ? "card" : "explore");
          set(home.openExplore$, change.explore);
          break;
        }
        case "task": {
          set(
            cards.create.click$,
            change.cover
              ? "card"
              : change.task === "visualization"
                ? "chart"
                : change.task,
          );
          set(openTask$, change.task);
          set(home.offerKinds$, change.cover === true);
          break;
        }
        case "workflow": {
          set(cards.workflow.click$, change.cover ? "card" : change.workflow);
          set(home.openWorkflow$, change.workflow);
          set(home.offerKinds$, change.cover === true);
          break;
        }
        case "close": {
          closing = set(home.close$, signal);
          break;
        }
      }
    };
    if (
      change.transition !== false &&
      "startViewTransition" in document &&
      CSS.supports("selector(:active-view-transition-type(a))")
    ) {
      await updateWithViewTransition({
        update,
        types: [HOME_SWAP_TRANSITION],
      });
    } else {
      update();
    }
    await closing;
  });
}

/** Discovery and its injected prompts are local to each composer. */
export function createComposerHomeSignals(
  selectedTask$: Computed<ComposerTask | null>,
  openTask$: Command<void, [ComposerTask]>,
  clearTask$: Command<boolean, []>,
  actions: WorkflowRecommendationActions,
  surface: CapabilitySurface,
) {
  const cards = createCapabilityCards(surface);
  // A template page's search. Every page opens, and every type switch lands,
  // on an empty search, so a query never silently narrows another catalog.
  const templateQuery$ = state("");
  const openPage$ = command(({ set }, task: ComposerTask) => {
    set(templateQuery$, "");
    set(openTask$, task);
  });
  // The collection is a view of Website, never a new submission type.
  const holidayTemplates$ = state(false);
  const holidaySeason$ = state<"christmas" | "newYear">("newYear");
  const changeHolidaySeason$ = command(
    ({ get, set }, season: "christmas" | "newYear") => {
      if (get(holidaySeason$) !== season) {
        set(holidaySeason$, season);
        set(templateQuery$, "");
      }
    },
  );
  const holidayRequests$ = state<ReadonlyMap<string, string>>(new Map());
  const openHolidayTemplates$ = command(({ set }) => {
    set(holidaySeason$, "newYear");
    set(holidayRequests$, new Map());
    set(openPage$, "website");
    set(holidayTemplates$, true);
  });
  const home = createHomeDiscoverySignals(
    selectedTask$,
    openPage$,
    clearTask$,
    holidayTemplates$,
    actions,
  );
  const activateCapability$ = command(
    async ({ set }, target: HomeCapability, signal: AbortSignal) => {
      await set(home.openCapability$, target, signal);
      set(actions.focusEditor$);
    },
  );
  return {
    ...home,
    surface,
    templateQuery$: computed((get) => {
      return get(templateQuery$);
    }),
    searchTemplates$: command(({ set }, query: string) => {
      set(templateQuery$, query);
    }),
    holidayTemplates$: computed((get) => {
      return get(holidayTemplates$);
    }),
    openHolidayTemplates$,
    holidaySeason$: computed((get) => {
      return get(holidaySeason$);
    }),
    changeHolidaySeason$,
    holidayRequests$: computed((get) => {
      return get(holidayRequests$);
    }),
    editHolidayRequest$: command(({ set }, slug: string, request: string) => {
      set(holidayRequests$, (requests) => {
        return new Map(requests).set(slug, request);
      });
    }),
    activateCapability$,
    cards,
    swap$: createHomeSwapCommand(cards, home, openPage$),
  };
}

/** Remember Create's type separately from the active submission intent. */
function createRememberedCreationTaskSignals(
  selectedTask$: Computed<ComposerTask | null>,
) {
  const remembered$ = state<Exclude<ComposerTask, "workflow">>("presentation");
  const task$ = computed((get) => {
    const task = get(selectedTask$);
    return task !== null && task !== "workflow" ? task : get(remembered$);
  });
  const remember$ = command(({ get, set }) => {
    set(remembered$, get(task$));
  });
  return { task$, remember$ };
}

/**
 * Whether the open tray offers its capability's kinds as tabs. Opening Create
 * or Workflow as a whole offers them; opening one of their kinds directly, from
 * a card's choice or a type the slash search found, keeps the tray to that
 * kind.
 */
function createKindTabsSignals() {
  const internalOffered$ = state(true);
  const kindTabs$ = computed((get) => {
    return get(internalOffered$);
  });
  const offerKinds$ = command(({ set }, offered: boolean) => {
    set(internalOffered$, offered);
  });
  return { kindTabs$, offerKinds$ };
}

function createTrayDismissActions(
  internalVisible$: State<boolean>,
  internalMenuOpen$: State<boolean>,
  exitTask$: Command<boolean, []>,
  actions: WorkflowRecommendationActions,
  syncLayout$: Command<Promise<void>, [AbortSignal]>,
) {
  const hide$ = command(({ set }) => {
    set(internalVisible$, false);
    set(internalMenuOpen$, false);
  });
  const useWebsiteExample$ = command(
    async ({ set }, prompt: string, keepOpen: boolean, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (!keepOpen) {
        set(hide$);
      }
      set(actions.insertPrompt$, prompt);
      set(actions.focusEditor$);
      await set(actions.saveDraft$, signal);
      signal.throwIfAborted();
      await set(syncLayout$, signal);
    },
  );
  const close$ = command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const cleared = set(exitTask$);
    set(hide$);
    await set(syncLayout$, signal);
    if (cleared) {
      await set(actions.saveDraft$, signal);
    }
  });
  return { close$, useWebsiteExample$ };
}

function createHomeDiscoverySignals(
  selectedTask$: Computed<ComposerTask | null>,
  openTask$: Command<void, [ComposerTask]>,
  clearTask$: Command<boolean, []>,
  holidayTemplates$: State<boolean>,
  actions: WorkflowRecommendationActions,
) {
  const internalVisible$ = state(true);
  const internalMenuOpen$ = state(false);
  const internalMenuRevision$ = state(0);
  const layout = createCapabilityLayoutSignals();
  const internalExploreKind$ = state<HomeExploreKind | null>(null);
  const internalWorkflowKind$ = state<HomeWorkflowKind>("scheduled");
  const creationTask = createRememberedCreationTaskSignals(selectedTask$);
  const kindTabs = createKindTabsSignals();
  const task$ = computed((get) => {
    return get(internalVisible$)
      ? (get(internalExploreKind$) ?? get(selectedTask$))
      : null;
  });
  const menuTask$ = computed((get) => {
    return get(internalMenuOpen$) ? get(task$) : null;
  });
  const menuRevision$ = computed((get) => {
    return get(internalMenuRevision$);
  });
  const workflowKind$ = computed((get) => {
    return get(internalWorkflowKind$);
  });
  const show$ = command(({ set }) => {
    set(holidayTemplates$, false);
    set(internalVisible$, true);
    set(internalExploreKind$, null);
  });
  const dismissMenu$ = command(
    async ({ get, set }, revision: number, signal: AbortSignal) => {
      if (get(internalMenuOpen$) && get(internalMenuRevision$) === revision) {
        set(internalMenuOpen$, false);
        await set(layout.sync$, signal);
      }
    },
  );
  const exitTask$ = command(({ set }) => {
    set(creationTask.remember$);
    return set(clearTask$);
  });
  const openWorkflow$ = command(({ set }, kind: HomeWorkflowKind) => {
    set(creationTask.remember$);
    set(internalWorkflowKind$, kind);
    set(openTask$, "workflow");
  });
  const openExplore$ = command(({ set }, kind: HomeExploreKind) => {
    set(exitTask$);
    set(internalVisible$, true);
    set(internalExploreKind$, kind);
  });
  const openCreation$ = command(
    async ({ set }, task: ComposerTask, signal: AbortSignal) => {
      set(internalMenuRevision$, (revision) => {
        return revision + 1;
      });
      set(openTask$, task);
      await set(layout.sync$, signal);
    },
  );
  const selectWorkflowKind$ = command(
    async ({ set }, kind: HomeWorkflowKind, signal: AbortSignal) => {
      set(internalMenuRevision$, (revision) => {
        return revision + 1;
      });
      set(openWorkflow$, kind);
      await set(layout.sync$, signal);
    },
  );
  const openCapability$ = command(
    async ({ get, set }, target: HomeCapabilityTarget, signal: AbortSignal) => {
      set(internalMenuOpen$, true);
      set(internalMenuRevision$, (revision) => {
        return revision + 1;
      });
      switch (target) {
        case "search":
        case "research": {
          set(openExplore$, target);
          break;
        }
        case "workflow": {
          set(openWorkflow$, get(workflowKind$));
          break;
        }
        default: {
          const task = target === "create" ? get(creationTask.task$) : target;
          set(openTask$, task);
        }
      }
      set(kindTabs.offerKinds$, target === "create" || target === "workflow");
      await set(layout.sync$, signal);
    },
  );
  return {
    task$,
    ...kindTabs,
    menuTask$,
    menuRevision$,
    layout,
    workflowKind$,
    show$,
    ...createTrayDismissActions(
      internalVisible$,
      internalMenuOpen$,
      exitTask$,
      actions,
      layout.sync$,
    ),
    dismissMenu$,
    openWorkflow$,
    openExplore$,
    openCreation$,
    selectWorkflowKind$,
    openCapability$,
    prepareWorkflow$: createPrepareWorkflowCommand(actions),
    ...createPromptActions(internalExploreKind$, clearTask$, actions),
  };
}
