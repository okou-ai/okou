import type {
  GetStartedProgress,
  GetStartedQuestKey,
} from "@okouai/api-contracts/contracts/get-started";
import type { ReactNode } from "react";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  CalendarCheck,
  Presentation,
  Globe,
  Check,
  ChevronRight,
  Coins,
  Gift,
  Hash,
  Link2,
  Loader2,
  MessageCircle,
  Route,
  UserPlus,
} from "lucide-react";
import {
  Button,
  buttonVariants,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  Skeleton,
} from "@okouai/ui";
import { assistantName$ } from "../../signals/branding.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  checkInGetStarted$,
  checkinRequest$,
  dailyCheckin$,
  withDailyCheckin,
  summarizeGetStarted,
  getStartedMenuOpen$,
  getStartedProgress$,
  getStartedPanelProgress$,
  getStartedQuests$,
  getStartedStreak$,
  rewardsNoteOpen$,
  openQuestIntro$,
  inviteFromQuest$,
  setRewardsNoteOpen$,
  setGetStartedMenuOpen$,
  type GetStartedQuest,
  hasCurrentGetStartedPanel$,
} from "../../signals/okou-page/get-started.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { openAgentPhoneConnection$ } from "../../signals/okou-page/agentphone.ts";
import { openFriendReferral$ } from "../../signals/friend-referrals.ts";
import { AgentPhoneConnectDialog } from "./agentphone-connect-dialog.tsx";
import { FriendReferralDialog } from "./friend-referral-dialog.tsx";
import { GetStartedCheckinDialog } from "./get-started-checkin-dialog.tsx";
import {
  GetStartedQuestIntroDialog,
  questHasIntro,
} from "./get-started-quest-intro-dialog.tsx";

// The ring is drawn at 16px so it agrees with the `[&_svg]:size-4` that Button
// enforces on its descendants, and its geometry is fixed at that size.
const RING_RADIUS = 7;
const RING_CIRCUMFERENCE = 2 * Math.PI * RING_RADIUS;
const ENTRY_CLASS_NAME =
  "h-8 min-w-0 gap-2 rounded-surface-compact border border-surface-border bg-card px-[11px] text-foreground shadow-surface data-popup-open:bg-state-hover";

function QuestRing({ completed, total }: { completed: number; total: number }) {
  const fraction = completed / total;
  return (
    <svg
      viewBox="0 0 16 16"
      className="size-4 shrink-0"
      fill="none"
      strokeWidth={2}
      aria-hidden="true"
    >
      <circle cx={8} cy={8} r={RING_RADIUS} className="stroke-divider" />
      {fraction > 0 && (
        <circle
          cx={8}
          cy={8}
          r={RING_RADIUS}
          className="stroke-primary"
          strokeLinecap="round"
          strokeDasharray={RING_CIRCUMFERENCE}
          strokeDashoffset={RING_CIRCUMFERENCE * (1 - fraction)}
          transform="rotate(-90 8 8)"
        />
      )}
    </svg>
  );
}

// Every tile draws the task in the same muted line glyph, channels included.
// A full-colour brand mark was the one saturated block in the panel, pulled the
// eye to its row ahead of equal rewards, and nested a rounded app tile inside
// the rounded tile; the title already names the app. The colour marks stay on
// the surfaces that connect the app: the phone card, its connect page, Works.
const QUEST_ICONS = Object.freeze<Record<GetStartedQuestKey, ReactNode>>({
  presentation: <Presentation className="text-muted-foreground" />,
  website: <Globe className="text-muted-foreground" />,
  connector: <Link2 className="text-muted-foreground" />,
  slack: <Hash className="text-muted-foreground" />,
  imessage: <MessageCircle className="text-muted-foreground" />,
  workflow: <Route className="text-muted-foreground" />,
  invite: <UserPlus className="text-muted-foreground" />,
  checkin: <CalendarCheck className="text-muted-foreground" />,
});

interface QuestCopy {
  readonly name: string;
  readonly description?: string;
  /** The trailing unit on a reward that is paid more than once, if any. */
  readonly unit: string | null;
  /** The verb on the row's affordance, or null when the quest opens nothing. */
  readonly action: string | null;
}

