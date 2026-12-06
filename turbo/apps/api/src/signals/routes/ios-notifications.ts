import { command, computed } from "ccstate";
import { and, eq, isNull, ne, or, sql } from "drizzle-orm";
import { iosNotificationsContract } from "@okouai/api-contracts/contracts/ios-notifications";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { iosPushRegistrations } from "@okouai/db/schema/ios-push-registration";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { unreadIosNotificationThreadCondition } from "../services/ios-notification-query";
import { recordIosNotificationFact } from "../services/ios-notification-telemetry";
import { reconcileDeliveredNotifications$ } from "../services/native-notification-reconciliation";
import { nowDateSql } from "../../lib/time";
import type { RouteEntry } from "../route-entry";

const reconciliationBody$ = bodyResultOf(iosNotificationsContract.reconcile);

const reconcile$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "session" || !auth.sessionId) {
    return {
      status: 403 as const,
      body: {
        error: {
          code: "FORBIDDEN",
          message: "An active app session is required",
        },
      },
    };
  }
  const body = await get(reconciliationBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { installationId, registrationRevision, badgeClearSequence } =
    body.data;
  let badgeClearedAt: Date | null = null;
  if (registrationRevision !== undefined) {
    // A new client's handshake only activates its exact current binding.
    // An old API writer advancing revision retires this capability as well.
    const [acknowledged] = await set(writeDb$)
      .update(iosPushRegistrations)
      .set({
        notificationStateRevision: registrationRevision,
        ...(badgeClearSequence === undefined
          ? {}
          : {
              badgeClearedRevision: registrationRevision,
              badgeClearSequence: sql`CASE
                WHEN ${iosPushRegistrations.badgeClearedRevision} = ${registrationRevision}
                THEN GREATEST(${iosPushRegistrations.badgeClearSequence}, ${badgeClearSequence})
                ELSE ${badgeClearSequence}
              END`,
              badgeClearedAt: sql`CASE
                WHEN ${iosPushRegistrations.badgeClearedRevision} = ${registrationRevision}
                  AND ${iosPushRegistrations.badgeClearSequence} >= ${badgeClearSequence}
                THEN ${iosPushRegistrations.badgeClearedAt}
                ELSE ${nowDateSql()}
              END`,
            }),
      })
      .where(
        and(
          eq(iosPushRegistrations.installationId, installationId),
          eq(iosPushRegistrations.userId, auth.userId),
          eq(iosPushRegistrations.sessionId, auth.sessionId),
          eq(iosPushRegistrations.revision, registrationRevision),
          eq(iosPushRegistrations.enabled, true),
          badgeClearSequence === undefined
            ? or(
                isNull(iosPushRegistrations.notificationStateRevision),
                ne(
                  iosPushRegistrations.notificationStateRevision,
                  registrationRevision,
                ),
              )
            : undefined,
        ),
      )
      .returning({ badgeClearedAt: iosPushRegistrations.badgeClearedAt });
    signal.throwIfAborted();
    badgeClearedAt = acknowledged?.badgeClearedAt ?? null;
  }
  const db = get(db$);
  const [unreadCount, badgeCount, removeIdentifiers] = await Promise.all([
    db.$count(chatThreads, unreadIosNotificationThreadCondition(auth.userId)),
    badgeClearSequence === undefined
      ? Promise.resolve(undefined)
      : badgeClearedAt === null
        ? Promise.resolve(0)
        : db.$count(
            chatThreads,
            unreadIosNotificationThreadCondition(auth.userId, badgeClearedAt),
          ),
    set(
      reconcileDeliveredNotifications$,
      { userId: auth.userId, notifications: body.data.notifications },
      signal,
    ),
  ]);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      unreadCount,
      ...(badgeCount === undefined ? {} : { badgeCount }),
      removeIdentifiers,
    },
  };
});

const prefetchBody$ = bodyResultOf(iosNotificationsContract.prefetch);
const reportPrefetch$ = computed(async (get) => {
  const body = await get(prefetchBody$);
  if (!body.ok) {
    return body.response;
  }
  const auth = get(authContext$);
  // This is a client observation, not a server attestation of successful delivery.
  recordIosNotificationFact({
    event: "prefetch_observed",
    userId: auth.userId,
    ...body.data,
  });
  return { status: 200 as const, body: { success: true as const } };
});

export const iosNotificationsRoutes: readonly RouteEntry[] = [
  {
    route: iosNotificationsContract.prefetch,
    handler: authRoute({ accept: ["session"] }, reportPrefetch$),
    requestBodyPolicy: {
      maxBytes: 2048,
      tooLargeMessage: "Prefetch report is too large",
    },
  },
  {
    route: iosNotificationsContract.reconcile,
    handler: authRoute({ accept: ["session"] }, reconcile$),
    requestBodyPolicy: {
      maxBytes: 512 * 1024,
      tooLargeMessage: "Too many delivered notifications",
    },
  },
];
