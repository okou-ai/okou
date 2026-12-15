import type { EmailSubscriptionResponse } from "@okouai/api-contracts/contracts/email-subscription";
import { emailSuppressions } from "@okouai/db/schema/email-suppression";
import { users } from "@okouai/db/runtime/user";
import { command } from "ccstate";
import { eq, exists, sql } from "drizzle-orm";

import { pgBooleanDecoder } from "../../lib/db-structured-result";

import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { getUserEmail$ } from "./email-common.service";

export const emailSubscription$ = command(
  async (
    { get, set },
    userId: string,
    signal: AbortSignal,
  ): Promise<EmailSubscriptionResponse> => {
    const db = get(db$);
    const email = await set(getUserEmail$, userId, signal);
    signal.throwIfAborted();
    const [row] = await db
      .select({
        emailUnsubscribed: users.emailUnsubscribed,
        suppressed: (email
          ? exists(
              db
                .select({ id: emailSuppressions.id })
                .from(emailSuppressions)
                .where(
                  eq(
                    sql`lower(${emailSuppressions.emailAddress})`,
                    email.toLowerCase(),
                  ),
                ),
            )
          : sql`false`
        ).mapWith(pgBooleanDecoder),
      })
      .from(sql`(select 1) as s`)
      .leftJoin(users, eq(users.id, userId));
    signal.throwIfAborted();
    // Users without an opt-out row already receive optional emails.
    const subscribed = !row?.emailUnsubscribed;
    return {
      subscribed,
      email,
      deliveryStatus: !email
        ? "no-email"
        : row?.suppressed
          ? "suppressed"
          : "available",
    };
  },
);

export const updateEmailSubscription$ = command(
  async ({ set }, userId: string, subscribed: boolean, signal: AbortSignal) => {
    await set(writeDb$)
      .insert(users)
      .values({ id: userId, emailUnsubscribed: !subscribed })
      .onConflictDoUpdate({
        target: users.id,
        set: { emailUnsubscribed: !subscribed, updatedAt: nowDate() },
      });
    signal.throwIfAborted();
    return { subscribed };
  },
);
