import { command, computed, state } from "ccstate";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/validators/get-started";
import { getStartedContract } from "@okouai/api-contracts/client/get-started";
import type {
  DailyCheckinStatus,
  GetStartedQuestKey,
  GetStartedStatus,
  GetStartedClaim,
} from "@okouai/api-contracts/contracts/get-started";
import { apiClient$ } from "../api-client.ts";
import { authenticatedIdentity$ } from "../auth.ts";
import { subscribeBuiltinConnectorChanges$ } from "../external/connectors.ts";
import { accept } from "../../lib/accept.ts";
import { resetSignal } from "../utils.ts";
import { reloadAccountMenuCreditBalances$ } from "./billing.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import {
  agentPhoneConnectDialogOpen$,
  openAgentPhoneConnection$,
} from "./agentphone.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { openSettingsDialogAt$ } from "./settings/settings-dialog.ts";
import { reloadSlackOrg$ } from "./slack.ts";

export type GetStartedQuestStatus = "todo" | "inReview" | "done";
export interface GetStartedQuest {
  readonly key: GetStartedQuestKey;
  readonly offersSlackAlternative?: boolean;
  readonly status: GetStartedQuestStatus;
  readonly earnedCredits: number;
  readonly completedCount: number;
  readonly pendingCount: number;
  readonly limit: number | null;
  readonly canEarnMore: boolean;
  readonly rewardAmount: number;
  readonly rewardTarget: "user" | "org";
}

/** These actions can be saved before their financial confirmation arrives. */
const PENDING_QUEST_KEYS: ReadonlySet<GetStartedQuestKey> = new Set([
  "workflow",
  "checkin",
]);

const reloadVersion$ = state(0);
const menuVersion$ = state<{ reload: number } | null>(null);
export const getStartedProgress$ = computed(async (get) => {
  get(reloadVersion$);
  await get(authenticatedIdentity$);
  const response = await accept(
    get(apiClient$)(getStartedContract).progress(),
    [200, 403],
    undefined,
    { showErrorToast: false },
  );
  if (response.status === 403) {
    return { completed: 0, total: 0 };
  }
  return response.body;
});

const completedCheckin$ = state<{
  userId: string;
  receipt: DailyCheckinStatus;
} | null>(null);
const observedCheckin$ = computed(async (get) => {
  get(menuVersion$);
  get(reloadVersion$);
  await get(authenticatedIdentity$);
  const response = await accept(
    get(apiClient$)(getStartedContract).dailyCheckin(),
    [200, 403, 404],
    undefined,
    { showErrorToast: false },
  );
  return response.status === 200 ? response.body : null;
});
export const dailyCheckin$ = computed(async (get) => {
  if (!get(getStartedMenuOpen$)) {
    return null;
  }
  // The full response already contains today's status and streak. Keep the
  // independent check-in available when the reward catalog cannot be read.
  const observed = (await get(getStartedStatus$))
    ? null
    : await get(observedCheckin$);
  const latest = get(completedCheckin$);
  if (latest && latest.userId === (await get(authenticatedIdentity$)).userId) {
    if (observed) {
      if (latest.receipt.utcDay >= observed.utcDay) {
        return latest.receipt;
      }
    } else {
      const status = await get(getStartedStatus$);
      const currentUtcDay = status?.serverNow.slice(0, 10);
      if (!currentUtcDay || latest.receipt.utcDay >= currentUtcDay) {
        return latest.receipt;
      }
    }
  }
  return observed;
});

