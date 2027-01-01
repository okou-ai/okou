import { wakeThreadInput$ } from "./runner-input.service";
import {
  enqueuedChatQueueWaitReason$,
  pickEnqueuedChatThread$,
} from "./chat-thread-queue-drain.service";
import { chatQueueWaitNotice } from "./chat-queue-wait-notice";
import {
  deliverEmailChatReply$,
  type EmailChatReply,
} from "./internal-email-chat-run-callback.service";
import type { ApiOrgRole } from "../../types/auth";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import {
  materializeIntegrationInputAssets$,
  integrationInputMessageFiles,
  canonicalInputFilePrompt,
  type IntegrationInputFile,
} from "./integration-input-assets.service";
import { command } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { createHmac } from "node:crypto";
import { v5 as uuidv5 } from "uuid";
import { array, object, string, uuid, record, type infer as zInfer } from "zod";
import { accept } from "@okouai/connectors/accept";
import { connectors } from "@okouai/db/runtime/connector";
import {
  emailChannelMessages,
  emailChatThreadRoutes,
  emailUserLinks,
} from "@okouai/db/schema/email-integration";
import { env } from "../../lib/env";
import { timingSafeTextEqual } from "../../lib/signed-token";
import { now, nowDate } from "../../lib/time";
import { plainTextFromHtml } from "../../lib/email-markdown";
import { writeDb$ } from "../external/db";
import { clerk$, type ClerkUser } from "../external/clerk";
import { requestIO } from "../context/request-io";
import { completeOnboarding$ } from "./onboarding.service";
import {
  createEnsureIntegrationChatThreadRoute,
  UNAVAILABLE_DEFAULT_MODEL_NOTICE,
} from "./integration-chat-thread-publication";
import { createUserMessageDocument } from "./chat-user-message.service";
import { resolveAndEnqueueIntegrationChatInput$ } from "./integration-chat-queue.service";

import { sendEmailText$ } from "./email-channel-delivery.service";
import {
  connectedOAuthConnectorCondition,
  linkEmailIdentity$,
  loadActiveEmailOrgMember$,
  ownsVerifiedEmail,
  consumeEmailConnectionCode$,
  emailConnectionCodeFromText,
  replyEmailSubject,
} from "./email-connection.service";
import {
  confirmEmailSignup$,
  isEmailSignupReplyAddress,
  rejectUnsafeEmailSignup$,
  sendEmailSignupConnectionConflict$,
  sendEmailSignupConfirmation$,
} from "./email-signup.service";

export const EMAIL_CHANNEL_ADDRESS = "okou@okou.io";
const EVENT_NAMESPACE = "511cc626-e844-4718-80d1-9d38d994e1ac";
const LINK_TTL_SECONDS = 24 * 60 * 60;

const receivedChannelEmailSchema = object({
  id: uuid(),
  from: string(),
  to: array(string()),
  message_id: string()
    .max(998)
    .regex(/^<[^<>\s]+>$/u),
  subject: string()
    .max(998)
    .regex(/^[^\r\n]*$/u),
  text: string().nullable(),
  html: string().nullable(),
  headers: record(string(), string()),
  authentication: object({
    spf: string(),
    dkim: string(),
    dmarc: string(),
  }).nullable(),
  attachments: array(object({ id: string(), filename: string().nullable() })),
});

function normalizeMailbox(value: string): string | null {
  const match = /^(?:[^<>\r\n]*<)?([^<>\s,@]+@[^<>\s,@]+\.[^<>\s,@]+)>?$/u.exec(
    value.trim(),
  );
  return match?.[1]?.toLowerCase() ?? null;
}

function header(
  headers: Readonly<Record<string, string>>,
  name: string,
): string | undefined {
  return Object.entries(headers).find(([key]) => {
    return key.toLowerCase() === name;
  })?.[1];
}

function messageReferences(value: string | undefined): string[] {
  return value?.match(/<[^<>\s]+>/gu)?.slice(-100) ?? [];
}

function emailConnectionSignature(
  messageId: string,
  sender: string,
  expires: number,
): string {
  return createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
    .update(`email-connect:v1:${messageId}:${sender}:${expires}`)
    .digest("hex");
}

