import {
  morningBriefReceiptSql,
  proactiveRunReceipt$,
} from "./proactive-run-context.service";
import { createHash } from "node:crypto";
import { MORNING_BRIEF_PREFERENCES_PATH } from "../../lib/proactive-constants";
import type {
  NotificationResponse,
  NotifyMailBody,
} from "@okouai/api-contracts/contracts/notifications";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { emailSuppressions } from "@okouai/db/schema/email-suppression";
import { mailNotifications } from "@okouai/db/schema/mail-notification";
import { users } from "@okouai/db/runtime/user";
import { command, computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { boolean, strictObject, string, enum as zEnum } from "zod";
import {
  conflict,
  notConfigured,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { env, optionalEnv } from "../../lib/env";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { emailSubscription$ } from "./email-subscription.service";
import {
  buildOneClickUnsubscribeUrl,
  buildUnsubscribeHeaders,
  type EmailTemplate,
  type OutboundEmail,
} from "./email-common.service";

interface Owner {
  readonly userId: string;
  readonly orgId: string;
}
type Receipt = Pick<
  typeof mailNotifications.$inferSelect,
  "id" | "payloadHash" | "status" | "reason"
>;

function receiptSelection() {
  return {
    id: mailNotifications.id,
    payloadHash: mailNotifications.payloadHash,
    status: mailNotifications.status,
    reason: mailNotifications.reason,
  };
}

function response(
  receipt: Receipt,
  deduplicated: boolean,
): NotificationResponse {
  return {
    notificationId: receipt.id,
    channel: "mail",
    recipient: "me",
    status: receipt.status,
    reason: receipt.reason,
    deduplicated,
  };
}

function notificationKeyScope(owner: Owner, key: string) {
  return and(
    eq(mailNotifications.orgId, owner.orgId),
    eq(mailNotifications.userId, owner.userId),
    eq(mailNotifications.idempotencyKey, key),
  );
}

function activeRunScope(owner: Owner & { readonly runId: string }) {
  return and(
    eq(activeAgentRuns.runId, owner.runId),
    eq(activeAgentRuns.userId, owner.userId),
    eq(activeAgentRuns.orgId, owner.orgId),
    eq(activeAgentRuns.status, "running"),
  );
}

function replay(receipt: Receipt, body: NotifyMailBody, payloadHash: string) {
  if (receipt.payloadHash === payloadHash) {
    return { status: 200 as const, body: response(receipt, true) };
  }
  return conflict(
    body.kind === "morning-brief"
      ? "This scheduled Morning Brief already has a notification with different content. Retry with the original subject and body."
      : "This idempotency key already has different content. Reuse the original content or choose a new key for an intentional new notification.",
  );
}

function notificationTemplate(
  body: NotifyMailBody,
  chatThreadId: string | null,
): EmailTemplate {
  const props = {
    subject: body.subject,
    text: body.text,
    runUrl: chatThreadId
      ? `${env("APP_URL")}/chats/${chatThreadId}`
      : `${env("APP_URL")}/`,
  };
  return body.kind === "morning-brief"
    ? {
        template: "agent-morning-brief",
        props: {
          ...props,
          manageUrl: `${env("APP_URL")}${MORNING_BRIEF_PREFERENCES_PATH}`,
        },
      }
    : { template: "agent-notification", props };
}

function buildNotificationOutboundEmail(
  owner: Owner & { readonly runId: string },
  body: NotifyMailBody,
  email: string,
  chatThreadId: string | null,
): OutboundEmail {
  return {
    to: [email],
    subject: body.subject,
    headers: buildUnsubscribeHeaders(buildOneClickUnsubscribeUrl(owner.userId)),
    template: notificationTemplate(body, chatThreadId),
  };
}

interface NotificationDelivery {
  readonly idempotencyKey: string;
  readonly payloadHash: string;
  readonly email: string | null;
  readonly chatThreadId: string | null;
}

const MORNING_BRIEF_SOURCE_REQUIRED =
  "morning-brief notifications require a scheduled Morning Brief run. Use --kind notification for ordinary updates.";

const mailAdmissionSchema = strictObject({
  active: boolean(),
  sourceAllowed: boolean(),
  reason: zEnum(["unsubscribed", "no-email", "suppressed"]).nullable(),
  inserted: boolean(),
  receipt: strictObject({
    id: string(),
    payloadHash: string(),
    status: zEnum(["queued", "sent", "skipped", "failed"]),
    reason: zEnum([
      "unsubscribed",
      "suppressed",
      "no-email",
      "expired",
      "delivery-failed",
    ]).nullable(),
  }).nullable(),
});

function mailAdmissionSql(
  owner: Owner & { readonly runId: string },
  body: NotifyMailBody,
  delivery: NotificationDelivery,
  configured: boolean,
) {
  const query = new QueryBuilder();
  const run = query
    .select({ id: activeAgentRuns.runId })
    .from(activeAgentRuns)
    .where(activeRunScope(owner))
    .for("update");
  const winner = query
    .select(receiptSelection())
    .from(mailNotifications)
    .where(notificationKeyScope(owner, delivery.idempotencyKey))
    .limit(1);
  const suppression = query
    .select({ id: emailSuppressions.id })
    .from(emailSuppressions)
    .where(
      eq(
        sql`lower(${emailSuppressions.emailAddress})`,
        delivery.email?.toLowerCase() ?? "",
      ),
    );
  const sourceAllowed =
    body.kind === "morning-brief"
      ? morningBriefReceiptSql(sql`active_run.id`, owner.orgId, owner.userId)
      : sql`true`;
  return sql`WITH active_run AS MATERIALIZED (${run}),
    preference AS (
      INSERT INTO ${users} (id) SELECT ${owner.userId} FROM active_run WHERE true
      ON CONFLICT (id) DO UPDATE SET id = EXCLUDED.id
      RETURNING email_unsubscribed
    ), visible_winner AS MATERIALIZED (${winner}),
    eligibility AS MATERIALIZED (
      SELECT ${sourceAllowed} AS source_allowed,
        CASE WHEN preference.email_unsubscribed THEN 'unsubscribed'
          WHEN ${!delivery.email} THEN 'no-email'
          WHEN EXISTS (${suppression}) THEN 'suppressed'
          ELSE NULL END AS reason
      FROM active_run CROSS JOIN preference
    ), inserted_receipt AS (
      INSERT INTO ${mailNotifications} (
        org_id, user_id, source_run_id, idempotency_key, payload_hash,
        status, reason
      ) SELECT ${owner.orgId}, ${owner.userId}, ${owner.runId}::uuid,
        ${delivery.idempotencyKey}, ${delivery.payloadHash},
        CASE WHEN reason IS NULL THEN 'sent' ELSE 'skipped' END, reason
      FROM eligibility
      WHERE source_allowed AND (reason IS NOT NULL OR ${configured})
        AND NOT EXISTS (SELECT 1 FROM visible_winner)
      ON CONFLICT (org_id, user_id, idempotency_key) DO NOTHING
      RETURNING id, payload_hash, status, reason
    )
    SELECT EXISTS (SELECT 1 FROM active_run) AS active,
      COALESCE((SELECT source_allowed FROM eligibility), false) AS "sourceAllowed",
      (SELECT reason FROM eligibility) AS reason,
      EXISTS (SELECT 1 FROM inserted_receipt) AS inserted,
      (SELECT jsonb_build_object('id', id, 'payloadHash', payload_hash,
          'status', status, 'reason', reason)
        FROM (SELECT id, payload_hash, status, reason FROM inserted_receipt
          UNION ALL SELECT id, payload_hash, status, reason FROM visible_winner
        ) AS receipt LIMIT 1) AS receipt`;
}

const commitMailNotification$ = command(
  async (
    { set },
    owner: Owner & { readonly runId: string },
    body: NotifyMailBody,
    delivery: NotificationDelivery,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const { idempotencyKey, payloadHash } = delivery;
    const keyScope = notificationKeyScope(owner, idempotencyKey);
    const configured = Boolean(optionalEnv("RESEND_API_KEY"));
    // The preference upsert returns the current opt-out after any row wait.
    signal.throwIfAborted();
    const rows = parseRawRows(
      mailAdmissionSchema,
      await db.execute(mailAdmissionSql(owner, body, delivery, configured)),
    );
    signal.throwIfAborted();
    if (rows.length !== 1 || !rows[0]) {
      throw new Error("Expected one mail notification admission outcome");
    }
    const result = rows[0];
    if (!result.active) {
      return {
        response: resourceUnavailable(
          "Mail notifications require an active run owned by you in this workspace.",
        ),
        outbound: null,
      };
    }
    if (result.receipt) {
      if (!result.inserted) {
        return {
          response: replay(result.receipt, body, payloadHash),
          outbound: null,
        };
      }
      return {
        response: {
          status: 200 as const,
          body: response(result.receipt, false),
        },
        outbound:
          result.receipt.status === "sent" && delivery.email
            ? buildNotificationOutboundEmail(
                owner,
                body,
                delivery.email,
                delivery.chatThreadId,
              )
            : null,
      };
    }
    // A uniqueness winner can commit while this statement waits for Run/user.
    // Read a new snapshot before returning source/configuration errors too.
    const [winner] = await db
      .select(receiptSelection())
      .from(mailNotifications)
      .where(keyScope)
      .limit(1);
    signal.throwIfAborted();
    if (winner) {
      return { response: replay(winner, body, payloadHash), outbound: null };
    }
    if (!result.sourceAllowed) {
      return {
        response: resourceUnavailable(MORNING_BRIEF_SOURCE_REQUIRED),
        outbound: null,
      };
    }
    if (!result.reason && !configured) {
      return {
        response: notConfigured(
          "Okou email delivery is not configured. Retry with the same key after configuration is restored.",
        ),
        outbound: null,
      };
    }
    throw new Error("Mail notification claim missing after conflict");
  },
);

export const prepareMailNotification$ = command(
  async (
    { set },
    owner: Owner & { readonly runId: string },
    body: NotifyMailBody,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [run] = await db
      .select({
        triggerSource: activeAgentRuns.triggerSource,
        status: activeAgentRuns.status,
        chatThreadId: activeAgentRuns.chatThreadId,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, owner.runId),
          eq(activeAgentRuns.userId, owner.userId),
          eq(activeAgentRuns.orgId, owner.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const proactive =
      run?.triggerSource === "proactive"
        ? await set(proactiveRunReceipt$, owner, signal)
        : null;
    if (
      run?.triggerSource === "proactive" &&
      proactive?.task !== "morning-brief"
    ) {
      return {
        response: resourceUnavailable(
          "Only Morning Brief may send mail from a proactive Run.",
        ),
        outbound: null,
      };
    }
    const occurrenceKey = proactive && `morning-brief:${proactive.id}`;
    const idempotencyKey =
      body.kind === "morning-brief" ? occurrenceKey : body.idempotencyKey;
    if (idempotencyKey === null) {
      return {
        response: resourceUnavailable(MORNING_BRIEF_SOURCE_REQUIRED),
        outbound: null,
      };
    }
    const keyScope = notificationKeyScope(owner, idempotencyKey);
    // The default purpose keeps its established byte encoding. An explicit
    // Morning Brief purpose adds a discriminator, so changing kind conflicts.
    const payloadHash = createHash("sha256")
      .update(
        JSON.stringify([
          body.to,
          body.subject,
          body.text,
          ...(body.kind === "morning-brief" ? [body.kind] : []),
        ]),
      )
      .digest("hex");
    const [existing] = await db
      .select(receiptSelection())
      .from(mailNotifications)
      .where(keyScope)
      .limit(1);
    signal.throwIfAborted();
    if (existing) {
      return { response: replay(existing, body, payloadHash), outbound: null };
    }

    if (run?.status !== "running") {
      return {
        response: resourceUnavailable(
          "Mail notifications require an active run owned by you in this workspace.",
        ),
        outbound: null,
      };
    }
    const subscription = await set(emailSubscription$, owner.userId, signal);
    return await set(
      commitMailNotification$,
      owner,
      body,
      {
        idempotencyKey,
        payloadHash,
        email: subscription.email,
        chatThreadId: run.chatThreadId,
      },
      signal,
    );
  },
);

export function mailNotification(owner: Owner, id: string) {
  return computed(async (get) => {
    const [receipt] = await get(db$)
      .select(receiptSelection())
      .from(mailNotifications)
      .where(
        and(
          eq(mailNotifications.id, id),
          eq(mailNotifications.orgId, owner.orgId),
          eq(mailNotifications.userId, owner.userId),
        ),
      )
      .limit(1);
    return receipt
      ? { status: 200 as const, body: response(receipt, false) }
      : notFound("Notification not found in your workspace.");
  });
}

export const eraseMailNotifications$ = command(
  async ({ set }, owner: Owner, signal: AbortSignal) => {
    await set(writeDb$)
      .delete(mailNotifications)
      .where(
        and(
          eq(mailNotifications.userId, owner.userId),
          eq(mailNotifications.orgId, owner.orgId),
        ),
      );
    // SQL has committed; cancellation stops the caller's remaining cleanup.
    signal.throwIfAborted();
  },
);
