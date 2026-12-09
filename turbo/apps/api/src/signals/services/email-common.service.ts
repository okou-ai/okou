import artifactInvitationTemplate from "../../lib/artifact-invitation-template.json";
import { renderEmailMarkdown } from "../../lib/email-markdown";
import crypto from "node:crypto";
import { escapeUTF8 as escapeHtml } from "entities";

import { emailUserLinks } from "@okouai/db/schema/email-integration";
import {
  notifyMailSubjectSchema,
  notifyMailTextSchema,
} from "@okouai/api-contracts/contracts/notifications";
import {
  renderAgentMorningBriefEmail,
  renderAgentNotificationEmail,
} from "../../lib/agent-notification-email-renderer";
import { emailSuppressions } from "@okouai/db/schema/email-suppression";
import { userCache } from "@okouai/db/schema/user-cache";
import { users } from "@okouai/db/runtime/user";
import { command } from "ccstate";
import { and, eq, inArray, isNull, sql } from "drizzle-orm";
import { Resend } from "resend";
import { Webhook } from "svix";
import {
  array,
  discriminatedUnion,
  literal,
  number,
  object,
  string,
  url as zUrl,
  type output,
} from "zod";

import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";

import { apiBackendUrl } from "../../lib/api-backend-url";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { renderCreditLowBalanceEmail } from "./credit-low-balance-email-renderer";
import { renderDataExportReadyEmail } from "./data-export-ready-email-renderer";
import hostedSiteInvitationTemplate from "../../lib/hosted-site-invitation-template.json";

const log = logger("EmailCommon");
const USER_CACHE_TTL_MS = 900_000;
export const CREDIT_LOW_BALANCE_EMAIL_SUBJECT =
  "Your credit balance is running low";

const emailAttachmentSchema = object({
  filename: string(),
  contentType: string(),
  path: zUrl(),
}).strict();

export const emailTemplateSchema = discriminatedUnion("template", [
  object({
    template: literal("artifact-invitation"),
    props: object({
      inviterName: string(),
      email: string(),
      artifactUrl: zUrl(),
      canEdit: literal(true).optional(),
    }).strict(),
  }).strict(),
  object({
    template: literal("hosted-site-invitation"),
    props: object({
      inviterName: string(),
      email: string(),
      siteUrl: zUrl(),
      canEdit: literal(true).optional(),
    }).strict(),
  }).strict(),
  object({
    template: literal("email-channel"),
    props: object({
      text: string(),
      userLinkId: string().optional(),
      attachments: array(emailAttachmentSchema).max(1).optional(),
    }).strict(),
  }).strict(),
  object({
    template: literal("agent-morning-brief"),
    props: object({
      subject: notifyMailSubjectSchema,
      text: notifyMailTextSchema,
      runUrl: zUrl().max(1024),
      manageUrl: zUrl().max(1024),
    }).strict(),
  }).strict(),
  object({
    template: literal("agent-notification"),
    props: object({
      subject: notifyMailSubjectSchema,
      text: notifyMailTextSchema,
      runUrl: zUrl().max(1024),
    }).strict(),
  }).strict(),
  object({
    template: literal("data-export-ready"),
    props: object({
      downloadUrl: string(),
      expiresAt: string(),
      artifactCount: number(),
      unsubscribeUrl: string().optional(),
    }),
  }),
  object({
    template: literal("credit-low-balance"),
    props: object({
      orgName: string(),
      remainingCredits: number(),
      thresholdCredits: number(),
      billingUrl: string(),
      unsubscribeUrl: string().optional(),
    }),
  }),
]);

export type EmailTemplate = output<typeof emailTemplateSchema>;
export type EmailAttachment = output<typeof emailAttachmentSchema>;

export interface OutboundEmail {
  readonly id?: string;
  readonly to: string | readonly string[];
  readonly cc?: string | readonly string[];
  readonly subject: string;
  readonly replyTo?: string;
  readonly headers?: Readonly<Record<string, string>>;
  readonly template: EmailTemplate;
}

export type SendEmailOutcome =
  | { readonly kind: "sent"; readonly resendId: string }
  | { readonly kind: "skipped"; readonly reason: "revoked" | "suppressed" }
  | { readonly kind: "failed"; readonly error: string };

