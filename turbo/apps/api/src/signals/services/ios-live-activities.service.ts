import { createHash } from "node:crypto";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { iosLiveActivities } from "@okouai/db/schema/ios-live-activity";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { command } from "ccstate";
import {
  and,
  arrayContains,
  desc,
  eq,
  gt,
  inArray,
  isNull,
  lt,
  or,
  sql,
} from "drizzle-orm";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { hasApnsConfiguration, sendApnsNotification } from "../external/apns";
import { writeDb$ } from "../external/db";
import { waitUntil } from "../context/wait-until";
import { bestEffort, settle } from "../utils";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  isActiveNativePushSession$,
  isClerkSessionCheckUnavailable,
} from "./native-push-session.service";

const log = logger("api:live-activity");

/** ActivityKit ends an activity after eight hours. */
const ACTIVITY_LIFETIME_MS = 8 * 60 * 60_000;
/**
 * The App registers its activity just after its send, so the send's run can
 * predate the activity by moments; an ended run created earlier than this
 * belongs to an earlier send.
 */
const SENT_GRACE_MS = 2 * 60_000;
/** The activity shows as possibly out of date when no update arrives for this long. */
const STALE_AFTER_MS = 30 * 60_000;
/** An ended activity stays on the Lock Screen this long. */
const DISMISS_AFTER_MS = 15 * 60_000;
/** Progress refreshes resend unchanged content this often, moving its stale date. */
const REFRESH_AFTER_MS = 20 * 60_000;
/** Rows the activity's Lock Screen presentation fits (`ContentState.shown`). */
const SHOWN = 3;
/** Swift's default `Date` coding counts seconds from 2001-01-01. */
const APPLE_EPOCH_SECONDS = 978_307_200;

