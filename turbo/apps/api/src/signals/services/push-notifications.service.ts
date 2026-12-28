import { command } from "ccstate";
import { androidPushRegistrations } from "@okouai/db/schema/android-push-registration";
import { iosPushRegistrations } from "@okouai/db/schema/ios-push-registration";
import {
  ApnsRequestError,
  authorizeApns$,
  hasApnsConfiguration,
  type ApnsNotification,
  sendApnsNotification$,
} from "../external/apns";
import {
  authorizeFcm$,
  hasFcmConfiguration,
  type FcmNotification,
  sendFcmNotification$,
} from "../external/fcm";
import type { DeliveryTokens } from "../external/provider-response-cache";
import {
  isActiveNativePushSession$,
  isPushOrgMember$,
  isClerkSessionCheckUnavailable,
} from "./native-push-session.service";
import webpush, { WebPushError } from "web-push";
import { and, eq, exists, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { projects } from "@okouai/db/schema/project";
import { pushSubscriptions } from "@okouai/db/schema/push-subscription";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";

import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { isUserInForeground$ } from "../external/realtime";
import { awaitWithSignal, joinAll, settle } from "../utils";
import { threadProjectJoin } from "./chat-thread-unread";
import { generateChatNotificationSummary } from "./chat-title.service";
import { openRouterKey$ } from "./openrouter-key";
import {
  iosBadgeCount,
  unreadIosNotificationThreadCondition,
} from "./ios-notification-query";

const log = logger("api:push");

interface PushNotification {
  readonly title?: string;
  readonly body: string;
  readonly url: string;
}

interface PushThread {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
}

type RunPush = PushThread & {
  readonly runId: string;
  readonly prompt: string;
} & (
    | { readonly status: "completed"; readonly lastResultText: string | null }
    | { readonly status: "failed"; readonly displayErrorMessage: string }
  );

interface PushDelivery extends PushThread {
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly notification: PushNotification;
}

interface NativePushDelivery {
  readonly thread?: PushThread;
  readonly runId?: string;
  readonly notificationId: string;
  readonly payload: string;
}

function nativeRunNotification(
  args: PushDelivery,
  unreadCount?: number,
): NativePushDelivery {
  const notificationId = `${args.runId}:${args.status}`;
  return {
    thread: args,
    runId: args.runId,
    notificationId,
    payload: JSON.stringify({
      aps: {
        alert: {
          title: (
            args.notification.title ?? BRAND_PRESENTATION.assistantName
          ).slice(0, 120),
          body: args.notification.body.slice(0, 512),
        },
        sound: "default",
        ...(unreadCount === undefined ? {} : { badge: unreadCount }),
        "content-available": 1,
        "mutable-content": 1,
      },
      okou: {
        version: 1,
        userId: args.userId,
        workspaceId: args.orgId,
        threadId: args.threadId,
        runId: args.runId,
        notificationId,
      },
    }),
  };
}

interface AndroidPushDelivery extends NativePushDelivery {
  readonly thread: PushThread;
  readonly runId: string;
}

/**
 * Bound UTF-16 length without splitting surrogate pairs or leaving lone
 * surrogates that FCM's Protobuf JSON parser rejects as invalid UTF-8.
 */
function truncateWellFormed(value: string, maxUnits: number): string {
  let end = Math.min(value.length, maxUnits);
  const last = value.charCodeAt(end - 1);
  if (end < value.length && last >= 0xd8_00 && last <= 0xdb_ff) {
    end -= 1;
  }
  return Array.from(value.slice(0, end))
    .filter((character) => {
      const code = character.codePointAt(0) ?? 0;
      return code < 0xd8_00 || code > 0xdf_ff;
    })
    .join("");
}

function androidRunNotification(args: PushDelivery): AndroidPushDelivery {
  const notificationId = `${args.runId}:${args.status}`;
  return {
    thread: args,
    runId: args.runId,
    notificationId,
    payload: JSON.stringify({
      version: 1,
      userId: args.userId,
      workspaceId: args.orgId,
      threadId: args.threadId,
      runId: args.runId,
      status: args.status,
      notificationId,
      title: truncateWellFormed(
        args.notification.title ?? BRAND_PRESENTATION.assistantName,
        120,
      ),
      body: truncateWellFormed(args.notification.body, 512),
    }),
  };
}

function notificationUrl(pathOrUrl: string) {
  if (/^https?:\/\//u.test(pathOrUrl)) {
    return pathOrUrl;
  }
  const path = pathOrUrl.startsWith("/") ? pathOrUrl : `/${pathOrUrl}`;
  return `${env("APP_URL")}${path}`;
}

function pushThreadCondition(thread: PushThread) {
  return and(
    eq(chatThreads.id, thread.threadId),
    eq(chatThreads.orgId, thread.orgId),
    eq(chatThreads.userId, thread.userId),
    eq(chatThreads.muted, false),
    eq(chatThreads.hidden, false),
    eq(chatThreads.archived, false),
  );
}

// A mute or archive can commit during remote access checks. Read the thread
// and the actual recipient in the same statement just before sending.
function threadAllowsPush(thread: PushThread) {
  return exists(
    new QueryBuilder()
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(pushThreadCondition(thread)),
  );
}

const loadUserPushTargets$ = command(
  async (
    { get },
    args: PushThread & {
      readonly webConfigured: boolean;
      readonly apnsConfigured: boolean;
      readonly fcmConfigured: boolean;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const webSubscribed = args.webConfigured
      ? exists(
          db
            .select({ id: pushSubscriptions.id })
            .from(pushSubscriptions)
            .where(eq(pushSubscriptions.userId, args.userId)),
        )
      : sql`false`;
    const [thread] = await db
      .select({ webSubscribed: webSubscribed.mapWith(pgBooleanDecoder) })
      .from(chatThreads)
      .where(pushThreadCondition(args))
      .limit(1);
    signal.throwIfAborted();
    if (!thread) {
      return undefined;
    }

    const ios = args.apnsConfigured
      ? await db
          .select()
          .from(iosPushRegistrations)
          .where(
            and(
              eq(iosPushRegistrations.userId, args.userId),
              eq(iosPushRegistrations.enabled, true),
            ),
          )
      : [];
    signal.throwIfAborted();
    const android = args.fcmConfigured
      ? await db
          .select()
          .from(androidPushRegistrations)
          .where(
            and(
              eq(androidPushRegistrations.userId, args.userId),
              eq(androidPushRegistrations.enabled, true),
            ),
          )
      : [];
    signal.throwIfAborted();
    return { webSubscribed: thread.webSubscribed, ios, android };
  },
);

const sendWebPushTargets$ = command(
  async (
    { get, set },
    args: PushDelivery & {
      readonly publicKey: string;
      readonly privateKey: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    // Web presence is scoped to the notification's org and only gates Web Push.
    const foreground = await set(
      isUserInForeground$,
      args.userId,
      args.orgId,
      signal,
    );
    if (foreground) {
      return;
    }
    if (
      args.status === "completed" &&
      !(await set(
        isPushOrgMember$,
        { userId: args.userId, orgId: args.orgId },
        signal,
      ))
    ) {
      return;
    }
    // A browser can register its existing endpoint for a different account
    // while presence or membership is being checked.
    const subscriptions = await get(db$)
      .select()
      .from(pushSubscriptions)
      .where(
        and(eq(pushSubscriptions.userId, args.userId), threadAllowsPush(args)),
      );
    signal.throwIfAborted();
    await joinAll(
      subscriptions.map((subscription) => {
        return set(
          sendWebSubscription$,
          {
            subscription,
            notification: args.notification,
            publicKey: args.publicKey,
            privateKey: args.privateKey,
          },
          signal,
        );
      }),
    );
  },
);

const countUnreadIosThreadsByCutoff$ = command(
  async (
    { get },
    userId: string,
    cutoffs: readonly (Date | null)[],
    signal: AbortSignal,
  ): Promise<ReadonlyMap<number, number>> => {
    const distinct = new Map<number, Date | null>();
    for (const cutoff of cutoffs) {
      const key = cutoff?.getTime() ?? -1;
      if (!distinct.has(key)) {
        distinct.set(key, cutoff);
      }
    }
    if (distinct.size === 0) {
      return new Map();
    }
    const entries = [...distinct.entries()];
    const selection = Object.fromEntries(
      entries.map(([, cutoff], index) => {
        return [`c${index}`, iosBadgeCount(cutoff)];
      }),
    );
    const [row] = await get(db$)
      .select(selection)
      .from(chatThreads)
      .leftJoin(projects, threadProjectJoin())
      .where(unreadIosNotificationThreadCondition(userId));
    signal.throwIfAborted();
    return new Map(
      entries.map(([key], index) => {
        return [key, Number(row?.[`c${index}`] ?? 0)];
      }),
    );
  },
);

function iosBadgeCutoff(
  subscription: Pick<
    typeof iosPushRegistrations.$inferSelect,
    "badgeClearedRevision" | "revision" | "badgeClearedAt"
  >,
): Date | null {
  return subscription.badgeClearedRevision === subscription.revision
    ? subscription.badgeClearedAt
    : null;
}

const buildRunPush$ = command(
  async ({ get }, run: RunPush, signal: AbortSignal): Promise<PushDelivery> => {
    const { runId, threadId, userId, orgId, prompt, status } = run;
    const summary =
      run.status === "completed" && run.lastResultText
        ? await generateChatNotificationSummary(
            await get(openRouterKey$),
            { prompt, resultText: run.lastResultText, runId },
            signal,
          )
        : null;
    return {
      runId,
      threadId,
      userId,
      orgId,
      status,
      notification: {
        title: prompt.slice(0, 60),
        body:
          run.status === "failed"
            ? `Task failed: ${run.displayErrorMessage.slice(0, 80)}`
            : (summary ?? "Your task is complete"),
        url: `/chats/${threadId}`,
      },
    };
  },
);

/**
 * Send push notifications to all registered devices for a user.
 *
 * Each transport independently requires its own configured credentials.
 */
export const sendUserPushNotifications$ = command(
  async ({ set }, run: RunPush, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const publicKey = optionalEnv("VAPID_PUBLIC_KEY");
    const privateKey = optionalEnv("VAPID_PRIVATE_KEY");
    const webConfigured = Boolean(publicKey && privateKey);
    const apnsConfigured =
      hasApnsConfiguration("production") || hasApnsConfiguration("sandbox");
    const fcmConfigured = hasFcmConfiguration();
    if (!webConfigured && !apnsConfigured && !fcmConfigured) {
      return;
    }

    const targets = await set(
      loadUserPushTargets$,
      {
        userId: run.userId,
        orgId: run.orgId,
        threadId: run.threadId,
        webConfigured,
        apnsConfigured,
        fcmConfigured,
      },
      signal,
    );
    signal.throwIfAborted();
    if (
      !targets ||
      (!targets.webSubscribed &&
        targets.android.length === 0 &&
        !targets.ios.some(({ environment }) => {
          return hasApnsConfiguration(environment);
        }))
    ) {
      return;
    }

    // Share one summary across candidates. Each sender still verifies the
    // recipient after generation and any provider setup.
    const args = await set(buildRunPush$, run, signal);
    signal.throwIfAborted();
    const syncedIos = targets.ios.filter((subscription) => {
      return subscription.notificationStateRevision === subscription.revision;
    });
    const countsByCutoff = await set(
      countUnreadIosThreadsByCutoff$,
      args.userId,
      syncedIos.map(iosBadgeCutoff),
      signal,
    );
    const unreadCounts = targets.ios.map((subscription) => {
      return subscription.notificationStateRevision !== subscription.revision
        ? undefined
        : (countsByCutoff.get(iosBadgeCutoff(subscription)?.getTime() ?? -1) ??
            0);
    });
    signal.throwIfAborted();
    const androidDelivery =
      targets.android.length > 0 ? androidRunNotification(args) : null;
    const tokens: DeliveryTokens = new Map();
    const deliveries = await Promise.allSettled([
      // Native clients own foreground presentation; Web presence must not suppress their alerts.
      ...targets.ios.map((subscription, index) => {
        return set(
          deliverNativePushRegistration$,
          {
            platform: "iOS",
            tokens,
            args: nativeRunNotification(args, unreadCounts[index]),
            subscription,
          },
          signal,
        );
      }),
      ...(androidDelivery
        ? targets.android.map((subscription) => {
            return set(
              deliverNativePushRegistration$,
              {
                platform: "Android",
                tokens,
                args: androidDelivery,
                subscription,
              },
              signal,
            );
          })
        : []),
      ...(publicKey && privateKey && targets.webSubscribed
        ? [set(sendWebPushTargets$, { ...args, publicKey, privateKey }, signal)]
        : []),
    ]);
    signal.throwIfAborted();
    for (const delivery of deliveries) {
      if (delivery.status === "rejected") {
        throw delivery.reason;
      }
    }
  },
);

/** Badge-only pushes keep installed clients current after reminder changes on any device. */
export const synchronizeUserPushBadge$ = command(
  async ({ get, set }, userId: string, signal: AbortSignal): Promise<void> => {
    if (
      !hasApnsConfiguration("production") &&
      !hasApnsConfiguration("sandbox")
    ) {
      return;
    }
    const subscriptions = await get(db$)
      .select()
      .from(iosPushRegistrations)
      .where(
        and(
          eq(iosPushRegistrations.userId, userId),
          eq(iosPushRegistrations.enabled, true),
          eq(
            iosPushRegistrations.notificationStateRevision,
            iosPushRegistrations.revision,
          ),
        ),
      );
    signal.throwIfAborted();
    if (subscriptions.length === 0) {
      return;
    }
    const countsByCutoff = await set(
      countUnreadIosThreadsByCutoff$,
      userId,
      subscriptions.map(iosBadgeCutoff),
      signal,
    );
    const tokens: DeliveryTokens = new Map();
    await joinAll(
      subscriptions.map((subscription) => {
        const unreadCount =
          countsByCutoff.get(iosBadgeCutoff(subscription)?.getTime() ?? -1) ??
          0;
        const badge: NativePushDelivery = {
          notificationId: `badge:${userId}`,
          payload: JSON.stringify({ aps: { badge: unreadCount } }),
        };
        return set(
          deliverNativePushRegistration$,
          { platform: "iOS", tokens, args: badge, subscription },
          signal,
        );
      }),
    );
  },
);

type NativePushTarget =
  | {
      readonly platform: "iOS";
      readonly tokens: DeliveryTokens;
      readonly args: NativePushDelivery;
      readonly subscription: typeof iosPushRegistrations.$inferSelect;
    }
  | {
      readonly platform: "Android";
      readonly tokens: DeliveryTokens;
      readonly args: AndroidPushDelivery;
      readonly subscription: typeof androidPushRegistrations.$inferSelect;
    };

type NativePushProviderDelivery =
  | { readonly kind: "accepted" }
  | {
      readonly kind: "invalid_token" | "rejected";
      readonly fields: Record<string, unknown>;
    };

const canDeliverNativePush$ = command(
  async (
    { get, set },
    target: NativePushTarget,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { args, subscription } = target;
    const activeSession = await settle(
      set(
        isActiveNativePushSession$,
        {
          userId: subscription.userId,
          sessionId: subscription.sessionId,
          orgId: args.thread?.orgId,
        },
        signal,
      ),
      signal,
    );
    if (!activeSession.ok) {
      if (isClerkSessionCheckUnavailable(activeSession.error)) {
        log.warn(
          `Skipping ${target.platform} push while Clerk session verification is unavailable`,
          { runId: args.runId, error: activeSession.error },
        );
        return false;
      }
      throw activeSession.error;
    }
    if (!activeSession.value) {
      return false;
    }

    // Badge-only updates span all threads and must still clear a muted chat.
    const eligible = target.args.thread && threadAllowsPush(target.args.thread);
    if (target.platform === "iOS") {
      const [current] = await get(db$)
        .select({
          badgeClearedAt: iosPushRegistrations.badgeClearedAt,
          badgeClearedRevision: iosPushRegistrations.badgeClearedRevision,
        })
        .from(iosPushRegistrations)
        .where(
          and(
            eq(
              iosPushRegistrations.installationId,
              target.subscription.installationId,
            ),
            eq(iosPushRegistrations.revision, target.subscription.revision),
            eq(iosPushRegistrations.enabled, true),
            eligible,
          ),
        );
      signal.throwIfAborted();
      return (
        current !== undefined &&
        current.badgeClearedRevision ===
          target.subscription.badgeClearedRevision &&
        current.badgeClearedAt?.getTime() ===
          target.subscription.badgeClearedAt?.getTime()
      );
    }
    const [current] = await get(db$)
      .select({ revision: androidPushRegistrations.revision })
      .from(androidPushRegistrations)
      .where(
        and(
          eq(
            androidPushRegistrations.installationId,
            target.subscription.installationId,
          ),
          eq(androidPushRegistrations.revision, target.subscription.revision),
          eq(androidPushRegistrations.enabled, true),
          eligible,
        ),
      );
    signal.throwIfAborted();
    return Boolean(current);
  },
);

type PreparedNativePush =
  | {
      readonly platform: "iOS";
      readonly request: ApnsNotification;
    }
  | {
      readonly platform: "Android";
      readonly request: FcmNotification;
    };

const prepareNativePush$ = command(
  async (
    { set },
    target: NativePushTarget,
    signal: AbortSignal,
  ): Promise<PreparedNativePush> => {
    if (target.platform === "iOS") {
      const authorization = await set(
        authorizeApns$,
        target.subscription.environment,
        target.tokens,
        signal,
      );
      return {
        platform: target.platform,
        request: {
          ...authorization,
          deviceToken: target.subscription.deviceToken,
          notificationId: target.args.notificationId,
          payload: target.args.payload,
        },
      };
    }
    const authorization = await set(authorizeFcm$, target.tokens, signal);
    return {
      platform: target.platform,
      request: {
        ...authorization,
        fcmToken: target.subscription.fcmToken,
        payload: target.args.payload,
      },
    };
  },
);

const dispatchNativePushProvider$ = command(
  async (
    { set },
    prepared: PreparedNativePush,
    signal: AbortSignal,
  ): Promise<NativePushProviderDelivery> => {
    if (prepared.platform === "iOS") {
      const { status, reason } = await set(
        sendApnsNotification$,
        prepared.request,
        signal,
      );
      if (
        (status === 410 &&
          (reason === "Unregistered" || reason === "ExpiredToken")) ||
        (status === 400 &&
          (reason === "BadDeviceToken" || reason === "DeviceTokenNotForTopic"))
      ) {
        return { kind: "invalid_token", fields: { status, reason } };
      }
      return status === 200
        ? { kind: "accepted" }
        : { kind: "rejected", fields: { status, reason } };
    }
    const res = await set(sendFcmNotification$, prepared.request, signal);
    return res.kind === "accepted"
      ? { kind: "accepted" }
      : {
          kind: res.kind,
          fields: { status: res.status, errorCode: res.errorCode },
        };
  },
);

const deliverNativePushRegistration$ = command(
  async ({ set }, target: NativePushTarget, signal: AbortSignal) => {
    const { args, subscription } = target;
    const isIos = target.platform === "iOS";
    const provider = isIos ? "APNs" : "FCM";
    if (
      isIos
        ? !hasApnsConfiguration(target.subscription.environment)
        : !hasFcmConfiguration()
    ) {
      return;
    }
    // Provider authorization can wait on the network. Check the recipient
    // after it finishes, with no other I/O before sending the notification.
    const started = performance.now();
    const prepared = await settle(
      set(prepareNativePush$, target, signal),
      signal,
    );
    const preparationMs = performance.now() - started;
    if (prepared.ok && !(await set(canDeliverNativePush$, target, signal))) {
      return;
    }
    const sending = performance.now();
    const result = prepared.ok
      ? await settle(
          set(dispatchNativePushProvider$, prepared.value, signal),
          signal,
        )
      : prepared;
    const durationMs = preparationMs + (performance.now() - sending);
    if (!result.ok) {
      log.warn(`${provider} provider request failed`, {
        runId: args.runId,
        ...(isIos
          ? {
              phase:
                result.error instanceof ApnsRequestError
                  ? result.error.phase
                  : "send",
              errorType:
                result.error instanceof ApnsRequestError
                  ? result.error.errorType
                  : "Error",
            }
          : { error: result.error }),
        durationMs,
      });
      return;
    }
    if (result.value.kind === "invalid_token") {
      log.warn(`${provider} registration disabled`, {
        notificationId: args.notificationId,
        runId: args.runId,
        ...result.value.fields,
      });
      const table = isIos ? iosPushRegistrations : androidPushRegistrations;
      await set(writeDb$)
        .update(table)
        .set(
          isIos
            ? { enabled: false }
            : { enabled: false, updatedAt: sql`now()` },
        )
        .where(
          and(
            eq(table.installationId, subscription.installationId),
            eq(table.revision, subscription.revision),
          ),
        );
      signal.throwIfAborted();
    } else if (result.value.kind === "rejected") {
      log.warn(`${provider} rejected notification`, {
        runId: args.runId,
        ...result.value.fields,
        durationMs,
      });
    } else {
      log.debug(`${provider} accepted notification`, {
        notificationId: args.notificationId,
        runId: args.runId,
        durationMs,
      });
    }
  },
);

const sendWebSubscription$ = command(
  async (
    { set },
    args: {
      readonly subscription: typeof pushSubscriptions.$inferSelect;
      readonly notification: PushNotification;
      readonly publicKey: string;
      readonly privateKey: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { subscription, publicKey, privateKey } = args;
    const payload = JSON.stringify({
      ...args.notification,
      title: args.notification.title ?? BRAND_PRESENTATION.assistantName,
      url: notificationUrl(args.notification.url),
    });
    // web-push has no AbortSignal option. An interrupted send is never replayed.
    const sending = webpush.sendNotification(
      {
        endpoint: subscription.endpoint,
        keys: {
          p256dh: subscription.p256dh,
          auth: subscription.auth,
        },
      },
      payload,
      {
        vapidDetails: {
          subject: `mailto:${BRAND_PRESENTATION.contactEmail}`,
          publicKey,
          privateKey,
        },
      },
    );
    const result = await settle(awaitWithSignal(sending, signal), signal);
    if (result.ok) {
      return;
    }

    const statusCode =
      result.error instanceof WebPushError
        ? result.error.statusCode
        : undefined;
    if (statusCode === 410 || statusCode === 404) {
      await set(writeDb$)
        .delete(pushSubscriptions)
        .where(
          and(
            eq(pushSubscriptions.id, subscription.id),
            eq(pushSubscriptions.userId, subscription.userId),
          ),
        );
      signal.throwIfAborted();
      log.debug("Removed stale push subscription", {
        endpoint: subscription.endpoint,
      });
      return;
    }

    log.warn("Failed to send push notification", {
      endpoint: subscription.endpoint,
      error: result.error,
    });
    signal.throwIfAborted();
  },
);
