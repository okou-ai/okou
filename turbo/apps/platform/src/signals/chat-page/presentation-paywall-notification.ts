import { command, computed, state, type Computed } from "ccstate";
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
import type { ChatEventSignals } from "./chat-event-signals.ts";
import type { ChatEvent } from "./chat-event-types.ts";

function hasPresentationLimitRefusal(
  events: readonly ChatEvent[],
  threadId: string,
  runId: string,
): boolean {
  for (let index = events.length - 1; index >= 0; index--) {
    const event = events[index];
    if (event?.seqId === undefined || event.runId !== runId) {
      continue;
    }
    if (event.eventType === "input.prompt") {
      break;
    }
    if (
      event.eventType === "output.message" &&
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
  { threadId, chatEvents$: events$, newResponseRunIds$ }: ChatEventSignals,
  latestRunId$: Computed<string | null>,
) {
  const openedRun$ = state<string | null>(null);
  const isDisplayed$ = computed((get) => {
    const pathname = get(pathname$);
    return (
      pathname === `/chats/${threadId}` ||
      (pathname.startsWith("/chats/") &&
        get(searchParams$).get(SIDEBAR_PARAM) === threadId)
    );
  });

  const handleEvents$ = command(
    async (
      { get, set },
      _handler: ChatEventChangeHandler,
      signal: AbortSignal,
    ) => {
      const runId = get(latestRunId$);
      if (
        !runId ||
        get(openedRun$) === runId ||
        !get(isDisplayed$) ||
        !get(newResponseRunIds$).has(runId)
      ) {
        return;
      }

      if (
        !hasPresentationLimitRefusal(get(events$), threadId, runId) ||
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

  return command(({ set }, signal: AbortSignal) => {
    set(
      registerChatEventChangeHandler$,
      events$,
      { command$: handleEvents$ },
      signal,
    );
  });
}