function useQuestCopy(
  offersSlackAlternative: boolean,
): Record<GetStartedQuestKey, QuestCopy> {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  return {
    presentation: {
      name: t(($) => {
        return $.chat.homePage.getStarted.presentation.name;
      }),
      action: t(($) => {
        return $.chat.homePage.getStarted.presentation.action;
      }),
      unit: null,
    },
    website: {
      name: t(($) => {
        return $.chat.homePage.getStarted.website.name;
      }),
      action: t(($) => {
        return $.chat.homePage.getStarted.website.action;
      }),
      unit: null,
    },
    connector: {
      name: t(($) => {
        return $.chat.homePage.getStarted.connector.name;
      }),
      description: t(($) => {
        return $.chat.homePage.getStarted.connector.description;
      }),
      unit: t(($) => {
        return $.chat.homePage.getStarted.connector.unit;
      }),
      action: t(($) => {
        return $.chat.homePage.getStarted.connector.action;
      }),
    },
    slack: {
      name: t(
        ($) => {
          return $.chat.homePage.getStarted.slack.name;
        },
        { assistantName },
      ),
      description: t(($) => {
        return $.chat.homePage.getStarted.slack.description;
      }),
      unit: null,
      action: t(($) => {
        return $.chat.homePage.getStarted.slack.action;
      }),
    },
    imessage: {
      name: offersSlackAlternative
        ? t(($) => {
            return $.chat.homePage.getStarted.messaging.name;
          })
        : t(($) => {
            return $.chat.homePage.getStarted.imessage.name;
          }),
      description: t(
        ($) => {
          return $.chat.homePage.getStarted.imessage.description;
        },
        { assistantName },
      ),
      unit: null,
      action: t(($) => {
        return $.chat.homePage.getStarted.imessage.action;
      }),
    },
    workflow: {
      name: t(($) => {
        return $.chat.homePage.getStarted.workflow.name;
      }),
      description: t(($) => {
        return $.chat.homePage.getStarted.workflow.description;
      }),
      unit: null,
      action: t(($) => {
        return $.chat.homePage.getStarted.workflow.action;
      }),
    },
    invite: {
      name: t(($) => {
        return $.chat.homePage.getStarted.invite.name;
      }),
      description: t(($) => {
        return $.chat.homePage.getStarted.invite.description;
      }),
      unit: t(($) => {
        return $.chat.homePage.getStarted.invite.unit;
      }),
      action: t(($) => {
        return $.chat.homePage.getStarted.invite.action;
      }),
    },
    checkin: {
      name: t(($) => {
        return $.chat.homePage.getStarted.checkin.name;
      }),
      description: t(($) => {
        return $.chat.homePage.getStarted.checkin.description;
      }),
      unit: t(($) => {
        return $.chat.homePage.getStarted.checkin.unit;
      }),
      action: t(($) => {
        return $.chat.homePage.getStarted.checkin.action;
      }),
    },
  };
}

/**
 * What the quest pays, shown at the head of the row's second line.
 *
 * It led the trailing edge until the rows gained an affordance, and only one
 * of the two can sit there: a row that states its price where its button
 * belongs reads as a label rather than something to press. The amount keeps
 * the brand foreground so it still carries the row, and the unit stays muted
 * so the eye lands on the number.
 */
function QuestReward({
  amount,
  earned,
}: {
  amount: number;
  /** A banked reward is history, so it drops out of the brand foreground. */
  earned: boolean;
}) {
  const numberFormat = useGet(numberFormat$);
  return (
    <span
      className={`flex items-center gap-1 text-xs font-semibold tabular-nums ${
        earned ? "text-muted-foreground" : "text-brand-text"
      }`}
    >
      <Coins className="size-3 shrink-0" />+{numberFormat.format(amount)}
    </span>
  );
}

/**
 * The row's action.
 *
 * The row itself is the menu item, so this is a span: a control nested inside
 * an option is invalid for the menu's roles. It borrows `buttonVariants` so the
 * two cannot drift, and every action is drawn at 76px -- "Check in" is the
 * widest label -- so the left edges line up with the right edges.
 */
