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
  activeNativePushSession$,
  isPushOrgMember$,
  isClerkSessionCheckUnavailable,
} from "./native-push-session.service";
import webpush, { WebPushError } from "web-push";
import { and, eq, exists, inArray, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { projects } from "@okouai/db/schema/project";
import { pushSubscriptions } from "@okouai/db/schema/push-subscription";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";

import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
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

function iosRunPayload(
  args: PushDelivery,
  notificationId: string,
  unreadCount: number | null,
): string {
  return JSON.stringify({
    aps: {
      alert: {
        title: (
          args.notification.title ?? BRAND_PRESENTATION.assistantName
        ).slice(0, 120),
        body: args.notification.body.slice(0, 512),
      },
      sound: "default",
      ...(unreadCount === null ? {} : { badge: unreadCount }),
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
  });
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

function androidRunPayload(args: PushDelivery, notificationId: string): string {
  return JSON.stringify({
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
  });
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

const preparePushTargets$ = command(
  async ({ get }, run: RunPush, signal: AbortSignal) => {
    const publicKey = optionalEnv("VAPID_PUBLIC_KEY");
    const privateKey = optionalEnv("VAPID_PRIVATE_KEY");
    const web = publicKey && privateKey ? { publicKey, privateKey } : undefined;
    const apnsEnvironments =
      iosPushRegistrations.environment.enumValues.filter(hasApnsConfiguration);
    const fcmConfigured = hasFcmConfiguration();
    if (!web && apnsEnvironments.length === 0 && !fcmConfigured) {
      return;
    }

    const db = get(db$);
    const webSubscribed = web
      ? exists(
          db
            .select({ id: pushSubscriptions.id })
            .from(pushSubscriptions)
            .where(eq(pushSubscriptions.userId, run.userId)),
        )
      : sql`false`;
    const iosRegistrations = db
      .select()
      .from(iosPushRegistrations)
      .where(
        and(
          eq(iosPushRegistrations.userId, run.userId),
          eq(iosPushRegistrations.enabled, true),
          inArray(iosPushRegistrations.environment, apnsEnvironments),
        ),
      );
    const androidRegistrations = db
      .select()
      .from(androidPushRegistrations)
      .where(
        and(
          eq(androidPushRegistrations.userId, run.userId),
          eq(androidPushRegistrations.enabled, true),
        ),
      );
    const iosSubscribed = exists(iosRegistrations);
    const androidSubscribed = fcmConfigured
      ? exists(androidRegistrations)
      : sql`false`;
    const thread = pushThreadCondition(run);
    let summary: string | null = null;
    if (run.status === "completed" && run.lastResultText) {
      // Only decide whether to generate a summary. A platform can gain its
      // first subscription while the model is running.
      const [subscribed] = await db
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .where(and(thread, or(webSubscribed, iosSubscribed, androidSubscribed)))
        .limit(1);
      signal.throwIfAborted();
      if (!subscribed) {
        return;
      }
      summary = await generateChatNotificationSummary(
        await get(openRouterKey$),
        {
          prompt: run.prompt,
          resultText: run.lastResultText,
          runId: run.runId,
        },
        signal,
      );
      signal.throwIfAborted();
    }

    const [channels] = await db
      .select({
        web: webSubscribed.mapWith(pgBooleanDecoder),
        ios: iosSubscribed.mapWith(pgBooleanDecoder),
        android: androidSubscribed.mapWith(pgBooleanDecoder),
      })
      .from(chatThreads)
      .where(thread)
      .limit(1);
    signal.throwIfAborted();
    if (!channels || (!channels.web && !channels.ios && !channels.android)) {
      return;
    }

    const delivery = buildRunPush(run, summary);
    const ios = channels.ios ? await iosRegistrations : [];
    signal.throwIfAborted();
    const android = channels.android ? await androidRegistrations : [];
    signal.throwIfAborted();
    return { delivery, ios, android, web: channels.web ? web : undefined };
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

function iosUnreadBadge(userId: string) {
  const {
    badgeClearedRevision,
    badgeClearedAt,
    notificationStateRevision,
    revision,
  } = iosPushRegistrations;
  const cutoff = sql`CASE WHEN ${eq(badgeClearedRevision, revision)} THEN ${badgeClearedAt} END`;
  const unread = new QueryBuilder()
    .select({ badge: iosBadgeCount(cutoff) })
    .from(chatThreads)
    .leftJoin(projects, threadProjectJoin())
    .where(unreadIosNotificationThreadCondition(userId));
  return sql`CASE WHEN ${eq(notificationStateRevision, revision)} THEN (${unread}) END`.mapWith(
    nullableDriverValueDecoder(pgIntegerDecoder),
  );
}

function buildRunPush(run: RunPush, summary: string | null): PushDelivery {
  const { runId, threadId, userId, orgId, prompt, status } = run;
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
}

/**
 * Send push notifications to all registered devices for a user.
 *
 * Each transport independently requires its own configured credentials.
 */
export const sendUserPushNotifications$ = command(
  async ({ set }, run: RunPush, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const targets = await set(preparePushTargets$, run, signal);
    signal.throwIfAborted();
    if (!targets) {
      return;
    }

    const { delivery, ios, android, web } = targets;
    const notificationId = `${delivery.runId}:${delivery.status}`;
    const androidPayload =
      android.length > 0 ? androidRunPayload(delivery, notificationId) : null;
    const tokens: DeliveryTokens = new Map();
    const deliveries = await Promise.allSettled([
      // Native clients own foreground presentation; Web presence must not suppress their alerts.
      ...ios.map((subscription) => {
        return set(
          deliverNativePushRegistration$,
          {
            platform: "iOS",
            tokens,
            run: delivery,
            notificationId,
            subscription,
          },
          signal,
        );
      }),
      ...(androidPayload
        ? android.map((subscription) => {
            return set(
              deliverNativePushRegistration$,
              {
                platform: "Android",
                tokens,
                run: delivery,
                notificationId,
                payload: androidPayload,
                subscription,
              },
              signal,
            );
          })
        : []),
      ...(web
        ? [set(sendWebPushTargets$, { ...delivery, ...web }, signal)]
        : []),
    ]);
    signal.throwIfAborted();
    for (const result of deliveries) {
      if (result.status === "rejected") {
        throw result.reason;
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
    const tokens: DeliveryTokens = new Map();
    await joinAll(
      subscriptions.map((subscription) => {
        return set(
          deliverNativePushRegistration$,
          {
            platform: "iOS",
            tokens,
            notificationId: `badge:${userId}`,
            subscription,
          },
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
      readonly run?: PushDelivery;
      readonly notificationId: string;
      readonly subscription: typeof iosPushRegistrations.$inferSelect;
    }
  | {
      readonly platform: "Android";
      readonly tokens: DeliveryTokens;
      readonly run: PushDelivery;
      readonly notificationId: string;
      readonly payload: string;
      readonly subscription: typeof androidPushRegistrations.$inferSelect;
    };

type NativePushProviderDelivery =
  | { readonly kind: "accepted" }
  | {
      readonly kind: "invalid_token" | "rejected";
      readonly fields: {
        readonly status: number;
        readonly reason?: string;
        readonly errorCode?: string;
      };
    };

const deliverySession$ = command(
  async ({ set }, target: NativePushTarget, signal: AbortSignal) => {
    const { platform, run, subscription } = target;
    const activeSession = await settle(
      set(
        activeNativePushSession$,
        {
          userId: subscription.userId,
          sessionId: subscription.sessionId,
          orgId: run?.orgId,
        },
        signal,
      ),
      signal,
    );
    if (!activeSession.ok) {
      if (isClerkSessionCheckUnavailable(activeSession.error)) {
        log.warn(
          `Skipping ${platform} push while Clerk session verification is unavailable`,
          { runId: run?.runId, error: activeSession.error },
        );
        return null;
      }
      throw activeSession.error;
    }
    return activeSession.value;
  },
);

const resolveNativePushPayload$ = command(
  async (
    { get },
    target: NativePushTarget,
    signal: AbortSignal,
  ): Promise<string | undefined> => {
    const { platform, run, subscription } = target;
    // Badge-only updates span all threads and must still clear a muted chat.
    const eligible = run && threadAllowsPush(run);
    if (platform === "iOS") {
      // Reads and badge clears change the count without revoking the alert.
      // Read the device's current cutoff and unread threads together.
      const [current] = await get(db$)
        .select({ badge: iosUnreadBadge(subscription.userId) })
        .from(iosPushRegistrations)
        .where(
          and(
            eq(
              iosPushRegistrations.installationId,
              subscription.installationId,
            ),
            eq(iosPushRegistrations.revision, subscription.revision),
            eq(iosPushRegistrations.enabled, true),
            eligible,
          ),
        );
      signal.throwIfAborted();
      if (!current) {
        return undefined;
      }
      return run
        ? iosRunPayload(run, target.notificationId, current.badge)
        : JSON.stringify({ aps: { badge: current.badge } });
    }
    const [current] = await get(db$)
      .select({ revision: androidPushRegistrations.revision })
      .from(androidPushRegistrations)
      .where(
        and(
          eq(
            androidPushRegistrations.installationId,
            subscription.installationId,
          ),
          eq(androidPushRegistrations.revision, subscription.revision),
          eq(androidPushRegistrations.enabled, true),
          eligible,
        ),
      );
    signal.throwIfAborted();
    return current ? target.payload : undefined;
  },
);

type PreparedNativePush =
  | {
      readonly platform: "iOS";
      readonly request: Omit<ApnsNotification, "payload">;
    }
  | {
      readonly platform: "Android";
      readonly request: Omit<FcmNotification, "payload">;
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
          notificationId: target.notificationId,
        },
      };
    }
    const authorization = await set(authorizeFcm$, target.tokens, signal);
    return {
      platform: target.platform,
      request: {
        ...authorization,
        fcmToken: target.subscription.fcmToken,
      },
    };
  },
);

const dispatchNativePushProvider$ = command(
  async (
    { set },
    prepared: PreparedNativePush,
    payload: string,
    signal: AbortSignal,
  ): Promise<NativePushProviderDelivery> => {
    if (prepared.platform === "iOS") {
      const { status, reason } = await set(
        sendApnsNotification$,
        { ...prepared.request, payload },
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
    const res = await set(
      sendFcmNotification$,
      { ...prepared.request, payload },
      signal,
    );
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
    const { run, subscription, notificationId } = target;
    const runId = run?.runId;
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
    let durationMs = performance.now() - started;
    let result;
    if (prepared.ok) {
      const session = await set(deliverySession$, target, signal);
      if (!session) {
        return;
      }
      const payload = await set(resolveNativePushPayload$, target, signal);
      // Membership and registration reads can outlast the verified session.
      if (payload === undefined || session.expireAt <= now()) {
        return;
      }
      const sending = performance.now();
      result = await settle(
        set(dispatchNativePushProvider$, prepared.value, payload, signal),
        signal,
      );
      durationMs += performance.now() - sending;
    } else {
      result = prepared;
    }
    if (!result.ok) {
      log.warn(`${provider} provider request failed`, {
        runId,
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
      // APNs 400 can indicate a mismatched environment or topic.
      const level =
        isIos && result.value.fields.status === 400 ? "warn" : "debug";
      log[level](`${provider} rejected device token`, {
        notificationId,
        runId,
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
        runId,
        ...result.value.fields,
        durationMs,
      });
    } else {
      log.debug(`${provider} accepted notification`, {
        notificationId,
        runId,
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
      log.debug("Removed stale push subscription", { statusCode });
      return;
    }

    log.warn("Failed to send push notification", { statusCode });
    signal.throwIfAborted();
  },
);