interface ProviderEnvelope {
  readonly from: string;
  readonly to: string | readonly string[];
  readonly cc?: string | readonly string[];
  readonly subject: string;
  readonly replyTo?: string;
  readonly headers?: Readonly<Record<string, string>>;
  readonly tags?: readonly { readonly name: string; readonly value: string }[];
  readonly attachments?: readonly EmailAttachment[];
}

type ProviderRequest =
  | (ProviderEnvelope & { readonly html: string; readonly text?: string })
  | (ProviderEnvelope & {
      readonly template: {
        readonly id: string;
        readonly variables: Readonly<Record<string, string>>;
      };
    });

function appUrl(): string {
  return env("APP_URL");
}

function notificationEmailUnsubscribeUrl(
  headers: Readonly<Record<string, string>> | undefined,
): string {
  const listUnsubscribe = headers?.["List-Unsubscribe"];
  if (
    !listUnsubscribe ||
    !listUnsubscribe.startsWith("<") ||
    !listUnsubscribe.endsWith(">")
  ) {
    throw new Error("Notification email is missing its List-Unsubscribe URL");
  }
  const oneClickUrl = new URL(listUnsubscribe.slice(1, -1));
  if (
    oneClickUrl.protocol !== "https:" ||
    !oneClickUrl.pathname.endsWith("/api/email/unsubscribe")
  ) {
    throw new Error("Notification email has an invalid List-Unsubscribe URL");
  }
  const token = oneClickUrl.searchParams.get("token");
  if (!token) {
    throw new Error("Notification email is missing its unsubscribe token");
  }

  const unsubscribeUrl = new URL(`${appUrl()}/email/unsubscribe`);
  unsubscribeUrl.searchParams.set("token", token);
  return unsubscribeUrl.toString();
}

function getFromDomain(): string {
  const domain = env("RESEND_FROM_DOMAIN");
  if (!domain) {
    throw new Error("RESEND_FROM_DOMAIN is not configured");
  }
  return domain;
}

export function buildFromAddress(): string {
  return `${BRAND_PRESENTATION.assistantName} <okou@${getFromDomain()}>`;
}

export function buildTeamFromAddress(): string {
  return `${BRAND_PRESENTATION.brandName} Team <support@${getFromDomain()}>`;
}

function generateUnsubscribeToken(userId: string): string {
  const hmac = crypto
    .createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
    .update(`unsubscribe:${userId}`)
    .digest("hex")
    .slice(0, 32);
  return `${userId}.${hmac}`;
}

export function buildUnsubscribeUrl(userId: string): string {
  return `${appUrl()}/email/unsubscribe?token=${generateUnsubscribeToken(
    userId,
  )}`;
}

export function buildOneClickUnsubscribeUrl(userId: string): string {
  return `${apiBackendUrl()}/api/email/unsubscribe?token=${generateUnsubscribeToken(
    userId,
  )}`;
}

export function buildUnsubscribeHeaders(url: string): Record<string, string> {
  return {
    "List-Unsubscribe": `<${url}>`,
    "List-Unsubscribe-Post": "List-Unsubscribe=One-Click",
  };
}

interface RenderedEmailTemplate {
  readonly html: string;
  readonly text?: string;
}

function renderTemplate(
  template: Exclude<
    EmailTemplate,
    { readonly template: "hosted-site-invitation" | "artifact-invitation" }
  >,
  headers: Readonly<Record<string, string>> | undefined,
): RenderedEmailTemplate {
  switch (template.template) {
    case "email-channel": {
      return {
        html: renderEmailMarkdown(template.props.text),
        text: template.props.text,
      };
    }
    case "agent-morning-brief": {
      return renderAgentMorningBriefEmail(
        template.props,
        notificationEmailUnsubscribeUrl(headers),
      );
    }
    case "agent-notification": {
      return renderAgentNotificationEmail(
        template.props,
        notificationEmailUnsubscribeUrl(headers),
      );
    }
    case "data-export-ready": {
      return renderDataExportReadyEmail(template.props);
    }
    case "credit-low-balance": {
      return renderCreditLowBalanceEmail({
        ...template.props,
        title: CREDIT_LOW_BALANCE_EMAIL_SUBJECT,
        websiteUrl: "https://www.okou.ai",
      });
    }
  }
}