function QuestAction({
  label,
  pending = false,
}: {
  label: string;
  pending?: boolean;
}) {
  return (
    <span
      aria-hidden="true"
      className={buttonVariants({
        variant: "neutral",
        size: "xs",
        className: "pointer-events-none relative w-[76px] shrink-0 px-0",
      })}
    >
      <span className={pending ? "invisible" : undefined}>{label}</span>
      {pending && <Loader2 className="absolute animate-spin" />}
    </span>
  );
}

// A quest row renders as a menu item, or as a plain div once nothing is left to
// open, so the row class has to carry the two rules `DropdownMenuItem` applies
// on its own: the menu's text size and the 16px icon. Without them a finished
// quest fell back to the document's 16px text and lucide's 24px default, which
// set the done rows a size above the rows beside them and pushed their titles
// 8px further right than the rest of the column.
// A 36px tile, the title column, and a 76px trailing slot. The tile is sized
// against the two-line text block beside it -- at 28 it sat 10px short of the
// block and read as floating.
const QUEST_ROW_CLASS =
  "grid grid-cols-[36px_minmax(0,1fr)_76px] items-center gap-3 px-3 py-2 text-sm [&_svg]:size-4 [&_svg]:shrink-0";

/**
 * The state a row carries, as one muted fragment after a middot.
 *
 * The descriptions moved to the intro dialogs, so the second line went with
 * them; what is left is the part the dialog cannot know -- how far along this
 * user is. Facts, not prose.
 */
function useQuestState(
  quest: GetStartedQuest,
  /** Consecutive days, which only the check-in row states. */
  checkinStreak: number,
  completedWithoutCredits: boolean,
): string | null {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  if (quest.status === "inReview") {
    return null;
  }
  if (quest.key === "checkin") {
    // The streak is the whole reason anyone comes back tomorrow, and it is the
    // one fact about this quest that neither its name nor its reward carries.
    return checkinStreak > 0
      ? t(
          ($) => {
            return $.chat.homePage.getStarted.streak;
          },
          { amount: numberFormat.format(checkinStreak) },
        )
      : null;
  }
  if (
    (quest.key === "connector" || quest.key === "invite") &&
    quest.limit !== null
  ) {
    const counts = `${numberFormat.format(quest.completedCount)}/${numberFormat.format(quest.limit)}`;
    return quest.pendingCount > 0
      ? `${counts} · ${t(
          ($) => {
            return $.chat.homePage.getStarted.pendingState;
          },
          { amount: numberFormat.format(quest.pendingCount) },
        )}`
      : counts;
  }
  return completedWithoutCredits
    ? t(($) => {
        return $.activity.statuses.completed;
      })
    : null;
}

function displayedQuestCredits(quest: GetStartedQuest, done: boolean) {
  if (done && quest.key !== "checkin") {
    return quest.earnedCredits;
  }
  return quest.rewardAmount;
}

function QuestRowBody({
  quest,
  copy,
  checkinStreak,
  pending,
}: {
  quest: GetStartedQuest;
  copy: QuestCopy;
  checkinStreak: number;
  pending: boolean;
}) {
  const { t } = useTranslation();
  const done = quest.status === "done" && !quest.canEarnMore && !pending;
  const actionable = quest.canEarnMore && quest.status !== "inReview";
  const amount = displayedQuestCredits(quest, done);
  const state = useQuestState(quest, checkinStreak, done && amount === 0);
  // The check-in is the one quest whose name depends on its state: every other
  // row names a thing to do once, and this one is asked again tomorrow, so
  // once today is claimed it reports what happened instead of repeating the
  // instruction.
  const name =
    quest.key === "checkin" && done
      ? t(($) => {
          return $.chat.homePage.getStarted.checkedIn;
        })
      : copy.name;
  return (
    <>
      <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
        {QUEST_ICONS[quest.key]}
      </span>
      <span className="min-w-0">
        <span
          className={`block truncate ${done ? "text-muted-foreground" : ""}`}
        >
          {name}
        </span>
        {/* A finished task shows only credits its wallet actually received. */}
        <span className="mt-0.5 flex min-w-0 items-center truncate text-xs">
          {amount > 0 && (
            <QuestReward amount={amount} earned={quest.earnedCredits > 0} />
          )}
          {state !== null && (
            <span
              className={cn(
                "truncate text-muted-foreground",
                amount > 0 && "ml-1.5",
              )}
            >
              {amount > 0 && "· "}
              {state}
            </span>
          )}
        </span>
      </span>
      {/* One trailing slot, one meaning: finished, waiting, or pressable. */}
      <span className="flex items-center justify-end">
        {!pending && done && <Check className="shrink-0 text-chart-green" />}
        {!pending && quest.status === "inReview" && (
          <span className="text-xs text-muted-foreground">
            {t(($) => {
              return $.chat.homePage.getStarted.inReview;
            })}
          </span>
        )}
        {(actionable || pending) && copy.action !== null && (
          <QuestAction label={copy.action} pending={pending} />
        )}
      </span>
    </>
  );
}

