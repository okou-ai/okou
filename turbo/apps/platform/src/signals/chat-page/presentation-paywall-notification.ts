import { command, computed, state, type Computed, type State } from "ccstate";
import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { pathname$, searchParams$ } from "../route.ts";
import { SIDEBAR_PARAM } from "./chat-thread-pane-navigation.ts";
import { pageSignal$ } from "../page-signal.ts";
import { presentationSlideCountPaywallLocked$ } from "../okou-page/composer-create.ts";
import {
  openSettingsBillingPlansDialog$,
  settingsDialogOpen$,
} from "../okou-page/settings/settings-dialog.ts";
import { chatEventTreePlan } from "./chat-event-body-blocks.ts";
import {
  registerChatEventChangeHandler$,
  type ChatEventChangeHandler,
} from "./chat-event-change-registry.ts";
import type { ChatEvent } from "./chat-event-types.ts";

const pendingNewThread$ = state<string | null>(null);

export const rememberNewPresentationPaywallThread$ = command(
  ({ set }, threadId: string) => {
    set(pendingNewThread$, threadId);
  },
);

function latestPersistedSequence(
  events: readonly ChatEvent[],
): number | undefined {
  for (let index = events.length - 1; index >= 0; index--) {
    const sequence = events[index]?.seqId;
    if (sequence !== undefined) {
      return sequence;
    }
  }
  return undefined;
}

function hasNewRunRefusal(
  events: readonly ChatEvent[],
  threadId: string,
  runId: string,
  since: number,
): boolean {
  for (let index = events.length - 1; index >= 0; index--) {
    const event = events[index];
    if (event?.seqId === undefined) {
      continue;
    }
    if (event.seqId <= since) {
      break;
    }
    if (
      event.eventType === "output.message" &&
      event.runId === runId &&
      event.content?.includes(PRESENTATION_PAYWALL_RUN_PARAM) &&
      chatEventTreePlan(event, { threadId })?.descriptors.some((block) => {
        return (
          block.type === "plan-upgrade" &&
          block.descriptor.presentationRunId === runId
        );
      })
    ) {
      return true;
    }
  }
  return false;
}

/** Only new output from the displayed Chat can open a plans dialog. */
export function createPresentationPaywallNotification(
  threadId: string,
  events$: Computed<ChatEvent[]>,
  latestRunId$: Computed<string | null>,
  initialEventsReady$: State<boolean>,
) {
  const observedSequence$ = state(0);
  const openedRun$ = state<string | null>(null);
  const newThread$ = state(false);
  const isDisplayed$ = computed((get) => {
    const pathname = get(pathname$);
    return (
      pathname === `/chats/${threadId}` ||
      (pathname.startsWith("/chats/") &&
        get(searchParams$).get(SIDEBAR_PARAM) === threadId)
    );
  });

  const handleEvents$ = command(
    async ({ get, set }, isNewThread: boolean, signal: AbortSignal) => {
      const events = get(events$);
      const since = get(observedSequence$);
      const latest = latestPersistedSequence(events);
      if (latest !== undefined && latest > since) {
        set(observedSequence$, latest);
      }

      const runId = get(latestRunId$);
      if (
        (!get(newThread$) && !get(initialEventsReady$)) ||
        !runId ||
        get(openedRun$) === runId ||
        !get(isDisplayed$)
      ) {
        return;
      }

      if (
        !hasNewRunRefusal(events, threadId, runId, since) ||
        !(await get(presentationSlideCountPaywallLocked$))
      ) {
        return;
      }

      signal.throwIfAborted();
      if (
        get(latestRunId$) !== runId ||
        get(openedRun$) === runId ||
        !get(isDisplayed$) ||
        get(settingsDialogOpen$)
      ) {
        return;
      }
      set(openedRun$, runId);
      await set(
        openSettingsBillingPlansDialog$,
        "presentation_prompt_limit",
        get(pageSignal$),
      );
    },
  );

  return command(({ get, set }, signal: AbortSignal) => {
    const isNewThread = get(pendingNewThread$) === threadId;
    if (isNewThread) {
      set(pendingNewThread$, null);
    }
    set(newThread$, isNewThread);
    set(
      registerChatEventChangeHandler$,
      events$,
      { command$: handleEvents$ },
      signal,
    );
  });
}