const campaignStatus$ = computed(
  async (get): Promise<GetStartedStatus | null> => {
    get(menuVersion$);
    get(reloadVersion$);
    await get(authenticatedIdentity$);
    const response = await accept(
      get(apiClient$)(getStartedContract).status(),
      [200, 403, 404, 503],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200 ? response.body : null;
  },
);
// Dismissal keeps the newest panel count until navigation or a realtime refresh.
export const hasCurrentGetStartedPanel$ = computed((get) => {
  const menu = get(menuVersion$);
  return (
    (menu !== null && menu.reload === get(reloadVersion$)) ||
    get(getStartedMenuOpen$)
  );
});
export const getStartedPanelProgress$ = computed(async (get) => {
  return (await get(campaignStatus$))?.progress ?? null;
});

const getStartedStatus$ = computed((get) => {
  if (
    get(hasCurrentGetStartedPanel$) ||
    get(questIntroKey$) ||
    get(agentPhoneConnectDialogOpen$) ||
    get(checkinConfirmation$)?.open
  ) {
    return get(campaignStatus$);
  }
  return null;
});
const reloadGetStarted$ = command(({ set }) => {
  set(reloadVersion$, (value) => {
    return value + 1;
  });
});
const menuOpen$ = state(false);
const resetCheckinFeedback$ = resetSignal();
export const getStartedMenuOpen$ = computed((get) => {
  return get(menuOpen$);
});
export const setGetStartedMenuOpen$ = command(({ get, set }, open: boolean) => {
  // An old check-in must not interrupt a menu the user dismissed or reopened.
  set(resetCheckinFeedback$);
  set(menuOpen$, open);
  if (open) {
    set(reloadSlackOrg$);
    set(menuVersion$, { reload: get(reloadVersion$) });
  }
});

export const getStartedQuests$ = computed(
  async (get): Promise<readonly GetStartedQuest[]> => {
    const data = await get(getStartedStatus$);
    if (!data) {
      return [];
    }
    return data.quests.map((quest): GetStartedQuest => {
      let status: GetStartedQuestStatus = (
        quest.key === "checkin" ? data.claimedToday : quest.completedCount > 0
      )
        ? "done"
        : "todo";
      // A reviewed quest that has a claim in flight is waiting, not untouched.
      // Without this the workflow row kept offering its own action for as long
      // as the hourly worker took to reach the claim the user had just earned.
      if (
        status === "todo" &&
        PENDING_QUEST_KEYS.has(quest.key) &&
        quest.pendingCount > 0
      ) {
        status = "inReview";
      }
      return { ...quest, status };
    });
  },
);

/**
 * What linking a phone still pays, or null once it pays nothing -- already
 * earned, already linked, or not offered in this workspace.
 */
export const imessageQuestReward$ = computed(
  async (get): Promise<number | null> => {
    const quest = (await get(getStartedQuests$)).find((candidate) => {
      return candidate.key === "imessage";
    });
    return quest?.canEarnMore && quest.rewardAmount > 0
      ? quest.rewardAmount
      : null;
  },
);
export const getStartedStreak$ = computed(async (get) => {
  return (await get(getStartedStatus$))?.checkinStreak ?? 0;
});

export function summarizeGetStarted(
  quests: readonly GetStartedQuest[],
  checkinStreak: number,
) {
  return {
    remainingCredits: quests.reduce((sum, q) => {
      return (
        sum + (q.canEarnMore && q.status !== "inReview" ? q.rewardAmount : 0)
      );
    }, 0),
    checkinStreak,
  };
}

export function withDailyCheckin(
  quests: readonly GetStartedQuest[],
  receipt: DailyCheckinStatus,
): readonly GetStartedQuest[] {
  const advertised = quests.find((q) => {
    return q.key === "checkin";
  });
  const row: GetStartedQuest = {
    key: "checkin",
    status: receipt.checkedInToday ? "done" : "todo",
    canEarnMore: !receipt.checkedInToday,
    rewardAmount: receipt.checkedInToday ? 0 : (advertised?.rewardAmount ?? 0),
    rewardTarget: "user",
    completedCount: Number(receipt.checkedInToday),
    earnedCredits: advertised?.earnedCredits ?? 0,
    pendingCount: 0,
    limit: null,
  };
  return [
    row,
    ...quests.filter((q) => {
      return q.key !== "checkin";
    }),
  ];
}

/** Whether the panel's reward note is unfolded. */
const rewardsNoteOpenState$ = state(false);
export const rewardsNoteOpen$ = computed((get) => {
  return get(rewardsNoteOpenState$);
});
export const setRewardsNoteOpen$ = command(({ set }, open: boolean) => {
  set(rewardsNoteOpenState$, open);
});

/**
 * Which quest's intro dialog is open, if any.
 *
 * The panel is a dropdown and its rows close it on select, so the dialog that
 * explains a quest cannot live in the panel's own tree and is held here.
 */
const internalQuestIntroKey$ = state<GetStartedQuestKey | null>(null);
export const questIntroKey$ = computed((get) => {
  return get(internalQuestIntroKey$);
});
/**
 * The quest whose intro was last open. It outlives the close so the dialog's
 * body stays mounted through its exit transition instead of going blank.
 */
const internalQuestIntroLastKey$ = state<GetStartedQuestKey | null>(null);
export const questIntroLastKey$ = computed((get) => {
  return get(internalQuestIntroLastKey$);
});
const resetConnectorQuestSubscription$ = resetSignal();
export const closeQuestIntro$ = command(({ set }) => {
  set(resetConnectorQuestSubscription$);
  set(internalQuestIntroKey$, null);
});
export const openQuestIntro$ = command(
  ({ get, set }, key: GetStartedQuestKey, pageSignal: AbortSignal) => {
    pageSignal.throwIfAborted();
    if (key === "connector" && get(internalQuestIntroKey$) !== "connector") {
      const signal = set(resetConnectorQuestSubscription$, pageSignal);
      set(subscribeBuiltinConnectorChanges$, signal);
    } else if (key !== "connector") {
      set(resetConnectorQuestSubscription$);
    }
    set(internalQuestIntroKey$, key);
    set(internalQuestIntroLastKey$, key);
  },
);

export const startQuestWorkflow$ = command(({ set }, prompt: string) => {
  set(closeQuestIntro$);
  set(detachedNavigateTo$, ROUTES.home, {
    searchParams: new URLSearchParams({ prompt }),
  });
});

export const connectPhoneFromQuest$ = command(
  ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (get(questIntroKey$) === "imessage") {
      set(closeQuestIntro$);
    }
    return set(openAgentPhoneConnection$, signal);
  },
);