function QuestRow({
  quest,
  copy,
  onSelect,
  checkinStreak,
  opensModal = false,
  pending = false,
}: {
  quest: GetStartedQuest;
  copy: QuestCopy;
  onSelect: (() => void) | null;
  checkinStreak: number;
  /** Whether selecting the row opens a dialog rather than navigating. */
  opensModal?: boolean;
  pending?: boolean;
}) {
  const body = (
    <QuestRowBody
      quest={quest}
      copy={copy}
      checkinStreak={checkinStreak}
      pending={pending}
    />
  );
  const testId = `get-started-quest-${quest.key}`;

  // A quest with nothing left to open is a status line, not a control, so it
  // renders without a hover state rather than as a menu item that does nothing.
  if (onSelect === null) {
    return (
      <div className={QUEST_ROW_CLASS} aria-busy={pending} data-testid={testId}>
        {body}
      </div>
    );
  }

  // A row that opens a dialog stays on the shared modal-item composition
  // path: a plain menu item closes the menu on click and takes the dialog it
  // just opened down with it.
  if (opensModal) {
    return (
      <DropdownMenuItem
        className={QUEST_ROW_CLASS}
        onClick={onSelect}
        data-testid={testId}
      >
        {body}
      </DropdownMenuItem>
    );
  }

  return (
    <DropdownMenuItem
      className={QUEST_ROW_CLASS}
      onClick={onSelect}
      disabled={pending}
      aria-busy={pending}
      closeOnClick={quest.key !== "checkin"}
      data-testid={testId}
    >
      {body}
    </DropdownMenuItem>
  );
}

/**
 * Quest actions that perform work or open another dialog. Static browse
 * destinations belong to the links in the intro dialog.
 */
type CreationActions = {
  onCreate: (kind: "presentation" | "website") => void;
};

function useQuestHandoffs(
  onCreate: CreationActions["onCreate"],
  connectPhone: () => void,
): Record<"imessage" | "invite" | "presentation" | "website", () => void> {
  const pageSignal = useGet(pageSignal$);
  const invite = useSet(inviteFromQuest$);
  return {
    presentation: () => {
      onCreate("presentation");
    },
    website: () => {
      onCreate("website");
    },
    imessage: connectPhone,
    invite: () => {
      detach(invite(pageSignal), Reason.DomCallback);
    },
  };
}

/**
 * What a row does when it is selected.
 *
 * A quest that has something to explain opens its dialog first and the
 * dialog performs the handoff; every other quest keeps going straight to its
 * destination.
 */
function useQuestActions(
  handoffs: ReturnType<typeof useQuestHandoffs>,
  offersSlackAlternative: boolean,
  checkIn: () => void,
): Record<GetStartedQuestKey, () => void> {
  const pageSignal = useGet(pageSignal$);
  const openQuestIntro = useSet(openQuestIntro$);
  return {
    ...handoffs,
    imessage: offersSlackAlternative
      ? () => {
          openQuestIntro("imessage", pageSignal);
        }
      : handoffs.imessage,
    checkin: checkIn,
    connector: () => {
      openQuestIntro("connector", pageSignal);
    },
    slack: () => {
      openQuestIntro("slack", pageSignal);
    },
    workflow: () => {
      openQuestIntro("workflow", pageSignal);
    },
    invite: () => {
      openQuestIntro("invite", pageSignal);
    },
  };
}

