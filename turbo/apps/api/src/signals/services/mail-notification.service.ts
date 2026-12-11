import { proactiveRunReceipt$ } from "./proactive-run-context.service";
import { createHash } from "node:crypto";
import { MORNING_BRIEF_PREFERENCES_PATH } from "../../lib/proactive-constants";
import type { EmailSubscriptionResponse } from "@okouai/api-contracts/contracts/email-subscription";
import type {
  NotificationResponse,
  NotifyMailBody,
} from "@okouai/api-contracts/contracts/notifications";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { mailNotifications } from "@okouai/db/schema/mail-notification";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  conflict,
  notConfigured,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { env, optionalEnv } from "../../lib/env";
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

const MORNING_BRIEF_SOURCE_REQUIRED =
  "morning-brief notifications require a scheduled Morning Brief run. Use --kind notification for ordinary updates.";

// The default purpose keeps its established byte encoding. An explicit
// Morning Brief purpose adds a discriminator, so changing kind conflicts.
function mailPayloadHash(body: NotifyMailBody) {
  return createHash("sha256")
    .update(
      JSON.stringify([
        body.to,
        body.subject,
        body.text,
        ...(body.kind === "morning-brief" ? [body.kind] : []),
      ]),
    )
    .digest("hex");
}

function skipReason(subscription: EmailSubscriptionResponse) {
  if (!subscription.subscribed) {
    return "unsubscribed" as const;
  }
  return subscription.deliveryStatus === "available"
    ? null
    : subscription.deliveryStatus;
}

const mailReceipt$ = command(
  async ({ set }, owner: Owner, key: string, signal: AbortSignal) => {
    const [receipt] = await set(writeDb$)
      .select(receiptSelection())
      .from(mailNotifications)
      .where(notificationKeyScope(owner, key))
      .limit(1);
    signal.throwIfAborted();
    return receipt ?? null;
  },
);

interface MailAdmission {
  readonly idempotencyKey: string;
  readonly payloadHash: string;
  readonly chatThreadId: string | null;
}

const admitMailNotification$ = command(
  async (
    { set },
    owner: Owner & { readonly runId: string },
    body: NotifyMailBody,
    admission: MailAdmission,
    signal: AbortSignal,
  ) => {
    const subscription = await set(emailSubscription$, owner.userId, signal);
    signal.throwIfAborted();
    const reason = skipReason(subscription);
    if (!reason && !optionalEnv("RESEND_API_KEY")) {
      return {
        response: notConfigured(
          "Okou email delivery is not configured. Retry with the same key after configuration is restored.",
        ),
        outbound: null,
      };
    }
    // The owner/key unique index admits exactly one receipt per key.
    const [inserted] = await set(writeDb$)
      .insert(mailNotifications)
      .values({
        orgId: owner.orgId,
        userId: owner.userId,
        sourceRunId: owner.runId,
        idempotencyKey: admission.idempotencyKey,
        payloadHash: admission.payloadHash,
        status: reason ? "skipped" : "sent",
        reason,
      })
      .onConflictDoNothing({
        target: [
          mailNotifications.orgId,
          mailNotifications.userId,
          mailNotifications.idempotencyKey,
        ],
      })
      .returning(receiptSelection());
    signal.throwIfAborted();
    if (!inserted) {
      const winner = await set(
        mailReceipt$,
        owner,
        admission.idempotencyKey,
        signal,
      );
      signal.throwIfAborted();
      if (!winner) {
        throw new Error("Mail notification claim missing after conflict");
      }
      return {
        response: replay(winner, body, admission.payloadHash),
        outbound: null,
      };
    }
    return {
      response: { status: 200 as const, body: response(inserted, false) },
      outbound:
        inserted.status === "sent" && subscription.email
          ? buildNotificationOutboundEmail(
              owner,
              body,
              subscription.email,
              admission.chatThreadId,
            )
          : null,
    };
  },
);

export const prepareMailNotification$ = command(
  async (
    { set },
    owner: Owner & { readonly runId: string },
    body: NotifyMailBody,
    signal: AbortSignal,
  ) => {
    const [run] = await set(writeDb$)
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
    const payloadHash = mailPayloadHash(body);
    // Replays succeed even after the Run has ended.
    const existing = await set(mailReceipt$, owner, idempotencyKey, signal);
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
    return await set(
      admitMailNotification$,
      owner,
      body,
      { idempotencyKey, payloadHash, chatThreadId: run.chatThreadId },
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