function fromAddressForTemplate(template: EmailTemplate): string {
  switch (template.template) {
    case "artifact-invitation": {
      return artifactInvitationTemplate.from;
    }
    case "hosted-site-invitation": {
      return hostedSiteInvitationTemplate.from;
    }
    case "credit-low-balance": {
      return buildTeamFromAddress();
    }
    case "email-channel": {
      return `${BRAND_PRESENTATION.assistantName} <okou@okou.io>`;
    }
    case "data-export-ready":
    case "agent-morning-brief":
    case "agent-notification": {
      return buildFromAddress();
    }
  }
}

function buildProviderRequest(email: OutboundEmail): ProviderRequest {
  const envelope: ProviderEnvelope = {
    from: fromAddressForTemplate(email.template),
    to: email.to,
    ...(email.cc === undefined ? {} : { cc: email.cc }),
    subject: email.subject,
    ...(email.replyTo === undefined ? {} : { replyTo: email.replyTo }),
    ...(email.headers === undefined ? {} : { headers: email.headers }),
    ...(email.template.template === "email-channel" && email.id
      ? { tags: [{ name: "okou_email_message", value: email.id }] }
      : {}),
    ...(email.template.template === "email-channel" &&
    email.template.props.attachments
      ? { attachments: email.template.props.attachments }
      : {}),
  };
  if (
    (email.template.template === "artifact-invitation" ||
      email.template.template === "hosted-site-invitation") &&
    email.template.props.canEdit
  ) {
    const template =
      email.template.template === "artifact-invitation"
        ? artifactInvitationTemplate
        : hostedSiteInvitationTemplate;
    const link =
      email.template.template === "artifact-invitation"
        ? email.template.props.artifactUrl
        : email.template.props.siteUrl;
    const variables: Record<string, string> = {
      INVITER_NAME: email.template.props.inviterName,
      RECIPIENT_EMAIL: email.template.props.email,
      ARTIFACT_URL: link,
      SITE_URL: link,
    };
    const render = (body: string, escape: (value: string) => string) => {
      return body
        .replaceAll("invited you to view", "invited you to edit")
        .replace(
          /\{\{\{(INVITER_NAME|RECIPIENT_EMAIL|ARTIFACT_URL|SITE_URL)\}\}\}/gu,
          (_, key: string) => {
            return escape(variables[key]!);
          },
        );
    };
    return {
      ...envelope,
      html: render(template.html, escapeHtml),
      text: render(template.text, (value) => {
        return value;
      }),
    };
  }
  if (email.template.template === "artifact-invitation") {
    return {
      ...envelope,
      template: {
        id: artifactInvitationTemplate.alias,
        variables: {
          INVITER_NAME: escapeHtml(email.template.props.inviterName),
          RECIPIENT_EMAIL: escapeHtml(email.template.props.email),
          ARTIFACT_URL: email.template.props.artifactUrl,
        },
      },
    };
  }
  if (email.template.template === "hosted-site-invitation") {
    return {
      ...envelope,
      template: {
        id: hostedSiteInvitationTemplate.alias,
        variables: {
          INVITER_NAME: escapeHtml(email.template.props.inviterName),
          RECIPIENT_EMAIL: escapeHtml(email.template.props.email),
          SITE_URL: email.template.props.siteUrl,
        },
      },
    };
  }
  const rendered = renderTemplate(email.template, email.headers);
  return {
    ...envelope,
    html: rendered.html,
    ...(rendered.text === undefined ? {} : { text: rendered.text }),
  };
}

function suppressionAddressCondition(addresses: readonly string[]) {
  return inArray(
    sql`lower(${emailSuppressions.emailAddress})`,
    addresses.map((address) => {
      return address.toLowerCase();
    }),
  );
}