/** The reward rules, unfolded in place rather than behind another surface. */
function RewardsNote() {
  const { t } = useTranslation();
  const open = useGet(rewardsNoteOpen$);
  const setOpen = useSet(setRewardsNoteOpen$);
  return (
    <div className="mt-2">
      <button
        type="button"
        className="flex w-full items-center gap-1 rounded-lg px-3 py-2 text-left text-xs text-muted-foreground transition-colors hover:bg-state-hover [&_svg]:size-3 [&_svg]:shrink-0"
        onClick={() => {
          setOpen(!open);
        }}
        aria-expanded={open}
      >
        <span>
          {t(($) => {
            return $.chat.homePage.getStarted.howRewardsWork;
          })}
        </span>
        <ChevronRight
          className={`transition-transform ${open ? "rotate-90" : ""}`}
        />
      </button>
      {open && (
        <p className="px-3 pb-1 text-xs leading-[1.5] text-muted-foreground">
          {t(($) => {
            return $.chat.homePage.getStarted.rewardsNote;
          })}
        </p>
      )}
    </div>
  );
}

function QuestPanelSkeleton({ total }: { total: number }) {
  return (
    <div aria-busy="true">
      <div className="flex h-[34px] items-center px-3">
        <Skeleton className="h-3 w-36 rounded" />
      </div>
      {Array.from({ length: total }, (_, index) => {
        return (
          <div
            key={index}
            className={QUEST_ROW_CLASS}
            data-testid="get-started-quest-skeleton"
          >
            <Skeleton className="size-9" />
            <div className="flex flex-col gap-2 py-1">
              <Skeleton className="h-3 w-3/4 rounded" />
              <Skeleton className="h-2.5 w-1/3 rounded" />
            </div>
            <Skeleton className="h-7 w-full" />
          </div>
        );
      })}
      <div className="mt-2 flex h-8 items-center px-3">
        <Skeleton className="h-3 w-32 rounded" />
      </div>
    </div>
  );
}

function FriendReferralRow({ onSelect }: { readonly onSelect: () => void }) {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem
      className={QUEST_ROW_CLASS}
      onClick={onSelect}
      data-testid="get-started-friend-referral"
    >
      <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
        <Gift className="text-muted-foreground" />
      </span>
      <span className="min-w-0">
        <span className="block truncate">
          {t(($) => {
            return $.friendReferrals.title;
          })}
        </span>
        <span className="mt-0.5 block truncate text-xs text-muted-foreground">
          {t(($) => {
            return $.friendReferrals.dialogTitle;
          })}
        </span>
      </span>
      <span className="flex items-center justify-end">
        <QuestAction
          label={t(($) => {
            return $.chat.homePage.getStarted.invite.action;
          })}
        />
      </span>
    </DropdownMenuItem>
  );
}

