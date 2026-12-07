import { command } from "ccstate";
import { recordIosNotificationFact } from "./ios-notification-telemetry";
import { androidPushRegistrations } from "@okouai/db/schema/android-push-registration";
import { iosPushRegistrations } from "@okouai/db/schema/ios-push-registration";
import { hasApnsConfiguration, sendApnsNotification } from "../external/apns";
import { hasFcmConfiguration, sendFcmNotification } from "../external/fcm";
import { isActiveNativePushSession$ } from "./native-push-session.service";
import { pushIosLiveActivities$ } from "./ios-live-activities.service";
import webpush, { WebPushError } from "web-push";
import { and, eq, sql } from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { pushSubscriptions } from "@okouai/db/schema/push-subscription";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";

import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import { isUserInForeground } from "../external/realtime";
import { settle } from "../utils";
import { unreadIosNotificationThreadCondition } from "./ios-notification-query";

const log = logger("api:push");

interface PushNotification {
  readonly title?: string;
  readonly body: string;
  readonly url: string;
}

interface PushDelivery {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly notification: PushNotification;
  /** How the run ended, for a Live Activity that follows its chat. */
  readonly detail?: string | null;
}

interface NativePushDelivery {
  readonly orgId?: string;
  readonly runId?: string;
  readonly notificationId: string;
  readonly payload: string;
}