export const inviteFromQuest$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(closeQuestIntro$);
    await set(openSettingsDialogAt$, "people", signal);
  },
);

const checkinConfirmationState$ = state<{
  readonly receipt: GetStartedClaim | DailyCheckinStatus;
  readonly open: boolean;
} | null>(null);
export const checkinConfirmation$ = computed((get) => {
  return get(checkinConfirmationState$);
});
export const resetGetStartedMenu$ = command(({ set }) => {
  set(resetCheckinFeedback$);
  set(menuOpen$, false);
  set(menuVersion$, null);
  set(checkinConfirmationState$, null);
});
export const closeCheckinConfirmation$ = command(({ get, set }) => {
  const confirmation = get(checkinConfirmationState$);
  if (confirmation) {
    set(checkinConfirmationState$, { ...confirmation, open: false });
  }
});

const checkinRequestState$ = state<Promise<void> | null>(null);
export const checkinRequest$ = computed((get) => {
  return get(checkinRequestState$);
});

const claimGetStartedCheckin$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const feedbackSignal = set(resetCheckinFeedback$, signal);
    const identity = await get(authenticatedIdentity$);
    signal.throwIfAborted();
    const result = await accept(
      get(apiClient$)(getStartedContract).checkin({
        query: { receipt: "completion" },
        fetchOptions: { signal },
      }),
      [200, 202],
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 202 && result.body.checkin) {
      set(reloadGetStarted$);
      set(completedCheckin$, {
        userId: identity.userId,
        receipt: result.body.checkin,
      });
      if (!feedbackSignal.aborted) {
        set(setGetStartedMenuOpen$, false);
        set(checkinConfirmationState$, {
          receipt: result.body.checkin,
          open: true,
        });
      }
      return;
    }
    const granted = result.status === 200 && result.body.status === "granted";
    if (granted && !feedbackSignal.aborted) {
      set(setGetStartedMenuOpen$, false);
      set(checkinConfirmationState$, {
        receipt: result.body,
        open: true,
      });
    }
    // The financial receipt confirms success. Refreshing the list must not
    // delay or erase it, even if another service is slow or unavailable.
    set(reloadGetStarted$);
    await Promise.all([
      granted ? undefined : get(getStartedStatus$),
      set(reloadAccountMenuCreditBalances$, signal),
    ]);
    signal.throwIfAborted();
  },
);

export const checkInGetStarted$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const request = set(claimGetStartedCheckin$, signal);
    set(checkinRequestState$, request);
    await request;
  },
);

/** An authenticated app daemon; reward availability never delays route readiness. */
export const setupGetStartedRewards$ = command(
  ({ set }, signal: AbortSignal): void => {
    for (const [scope, topic] of [
      ["user", GET_STARTED_REWARDS_CHANGED_EVENT],
      ["org", GET_STARTED_REWARDS_CHANGED_EVENT],
      ["member", "billing:changed"],
      ["member", "agentphone:changed"],
    ] as const) {
      set(
        setAblyInvalidationLoop$,
        {
          topic,
          scope,
          invalidations: [reloadGetStarted$],
        },
        signal,
      );
    }
  },
);