function GetStartedPanel({
  handoffs,
  total,
  onOpenFriendReferral,
}: {
  total: number;
  handoffs: ReturnType<typeof useQuestHandoffs>;
  onOpenFriendReferral: () => void;
}) {
  const { quests, checkinStreak, hasCampaign, retry } = useQuestPanel();
  const setMenuOpen = useSet(setGetStartedMenuOpen$);
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const offersSlackAlternative = quests.some((quest) => {
    return quest.offersSlackAlternative;
  });
  const copy = useQuestCopy(offersSlackAlternative);
  const pageSignal = useGet(pageSignal$);
  const checkinLoadable = useLoadable(checkinRequest$);
  const checkIn = useSet(checkInGetStarted$);
  const actions = useQuestActions(handoffs, offersSlackAlternative, () => {
    detach(checkIn(pageSignal), Reason.DomCallback);
  });
  if (quests.length === 0) {
    if (total === 0) {
      return <FriendReferralRow onSelect={onOpenFriendReferral} />;
    }
    return retry ? (
      <DropdownMenuItem
        onClick={() => {
          setMenuOpen(true);
        }}
        closeOnClick={false}
      >
        {t(($) => {
          return $.chat.workspace.retry;
        })}
      </DropdownMenuItem>
    ) : (
      <QuestPanelSkeleton total={total} />
    );
  }
  const opensModal = (quest: GetStartedQuest): boolean => {
    return questHasIntro(quest.key);
  };
  // A newer API can add quests while this App is open. Filter before summing
  // and rendering until the API only sends keys supported by each client.
  const orderedQuests = quests.filter((quest) => {
    return Object.hasOwn(copy, quest.key);
  });
  const summary = summarizeGetStarted(orderedQuests, checkinStreak);
  // The check-in leads whatever its state, because it is asked again tomorrow:
  // a daily row that changes place with the day would have to be found again
  // every morning. Behind it, finished work sinks to the bottom, so what is
  // still claimable leads the rest of the list.
  orderedQuests.sort((left, right) => {
    const rank = (quest: GetStartedQuest): number => {
      if (quest.key === "checkin") {
        return 0;
      }
      return quest.status === "done" && !quest.canEarnMore ? 2 : 1;
    };
    return rank(left) - rank(right);
  });
  const selectHandler = (quest: GetStartedQuest): (() => void) | null => {
    return quest.canEarnMore && quest.status !== "inReview"
      ? actions[quest.key]
      : null;
  };

  // 420px with a 16px outer radius and an 8px tray. The total is the panel
  // talking about the whole list rather than about any one quest, so it takes
  // a header line on the tray and leaves every row on one grid: one tile
  // column, one title column, one 76px trailing slot, one content edge. Only
  // what is still claimable is stated: an earned total summed every reward the
  // user ever claimed, across workspaces and past its expiry, so it never
  // matched the balance.
  return (
    <>
      {hasCampaign && (
        <p className="min-w-0 truncate px-3 pb-2 pt-1.5 text-[13px] font-semibold tabular-nums">
          {t(
            ($) => {
              return $.chat.homePage.getStarted.toGo;
            },
            { amount: numberFormat.format(summary.remainingCredits) },
          )}
        </p>
      )}
      <div>
        {orderedQuests.map((quest) => {
          return (
            <QuestRow
              key={quest.key}
              quest={quest}
              copy={copy[quest.key]}
              onSelect={selectHandler(quest)}
              checkinStreak={summary.checkinStreak}
              opensModal={opensModal(quest)}
              pending={
                quest.key === "checkin" && checkinLoadable.state === "loading"
              }
            />
          );
        })}
      </div>
      <div className="my-1.5 h-px bg-divider" />
      <FriendReferralRow onSelect={onOpenFriendReferral} />
      {hasCampaign && <RewardsNote />}
    </>
  );
}

/**
 * The home corner's onboarding entry.
 *
 * It takes the same shape as the growth control beside it — 32px tall, the same
 * 12px radius, hairline and card shadow — so the two read as one row rather
 * than as a control and a banner. The ring is the only mark the corner gains.
 */
export function GetStartedEntry({ onCreate }: CreationActions) {
  return (
    <>
      <GetStartedMenu onCreate={onCreate} />
      <GetStartedCheckinDialog />
    </>
  );
}

function GetStartedEntrySkeleton() {
  const { t } = useTranslation();
  return (
    <div
      aria-busy="true"
      className={cn(
        buttonVariants({ variant: "quiet", size: "sm" }),
        ENTRY_CLASS_NAME,
        "pointer-events-none",
      )}
    >
      <QuestRing completed={0} total={1} />
      <span className="truncate text-[13px] font-medium">
        {t(($) => {
          return $.chat.homePage.getStarted.title;
        })}
      </span>
      <span aria-hidden="true" className="h-4 w-px shrink-0 bg-divider" />
      <Skeleton aria-hidden="true" className="h-3 rounded">
        <span className="invisible text-xs font-semibold tabular-nums">
          {t(
            ($) => {
              return $.chat.homePage.getStarted.stepCount;
            },
            { completed: 0, total: 0 },
          )}
        </span>
      </Skeleton>
    </div>
  );
}

function useQuestPanel() {
  const native = useLoadable(dailyCheckin$);
  const receipt = native.state === "hasData" ? native.data : null;
  const questsLoadable = useLastLoadable(getStartedQuests$);
  const streakLoadable = useLastLoadable(getStartedStreak$);
  const otherQuests =
    questsLoadable.state === "hasData" ? questsLoadable.data : [];
  const quests = receipt ? withDailyCheckin(otherQuests, receipt) : otherQuests;
  const campaignStreak =
    streakLoadable.state === "hasData" ? streakLoadable.data : 0;
  const failed =
    questsLoadable.state === "hasError" || streakLoadable.state === "hasError";
  const loading =
    questsLoadable.state === "loading" || streakLoadable.state === "loading";
  return {
    quests,
    checkinStreak: receipt?.streak ?? campaignStreak,
    hasCampaign: otherQuests.length > 0,
    retry:
      failed ||
      native.state === "hasError" ||
      (!loading && native.state === "hasData"),
  };
}

