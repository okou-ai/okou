import { pageSignal$ } from "./page-signal.ts";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/validators/get-started";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { command, computed, state } from "ccstate";
import { timeout } from "signal-timers";
import { christmasContract } from "@okouai/api-contracts/client/christmas";
import type { ChristmasStatus } from "@okouai/api-contracts/contracts/christmas";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { christmasTask } from "./christmas-link.ts";
import { searchParams$ } from "./route.ts";
import { rootSignal$ } from "./root-signal.ts";
import { createDraftSignals } from "./okou-page/chat-draft.ts";
import { sendNewThread$ } from "./chat-page/optimistic-chat-thread-page.ts";
import { onboardingStatus$ } from "./okou-page/onboarding.ts";
import { completeOnboarding$ } from "./onboarding/onboarding-actions.ts";
import { clearSourcesFirstDraft$ } from "./onboarding/onboarding-sources-first-state.ts";

import tasks from "./christmas-tasks.json";

const status$ = state<Promise<ChristmasStatus | null>>(Promise.resolve(null));
export const progress$ = computed((get) => {
  return get(status$);
});
const selection$ = state<number | null>(null);
const draft$ = state("");
const requested$ = state(false);
export const holiday$ = computed((get) => {
  return { gift: get(selection$), text: get(draft$), direct: get(requested$) };
});
export const chooseGift$ = command(({ set }, gift: number | null) => {
  set(requested$, false);
  set(selection$, gift);
  set(draft$, gift ? (tasks[gift - 1]?.prompt ?? "") : "");
});
export const editTask$ = command(({ set }, text: string) => {
  set(draft$, text);
});
const loadProgress$ = command(async ({ get }, signal: AbortSignal) => {
  const response = await accept(
    get(apiClient$)(christmasContract).status({ fetchOptions: { signal } }),
    [200],
    signal,
  );
  signal.throwIfAborted();
  return response.body;
});
export const initializeChristmas$ = command(({ get, set }) => {
  set(status$, Promise.resolve(null));
  const task = christmasTask(get(searchParams$));
  set(chooseGift$, task);
  set(requested$, task !== null);
});

const refresh$ = command(({ get, set }) => {
  set(status$, set(loadProgress$, get(pageSignal$)));
});
export const watchChristmas$ = command(({ set }, signal: AbortSignal) => {
  if (import.meta.env.VITE_CHRISTMAS_TREE_PATH !== "/holiday/tree") {
    return;
  }
  const reload = () => {
    set(status$, set(loadProgress$, signal));
  };
  set(
    setAblyInvalidationLoop$,
    {
      topic: GET_STARTED_REWARDS_CHANGED_EVENT,
      scope: "user",
      invalidations: [refresh$],
    },
    signal,
  );
  window.addEventListener("pageshow", reload, { signal });
  document.addEventListener(
    "visibilitychange",
    () => {
      if (!document.hidden) {
        reload();
      }
    },
    { signal },
  );
  for (const boundary of [
    "2026-12-19T08:00Z",
    "2026-12-25T08:00Z",
    "2026-12-28T08:00Z",
    "2027-01-11T08:00Z",
  ]) {
    const remaining = Date.parse(boundary) - now();
    if (remaining > 0 && remaining < 2_147_483_647) {
      timeout(reload, remaining + 50, { signal });
    }
  }
  reload();
});
export const submitChristmas$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { gift, text, direct } = get(holiday$);
    const progress = await get(progress$);
    signal.throwIfAborted();
    if (!progress?.active || gift === null || gift < 1 || gift > 6) {
      return false;
    }
    const send = direct || !progress.completed.includes(gift);
    if (
      send
        ? !text.trim()
        : progress.claims.some((row) => {
            return row.gift === gift;
          })
    ) {
      return false;
    }
    const current = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (current.needsOnboarding) {
      await set(completeOnboarding$, signal);
      set(clearSourcesFirstDraft$);
    }
    if (send) {
      const isolated = createDraftSignals();
      set(isolated.setInput$, text);
      return set(
        sendNewThread$,
        {
          prompt: text,
          draft: isolated,
          preserveWorkspaceDraft: true,
          modelSelection: null,
          christmasTask: gift,
        },
        get(rootSignal$),
      );
    }
    const response = await accept(
      get(apiClient$)(christmasContract).claim({
        body: { gift },
        fetchOptions: { signal },
      }),
      [202],
      signal,
    );
    signal.throwIfAborted();
    set(status$, Promise.resolve(response.body));
    return response.body.claims.some((row) => {
      return row.gift === gift;
    });
  },
);