const emailConnectionRevoked$ = command(
  async ({ get }, email: OutboundEmail, signal: AbortSignal) => {
    if (
      email.template.template !== "email-channel" ||
      !email.template.props.userLinkId
    ) {
      return false;
    }
    const [link] = await get(db$)
      .select({ email: emailUserLinks.emailAddress })
      .from(emailUserLinks)
      .where(
        and(
          eq(emailUserLinks.id, email.template.props.userLinkId),
          isNull(emailUserLinks.disconnectedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return !link || email.to !== link.email;
  },
);

function buildResendPayload(request: ProviderRequest) {
  const content =
    "template" in request
      ? {
          template: request.template,
          ...(request.tags ? { tags: [...request.tags] } : {}),
        }
      : {
          html: request.html,
          ...(request.tags ? { tags: [...request.tags] } : {}),
          ...(request.text === undefined ? {} : { text: request.text }),
        };
  return {
    from: request.from,
    to: typeof request.to === "string" ? request.to : [...request.to],
    subject: request.subject,
    ...content,
    ...(request.attachments ? { attachments: [...request.attachments] } : {}),
    ...(request.cc === undefined
      ? {}
      : {
          cc: typeof request.cc === "string" ? request.cc : [...request.cc],
        }),
    ...(request.replyTo === undefined ? {} : { replyTo: request.replyTo }),
    ...(request.headers === undefined
      ? {}
      : { headers: { ...request.headers } }),
  };
}

async function sendProviderRequest(apiKey: string, email: OutboundEmail) {
  const resend = new Resend(apiKey);
  const payload = buildResendPayload(buildProviderRequest(email));
  return await resend.emails.send(payload);
}

async function deliverViaResend(
  apiKey: string,
  email: OutboundEmail,
  signal: AbortSignal,
): Promise<SendEmailOutcome> {
  const settled = await settle(sendProviderRequest(apiKey, email), signal);
  if (!settled.ok) {
    const errorMessage =
      settled.error instanceof Error
        ? settled.error.message
        : String(settled.error);
    log.error("Failed to send email via Resend", {
      template: email.template.template,
      error: settled.error,
      errorMessage,
    });
    return { kind: "failed", error: errorMessage };
  }
  const data = settled.value?.data;
  const error = settled.value?.error;
  if (error || !data) {
    const errorMessage = error?.message ?? "unknown";
    log.error("Resend rejected email send", {
      template: email.template.template,
      errorName: error?.name ?? "unknown",
      errorMessage,
    });
    return { kind: "failed", error: errorMessage };
  }
  return { kind: "sent", resendId: data.id };
}

const attemptSendEmail$ = command(
  async (
    { get, set },
    email: OutboundEmail,
    signal: AbortSignal,
  ): Promise<SendEmailOutcome> => {
    signal.throwIfAborted();
    if (await set(emailConnectionRevoked$, email, signal)) {
      return { kind: "skipped", reason: "revoked" };
    }
    const toAddresses = typeof email.to === "string" ? [email.to] : email.to;
    if (toAddresses.length > 0) {
      const [suppressed] = await get(db$)
        .select({ emailAddress: emailSuppressions.emailAddress })
        .from(emailSuppressions)
        .where(suppressionAddressCondition(toAddresses))
        .limit(1);
      signal.throwIfAborted();
      if (suppressed) {
        return { kind: "skipped", reason: "suppressed" };
      }
    }

    const apiKey = optionalEnv("RESEND_API_KEY");
    if (!apiKey) {
      const message = "RESEND_API_KEY is not configured";
      log.error("Failed to send email via Resend", {
        template: email.template.template,
        errorMessage: message,
      });
      return { kind: "failed", error: message };
    }

    return await deliverViaResend(apiKey, email, signal);
  },
);

/**
 * Fire-and-forget Resend delivery: call the provider once without queueing or
 * retrying, and log any delivery failure for later inspection.
 */
export const sendEmail$ = command(
  async (
    { set },
    email: OutboundEmail,
    signal: AbortSignal,
  ): Promise<SendEmailOutcome> => {
    const settled = await settle(set(attemptSendEmail$, email, signal), signal);
    if (!settled.ok) {
      const errorMessage =
        settled.error instanceof Error
          ? settled.error.message
          : String(settled.error);
      log.error("Failed to send email via Resend", {
        template: email.template.template,
        error: settled.error,
        errorMessage,
      });
      return { kind: "failed", error: errorMessage };
    }
    return settled.value;
  },
);

export function getSvixHeaders(headers: Headers): {
  readonly "svix-id": string;
  readonly "svix-timestamp": string;
  readonly "svix-signature": string;
} | null {
  const id = headers.get("svix-id");
  const timestamp = headers.get("svix-timestamp");
  const signature = headers.get("svix-signature");
  return id && timestamp && signature
    ? {
        "svix-id": id,
        "svix-timestamp": timestamp,
        "svix-signature": signature,
      }
    : null;
}

export function verifyResendWebhook(
  payload: string,
  headers: {
    readonly "svix-id": string;
    readonly "svix-timestamp": string;
    readonly "svix-signature": string;
  },
): unknown {
  const secret = env("RESEND_WEBHOOK_SECRET");
  if (!secret) {
    throw new Error("RESEND_WEBHOOK_SECRET is not configured");
  }
  new Webhook(secret).verify(payload, headers);
  return JSON.parse(payload);
}

export const getUserEmail$ = command(
  async (
    { get, set },
    userId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = get(db$);
    const [cached] = await db
      .select()
      .from(userCache)
      .where(eq(userCache.userId, userId))
      .limit(1);
    signal.throwIfAborted();
    if (cached && now() - cached.cachedAt.getTime() < USER_CACHE_TTL_MS) {
      return cached.email;
    }

    const user = await findClerkUser(get(clerk$), userId, signal);
    signal.throwIfAborted();
    if (!user) {
      return null;
    }
    const email =
      user?.emailAddresses.find((entry) => {
        return entry.id === user.primaryEmailAddressId;
      })?.emailAddress ?? user?.emailAddresses[0]?.emailAddress;
    if (!email) {
      return null;
    }

    await set(writeDb$)
      .insert(userCache)
      .values({
        userId,
        email,
        name: [user.firstName, user.lastName].filter(Boolean).join(" ") || null,
        imageUrl: user.imageUrl ?? null,
        cachedAt: nowDate(),
      })
      .onConflictDoUpdate({
        target: userCache.userId,
        set: {
          email,
          name:
            [user.firstName, user.lastName].filter(Boolean).join(" ") || null,
          imageUrl: user.imageUrl ?? null,
          cachedAt: nowDate(),
        },
      });
    signal.throwIfAborted();
    return email;
  },
);

export const getUserIdByEmail$ = command(
  async ({ get, set }, email: string): Promise<string | null> => {
    const db = set(writeDb$);
    const clerk = get(clerk$);
    const [cached] = await db
      .select()
      .from(userCache)
      .where(eq(userCache.email, email))
      .limit(1);
    if (cached && now() - cached.cachedAt.getTime() < USER_CACHE_TTL_MS) {
      return cached.userId;
    }

    const usersResponse = await clerk.users.getUserList({
      emailAddress: [email],
    });
    const user = usersResponse.data[0];
    if (!user) {
      return null;
    }
    const resolvedEmail =
      user.emailAddresses.find((entry) => {
        return entry.id === user.primaryEmailAddressId;
      })?.emailAddress ??
      user.emailAddresses[0]?.emailAddress ??
      email;

    await db
      .insert(userCache)
      .values({
        userId: user.id,
        email: resolvedEmail,
        name: [user.firstName, user.lastName].filter(Boolean).join(" ") || null,
        imageUrl: user.imageUrl ?? null,
        cachedAt: nowDate(),
      })
      .onConflictDoUpdate({
        target: userCache.userId,
        set: {
          email: resolvedEmail,
          name:
            [user.firstName, user.lastName].filter(Boolean).join(" ") || null,
          imageUrl: user.imageUrl ?? null,
          cachedAt: nowDate(),
        },
      });
    return user.id;
  },
);

export const unsubscribeUser$ = command(
  async ({ set }, userId: string): Promise<void> => {
    const db = set(writeDb$);
    await db
      .insert(users)
      .values({ id: userId, emailUnsubscribed: true })
      .onConflictDoUpdate({
        target: users.id,
        set: { emailUnsubscribed: true, updatedAt: nowDate() },
      });
  },
);