function nativeRunNotification(
  args: PushDelivery,
  unreadCount: number | undefined,
  liveActivityAlerted: boolean,
): NativePushDelivery {
  const notificationId = `${args.runId}:${args.status}`;
  return {
    orgId: args.orgId,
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
        // The installation's Live Activity already alerted for this run, so
        // the notification only files it and updates the badge.
        ...(liveActivityAlerted
          ? { "interruption-level": "passive" }
          : { sound: "default" }),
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

interface AndroidPushDelivery {
  readonly orgId: string;
  readonly runId: string;
  readonly notificationId: string;
  readonly payload: string;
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
    orgId: args.orgId,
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

/**
 * A Live Activity that follows the chat shows the run's end; unless the chat
 * is quiet, its alert stands in for the notification's sound and banner.
 */
const pushLiveActivityEnd$ = command(
  ({ set }, args: PushDelivery, quiet: boolean, signal: AbortSignal) => {
    return set(
      pushIosLiveActivities$,
      {
        userId: args.userId,
        orgId: args.orgId,
        threadId: args.threadId,
        ...(quiet
          ? {}
          : {
              end: {
                threadId: args.threadId,
                title:
                  args.notification.title ?? BRAND_PRESENTATION.assistantName,
                body: args.notification.body,
                detail: args.detail ?? null,
              },
            }),
      },
      signal,
    );
  },
);

function notificationUrl(pathOrUrl: string) {
  if (/^https?:\/\//u.test(pathOrUrl)) {
    return pathOrUrl;
  }
  const path = pathOrUrl.startsWith("/") ? pathOrUrl : `/${pathOrUrl}`;
  return `${env("APP_URL")}${path}`;
}

const loadUserPushTargets$ = command(
  async (
    { get },
    args: {
      readonly userId: string;
      readonly webConfigured: boolean;
      readonly apnsConfigured: boolean;
      readonly fcmConfigured: boolean;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [web, ios, android] = await Promise.all([
      args.webConfigured
        ? db
            .select()
            .from(pushSubscriptions)
            .where(eq(pushSubscriptions.userId, args.userId))
        : Promise.resolve([]),
      args.apnsConfigured
        ? db
            .select()
            .from(iosPushRegistrations)
            .where(
              and(
                eq(iosPushRegistrations.userId, args.userId),
                eq(iosPushRegistrations.enabled, true),
              ),
            )
        : Promise.resolve([]),
      args.fcmConfigured
        ? db
            .select()
            .from(androidPushRegistrations)
            .where(
              and(
                eq(androidPushRegistrations.userId, args.userId),
                eq(androidPushRegistrations.enabled, true),
              ),
            )
        : Promise.resolve([]),
    ]);
    signal.throwIfAborted();
    return { web, ios, android };
  },
);

const sendWebPushTargets$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly subscriptions: readonly (typeof pushSubscriptions.$inferSelect)[];
      readonly notification: PushNotification;
      readonly publicKey: string;
      readonly privateKey: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    // Web presence is scoped to the notification's org and only gates Web Push.
    const foreground = await isUserInForeground(
      args.userId,
      args.orgId,
      signal,
    );
    if (foreground) {
      return;
    }
    await Promise.all(
      args.subscriptions.map((subscription) => {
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

/**
 * Send push notifications to all registered devices for a user.
 *
 * Each transport independently requires its own configured credentials.
 */
export const sendUserPushNotifications$ = command(
  async (
    { get, set },
    args: PushDelivery,
    signal: AbortSignal,
  ): Promise<void> => {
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

    // Read at delivery time, not Run admission: the user may mute a running chat.
    const [thread] = await get(db$)
      .select({
        muted: chatThreads.muted,
        hidden: chatThreads.hidden,
        archived: chatThreads.archived,
      })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const quiet = !thread || thread.muted || thread.hidden || thread.archived;
    const alerted = await set(pushLiveActivityEnd$, args, quiet, signal);
    if (quiet) {
      return;
    }

    const targets = await set(
      loadUserPushTargets$,
      {
        userId: args.userId,
        webConfigured,
        apnsConfigured,
        fcmConfigured,
      },
      signal,
    );
    signal.throwIfAborted();
    if (
      targets.web.length === 0 &&
      targets.ios.length === 0 &&
      targets.android.length === 0
    ) {
      return;
    }

    const unreadCounts = await Promise.all(
      targets.ios.map((subscription) => {
        return subscription.notificationStateRevision !== subscription.revision
          ? Promise.resolve(undefined)
          : get(db$).$count(
              chatThreads,
              unreadIosNotificationThreadCondition(
                args.userId,
                subscription.badgeClearedRevision === subscription.revision
                  ? subscription.badgeClearedAt
                  : null,
              ),
            );
      }),
    );
    signal.throwIfAborted();
    const androidDelivery =
      targets.android.length > 0 ? androidRunNotification(args) : null;
    const deliveries = await Promise.allSettled([
      // Native clients own foreground presentation; Web presence must not suppress their alerts.
      ...targets.ios.map((subscription, index) => {
        return set(
          sendNativeRegistration$,
          nativeRunNotification(
            args,
            unreadCounts[index],
            alerted.has(subscription.installationId),
          ),
          subscription,
          signal,
        );
      }),
      ...(androidDelivery
        ? targets.android.map((subscription) => {
            return set(
              sendAndroidRegistration$,
              androidDelivery,
              subscription,
              signal,
            );
          })
        : []),
      ...(publicKey && privateKey && targets.web.length > 0
        ? [
            set(
              sendWebPushTargets$,
              {
                userId: args.userId,
                orgId: args.orgId,
                subscriptions: targets.web,
                notification: args.notification,
                publicKey,
                privateKey,
              },
              signal,
            ),
          ]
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
    await Promise.all(
      subscriptions.map(async (subscription) => {
        const unreadCount = await get(db$).$count(
          chatThreads,
          unreadIosNotificationThreadCondition(
            userId,
            subscription.badgeClearedRevision === subscription.revision
              ? subscription.badgeClearedAt
              : null,
          ),
        );
        signal.throwIfAborted();
        const badge: NativePushDelivery = {
          notificationId: `badge:${userId}`,
          payload: JSON.stringify({ aps: { badge: unreadCount } }),
        };
        return set(sendNativeRegistration$, badge, subscription, signal);
      }),
    );
  },
);

function isClerkSessionCheckUnavailable(error: unknown): boolean {
  return clerkReadUnavailable(error) !== null || clerkRateLimit(error) !== null;
}

const sendNativeRegistration$ = command(
  async (
    { get, set },
    args: NativePushDelivery,
    subscription: typeof iosPushRegistrations.$inferSelect,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!hasApnsConfiguration(subscription.environment)) {
      return;
    }
    const activeSession = await settle(
      set(
        isActiveNativePushSession$,
        { ...subscription, orgId: args.orgId },
        signal,
      ),
      signal,
    );
    if (!activeSession.ok) {
      if (isClerkSessionCheckUnavailable(activeSession.error)) {
        log.warn(
          "Skipping iOS push while Clerk session verification is unavailable",
          {
            runId: args.runId,
            error: activeSession.error,
          },
        );
        return;
      }
      throw activeSession.error;
    }
    if (!activeSession.value) {
      return;
    }
    // Re-read the generation after the external session check. Never send a replaced binding.
    const [current] = await get(db$)
      .select({
        revision: iosPushRegistrations.revision,
        badgeClearedAt: iosPushRegistrations.badgeClearedAt,
        badgeClearedRevision: iosPushRegistrations.badgeClearedRevision,
      })
      .from(iosPushRegistrations)
      .where(
        and(
          eq(iosPushRegistrations.installationId, subscription.installationId),
          eq(iosPushRegistrations.revision, subscription.revision),
          eq(iosPushRegistrations.enabled, true),
        ),
      );
    signal.throwIfAborted();
    if (
      !current ||
      current.badgeClearedRevision !== subscription.badgeClearedRevision ||
      current.badgeClearedAt?.getTime() !==
        subscription.badgeClearedAt?.getTime()
    ) {
      return;
    }
    const started = performance.now();
    const result = await settle(
      sendApnsNotification(
        {
          environment: subscription.environment,
          deviceToken: subscription.deviceToken,
          notificationId: args.notificationId,
          payload: args.payload,
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      log.warn("APNs provider request failed", {
        runId: args.runId,
        error: result.error,
        durationMs: performance.now() - started,
      });
      return;
    }
    const { status, reason } = result.value;
    if (
      status === 410 ||
      (status === 400 &&
        (reason === "BadDeviceToken" || reason === "DeviceTokenNotForTopic"))
    ) {
      log.warn("APNs registration disabled", {
        notificationId: args.notificationId,
        runId: args.runId,
        status,
        reason,
      });
      await set(writeDb$)
        .update(iosPushRegistrations)
        .set({ enabled: false })
        .where(
          and(
            eq(
              iosPushRegistrations.installationId,
              subscription.installationId,
            ),
            eq(iosPushRegistrations.revision, subscription.revision),
          ),
        );
      signal.throwIfAborted();
    } else if (status !== 200) {
      log.warn("APNs rejected notification", {
        runId: args.runId,
        status,
        reason,
        durationMs: performance.now() - started,
      });
    } else {
      recordIosNotificationFact({
        event: "apns_accepted",
        source: "api",
        notificationId: args.notificationId,
        runId: args.runId,
        durationMs: performance.now() - started,
      });
      log.debug("APNs accepted notification", {
        notificationId: args.notificationId,
        runId: args.runId,
        durationMs: performance.now() - started,
      });
    }
  },
);

const sendAndroidRegistration$ = command(
  async (
    { get, set },
    args: AndroidPushDelivery,
    subscription: typeof androidPushRegistrations.$inferSelect,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!hasFcmConfiguration()) {
      return;
    }
    const activeSession = await settle(
      set(
        isActiveNativePushSession$,
        {
          userId: subscription.userId,
          sessionId: subscription.sessionId,
          orgId: args.orgId,
        },
        signal,
      ),
      signal,
    );
    if (!activeSession.ok) {
      if (isClerkSessionCheckUnavailable(activeSession.error)) {
        log.warn(
          "Skipping Android push while Clerk session verification is unavailable",
          {
            runId: args.runId,
            error: activeSession.error,
          },
        );
        return;
      }
      throw activeSession.error;
    }
    if (!activeSession.value) {
      return;
    }
    // Re-read the generation after the external session check. Never send a replaced binding.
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
        ),
      );
    signal.throwIfAborted();
    if (!current) {
      return;
    }
    const started = performance.now();
    const result = await settle(
      sendFcmNotification(
        {
          fcmToken: subscription.fcmToken,
          payload: args.payload,
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      log.warn("FCM provider request failed", {
        runId: args.runId,
        error: result.error,
        durationMs: performance.now() - started,
      });
      return;
    }
    if (result.value.kind === "invalid_token") {
      log.warn("FCM registration disabled", {
        notificationId: args.notificationId,
        runId: args.runId,
        status: result.value.status,
        errorCode: result.value.errorCode,
      });
      await set(writeDb$)
        .update(androidPushRegistrations)
        .set({ enabled: false, updatedAt: sql`now()` })
        .where(
          and(
            eq(
              androidPushRegistrations.installationId,
              subscription.installationId,
            ),
            eq(androidPushRegistrations.revision, subscription.revision),
          ),
        );
      signal.throwIfAborted();
    } else if (result.value.kind === "rejected") {
      log.warn("FCM rejected notification", {
        runId: args.runId,
        status: result.value.status,
        errorCode: result.value.errorCode,
        durationMs: performance.now() - started,
      });
    } else {
      log.debug("FCM accepted notification", {
        notificationId: args.notificationId,
        runId: args.runId,
        durationMs: performance.now() - started,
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
    const result = await settle(
      webpush.sendNotification(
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
      ),
    );
    signal.throwIfAborted();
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
        .where(eq(pushSubscriptions.id, subscription.id));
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