// The web's first-emoji rule for a chat title's status (`getChatThreadTitleParts`).
const TITLE_EMOJI =
  /(?:[\u{1f1e6}-\u{1f1ff}]{2}|[#*0-9]️?⃣|\p{Extended_Pictographic}(?:️|︎)?(?:[\u{1f3fb}-\u{1f3ff}])?(?:‍\p{Extended_Pictographic}(?:️|︎)?(?:[\u{1f3fb}-\u{1f3ff}])?)*)/u;

type TaskState =
  "needsYou" | "working" | "queued" | "finished" | "failed" | "stopped";

const RANK: Readonly<Record<TaskState, number>> = {
  needsYou: 0,
  working: 1,
  queued: 2,
  failed: 3,
  finished: 4,
  stopped: 5,
};

/** One task as `OkouTaskActivityAttributes.Item` decodes it. */
interface Task {
  readonly id: string;
  readonly title: string;
  readonly emoji?: string;
  readonly state: TaskState;
  readonly startedAt: number;
  readonly endedAt?: number;
  readonly detail?: string;
}

/** How a run's end reads in the activity and in its one alert. */
interface TaskEnd {
  readonly threadId: string;
  readonly title: string;
  readonly body: string;
  readonly detail: string | null;
}

type LiveActivity = typeof iosLiveActivities.$inferSelect;

function clip(text: string, length: number): string {
  const graphemes = Array.from(text.trim());
  return graphemes.length > length
    ? `${graphemes.slice(0, length - 1).join("")}…`
    : graphemes.join("");
}

function appleDate(ms: number): number {
  return ms / 1000 - APPLE_EPOCH_SECONDS;
}

function titleParts(title: string): { emoji?: string; text: string } {
  const trimmed = title.trim();
  const match = TITLE_EMOJI.exec(trimmed);
  if (!match) {
    return { text: trimmed };
  }
  const text = [
    trimmed.slice(0, match.index).trim(),
    trimmed.slice(match.index + match[0].length).trim(),
  ]
    .filter(Boolean)
    .join(" ");
  return { emoji: match[0], text: text || match[0] };
}

/** The activity summary holds a few phrases, one per line. */
function firstActivityPhrase(activity: string | null): string | undefined {
  return activity?.split(/\r?\n/u).find((line) => {
    return line.trim();
  });
}

function isEnded(state: TaskState): boolean {
  return state === "finished" || state === "failed" || state === "stopped";
}

function endedState(status: string): TaskState {
  if (status === "completed") {
    return "finished";
  }
  return status === "cancelled" ? "stopped" : "failed";
}

/** Mirrors `ContentState.init(tasks:updatedAt:)`, which push updates bypass. */
function liveActivityContentState(tasks: readonly Task[], updatedAt: number) {
  const ordered = tasks
    .map((task, index) => {
      return { task, index };
    })
    .sort((a, b) => {
      return RANK[a.task.state] - RANK[b.task.state] || a.index - b.index;
    })
    .map(({ task }) => {
      return task;
    });
  const count = (state: TaskState) => {
    return tasks.filter((task) => {
      return task.state === state;
    }).length;
  };
  const needsYou = count("needsYou");
  const working = count("working");
  const queued = count("queued");
  return {
    items: ordered.slice(0, SHOWN),
    needsYou,
    working,
    queued,
    ended: tasks.length - needsYou - working - queued,
    updatedAt: appleDate(updatedAt),
  };
}

const loadTasks$ = command(
  async (
    { set },
    activity: LiveActivity,
    end: TaskEnd | undefined,
    signal: AbortSignal,
  ): Promise<Task[]> => {
    const db = set(writeDb$);
    const threadIds = [...new Set(activity.threadIds)];
    const [threads, runs, queued] = await Promise.all([
      db
        .select({
          id: chatThreads.id,
          title: chatThreads.title,
          hidden: chatThreads.hidden,
          archived: chatThreads.archived,
        })
        .from(chatThreads)
        .where(
          and(
            eq(chatThreads.userId, activity.userId),
            eq(chatThreads.orgId, activity.orgId),
            inArray(chatThreads.id, threadIds),
          ),
        ),
      db
        .selectDistinctOn([agentRuns.chatThreadId], {
          threadId: agentRuns.chatThreadId,
          status: agentRuns.status,
          prompt: agentRuns.prompt,
          createdAt: agentRuns.createdAt,
          startedAt: agentRuns.startedAt,
          completedAt: agentRuns.completedAt,
          activity: activeAgentRuns.summary,
        })
        .from(agentRuns)
        .leftJoin(activeAgentRuns, eq(activeAgentRuns.runId, agentRuns.id))
        .where(
          and(
            eq(agentRuns.userId, activity.userId),
            eq(agentRuns.orgId, activity.orgId),
            inArray(agentRuns.chatThreadId, threadIds),
          ),
        )
        .orderBy(agentRuns.chatThreadId, desc(agentRuns.createdAt)),
      db
        .select({
          threadId: queuedChatThreads.chatThreadId,
          queuedAt: queuedChatThreads.queuedAt,
        })
        .from(queuedChatThreads)
        .where(inArray(queuedChatThreads.chatThreadId, threadIds)),
    ]);
    signal.throwIfAborted();
    const threadById = new Map(
      threads.map((thread) => {
        return [thread.id, thread];
      }),
    );
    const runByThread = new Map(
      runs.map((run) => {
        return [run.threadId, run];
      }),
    );
    const queuedAt = new Map(
      queued.map((row) => {
        return [row.threadId, row.queuedAt];
      }),
    );
    const sentAfter = activity.startedAt.getTime() - SENT_GRACE_MS;
    return threadIds.flatMap((threadId): Task[] => {
      const thread = threadById.get(threadId);
      if (!thread || thread.hidden || thread.archived) {
        return [];
      }
      const run = runByThread.get(threadId);
      const parts = titleParts(
        thread.title ?? run?.prompt ?? BRAND_PRESENTATION.assistantName,
      );
      const base = {
        id: threadId,
        title: clip(parts.text, 60),
        ...(parts.emoji ? { emoji: parts.emoji } : {}),
      };
      const detail = (text: string | null | undefined) => {
        return text?.trim() ? { detail: clip(text, 90) } : {};
      };
      if (run && (run.status === "pending" || run.status === "running")) {
        return [
          {
            ...base,
            state: "working",
            startedAt: appleDate((run.startedAt ?? run.createdAt).getTime()),
            ...detail(firstActivityPhrase(run.activity)),
          },
        ];
      }
      const waiting = queuedAt.get(threadId);
      if (waiting) {
        return [
          { ...base, state: "queued", startedAt: appleDate(waiting.getTime()) },
        ];
      }
      if (!run?.completedAt || run.createdAt.getTime() < sentAfter) {
        return [];
      }
      return [
        {
          ...base,
          state: endedState(run.status),
          startedAt: appleDate((run.startedAt ?? run.createdAt).getTime()),
          endedAt: appleDate(run.completedAt.getTime()),
          ...detail(
            end?.threadId === threadId
              ? end.detail
              : firstActivityPhrase(run.activity),
          ),
        },
      ];
    });
  },
);

const endLiveActivity$ = command(
  async (
    { set },
    activity: Pick<LiveActivity, "installationId" | "activityId">,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(writeDb$)
      .update(iosLiveActivities)
      .set({ endedAt: new Date(now()) })
      .where(
        and(
          eq(iosLiveActivities.installationId, activity.installationId),
          eq(iosLiveActivities.activityId, activity.activityId),
          isNull(iosLiveActivities.endedAt),
        ),
      );
    signal.throwIfAborted();
  },
);

interface LivePush {
  readonly at: number;
  readonly digest: string;
  readonly ending: boolean;
  readonly alert: boolean;
  readonly payload: string;
}

/** The push for an activity's tasks; none while its chats show nothing. */
function livePush(
  tasks: readonly Task[],
  end: TaskEnd | undefined,
  at: number,
): LivePush | null {
  // Between a queue claim and its run a chat can show nothing; wait for it.
  if (tasks.length === 0) {
    return null;
  }
  const ending = tasks.every((task) => {
    return isEnded(task.state);
  });
  const content = liveActivityContentState(tasks, at);
  const alert =
    end &&
    tasks.some((task) => {
      return task.id === end.threadId && isEnded(task.state);
    })
      ? end
      : undefined;
  const seconds = Math.floor(at / 1000);
  return {
    at,
    ending,
    alert: alert !== undefined,
    digest: createHash("sha256")
      .update(JSON.stringify({ ...content, updatedAt: null, ending }))
      .digest("base64url"),
    payload: JSON.stringify({
      aps: {
        timestamp: seconds,
        event: ending ? "end" : "update",
        "content-state": content,
        ...(ending
          ? { "dismissal-date": seconds + DISMISS_AFTER_MS / 1000 }
          : { "stale-date": seconds + STALE_AFTER_MS / 1000 }),
        ...(alert
          ? {
              alert: {
                title: clip(alert.title, 60),
                body: clip(alert.body, 150),
                sound: "default",
              },
            }
          : {}),
      },
    }),
  };
}

/**
 * Claims a push before sending it, so concurrent triggers skip content that
 * was already sent. An alert always sends: it is the run's one notification.
 */
const claimPush$ = command(
  async (
    { set },
    activity: LiveActivity,
    push: LivePush,
    refresh: boolean,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [claimed] = await set(writeDb$)
      .update(iosLiveActivities)
      .set({
        contentDigest: push.digest,
        pushedAt: new Date(push.at),
        ...(push.ending ? { endedAt: new Date(push.at) } : {}),
      })
      .where(
        and(
          eq(iosLiveActivities.installationId, activity.installationId),
          eq(iosLiveActivities.activityId, activity.activityId),
          isNull(iosLiveActivities.endedAt),
          push.alert
            ? undefined
            : or(
                sql`${iosLiveActivities.contentDigest} IS DISTINCT FROM ${push.digest}`,
                refresh
                  ? lt(
                      iosLiveActivities.pushedAt,
                      new Date(push.at - REFRESH_AFTER_MS),
                    )
                  : undefined,
              ),
        ),
      )
      .returning({ installationId: iosLiveActivities.installationId });
    signal.throwIfAborted();
    return claimed !== undefined;
  },
);

const releaseClaimedPush$ = command(
  async (
    { set },
    activity: Pick<LiveActivity, "installationId" | "activityId">,
    push: Pick<LivePush, "digest">,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(writeDb$)
      .update(iosLiveActivities)
      .set({ contentDigest: null, endedAt: null })
      .where(
        and(
          eq(iosLiveActivities.installationId, activity.installationId),
          eq(iosLiveActivities.activityId, activity.activityId),
          eq(iosLiveActivities.contentDigest, push.digest),
        ),
      );
    signal.throwIfAborted();
  },
);

/**
 * Applies the provider's answer: a retired token ends the activity, and any
 * other failure releases the content for the next trigger to resend.
 */
const settlePush$ = command(
  async (
    { set },
    activity: LiveActivity,
    push: LivePush,
    outcome: {
      readonly status: number;
      readonly reason?: string;
      readonly error?: unknown;
      readonly durationMs: number;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { status, reason } = outcome;
    if (status === 200) {
      log.debug("APNs accepted Live Activity update", {
        activityId: activity.activityId,
        event: push.ending ? "end" : "update",
        alert: push.alert,
        durationMs: outcome.durationMs,
      });
      return push.alert;
    }
    if (
      status === 410 ||
      (status === 400 &&
        (reason === "BadDeviceToken" ||
          reason === "DeviceTokenNotForTopic" ||
          reason === "ExpiredToken"))
    ) {
      log.warn("Live Activity token retired", { status, reason });
      await set(endLiveActivity$, activity, signal);
      return false;
    }
    log.warn("Live Activity update failed", outcome);
    await set(releaseClaimedPush$, activity, push, signal);
    return false;
  },
);

/** Pushes one activity's current tasks; true when it delivered `end`'s alert. */
const pushLiveActivity$ = command(
  async (
    { set },
    activity: LiveActivity,
    args: {
      readonly end?: TaskEnd;
      readonly priority: 5 | 10;
      readonly refresh: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (!hasApnsConfiguration(activity.environment)) {
      return false;
    }
    const tasks = await set(loadTasks$, activity, args.end, signal);
    const push = livePush(tasks, args.end, now());
    if (
      !push ||
      !(await set(claimPush$, activity, push, args.refresh, signal))
    ) {
      return false;
    }
    const activeSession = await settle(
      set(
        isActiveNativePushSession$,
        {
          userId: activity.userId,
          sessionId: activity.sessionId,
          orgId: activity.orgId,
        },
        signal,
      ),
      signal,
    );
    if (!activeSession.ok) {
      await set(releaseClaimedPush$, activity, push, signal);
      if (isClerkSessionCheckUnavailable(activeSession.error)) {
        log.warn(
          "Skipping Live Activity push while Clerk session verification is unavailable",
          {
            activityId: activity.activityId,
            error: activeSession.error,
          },
        );
        return false;
      }
      throw activeSession.error;
    }
    if (!activeSession.value) {
      await set(endLiveActivity$, activity, signal);
      return false;
    }
    const started = performance.now();
    const result = await settle(
      sendApnsNotification(
        {
          environment: activity.environment,
          deviceToken: activity.pushToken,
          notificationId: `live-activity:${activity.activityId}:${String(push.at)}`,
          payload: push.payload,
          liveActivity: {
            priority: push.alert || push.ending ? 10 : args.priority,
          },
        },
        signal,
      ),
      signal,
    );
    return await set(
      settlePush$,
      activity,
      push,
      {
        ...(result.ok ? result.value : { status: 0, error: result.error }),
        durationMs: performance.now() - started,
      },
      signal,
    );
  },
);

/** The user's current Live Activities, optionally only those following `threadId`. */
export const iosLiveActivitiesFollowing$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId?: string;
    },
    signal: AbortSignal,
  ): Promise<LiveActivity[]> => {
    if (
      !hasApnsConfiguration("production") &&
      !hasApnsConfiguration("sandbox")
    ) {
      return [];
    }
    const activities = await set(writeDb$)
      .select()
      .from(iosLiveActivities)
      .where(
        and(
          eq(iosLiveActivities.userId, args.userId),
          eq(iosLiveActivities.orgId, args.orgId),
          isNull(iosLiveActivities.endedAt),
          gt(
            iosLiveActivities.startedAt,
            new Date(now() - ACTIVITY_LIFETIME_MS),
          ),
          args.threadId
            ? arrayContains(iosLiveActivities.threadIds, [args.threadId])
            : undefined,
        ),
      );
    signal.throwIfAborted();
    if (activities.length === 0) {
      return [];
    }
    const features = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    signal.throwIfAborted();
    return isFeatureEnabled(FeatureSwitchKey.IosLiveActivities, features)
      ? activities
      : [];
  },
);

/**
 * Pushes the current tasks to the user's Live Activities that follow
 * `threadId` (all of them in the workspace without one). With `end`, the
 * run's end is the activity's alert; the returned installations got it.
 * Like other pushes this is best effort: failures are logged, not thrown.
 */
export const pushIosLiveActivities$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId?: string;
      readonly end?: TaskEnd;
    },
    signal: AbortSignal,
  ): Promise<ReadonlySet<string>> => {
    const alerted = new Set<string>();
    const found = await settle(
      set(iosLiveActivitiesFollowing$, args, signal),
      signal,
    );
    if (!found.ok) {
      log.warn("Live Activity lookup failed", { error: found.error });
      return alerted;
    }
    const activities = found.value;
    const results = await Promise.allSettled(
      activities.map((activity) => {
        return set(
          pushLiveActivity$,
          activity,
          { end: args.end, priority: 10, refresh: false },
          signal,
        );
      }),
    );
    signal.throwIfAborted();
    for (const [index, result] of results.entries()) {
      const activity = activities[index];
      if (result.status === "rejected") {
        log.warn("Live Activity push failed", {
          activityId: activity?.activityId,
          error: result.reason,
        });
      } else if (result.value && activity) {
        alerted.add(activity.installationId);
      }
    }
    return alerted;
  },
);