function GetStartedMenu({ onCreate }: CreationActions) {
  const entry = useLastLoadable(getStartedProgress$);
  if (entry.state === "hasError") {
    return null;
  }
  if (entry.state === "loading") {
    return <GetStartedEntrySkeleton />;
  }
  return <QuestMenu counter={entry.data} onCreate={onCreate} />;
}

function QuestCounter({ progress }: { progress: GetStartedProgress }) {
  const hasPanel = useGet(hasCurrentGetStartedPanel$);
  return hasPanel ? (
    <PanelCounter fallback={progress} />
  ) : (
    <ProgressCount counter={progress} />
  );
}

function PanelCounter({ fallback }: { fallback: GetStartedProgress }) {
  const latest = useLastResolved(getStartedPanelProgress$);
  return <ProgressCount counter={latest ?? fallback} />;
}

function ProgressCount({ counter }: { counter: GetStartedProgress }) {
  const { t } = useTranslation();
  if (counter.total === 0) {
    return (
      <>
        <Gift className="size-4 shrink-0 text-muted-foreground" aria-hidden />
        <span className="truncate text-[13px] font-medium">
          {t(($) => {
            return $.chat.homePage.getStarted.title;
          })}
        </span>
      </>
    );
  }
  return (
    <>
      <QuestRing completed={counter.completed} total={counter.total} />
      <span className="truncate text-[13px] font-medium">
        {t(($) => {
          return $.chat.homePage.getStarted.title;
        })}
      </span>
      <span aria-hidden="true" className="h-4 w-px shrink-0 bg-divider" />
      <span className="text-xs font-semibold tabular-nums text-muted-foreground">
        {t(
          ($) => {
            return $.chat.homePage.getStarted.stepCount;
          },
          { completed: counter.completed, total: counter.total },
        )}
      </span>
    </>
  );
}

function QuestMenu({
  counter,
  onCreate,
}: CreationActions & { counter: GetStartedProgress }) {
  const menuOpen = useGet(getStartedMenuOpen$);
  const setMenuOpen = useSet(setGetStartedMenuOpen$);
  // The phone dialog outlives the dropdown that opened it, so its connection
  // code stays with this shared owner.
  const [connectionCodeLoadable, createConnectionCode] = useLoadableSet(
    openAgentPhoneConnection$,
  );
  const [referral, openReferral] = useLoadableSet(openFriendReferral$);
  const pageSignal = useGet(pageSignal$);
  const requestConnectionCode = () => {
    detach(createConnectionCode(pageSignal), Reason.DomCallback);
  };
  const openFriendReferral = () => {
    detach(openReferral(pageSignal), Reason.DomCallback);
  };
  const handoffs = useQuestHandoffs(onCreate, requestConnectionCode);

  return (
    <>
      <DropdownMenu open={menuOpen} onOpenChange={setMenuOpen}>
        <DropdownMenuTrigger
          render={
            <Button
              type="button"
              variant="quiet"
              size="sm"
              className={ENTRY_CLASS_NAME}
              data-testid="get-started-entry"
            />
          }
        >
          <QuestCounter progress={counter} />
        </DropdownMenuTrigger>
        <DropdownMenuContent
          align="end"
          className="w-[420px] rounded-[16px] p-2"
        >
          <GetStartedPanel
            handoffs={handoffs}
            total={counter.total}
            onOpenFriendReferral={openFriendReferral}
          />
        </DropdownMenuContent>
      </DropdownMenu>
      <GetStartedQuestIntroDialog
        onImessage={handoffs.imessage}
        onInvite={handoffs.invite}
      />
      <AgentPhoneConnectDialog
        connectionCode={
          connectionCodeLoadable.state === "hasData"
            ? connectionCodeLoadable.data
            : null
        }
        connectionCodeFailed={connectionCodeLoadable.state === "hasError"}
      />
      <FriendReferralDialog
        data={referral.state === "hasData" ? referral.data : null}
        loading={referral.state === "loading"}
        failed={referral.state === "hasError"}
        onRetry={openFriendReferral}
      />
    </>
  );
}