export function validEmailConnectionSignature(
  message: typeof emailChannelMessages.$inferSelect,
  expires: number,
  signature: string,
): boolean {
  if (
    expires < Math.floor(now() / 1000) ||
    expires > Math.floor(now() / 1000) + LINK_TTL_SECONDS ||
    !/^[a-f0-9]{64}$/u.test(signature)
  ) {
    return false;
  }
  return timingSafeTextEqual(
    emailConnectionSignature(message.id, message.sender, expires),
    signature,
  );
}

const sendEmailConnectPrompt$ = command(
  async (
    { set },
    message: typeof emailChannelMessages.$inferSelect,
    signal: AbortSignal,
  ) => {
    const expires =
      Math.floor(message.createdAt.getTime() / 1000) + LINK_TTL_SECONDS;
    if (expires <= Math.floor(now() / 1000)) {
      return;
    }
    const url = new URL("/settings/email", env("APP_URL"));
    url.searchParams.set("message", message.id);
    url.searchParams.set("expires", String(expires));
    url.searchParams.set(
      "signature",
      emailConnectionSignature(message.id, message.sender, expires),
    );
    await set(
      sendEmailText$,
      {
        id: uuidv5(`connect:${message.id}`, EVENT_NAMESPACE),
        to: message.sender,
        subject: replyEmailSubject(message.subject),
        messageId: `<connect.${message.id}@okou.io>`,
        inReplyTo: message.messageId,
        references: message.references,
        text: `Hi, I'm Okou. Open this private link to connect your email to your active workspace. If needed, sign in and choose a workspace. I'll connect your email and continue your original request automatically.\n\n[Connect email](${url.toString()})\n\nEach new email starts a separate conversation. Reply within an email conversation to keep its context. This integration does not support HIPAA-regulated use.`,
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

interface EmailThreadRouteArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly currentTime: Date;
  readonly userLinkId: string;
  readonly rootMessageId: string;
}

const emailThreadRouteSchema = object({
  id: string(),
  chatThreadId: string(),
});

const ensureEmailThread$ = createEnsureIntegrationChatThreadRoute<
  EmailThreadRouteArgs,
  zInfer<typeof emailThreadRouteSchema>
>({
  routeCteName: "email_route",
  threadCteName: "email_thread",
  resultSql: sql`SELECT id, chat_thread_id AS "chatThreadId" FROM email_route WHERE EXISTS (SELECT 1 FROM inserted)`,
  schema: emailThreadRouteSchema,
  conflictErrorMessage: "Email thread route is unavailable",
  readRoute$: command(async ({ set }, args: EmailThreadRouteArgs, signal) => {
    const [existing] = await set(writeDb$)
      .select({
        id: emailChatThreadRoutes.id,
        chatThreadId: emailChatThreadRoutes.chatThreadId,
      })
      .from(emailChatThreadRoutes)
      .where(
        and(
          eq(emailChatThreadRoutes.userLinkId, args.userLinkId),
          eq(emailChatThreadRoutes.rootMessageId, args.rootMessageId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return existing;
  }),
  routeInsertSql$: command(({ set }, args: EmailThreadRouteArgs, threadId) => {
    return set(writeDb$)
      .insert(emailChatThreadRoutes)
      .values({
        userLinkId: args.userLinkId,
        rootMessageId: args.rootMessageId,
        chatThreadId: threadId,
      })
      .onConflictDoNothing()
      .returning()
      .getSQL();
  }),
});

const resolveEmailMessageRoute$ = command(
  async (
    { set },
    {
      message,
      link,
    }: {
      readonly message: typeof emailChannelMessages.$inferSelect;
      readonly link: typeof emailUserLinks.$inferSelect;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const refs = [
      ...message.references,
      ...(message.inReplyTo ? [message.inReplyTo] : []),
    ];
    const [referenced] = refs.length
      ? await db
          .select({ rootMessageId: emailChatThreadRoutes.rootMessageId })
          .from(emailChannelMessages)
          .innerJoin(
            emailChatThreadRoutes,
            eq(emailChatThreadRoutes.id, emailChannelMessages.routeId),
          )
          .where(
            and(
              eq(emailChannelMessages.sender, message.sender),
              eq(emailChatThreadRoutes.userLinkId, link.id),
              inArray(emailChannelMessages.messageId, refs),
            ),
          )
          .limit(1)
      : [];
    signal.throwIfAborted();
    const route = await set(
      ensureEmailThread$,
      {
        orgId: link.orgId,
        userId: link.userId,
        currentTime: nowDate(),
        userLinkId: link.id,
        rootMessageId:
          referenced?.rootMessageId ??
          message.references[0] ??
          message.inReplyTo ??
          message.messageId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!route) {
      return null;
    }
    await db
      .update(emailChannelMessages)
      .set({ routeId: route.id })
      .where(eq(emailChannelMessages.id, message.id));
    signal.throwIfAborted();
    return route;
  },
);

function emailInputFiles(
  message: typeof emailChannelMessages.$inferSelect,
  link: typeof emailUserLinks.$inferSelect,
): readonly IntegrationInputFile[] {
  const files: readonly IntegrationInputFile[] = message.attachmentIds.map(
    (id, index) => {
      const filename = message.attachmentNames[index];
      if (filename === undefined) {
        throw new Error(
          "Email attachment filename is missing from its receipt",
        );
      }
      return {
        sourceId: id,
        filename,
        maxBytes: 10 * 1024 * 1024,
        provenance: {
          provider: "email",
          installationId: link.id,
          messageId: message.messageId,
          externalFileId: `${message.providerEmailId}:${id}`,
        },
        resource: {
          provider: "email",
          emailId: message.providerEmailId,
          attachmentId: id,
        },
      };
    },
  );
  return files;
}

const completeEmailOnboarding$ = command(
  async (
    { set },
    { orgId, user, role }: { orgId: string; user: ClerkUser; role: ApiOrgRole },
    signal: AbortSignal,
  ) => {
    // Keep the durable email intact for redelivery when signup precedes Clerk's creation event.
    const db = set(writeDb$);
    const [workspace] = await db
      .select({ orgId: orgPlanEntitlements.orgId })
      .from(orgPlanEntitlements)
      .where(eq(orgPlanEntitlements.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    if (!workspace) {
      throw new Error("Email workspace initialization is pending");
    }
    await set(
      completeOnboarding$,
      {
        orgId,
        member: { userId: user.id, role },
        clerkUser: user,
        isAdmin: role === "admin",
      },
      signal,
    );
    signal.throwIfAborted();
  },
);

const pickEmailChat$ = command(
  async ({ set }, reply: EmailChatReply, signal: AbortSignal) => {
    const { orgId, chatThreadId, chatEventId } = reply;
    await set(pickEnqueuedChatThread$, { orgId, chatThreadId }, signal);
    signal.throwIfAborted();
    const reason = await set(
      enqueuedChatQueueWaitReason$,
      { chatThreadId, eventId: chatEventId },
      signal,
    );
    const waitNotice = chatQueueWaitNotice(reason, "markdown");
    if (waitNotice) {
      await set(deliverEmailChatReply$, { ...reply, waitNotice }, signal);
    }
  },
);

export const processEmailChannelMessage$ = command(
  async (
    { set },
    args: {
      readonly message: typeof emailChannelMessages.$inferSelect;
      readonly link: typeof emailUserLinks.$inferSelect;
    },
    signal: AbortSignal,
  ) => {
    const { message, link } = args;
    if (!message.text.trim() && message.attachmentIds.length === 0) {
      return;
    }
    if (
      !message.authenticated ||
      link.disconnectedAt ||
      message.sender !== link.emailAddress
    ) {
      return;
    }
    const active = await set(
      loadActiveEmailOrgMember$,
      { orgId: link.orgId, userId: link.userId },
      signal,
    );
    if (!active) {
      return;
    }
    await set(
      completeEmailOnboarding$,
      { orgId: link.orgId, user: active.user, role: active.role },
      signal,
    );
    signal.throwIfAborted();
    const db = set(writeDb$);
    const route = await set(resolveEmailMessageRoute$, args, signal);
    signal.throwIfAborted();
    if (!route) {
      await set(
        sendEmailText$,
        {
          id: uuidv5(`model-unavailable:${message.id}`, EVENT_NAMESPACE),
          userLinkId: link.id,
          to: message.sender,
          subject: replyEmailSubject(message.subject),
          messageId: `<model-unavailable.${message.id}@okou.io>`,
          inReplyTo: message.messageId,
          references: message.references,
          text: UNAVAILABLE_DEFAULT_MODEL_NOTICE,
        },
        signal,
      );
      return;
    }
    const files = emailInputFiles(message, link);
    const assets = await set(
      materializeIntegrationInputAssets$,
      {
        userId: link.userId,
        orgId: link.orgId,
        chatThreadId: route.chatThreadId,
        files,
      },
      signal,
    );
    signal.throwIfAborted();
    const text = [
      `Subject: ${message.subject}\n\n${message.text}`,
      ...assets.map(({ asset }) => {
        return canonicalInputFilePrompt(asset);
      }),
    ].join("\n\n");
    const eventId = await set(
      resolveAndEnqueueIntegrationChatInput$,
      {
        orgId: link.orgId,
        userId: link.userId,
        input: {
          id: uuidv5(`input:${message.id}`, EVENT_NAMESPACE),
          chatThreadId: route.chatThreadId,
          eventType: "input.prompt",
          runId: null,
          userMessage: createUserMessageDocument({
            text: `Subject: ${message.subject}\n\n${message.text}`,
            files: integrationInputMessageFiles(assets),
          }),
          emailContext: {
            userLinkId: link.id,
            emailMessageId: message.id,
            messageText: text,
          },
          createdAt: message.createdAt,
        },
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventId) {
      await db
        .update(emailChannelMessages)
        .set({ text: "", attachmentIds: [], attachmentNames: [] })
        .where(eq(emailChannelMessages.id, message.id));
      signal.throwIfAborted();
      requestIO().join(
        set(
          pickEmailChat$,
          {
            orgId: link.orgId,
            userId: link.userId,
            chatThreadId: route.chatThreadId,
            chatEventId: eventId,
            target: { userLinkId: link.id, emailMessageId: message.id },
          },
          signal,
        ),
      );
      requestIO().join(set(wakeThreadInput$, route.chatThreadId, signal));
    }
  },
);

const resolveGmailSender$ = command(
  async ({ set }, sender: string, signal: AbortSignal) => {
    const owners = await set(writeDb$)
      .selectDistinct({ userId: connectors.userId, orgId: connectors.orgId })
      .from(connectors)
      .where(
        and(
          eq(sql`lower(${connectors.externalEmail})`, sender),
          eq(connectors.connectorSlug, "gmail"),
          connectedOAuthConnectorCondition(),
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    if (owners.length > 1) {
      // An explicit Email binding must disambiguate shared mailbox ownership.
      return { kind: "ignored" } as const;
    }
    const owner = owners[0];
    if (!owner) {
      return null;
    }
    if (!(await set(loadActiveEmailOrgMember$, owner, signal))) {
      return { kind: "ignored" } as const;
    }
    const mailboxLink = await set(
      linkEmailIdentity$,
      { email: sender, ...owner },
      signal,
    );
    signal.throwIfAborted();
    return mailboxLink
      ? ({ kind: "connected", link: mailboxLink } as const)
      : ({ kind: "ignored" } as const);
  },
);

const resolveEmailSender$ = command(
  async ({ get, set }, sender: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const [link] = await db
      .select()
      .from(emailUserLinks)
      .where(eq(emailUserLinks.emailAddress, sender))
      .limit(1);
    signal.throwIfAborted();
    if (link) {
      if (link.disconnectedAt) {
        return { kind: "ignored" } as const;
      }
      return { kind: "connected", link } as const;
    }
    const mailSender = await set(resolveGmailSender$, sender, signal);
    signal.throwIfAborted();
    if (mailSender) {
      return mailSender;
    }
    const users = await get(clerk$).users.getUserList(
      { emailAddress: [sender], limit: 2 },
      undefined,
      signal,
    );
    signal.throwIfAborted();
    const matchingUsers = users.data.filter((entry) => {
      return ownsVerifiedEmail(entry, sender);
    });
    if (
      matchingUsers.length > 1 ||
      users.data.some((entry) => {
        return entry.banned;
      })
    ) {
      return { kind: "ignored" } as const;
    }
    const user = matchingUsers[0];
    if (user) {
      const memberships = await get(clerk$).users.getOrganizationMembershipList(
        { userId: user.id, limit: 2 },
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (memberships.totalCount === 1 && memberships.data[0]) {
        const orgId = memberships.data[0].organization.id;
        const linked = await set(
          linkEmailIdentity$,
          { email: sender, userId: user.id, orgId },
          signal,
        );
        signal.throwIfAborted();
        if (linked) {
          return { kind: "connected", link: linked } as const;
        }
      }
    }
    return { kind: "unconnected", hasAccount: users.data.length > 0 } as const;
  },
);

function isAutomatedEmail(headers: Readonly<Record<string, string>>): boolean {
  const autoSubmitted = header(headers, "auto-submitted");
  return Boolean(
    (autoSubmitted && autoSubmitted.toLowerCase() !== "no") ||
    header(headers, "list-id") ||
    /^(bulk|junk|list)$/iu.test(header(headers, "precedence") ?? ""),
  );
}

function isAuthenticatedSender(
  authentication: {
    readonly dmarc: string;
    readonly dkim: string;
  } | null,
): boolean {
  // Resend reports DMARC gray for p=none/missing policies; DKIM pass still
  // verifies a signature whose signing domain matches the From domain.
  return (
    authentication?.dmarc === "pass" ||
    (authentication?.dmarc === "gray" && authentication.dkim === "pass")
  );
}

const handleEmailConnectionCode$ = command(
  async (
    { set },
    args: {
      readonly received: zInfer<typeof receivedChannelEmailSchema>;
      readonly sender: string;
      readonly text: string;
      readonly signupReplyTo: string | undefined;
    },
    signal: AbortSignal,
  ) => {
    if (args.signupReplyTo) {
      return false;
    }
    const { received, sender } = args;
    const id = received.id;
    const code =
      emailConnectionCodeFromText(received.subject) ??
      emailConnectionCodeFromText(args.text);
    if (!code) {
      return false;
    }
    const result = await set(
      consumeEmailConnectionCode$,
      { code, sender, providerEmailId: id },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "unknown") {
      return (
        emailConnectionCodeFromText(args.text) !== null || !args.text.trim()
      );
    }
    if (
      result.kind === "ignored" ||
      (result.kind === "linked" && result.replayed)
    ) {
      return true;
    }
    await set(
      sendEmailText$,
      {
        id: uuidv5(`email-code:${id}`, EVENT_NAMESPACE),
        to: sender,
        subject: replyEmailSubject(received.subject),
        messageId: `<email-code.${id}@okou.io>`,
        inReplyTo: received.message_id,
        references: messageReferences(header(received.headers, "references")),
        ...(result.kind === "linked" ? { userLinkId: result.link.id } : {}),
        text:
          result.kind === "linked"
            ? "Email connected. Send a new email to Okou to start a chat in this workspace. Reply within that email conversation to keep its context."
            : result.kind === "conflict"
              ? "This email is already connected to another account or workspace. Disconnect it there first, then generate and send a new connection code."
              : "This connection code has expired or already been used. Generate a new code in Email connections and send it from the email address you want to connect.",
      },
      signal,
    );
    return true;
  },
);

const dispatchEmailChannelMessage$ = command(
  async (
    { set },
    args: {
      readonly message: typeof emailChannelMessages.$inferSelect;
      readonly link: typeof emailUserLinks.$inferSelect | undefined;
      readonly needsSignup: boolean;
      readonly signupReplyTo: string | undefined;
    },
    signal: AbortSignal,
  ) => {
    const { message, link, needsSignup, signupReplyTo } = args;
    if (signupReplyTo) {
      const signup = await set(
        confirmEmailSignup$,
        { confirmation: message, replyTo: signupReplyTo },
        signal,
      );
      if (!signup) {
        return;
      }
      if (!signup.orgId) {
        await set(sendEmailConnectPrompt$, signup.original, signal);
        return;
      }
      const signupLink = await set(
        linkEmailIdentity$,
        {
          email: message.sender,
          userId: signup.userId,
          orgId: signup.orgId,
        },
        signal,
      );
      if (signupLink) {
        await set(
          processEmailChannelMessage$,
          { message: signup.original, link: signupLink },
          signal,
        );
      } else {
        await set(sendEmailSignupConnectionConflict$, message, signal);
      }
    } else if (link) {
      await set(processEmailChannelMessage$, { message, link }, signal);
      signal.throwIfAborted();
    } else {
      if (await set(rejectUnsafeEmailSignup$, message, signal)) {
        return;
      }
      if (needsSignup) {
        await set(sendEmailSignupConfirmation$, message, signal);
      } else {
        await set(sendEmailConnectPrompt$, message, signal);
      }
      signal.throwIfAborted();
    }
  },
);

export const handleReceivedChannelEmail$ = command(
  async ({ set }, providerEmailId: string, signal: AbortSignal) => {
    const id = uuid().parse(providerEmailId);
    const response = await accept(
      fetch(`https://api.resend.com/emails/receiving/${id}`, {
        headers: { Authorization: `Bearer ${env("RESEND_API_KEY")}` },
        signal,
      }),
      [200],
    );
    signal.throwIfAborted();
    const received = receivedChannelEmailSchema.parse(await response.json());
    signal.throwIfAborted();
    const sender = normalizeMailbox(received.from);
    const recipients = received.to.map(normalizeMailbox);
    const signupReplyAddresses = [
      ...new Set(
        recipients.filter((address): address is string => {
          return address !== null && isEmailSignupReplyAddress(address);
        }),
      ),
    ];
    // Only provider-computed authentication is authority. Message headers are forgeable.
    if (
      received.id !== id ||
      (!recipients.includes(EMAIL_CHANNEL_ADDRESS) &&
        signupReplyAddresses.length === 0) ||
      signupReplyAddresses.length > 1 ||
      !sender ||
      sender === EMAIL_CHANNEL_ADDRESS ||
      !isAuthenticatedSender(received.authentication)
    ) {
      return;
    }
    if (isAutomatedEmail(received.headers)) {
      return;
    }
    const body =
      received.text ?? (received.html ? plainTextFromHtml(received.html) : "");
    const text = body;
    if (
      await set(
        handleEmailConnectionCode$,
        { received, sender, text, signupReplyTo: signupReplyAddresses[0] },
        signal,
      )
    ) {
      return;
    }
    signal.throwIfAborted();
    if (
      (!text.trim() && received.attachments.length === 0) ||
      received.attachments.length > 20
    ) {
      return;
    }
    const db = set(writeDb$);
    const senderState = await set(resolveEmailSender$, sender, signal);
    signal.throwIfAborted();
    if (senderState.kind === "ignored") {
      return;
    }
    const link =
      senderState.kind === "connected" ? senderState.link : undefined;
    await db
      .insert(emailChannelMessages)
      .values({
        providerEmailId: id,
        sender,
        messageId: received.message_id,
        subject: received.subject,
        text,
        authenticated: true,
        createdAt: nowDate(),
        attachmentIds: received.attachments.map((item) => {
          return item.id;
        }),
        attachmentNames: received.attachments.map((item) => {
          return item.filename ?? `attachment-${item.id}`;
        }),
        inReplyTo:
          messageReferences(header(received.headers, "in-reply-to"))[0] ?? null,
        references: messageReferences(header(received.headers, "references")),
      })
      .onConflictDoNothing();
    signal.throwIfAborted();
    const [message] = await db
      .select()
      .from(emailChannelMessages)
      .where(
        and(
          eq(emailChannelMessages.sender, sender),
          eq(emailChannelMessages.messageId, received.message_id),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!message) {
      throw new Error("Email ingress receipt is unavailable");
    }
    await set(
      dispatchEmailChannelMessage$,
      {
        message,
        link,
        signupReplyTo: signupReplyAddresses[0],
        needsSignup:
          senderState.kind === "unconnected" && !senderState.hasAccount,
      },
      signal,
    );
  },
);

export { ownsVerifiedEmail };