/** Pushes to the Live Activities following a chat after this request ends. */
export const scheduleIosLiveActivityUpdate$ = command(
  (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId?: string;
    },
  ): void => {
    waitUntil(
      bestEffort(
        set(pushIosLiveActivities$, args, new AbortController().signal),
      ),
    );
  },
);

/**
 * Pushes progress to activities following a working run: only changed
 * content, or unchanged content when the last push is getting old.
 */
export const pushIosLiveActivityProgress$ = command(
  async (
    { set },
    activities: readonly LiveActivity[],
    signal: AbortSignal,
  ): Promise<void> => {
    await Promise.all(
      activities.map((activity) => {
        return set(
          pushLiveActivity$,
          activity,
          { priority: 5, refresh: true },
          signal,
        );
      }),
    );
  },
);

/**
 * Records the activity an installation shows and adds the chats sent from
 * it. Another activity, user or workspace replaces the row and starts over.
 */
export const registerIosLiveActivity$ = command(
  async (
    { set },
    args: {
      readonly installationId: string;
      readonly activityId: string;
      readonly pushToken: string;
      readonly environment: "production" | "sandbox";
      readonly threadIds: readonly string[];
      readonly userId: string;
      readonly orgId: string;
      readonly sessionId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const at = new Date(now());
    const same = sql`${iosLiveActivities.activityId} = excluded.activity_id AND ${iosLiveActivities.userId} = excluded.user_id AND ${iosLiveActivities.orgId} = excluded.org_id`;
    await set(writeDb$)
      .insert(iosLiveActivities)
      .values({
        ...args,
        threadIds: [...new Set(args.threadIds)],
        startedAt: at,
        updatedAt: at,
      })
      .onConflictDoUpdate({
        target: iosLiveActivities.installationId,
        set: {
          activityId: sql`excluded.activity_id`,
          userId: sql`excluded.user_id`,
          orgId: sql`excluded.org_id`,
          sessionId: sql`excluded.session_id`,
          pushToken: sql`excluded.push_token`,
          environment: sql`excluded.environment`,
          // A relaunched App knows only the chats it sent since; keep the rest.
          threadIds: sql`CASE WHEN ${same} THEN ARRAY(SELECT DISTINCT unnest(${iosLiveActivities.threadIds} || excluded.thread_ids)) ELSE excluded.thread_ids END`,
          startedAt: sql`CASE WHEN ${same} THEN ${iosLiveActivities.startedAt} ELSE excluded.started_at END`,
          endedAt: sql`CASE WHEN ${same} THEN ${iosLiveActivities.endedAt} ELSE NULL END`,
          contentDigest: sql`CASE WHEN ${same} THEN ${iosLiveActivities.contentDigest} ELSE NULL END`,
          pushedAt: sql`CASE WHEN ${same} THEN ${iosLiveActivities.pushedAt} ELSE NULL END`,
          updatedAt: sql`excluded.updated_at`,
        },
      });
    signal.throwIfAborted();
  },
);

/** The installation stopped showing the activity: it ended or was dismissed. */
export const endIosLiveActivity$ = command(
  async (
    { set },
    args: {
      readonly installationId: string;
      readonly activityId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(writeDb$)
      .update(iosLiveActivities)
      .set({ endedAt: new Date(now()) })
      .where(
        and(
          eq(iosLiveActivities.installationId, args.installationId),
          eq(iosLiveActivities.activityId, args.activityId),
          eq(iosLiveActivities.userId, args.userId),
          isNull(iosLiveActivities.endedAt),
        ),
      );
    signal.throwIfAborted();
  },
);
