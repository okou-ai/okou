import { connectorMutation } from "./connector-mutation";
import { mailSendReceipt$ } from "./chat-action-mail";
import {
  GMAIL_ATTACHMENT_MAX_BYTES,
  type GmailAttachmentRequest,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import {
  gmailLinkConflict,
  gmailAttachmentMetadata,
  isBodyOnlyGmailDraft,
  type GmailMcpMessage,
  readReviewedGmail$,
  trashReviewedGmail$,
  readGmailLinkMetadata,
  gmailReviewPolicy$,
  reviewedGmailSend$,
} from "./gmail-reviewed-send.service";

import { connectorAccountAuditSql } from "./audit-event-sql";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  threadMailSummarySchema,
  mailDraftSchema,
  mailDraftStatusSchema,
  mailProviderSchema,
  type ReviewedAttachmentFile,
  type ReviewedSend,
  type MailBounce,
  type GmailBounceAccess,
  type MailDraft,
  type MailDraftStatus,
  type MailAttachment,
  type MailInlineImage,
  type MailProvider,
  type SendMailDraftBatchItem,
  type StoredMailDraftBatch,
  type ThreadMailSummary,
} from "@okouai/api-contracts/contracts/mail";
import {
  GMAIL_REVIEW_STALE_CODE,
  mailReviewDraftSchema,
  type MailReviewDraft,
} from "@okouai/api-contracts/validators/mail";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { connectorAuthMethodHasRequiredScopes } from "@okouai/connectors/connector-auth-method";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectors } from "@okouai/db/runtime/connector";
import {
  gmailSendQueue,
  mailDraftBatches,
  mailDrafts,
  type MailConnectorSlug,
} from "@okouai/db/schema/mail-draft";
import { command, computed } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  exists,
  inArray,
  isNotNull,
  lte,
  sql,
  type QueryPromise,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { convert } from "html-to-text";
import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import {
  array,
  email,
  lazy,
  literal,
  number,
  object,
  record,
  string,
  type infer as zInfer,
  type ZodType,
} from "zod";
import { delay } from "signal-timers";

import { parseRawRows } from "../../lib/db-raw-rows";
import { isOriginalGoogleOAuthClient } from "./connector-oauth-request.service";
import {
  pgBooleanDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import { writeDb$, type Db } from "../external/db";
import { publishMailDraftChangedSafely$ } from "../external/realtime";
import { safeSync, settle, settleIncludingAbort } from "../utils";
import {
  chatConnectorExecutionFromRows,
  chatConnectorExecutionReadPlan,
} from "./chat-connector-execution";
import { resolveBuiltinConnectorCredentialAccess } from "./builtin-connector-credential-access.service";
import {
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
  builtinConnectorCredentialRuntimeValueRef,
  type BuiltinConnectorCredentialConnection,
} from "./builtin-connector-credential-runtime.service";

import type { ConnectorRuntimeSelection } from "./connector-catalog-runtime.service";
import {
  GmailAuthorizationError,
  GmailRateLimitError,
  gmailResponseRequiresReconnect,
  handleGmailDraftReadFailure,
  handleGmailSendError,
  isGmailReadTimeout,
  type GmailDraftRejection,
  type GmailTransientSendFailure,
} from "./gmail-error";
import { currentCatalogSchema } from "./connector-catalog-columns";
import {
  connectorRuntimeSlugSelectionReadPlan,
  connectorRuntimeSlugSelectionFromRows,
} from "./connector-catalog-slug-source.service";

import {
  OutlookAuthorizationError,
  OutlookRequestError,
  outlookGetMessage,
  outlookHasRequiredMailScopes,
  outlookGetAttachment,
  outlookSendDraft,
  outlookDeleteDraft,
  type OutlookMailValue,
} from "./outlook-mail";
import {
  everyRecipientBounced,
  failedDeliveryStatusRecipients,
  isDeliveryStatusReport,
  mergeMailBounces,
  messageIdOf,
  nextMailBounceCheckAt,
  reportedMessageIds,
} from "./mail-bounce";
import type { MailDetails, MailDraftValue } from "./mail-details";

const L = logger("api:mail-draft");

const TOKEN_REFRESH_SKEW_MS = 60_000;
const DEFAULT_ACCESS_TOKEN_EXPIRES_IN_MS = 60 * 60 * 1000;
const GMAIL_API_BASE = "https://gmail.googleapis.com/gmail/v1/users/me";
const MAIL_PROVIDER_CONFIG = {
  gmail: {
    name: "Gmail",
    connectorSlugs: ["gmail", "google-gmail-mcp"],
  },
  outlook: {
    name: "Outlook",
    connectorSlugs: ["outlook-mail"],
  },
} as const;
const MAIL_TOKEN_ENV = {
  gmail: "GMAIL_TOKEN",
  "google-gmail-mcp": "GOOGLE_GMAIL_MCP_TOKEN",
  "outlook-mail": "OUTLOOK_MAIL_TOKEN",
} as const satisfies Record<MailConnectorSlug, string>;
const GMAIL_TEMPORARILY_REJECTED_MESSAGE =
  "Gmail temporarily declined to send this email, so it was not sent. Try again in a few minutes.";
// Gmail can decline a draft send transiently. drafts.send removes the draft
// when it sends the email, so a declined send, or a draft that still exists
// after a backend failure, was not sent and can be attempted again.
const GMAIL_TRANSIENT_SEND_RETRY_DELAYS_MS = [1000, 2000, 4000] as const;
const oauthScopesSchema = array(string());
const stringArraySchema = array(string());

interface GmailMessagePart {
  readonly partId: string;
  readonly mimeType: string;
  readonly filename: string;
  readonly headers: readonly {
    readonly name: string;
    readonly value: string;
  }[];
  readonly body: {
    readonly attachmentId?: string;
    readonly size: number;
    readonly data?: string;
  };
  readonly parts?: readonly GmailMessagePart[];
}

const gmailMessagePartSchema: ZodType<GmailMessagePart> = lazy(() => {
  return object({
    partId: string(),
    mimeType: string(),
    filename: string().default(""),
    headers: array(object({ name: string(), value: string() })).default([]),
    body: object({
      attachmentId: string().optional(),
      size: number().int().nonnegative().default(0),
      data: string().optional(),
    }),
    parts: array(gmailMessagePartSchema).optional(),
  });
});

const gmailHeaderPayloadSchema = object({
  headers: array(object({ name: string(), value: string() })),
}).transform(({ headers }): GmailMessagePart => {
  return { headers, partId: "", mimeType: "", filename: "", body: { size: 0 } };
});

const gmailDraftResourceSchema = object({
  id: string(),
  message: object({
    id: string(),
    threadId: string(),
    payload: gmailMessagePartSchema,
  }),
});

const gmailMessageResourceSchema = object({
  id: string(),
  threadId: string(),
  payload: gmailMessagePartSchema,
});

const gmailHeaderMessageSchema = gmailMessageResourceSchema.extend({
  payload: gmailHeaderPayloadSchema,
});
const gmailHeaderDraftSchema = gmailDraftResourceSchema.extend({
  message: gmailHeaderMessageSchema,
});

const gmailSentResourceSchema = object({
  id: string(),
  threadId: string(),
});

const gmailAttachmentResourceSchema = object({
  size: number().int().nonnegative(),
  data: string(),
});

interface MailConnection extends BuiltinConnectorCredentialConnection {
  readonly connectorSlug: MailConnectorSlug;
  readonly externalEmail: string;
  readonly externalUsername: string | null;
  readonly externalIssuer: string;
  readonly chatAllowed: boolean;
  readonly scopesReady: boolean;
}

// A legacy Gmail grant may still own a reviewed draft. Reconnecting the
// same account with the user client must not pass its new token to MCP.
function canUseGmailMcp(connection: MailConnection) {
  return (
    connection.connectorSlug === "google-gmail-mcp" ||
    (connection.connectorSlug === "gmail" &&
      isOriginalGoogleOAuthClient(connection.oauthClientId))
  );
}

interface MailDraftResult {
  readonly kind: "ok";
  readonly mailDraftId: string;
  readonly mailDraft: MailDraft;
}

interface MailDraftLinkResult {
  readonly kind: "ok";
  readonly mailDraftId: string;
}

export interface MailDraftAttachmentSuccess {
  readonly kind: "ok";
  readonly content: Uint8Array;
  readonly contentType: string;
  readonly filename: string;
}

interface MailDraftErrorResult {
  readonly kind: "not_found" | "conflict";
  readonly message: string;
}

export interface MailDraftRateLimitedResult {
  readonly kind: "rate_limited";
  readonly message: string;
  readonly retryAfterSeconds?: number;
}

export type MailDraftMutationResult = MailDraftResult | MailDraftErrorResult;

type MailDraftReadResult =
  | MailDraftMutationResult
  | MailDraftRateLimitedResult
  | { readonly kind: "gmail_read_timeout" };

interface MailDraftSendTemporarilyRejectedResult {
  readonly kind: "temporarily_rejected";
  readonly message: string;
}

type MailDraftSendResult =
  | MailDraftMutationResult
  | MailDraftRateLimitedResult
  | MailDraftSendTemporarilyRejectedResult
  | GmailDraftRejection;

function mailRateLimitedResult(
  provider: MailProvider,
  retryAfterSeconds?: number,
): MailDraftRateLimitedResult {
  return {
    kind: "rate_limited",
    message: `${MAIL_PROVIDER_CONFIG[provider].name} is temporarily rate-limiting email requests. Wait a moment and try again.`,
    ...(retryAfterSeconds !== undefined ? { retryAfterSeconds } : {}),
  };
}

function rateLimitFromError(
  error: unknown,
): { readonly retryAfterSeconds?: number } | null {
  if (error instanceof GmailRateLimitError) {
    return { retryAfterSeconds: error.retryAfterSeconds };
  }
  if (error instanceof OutlookRequestError && error.status === 429) {
    return { retryAfterSeconds: error.retryAfterSeconds };
  }
  return null;
}

export type MailDraftLinkMutationResult =
  | MailDraftLinkResult
  | MailDraftErrorResult
  | { readonly kind: "bad_request"; readonly message: string };

type MailDraftAttachmentResult =
  MailDraftAttachmentSuccess | MailDraftErrorResult;

function reconnectMailError(provider: MailProvider): MailAccessFailure {
  return {
    kind: "conflict",
    message: `Reconnect ${MAIL_PROVIDER_CONFIG[provider].name} before continuing`,
  };
}

// Keep the public status enum readable by installed clients. A pending
// Gmail move is a non-actionable draft until there is a confirmed receipt.
const storedStatus = mailDraftStatusSchema.or(literal(["trashing", "trashed"]));
function publicStatus(status: MailDraftRow["status"]): MailDraftStatus {
  return status === "trashing"
    ? "draft"
    : status === "trashed"
      ? "deleted"
      : status;
}

interface MailDraftRow {
  readonly provider: MailProvider;
  readonly boundConnectorSlug: typeof mailDrafts.$inferSelect.boundConnectorSlug;
  readonly webLink: string | null;
  readonly id: string;
  readonly chatThreadId: string;
  readonly connectorId: string | null;
  readonly draftId: string;
  readonly threadId: string;
  readonly messageId: string;
  readonly sentMessageId: string | null;
  readonly status: zInfer<typeof storedStatus>;
  readonly senderName: string | null;
  readonly senderAddress: string;
  readonly subject: string;
  readonly createdAt: Date;
  readonly updatedAt: Date;
  readonly sentAt: Date | null;
  readonly bounces: readonly MailBounce[] | null;
}

interface StoredMailDraftRow {
  readonly provider: MailProvider | null;
  readonly boundConnectorSlug: MailDraftRow["boundConnectorSlug"];
  readonly outlookMessageId: string | null;
  readonly outlookConversationId: string | null;
  readonly outlookWebLink: string | null;
  readonly id: string | null;
  readonly chatThreadId: string | null;
  readonly connectorId: string | null;
  readonly gmailDraftId: string | null;
  readonly gmailThreadId: string | null;
  readonly gmailMessageId: string | null;
  readonly sentGmailMessageId: string | null;
  readonly status: MailDraftRow["status"] | null;
  readonly senderName: string | null;
  readonly senderAddress: string | null;
  readonly subject: string | null;
  readonly createdAt: Date | null;
  readonly updatedAt: Date | null;
  readonly sentAt: Date | null;
  readonly bounces: readonly MailBounce[] | null;
}

interface MailAccessTokenSuccess {
  readonly kind: "ok";
  readonly accessToken: string;
}

interface MailAccessTokenFailure {
  readonly kind: "error";
  readonly needsReconnect: boolean;
  readonly message: string;
}

type MailAccessTokenResult = MailAccessTokenSuccess | MailAccessTokenFailure;

interface GmailSentValue {
  readonly messageId: string;
  readonly threadId: string;
  readonly details: MailDetails | null;
}

interface MailAccess {
  readonly kind: "ok";
  readonly accessToken: string;
  readonly connection: MailConnection;
  readonly legacyGmailReadConnectionId?: string;
}

interface MailAccessFailure {
  readonly gmailReadUnavailable?: true;
  readonly kind: "conflict";
  readonly message: string;
  readonly reconnectConnectionId?: string;
}

function linkResult(mailDraftId: string): MailDraftLinkResult {
  return {
    kind: "ok",
    mailDraftId,
  };
}

function okResult(mailDraftId: string, mailDraft: MailDraft): MailDraftResult {
  return {
    ...linkResult(mailDraftId),
    mailDraft,
  };
}

const loadMailCatalog$ = command(
  async (
    { set },
    provider: MailProvider,
  ): Promise<ConnectorRuntimeSelection> => {
    const db = set(writeDb$);
    const plan = connectorRuntimeSlugSelectionReadPlan({
      connectorSlugs: MAIL_PROVIDER_CONFIG[provider].connectorSlugs,
    });
    return connectorRuntimeSlugSelectionFromRows(
      plan.selection,
      await db
        .select(plan.columns)
        .from(connectorCatalog)
        .leftJoin(connectorCatalogEntries, plan.join)
        .where(currentCatalogSchema),
    );
  },
);

type LinkMetadata = Omit<MailDraftValue, "details"> & {
  readonly details: Pick<MailDetails, "from" | "fromName" | "subject">;
};

async function mailGetProviderDraft(
  args: {
    readonly provider: MailProvider;
    readonly useGmailMcp: boolean;
    readonly draftId: string;
    readonly access: MailAccess;
    readonly fallbackSender: {
      readonly address: string;
      readonly name: string | null;
    };
  },
  signal: AbortSignal,
): Promise<LinkMetadata | OutlookMailValue | MailAccessFailure | null> {
  if (args.useGmailMcp) {
    const draft = await readGmailLinkMetadata(
      { draftId: args.draftId, accessToken: args.access.accessToken },
      signal,
    );
    if ("kind" in draft) {
      return draft;
    }
    const sender = parseFromHeader(draft.sender, args.fallbackSender);
    return {
      draftId: draft.id,
      messageId: draft.messageId,
      threadId: draft.threadId,
      details: {
        from: sender.address,
        ...(sender.name ? { fromName: sender.name } : {}),
        subject: draft.subject,
      },
    };
  }
  return args.provider === "outlook"
    ? await outlookGetMessage(
        {
          accessToken: args.access.accessToken,
          messageId: args.draftId,
          fallbackSender: args.fallbackSender,
        },
        signal,
      )
    : await gmailGetDraft({ ...args, gmailDraftId: args.draftId }, signal);
}

const loadMailConnections$ = command(
  async (
    { set },
    args: {
      readonly connectorSlug: MailConnectorSlug;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly orgId: string;
      readonly userId: string;
      readonly sourceId?: string;
      readonly googleIdentity?: {
        readonly subject: string;
        readonly issuer: string;
      };
    },
  ): Promise<readonly MailConnection[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        connectorId: connectors.id,
        connectorSlug: connectors.connectorSlug,
        authMethod: connectors.authMethod,
        externalEmail: connectors.externalEmail,
        externalUsername: connectors.externalUsername,
        externalId: connectors.externalId,
        externalIssuer: connectors.externalIssuer,
        chatAllowed: memberConnectorAccountAllowedSql(),
        needsReconnect: connectors.needsReconnect,
        oauthClientId: connectors.oauthClientId,
        oauthGrantedScopes: connectors.oauthGrantedScopes,
        stateRevision: sql`${connectors.updatedAt}::text`.mapWith(
          pgTextDecoder,
        ),
        storageVersion: connectors.storageVersion,
        tokenExpiresAt: connectors.tokenExpiresAt,
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.connectorSlug, args.connectorSlug),
          args.googleIdentity
            ? and(
                eq(connectors.externalId, args.googleIdentity.subject),
                eq(connectors.externalIssuer, args.googleIdentity.issuer),
              )
            : args.sourceId
              ? eq(connectors.id, args.sourceId)
              : eq(connectors.isDefault, true),
        ),
      );

    return rows.flatMap((row): MailConnection[] => {
      if (row.connectorSlug !== args.connectorSlug || !row.externalEmail) {
        return [];
      }
      const accessResult = resolveBuiltinConnectorCredentialAccess({
        snapshot: args.snapshot,
        stored: {
          authMethodId: row.authMethod,
          connectorId: row.connectorId,
          connectorSlug: row.connectorSlug,
          orgId: args.orgId,
          storageVersion: row.storageVersion,
          userId: args.userId,
        },
      });
      if (accessResult.kind !== "ok") {
        return [];
      }
      const { access } = accessResult;
      const runtimeMethod = access.runtimeMethod;
      const persistedOauthScopes = row.oauthGrantedScopes;
      const oauthScopes = persistedOauthScopes
        ? oauthScopesSchema.parse(JSON.parse(persistedOauthScopes))
        : null;
      return [
        {
          access,
          connectorId: row.connectorId,
          connectorSlug: row.connectorSlug,
          runtimeMethod,
          externalEmail: row.externalEmail,
          externalUsername: row.externalUsername,
          externalId: row.externalId,
          externalIssuer: row.externalIssuer,
          chatAllowed: row.chatAllowed,
          needsReconnect: row.needsReconnect,
          oauthClientId: row.oauthClientId,
          oauthScopes,
          stateRevision: row.stateRevision,
          storageVersion: access.storageVersion,
          scopesReady:
            oauthScopes === null ||
            (row.connectorSlug === "outlook-mail"
              ? outlookHasRequiredMailScopes(oauthScopes)
              : connectorAuthMethodHasRequiredScopes(
                  runtimeMethod.method,
                  oauthScopes,
                )),
          tokenExpiresAt: row.tokenExpiresAt,
        },
      ];
    });
  },
);

function ownedMailThreadWhere(
  db: Db,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly threadId: string;
    readonly runId?: string;
  },
) {
  return and(
    eq(chatThreads.id, args.threadId),
    eq(chatThreads.userId, args.userId),
    eq(chatThreads.orgId, args.orgId),
    args.runId === undefined
      ? undefined
      : exists(
          db
            .select({ id: activeAgentRuns.runId })
            .from(activeAgentRuns)
            .where(
              and(
                eq(activeAgentRuns.runId, args.runId),
                eq(activeAgentRuns.chatThreadId, chatThreads.id),
                eq(activeAgentRuns.orgId, args.orgId),
                eq(activeAgentRuns.userId, args.userId),
              ),
            ),
        ),
  );
}

/** Read with `chatThreads` joined, so ownership is checked in the same query. */
function storedMailDraftColumns(
  chatThreadIdColumn:
    typeof chatThreads.id | typeof mailDrafts.chatThreadId = chatThreads.id,
) {
  return {
    id: mailDrafts.id,
    chatThreadId: chatThreadIdColumn,
    connectorId: mailDrafts.connectorId,
    boundConnectorSlug: mailDrafts.boundConnectorSlug,
    provider: mailDrafts.provider,
    outlookMessageId: mailDrafts.outlookMessageId,
    outlookConversationId: mailDrafts.outlookConversationId,
    outlookWebLink: mailDrafts.outlookWebLink,
    gmailDraftId: mailDrafts.gmailDraftId,
    gmailThreadId: mailDrafts.gmailThreadId,
    gmailMessageId: mailDrafts.gmailMessageId,
    sentGmailMessageId: mailDrafts.sentGmailMessageId,
    status: mailDrafts.status,
    senderName: mailDrafts.senderName,
    senderAddress: mailDrafts.senderAddress,
    subject: mailDrafts.subject,
    createdAt: mailDrafts.createdAt,
    updatedAt: mailDrafts.updatedAt,
    sentAt: mailDrafts.sentAt,
    bounces: mailDrafts.bounces,
  };
}

const loadOwnedMailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly pendingBounceMessageId?: string;
    },
  ): Promise<MailDraftRow | null> => {
    const db = set(writeDb$);
    const [row]: readonly StoredMailDraftRow[] = await db
      .select(storedMailDraftColumns())
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(chatThreads.id, mailDrafts.chatThreadId))
      .where(
        and(
          args.pendingBounceMessageId === undefined
            ? undefined
            : and(
                eq(mailDrafts.provider, "gmail"),
                eq(mailDrafts.status, "sent"),
                eq(mailDrafts.sentGmailMessageId, args.pendingBounceMessageId),
                isNotNull(mailDrafts.bounceCheckAt),
              ),
          eq(mailDrafts.id, args.mailDraftId),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      )
      .limit(1);
    return mailDraftRow(row);
  },
);

export const listThreadMail$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
    },
    signal: AbortSignal,
  ): Promise<ThreadMailSummary[] | null> => {
    const rows = await set(writeDb$)
      .select({
        mailDraftId: mailDrafts.id,
        provider: mailDrafts.provider,
        gmailMessageId: mailDrafts.gmailMessageId,
        boundConnectorSlug: mailDrafts.boundConnectorSlug,
        status: mailDrafts.status,
        subject: mailDrafts.subject,
        from: mailDrafts.senderAddress,
        createdAt: mailDrafts.createdAt,
        bounces: mailDrafts.bounces,
      })
      .from(chatThreads)
      .leftJoin(
        mailDrafts,
        and(
          eq(mailDrafts.chatThreadId, chatThreads.id),
          inArray(mailDrafts.status, [
            "draft",
            "queued",
            "sending",
            "sent",
            "trashing",
          ]),
        ),
      )
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      )
      .orderBy(desc(mailDrafts.createdAt), desc(mailDrafts.id));
    signal.throwIfAborted();
    if (rows.length === 0) {
      return null;
    }
    const reviewed =
      rows.some((row) => {
        return !!row.gmailMessageId;
      }) && (await set(gmailReviewPolicy$, args, signal)).reviewed;
    return rows.flatMap(
      ({
        mailDraftId,
        bounces,
        gmailMessageId,
        boundConnectorSlug,
        ...row
      }) => {
        if (!mailDraftId || !row.createdAt) {
          return [];
        }
        return [
          threadMailSummarySchema.parse({
            ...row,
            mailDraftId,
            ...(row.status === "trashing"
              ? { status: "draft", gmailReview: "trashing" }
              : {}),
            ...(gmailMessageId &&
            (reviewed || boundConnectorSlug === "google-gmail-mcp")
              ? { gmailMessageId }
              : {}),
            createdAt: row.createdAt.toISOString(),
            ...(bounces?.length ? { bounced: true } : {}),
          }),
        ];
      },
    );
  },
);

export type MailDraftBatchCreateResult =
  | { readonly kind: "ok"; readonly batchId: string }
  | { readonly kind: "not_found"; readonly message: string };

/**
 * Stores a review batch so its link carries one ID instead of every member.
 * Unknown members are rejected here, where the caller can still correct them;
 * the review re-authorizes each member when it is read.
 */
export const createMailDraftBatch$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
      readonly threadId: string;
      readonly mailDraftIds: readonly string[];
      readonly title: string;
    },
    signal: AbortSignal,
  ): Promise<MailDraftBatchCreateResult> => {
    const db = set(writeDb$);
    const [checked] = await db
      .select({
        id: chatThreads.id,
        ownedDraftIds: sql`COALESCE((
          SELECT json_agg("mail_drafts"."id")
          FROM ${mailDrafts}
          INNER JOIN ${chatThreads} AS owned_threads ON owned_threads.id = "mail_drafts"."chat_thread_id"
          WHERE ${inArray(mailDrafts.id, [...args.mailDraftIds])}
            AND owned_threads.user_id = ${args.userId}
            AND owned_threads.org_id = ${args.orgId}
        ), '[]'::json)`.mapWith(zodDriverValueDecoder(stringArraySchema)),
      })
      .from(chatThreads)
      .where(ownedMailThreadWhere(db, args))
      .limit(1);
    signal.throwIfAborted();
    if (!checked) {
      return { kind: "not_found", message: "Chat thread not found" };
    }
    const found = new Set(checked.ownedDraftIds);
    const missing = args.mailDraftIds.filter((id) => {
      return !found.has(id);
    });
    if (missing.length > 0) {
      return {
        kind: "not_found",
        message: `Mail drafts not found: ${missing.join(", ")}`,
      };
    }
    const batchId = randomUUID();
    await db.insert(mailDraftBatches).values({
      id: batchId,
      chatThreadId: checked.id,
      title: args.title,
      mailDraftIds: [...args.mailDraftIds],
      createdAt: nowDate(),
    });
    signal.throwIfAborted();
    return { kind: "ok", batchId };
  },
);

interface OwnedMailDraftBatch {
  readonly title: string;
  readonly mailDraftIds: readonly string[];
  readonly members: ReadonlyMap<string, MailDraftRow>;
}

/** Authorize the batch and each member together. A missing or inaccessible
 * draft keeps its place in the stored order without exposing its contents. */
export const loadOwnedMailDraftBatch$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly batchId: string;
    },
  ): Promise<OwnedMailDraftBatch | null> => {
    const db = set(writeDb$);
    const memberThreads = alias(chatThreads, "member_threads");
    const rows = await db
      .select({
        batchTitle: mailDraftBatches.title,
        batchMailDraftIds: mailDraftBatches.mailDraftIds,
        ...storedMailDraftColumns(mailDrafts.chatThreadId),
      })
      .from(mailDraftBatches)
      .innerJoin(chatThreads, eq(chatThreads.id, mailDraftBatches.chatThreadId))
      .leftJoin(
        mailDrafts,
        and(
          sql`${mailDrafts.id} = ANY(${mailDraftBatches.mailDraftIds})`,
          exists(
            db
              .select({ id: memberThreads.id })
              .from(memberThreads)
              .where(
                and(
                  eq(memberThreads.id, mailDrafts.chatThreadId),
                  eq(memberThreads.userId, args.userId),
                  eq(memberThreads.orgId, args.orgId),
                ),
              ),
          ),
        ),
      )
      .where(
        and(
          eq(mailDraftBatches.id, args.batchId),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      );
    const first = rows[0];
    if (!first) {
      return null;
    }
    // The same rows a single draft read would treat as missing stay unknown.
    const members = new Map(
      rows.flatMap((stored) => {
        const row = mailDraftRow(stored);
        return row ? [[row.id, row] as const] : [];
      }),
    );
    return {
      title: first.batchTitle,
      mailDraftIds: first.batchMailDraftIds,
      members,
    };
  },
);

export function mailDraftBatchSummary(
  batch: OwnedMailDraftBatch,
): StoredMailDraftBatch {
  return {
    title: batch.title,
    drafts: batch.mailDraftIds.map((mailDraftId) => {
      const member = batch.members.get(mailDraftId);
      return {
        mailDraftId,
        provider: member?.provider ?? null,
        status: member ? publicStatus(member.status) : null,
        ...(member?.bounces?.length ? { bounced: true } : {}),
      };
    }),
  };
}

function hasValidMailBinding(row: StoredMailDraftRow) {
  return (
    row.boundConnectorSlug === null ||
    (row.provider === "gmail" &&
      MAIL_PROVIDER_CONFIG.gmail.connectorSlugs.includes(
        row.boundConnectorSlug,
      ))
  );
}

function mailDraftRow(
  row: StoredMailDraftRow | undefined,
): MailDraftRow | null {
  if (
    !row?.id ||
    !row.chatThreadId ||
    !row.provider ||
    !row.createdAt ||
    !row.updatedAt ||
    !row.senderAddress ||
    row.subject === null
  ) {
    return null;
  }
  const status = storedStatus.safeParse(row.status);
  if (!status.success || !hasValidMailBinding(row)) {
    return null;
  }
  const provider = mailProviderSchema.parse(row.provider);
  const draftId =
    provider === "gmail" ? row.gmailDraftId : row.outlookMessageId;
  const threadId =
    provider === "gmail" ? row.gmailThreadId : row.outlookConversationId;
  const messageId =
    provider === "gmail" ? row.gmailMessageId : row.outlookMessageId;
  if (!draftId || !threadId || !messageId) {
    return null;
  }
  return {
    ...row,
    id: row.id,
    chatThreadId: row.chatThreadId,
    createdAt: row.createdAt,
    updatedAt: row.updatedAt,
    provider,
    draftId,
    threadId,
    messageId,
    sentMessageId:
      provider === "gmail"
        ? row.sentGmailMessageId
        : status.data === "sent"
          ? messageId
          : null,
    webLink: row.outlookWebLink,
    status: status.data,
    senderAddress: row.senderAddress,
    subject: row.subject,
  };
}

function mailIdentityValues(provider: MailProvider, mail: LinkMetadata) {
  return provider === "gmail"
    ? {
        gmailDraftId: mail.draftId,
        gmailThreadId: mail.threadId,
        gmailMessageId: mail.messageId,
      }
    : {
        outlookMessageId: mail.messageId,
        outlookConversationId: mail.threadId,
        outlookWebLink: mail.webLink ?? null,
      };
}

const resolveMailAccessToken$ = command(
  async (
    { set },
    args: {
      readonly connection: MailConnection;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<MailAccessTokenResult> => {
    const config =
      MAIL_PROVIDER_CONFIG[
        args.connection.connectorSlug === "outlook-mail" ? "outlook" : "gmail"
      ];
    const tokenEnv = MAIL_TOKEN_ENV[args.connection.connectorSlug];
    const reconnectMessage = `Reconnect ${config.name} before continuing`;
    if (args.connection.needsReconnect || !args.connection.scopesReady) {
      return { kind: "error", message: reconnectMessage, needsReconnect: true };
    }
    const accessTokenValueRef = builtinConnectorCredentialRuntimeValueRef(
      args.connection,
      tokenEnv,
    );
    if (accessTokenValueRef === null) {
      return {
        kind: "error",
        message: reconnectMessage,
        needsReconnect: false,
      };
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection: args.connection,
        valueRefs: [accessTokenValueRef],
      },
      signal,
    );
    const expiresAt = args.connection.tokenExpiresAt?.getTime() ?? 0;
    const accessToken = values.get(accessTokenValueRef);
    if (
      accessToken &&
      (expiresAt === 0 ||
        expiresAt > nowDate().getTime() + TOKEN_REFRESH_SKEW_MS)
    ) {
      return { kind: "ok", accessToken };
    }
    const refreshed = await set(
      refreshBuiltinConnectorCredentialAccess$,
      {
        connection: args.connection,
        orgId: args.orgId,
        userId: args.userId,
        runtimeEnvironmentName: tokenEnv,
        persist: {
          defaultExpiresInMs: DEFAULT_ACCESS_TOKEN_EXPIRES_IN_MS,
        },
      },
      signal,
    );
    if (refreshed.kind === "configuration-unavailable") {
      return {
        kind: "error",
        needsReconnect: false,
        message: `${config.name} OAuth is not configured`,
      };
    }
    return refreshed.kind === "ok"
      ? { kind: "ok", accessToken: refreshed.accessToken }
      : {
          kind: "error",
          message: reconnectMessage,
          needsReconnect:
            refreshed.kind === "reconnect-required" ||
            refreshed.kind === "missing-input",
        };
  },
);

// The caller has already checked the Run, Chat selection and tool policy.
// Resolve only that exact connection, including a refresh when necessary.
export const gmailForwardAccess$ = command(
  async (
    { set },
    owner: {
      orgId: string;
      userId: string;
      slug: "gmail" | "google-gmail-mcp";
      connectionId: string;
    },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug, connectionId } = owner;
    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();
    const [connection] = await set(loadMailConnections$, {
      orgId,
      userId,
      connectorSlug: slug,
      sourceId: connectionId,
      snapshot,
    });
    signal.throwIfAborted();
    if (!connection || !canUseGmailMcp(connection)) {
      return null;
    }
    const access = await set(
      resolveMailAccessToken$,
      { connection, orgId, userId },
      signal,
    );
    return access.kind === "ok" ? access.accessToken : null;
  },
);

function decodeHeader(value: string): string {
  return value.replace(
    /=\?UTF-8\?([BQ])\?([^?]+)\?=/giu,
    (_match, encoding: string, encoded: string) => {
      if (encoding.toLowerCase() === "b") {
        return Buffer.from(encoded, "base64").toString("utf8");
      }
      const binary = encoded
        .replaceAll("_", " ")
        .replace(/=([0-9A-F]{2})/giu, (_escape, hex: string) => {
          return String.fromCharCode(Number.parseInt(hex, 16));
        });
      return Buffer.from(binary, "binary").toString("utf8");
    },
  );
}

function parseAddressList(value: string | undefined): string[] {
  if (!value) {
    return [];
  }
  return value.split(",").flatMap((part): string[] => {
    const candidate = part.trim();
    const angle = candidate.match(/<([^>]+)>/u)?.[1];
    const address = (angle ?? candidate).trim();
    return email().safeParse(address).success ? [address] : [];
  });
}

function parseFromHeader(
  value: string | undefined,
  fallback: { readonly address: string; readonly name: string | null },
): { readonly address: string; readonly name?: string } {
  if (!value) {
    return fallback.name
      ? { address: fallback.address, name: fallback.name }
      : { address: fallback.address };
  }
  const decoded = decodeHeader(value).trim();
  const match = decoded.match(/^(.*?)\s*<([^>]+)>$/u);
  if (match?.[2] && email().safeParse(match[2]).success) {
    const name = match[1]?.trim().replace(/^"|"$/gu, "");
    return name ? { address: match[2], name } : { address: match[2] };
  }
  if (!email().safeParse(decoded).success) {
    throw new Error("Gmail draft has an invalid From header");
  }
  return { address: decoded };
}

function headerValue(
  part: Pick<GmailMessagePart, "headers">,
  name: string,
): string | undefined {
  return part.headers.find((header) => {
    return header.name.toLowerCase() === name.toLowerCase();
  })?.value;
}

function decodedPartBody(part: GmailMessagePart): string | null {
  return part.body.data
    ? Buffer.from(part.body.data, "base64url").toString("utf8")
    : null;
}

function findGmailPart(
  part: GmailMessagePart,
  predicate: (candidate: GmailMessagePart) => boolean,
): GmailMessagePart | null {
  if (predicate(part)) {
    return part;
  }
  for (const child of part.parts ?? []) {
    const found = findGmailPart(child, predicate);
    if (found) {
      return found;
    }
  }
  return null;
}

function findBodyPart(
  part: GmailMessagePart,
  mimeType: "text/plain" | "text/html",
): string | null {
  const matched = findGmailPart(part, (candidate) => {
    return !candidate.filename && candidate.mimeType.toLowerCase() === mimeType;
  });
  return matched ? decodedPartBody(matched) : null;
}

const htmlAttributesSchema = record(string(), string());

function normalizedContentId(value: string): string {
  return value
    .trim()
    .replace(/^cid:/iu, "")
    .replace(/^<|>$/gu, "")
    .toLowerCase();
}

function inlineImagePartsByContentId(
  part: GmailMessagePart,
): ReadonlyMap<string, GmailMessagePart> {
  const parts = new Map<string, GmailMessagePart>();
  const contentId = headerValue(part, "content-id");
  if (
    contentId &&
    part.partId &&
    part.mimeType.toLowerCase().startsWith("image/")
  ) {
    parts.set(normalizedContentId(contentId), part);
  }
  for (const child of part.parts ?? []) {
    for (const [childContentId, childPart] of inlineImagePartsByContentId(
      child,
    )) {
      parts.set(childContentId, childPart);
    }
  }
  return parts;
}

interface RichMailBody {
  readonly html: string;
  readonly inlineImages: readonly MailInlineImage[];
  readonly inlinePartIds: ReadonlySet<string>;
}

function richMailBody(
  payload: GmailMessagePart,
  htmlBody: string | null,
): RichMailBody | null {
  if (!htmlBody) {
    return null;
  }
  const mimeParts = inlineImagePartsByContentId(payload);
  const inlineImages: MailInlineImage[] = [];
  convert(htmlBody, {
    wordwrap: false,
    formatters: {
      inlineImage(element) {
        const attributes = htmlAttributesSchema.safeParse(element.attribs);
        if (!attributes.success) {
          return;
        }
        const source = attributes.data.src;
        if (!source?.toLowerCase().startsWith("cid:")) {
          return;
        }
        const mimePart = mimeParts.get(normalizedContentId(source));
        if (!mimePart) {
          return;
        }
        inlineImages.push({
          contentId: normalizedContentId(source),
          partId: mimePart.partId,
          alt:
            attributes.data.alt?.trim() ||
            decodeHeader(mimePart.filename) ||
            "Inline email image",
        });
      },
    },
    selectors: [{ selector: "img", format: "inlineImage" }],
  });
  return {
    html: htmlBody,
    inlineImages,
    inlinePartIds: new Set(
      inlineImages.map((image) => {
        return image.partId;
      }),
    ),
  };
}

function attachmentMetadata(
  part: GmailMessagePart,
  inlinePartIds: ReadonlySet<string>,
): readonly MailAttachment[] {
  if (inlinePartIds.has(part.partId)) {
    return [];
  }
  if (part.filename || part.body.attachmentId) {
    return [
      {
        filename: decodeHeader(part.filename || "attachment"),
        contentType: part.mimeType,
        size: part.body.size,
        ...(part.body.data !== undefined || part.body.attachmentId
          ? { partId: part.partId }
          : {}),
      },
    ];
  }
  return (part.parts ?? []).flatMap((child) => {
    return attachmentMetadata(child, inlinePartIds);
  });
}

function mailDetailsFromPayload(
  payload: GmailMessagePart,
  fallbackSender: { readonly address: string; readonly name: string | null },
): MailDetails {
  const from = parseFromHeader(headerValue(payload, "from"), fallbackSender);
  const plainBody = findBodyPart(payload, "text/plain");
  const htmlBody = findBodyPart(payload, "text/html");
  const richBody = richMailBody(payload, htmlBody);
  return {
    from: from.address,
    ...(from.name ? { fromName: from.name } : {}),
    to: parseAddressList(headerValue(payload, "to")),
    cc: parseAddressList(headerValue(payload, "cc")),
    bcc: parseAddressList(headerValue(payload, "bcc")),
    subject: decodeHeader(headerValue(payload, "subject") ?? ""),
    body:
      plainBody ??
      (htmlBody ? convert(htmlBody, { wordwrap: false }).trim() : ""),
    ...(richBody
      ? {
          bodyHtml: richBody.html,
          inlineImages: richBody.inlineImages,
        }
      : {}),
    ...(headerValue(payload, "reply-to")
      ? { replyTo: decodeHeader(headerValue(payload, "reply-to")!) }
      : {}),
    ...(headerValue(payload, "in-reply-to")
      ? { inReplyTo: headerValue(payload, "in-reply-to")! }
      : {}),
    references: (headerValue(payload, "references") ?? "")
      .split(/\s+/u)
      .filter(Boolean),
    attachments: attachmentMetadata(
      payload,
      richBody?.inlinePartIds ?? new Set(),
    ),
  };
}

function findAttachmentPart(
  part: GmailMessagePart,
  partId: string,
): GmailMessagePart | null {
  return findGmailPart(part, (candidate) => {
    return (
      candidate.partId === partId &&
      (candidate.body.data !== undefined ||
        Boolean(candidate.body.attachmentId))
    );
  });
}

async function gmailFetchResponse(
  args: {
    readonly access: MailAccess;
    readonly url: string | URL;
    readonly method?: "GET" | "POST" | "DELETE";
    readonly body?: string;
    readonly statuses: readonly [number, ...number[]];
  },
  signal?: AbortSignal,
): Promise<Response> {
  // Only pre-existing attachment and bounce reads can keep the pinned
  // credential when remediation is off. Writes always require Gmail OAuth.
  const { connection, legacyGmailReadConnectionId } = args.access;
  const boundRead =
    (args.method ?? "GET") === "GET" &&
    connection.connectorSlug === "google-gmail-mcp" &&
    connection.connectorId === legacyGmailReadConnectionId;
  if (
    (connection.connectorSlug !== "gmail" && !boundRead) ||
    connection.runtimeMethod.authMethodId !== "oauth"
  ) {
    throw new Error("Gmail REST requires a Gmail OAuth connection");
  }
  const accepted = await settle(
    accept(
      fetch(args.url, {
        ...(args.method ? { method: args.method } : {}),
        headers: {
          Authorization: `Bearer ${args.access.accessToken}`,
          ...(args.body !== undefined
            ? { "Content-Type": "application/json" }
            : {}),
        },
        ...(args.body !== undefined ? { body: args.body } : {}),
        ...(signal ? { signal } : {}),
      }),
      args.statuses,
    ),
  );
  if (accepted.ok) {
    return accepted.value;
  }
  if (
    accepted.error instanceof HttpStatusError &&
    accepted.error.status >= 300
  ) {
    return accepted.error.response;
  }
  throw accepted.error;
}

async function gmailGetResource<T>(
  args: {
    readonly access: MailAccess;
    readonly url: string | URL;
    readonly schema: ZodType<T>;
    readonly errorSummary: string;
  },
  signal?: AbortSignal,
): Promise<T | null> {
  const response = await gmailFetchResponse(
    {
      access: args.access,
      url: args.url,
      statuses: [200, 404],
    },
    signal,
  );
  if (await gmailResponseRequiresReconnect(response)) {
    throw new GmailAuthorizationError();
  }
  if (response.status === 404) {
    return null;
  }
  if (!response.ok) {
    throw new Error(`${args.errorSummary} (HTTP ${response.status})`);
  }
  return args.schema.parse(await response.json());
}

async function gmailGetDraftResource(
  args: {
    readonly headersOnly?: boolean;
    readonly access: MailAccess;
    readonly gmailDraftId: string;
  },
  signal: AbortSignal,
): Promise<zInfer<typeof gmailDraftResourceSchema> | null> {
  const response = await gmailFetchResponse(
    {
      access: args.access,
      url: `${GMAIL_API_BASE}/drafts/${encodeURIComponent(args.gmailDraftId)}?format=${args.headersOnly ? "metadata" : "full"}`,
      statuses: [200, 404],
    },
    signal,
  );
  if (response.status === 404) {
    return null;
  }
  if (!response.ok) {
    await handleGmailDraftReadFailure(response, signal);
  }
  return (
    args.headersOnly ? gmailHeaderDraftSchema : gmailDraftResourceSchema
  ).parse(await response.json());
}

async function gmailGetDraft(
  args: {
    readonly headersOnly?: boolean;
    readonly access: MailAccess;
    readonly gmailDraftId: string;
    readonly fallbackSender: {
      readonly address: string;
      readonly name: string | null;
    };
  },
  signal: AbortSignal,
): Promise<MailDraftValue | null> {
  const draft = await gmailGetDraftResource(args, signal);
  if (!draft) {
    return null;
  }
  return {
    draftId: draft.id,
    messageId: draft.message.id,
    threadId: draft.message.threadId,
    details: mailDetailsFromPayload(draft.message.payload, args.fallbackSender),
  };
}

async function gmailSendLinkedDraft(
  args: {
    readonly access: MailAccess;
    readonly gmailDraftId: string;
  },
  _signal: AbortSignal,
): Promise<
  | {
      readonly kind: "sent";
      readonly messageId: string;
      readonly threadId: string;
    }
  | GmailDraftRejection
  | GmailTransientSendFailure
  | null
> {
  const response = await gmailFetchResponse({
    access: args.access,
    url: `${GMAIL_API_BASE}/drafts/send`,
    method: "POST",
    body: JSON.stringify({ id: args.gmailDraftId }),
    statuses: [200, 404],
  });
  if (response.status === 404) {
    return null;
  }
  if (!response.ok) {
    return await handleGmailSendError(response);
  }
  const message = gmailSentResourceSchema.parse(await response.json());
  return { kind: "sent", messageId: message.id, threadId: message.threadId };
}

async function gmailGetMessageResource(
  args: {
    readonly headersOnly?: boolean;
    readonly access: MailAccess;
    readonly gmailMessageId: string;
  },
  signal: AbortSignal,
): Promise<zInfer<typeof gmailMessageResourceSchema> | null> {
  return await gmailGetResource(
    {
      access: args.access,
      url: `${GMAIL_API_BASE}/messages/${encodeURIComponent(args.gmailMessageId)}?format=${args.headersOnly ? "metadata" : "full"}`,
      schema: args.headersOnly
        ? gmailHeaderMessageSchema
        : gmailMessageResourceSchema,
      errorSummary: "Failed to read sent Gmail message",
    },
    signal,
  );
}

async function gmailGetMessage(
  args: {
    readonly headersOnly?: boolean;
    readonly access: MailAccess;
    readonly gmailMessageId: string;
    readonly fallbackSender: {
      readonly address: string;
      readonly name: string | null;
    };
  },
  signal: AbortSignal,
): Promise<GmailSentValue | null> {
  const message = await gmailGetMessageResource(args, signal);
  if (!message) {
    return null;
  }
  return {
    messageId: message.id,
    threadId: message.threadId,
    details: mailDetailsFromPayload(message.payload, args.fallbackSender),
  };
}

async function gmailGetAttachment(
  args: {
    readonly access: MailAccess;
    readonly gmailMessageId: string;
    readonly attachmentId: string;
  },
  signal: AbortSignal,
): Promise<Uint8Array | null> {
  const attachment = await gmailGetResource(
    {
      access: args.access,
      url: `${GMAIL_API_BASE}/messages/${encodeURIComponent(args.gmailMessageId)}/attachments/${encodeURIComponent(args.attachmentId)}`,
      schema: gmailAttachmentResourceSchema,
      errorSummary: "Failed to read Gmail attachment",
    },
    signal,
  );
  return attachment
    ? new Uint8Array(Buffer.from(attachment.data, "base64url"))
    : null;
}

async function gmailDeleteDraft(
  args: {
    readonly access: MailAccess;
    readonly gmailDraftId: string;
  },
  _signal: AbortSignal,
): Promise<void> {
  const response = await gmailFetchResponse({
    access: args.access,
    url: `${GMAIL_API_BASE}/drafts/${encodeURIComponent(args.gmailDraftId)}`,
    method: "DELETE",
    statuses: [204, 404],
  });
  if (await gmailResponseRequiresReconnect(response)) {
    throw new GmailAuthorizationError();
  }
  if (response.status !== 204 && response.status !== 404) {
    throw new Error(`Gmail rejected draft deletion (HTTP ${response.status})`);
  }
}

function responseDetails(
  row: MailDraftRow,
  details: MailDetails | null,
): MailDetails {
  return (
    details ?? {
      from: row.senderAddress,
      ...(row.senderName ? { fromName: row.senderName } : {}),
      to: [],
      cc: [],
      bcc: [],
      subject: row.subject,
      body: "",
      references: [],
      attachments: [],
    }
  );
}

function responseDraft(args: {
  readonly row: MailDraftRow;
  readonly details: MailDetails | null;
  readonly detailAvailable: boolean;
  readonly gmailReview?: MailDraft["gmailReview"];
  readonly accessStatus?: "ready" | "reconnect";
  readonly reconnectConnectionId?: string;
}): MailDraft {
  const details = responseDetails(args.row, args.details);
  return mailDraftSchema.parse({
    version: 3,
    provider: args.row.provider,
    from: details.from,
    fromName: details.fromName,
    to: details.to,
    cc: details.cc,
    bcc: details.bcc,
    subject: details.subject,
    body: details.body,
    bodyHtml: details.bodyHtml,
    inlineImages: details.inlineImages,
    accessStatus: args.accessStatus ?? "ready",
    reconnectConnectionId: args.reconnectConnectionId,
    replyTo: details.replyTo,
    inReplyTo: details.inReplyTo,
    references: details.references,
    attachments: details.attachments,
    status: publicStatus(args.row.status),
    detailAvailable: args.detailAvailable,
    ...(args.row.provider === "gmail"
      ? {
          ...(args.row.boundConnectorSlug
            ? { connectorSlug: args.row.boundConnectorSlug }
            : {}),
          gmailReview:
            args.row.status === "trashing" || args.row.status === "trashed"
              ? args.row.status
              : (args.gmailReview ?? details.gmailReview),
          gmailAttachmentMetadata: details.gmailAttachmentMetadata,
          gmailDraftId: args.row.draftId,
          gmailThreadId: args.row.threadId,
          gmailMessageId: args.row.messageId,
          sentGmailMessageId: args.row.sentMessageId ?? undefined,
        }
      : {
          outlookMessageId: args.row.messageId,
          outlookConversationId: args.row.threadId,
          outlookWebLink: args.row.webLink ?? undefined,
        }),
    createdAt: args.row.createdAt.toISOString(),
    updatedAt: args.row.updatedAt.toISOString(),
    sentAt: args.row.sentAt?.toISOString(),
    bounces: args.row.bounces?.length ? args.row.bounces : undefined,
  });
}

// The request store owns a single database sequence. Only the mailbox HTTP
// calls run in parallel. The caller still receives its own statement's error.
const mailReadQueue$ = computed(() => {
  return { pending: Promise.resolve<unknown>(undefined) };
});

const runMailQuery$ = computed((get) => {
  const queue = get(mailReadQueue$);
  return <T>(query: QueryPromise<T>, signal: AbortSignal) => {
    const result = (async () => {
      await queue.pending;
      signal.throwIfAborted();
      return await query.execute();
    })();
    queue.pending = settleIncludingAbort(result);
    return result;
  };
});

const markMailNeedsReconnect$ = command(
  async (
    { get, set },
    args: {
      readonly connection: MailConnection;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    await get(runMailQuery$)(
      db
        .update(connectors)
        .set({
          needsReconnect: true,
          updatedAt: sql`clock_timestamp()`,
        })
        .where(eq(connectors.id, args.connection.connectorId))
        .returning({
          streamSeq: connectorMutation().as("stream_seq"),
          auditEventId: connectorAccountAuditSql(
            "account.reconnect_required",
          ).as("audit_event_id"),
        }),
      signal,
    );
  },
);

function mailOperationResult<T>(
  result:
    | { readonly ok: true; readonly value: T }
    | { readonly ok: false; readonly error: unknown },
):
  | { readonly kind: "ok"; readonly value: T }
  | { readonly kind: "reconnect" }
  | { readonly kind: "error"; readonly error: unknown } {
  if (result.ok) {
    return { kind: "ok", value: result.value };
  }
  return result.error instanceof GmailAuthorizationError ||
    result.error instanceof OutlookAuthorizationError
    ? { kind: "reconnect" }
    : { kind: "error", error: result.error };
}

function reconnectDraftResult(
  row: MailDraftRow,
  reconnectConnectionId?: string,
): MailDraftResult {
  return okResult(
    row.id,
    responseDraft({
      row,
      details: null,
      detailAvailable: false,
      accessStatus: "reconnect",
      reconnectConnectionId,
    }),
  );
}

function accessReconnectDraftResult(
  row: MailDraftRow,
  access: MailAccessFailure,
): MailDraftResult {
  return reconnectDraftResult(
    row,
    access.reconnectConnectionId ?? row.connectorId ?? undefined,
  );
}

function fallbackSenderFor(connection: MailConnection) {
  return {
    address: connection.externalEmail,
    name: connection.externalUsername,
  };
}

type MailProviderFailure =
  | { readonly kind: "reconnect" }
  | { readonly kind: "rate_limited"; readonly retryAfterSeconds?: number };

const handleMailProviderFailure$ = command(
  async (
    { set },
    args: {
      readonly connection: MailConnection;
      readonly error: unknown;
      readonly catchRateLimit?: boolean;
    },
    signal: AbortSignal,
  ): Promise<MailProviderFailure> => {
    const result = mailOperationResult({ ok: false, error: args.error });
    if (result.kind === "reconnect") {
      await set(
        markMailNeedsReconnect$,
        { connection: args.connection },
        signal,
      );
      signal.throwIfAborted();
      return result;
    }
    if (args.catchRateLimit) {
      const rateLimit = rateLimitFromError(args.error);
      if (rateLimit) {
        return { kind: "rate_limited", ...rateLimit };
      }
    }
    throw args.error;
  },
);

const connectionForRow$ = command(
  async (
    { set },
    args: {
      readonly snapshot: ConnectorRuntimeSelection;
      readonly orgId: string;
      readonly userId: string;
      readonly row: MailDraftRow;
    },
  ): Promise<MailConnection | null> => {
    const { boundConnectorSlug, connectorId, provider } = args.row;
    // A From address can be an alias. It cannot replace a pinned grant.
    if (boundConnectorSlug && !connectorId) {
      return null;
    }
    const connections = await set(loadMailConnections$, {
      connectorSlug:
        boundConnectorSlug ?? (provider === "gmail" ? "gmail" : "outlook-mail"),
      snapshot: args.snapshot,
      orgId: args.orgId,
      userId: args.userId,
      sourceId: connectorId ?? undefined,
    });
    const linked = connections.find((connection) => {
      return connection.connectorId === connectorId;
    });
    if (linked || connectorId !== null) {
      return linked ?? null;
    }
    const senderAddress = args.row.senderAddress.toLowerCase();
    return (
      connections.find((connection) => {
        return connection.externalEmail.toLowerCase() === senderAddress;
      }) ?? null
    );
  },
);

function gmailReconnect(connection: MailConnection) {
  return {
    kind: "connect",
    email: connection.externalEmail,
    account: { intent: "reconnect", connectionId: connection.connectorId },
  } as const;
}

type GmailReadPurpose = "message" | "draft" | "bounce";

// Under remediation the MCP connection identifies the mailbox only.
// Match Google's OIDC subject within this membership, never the sender,
// a mutable email address, or a different default Gmail account.
const gmailRestAccount$ = command(
  async (
    { set },
    args: {
      readonly snapshot: ConnectorRuntimeSelection;
      readonly orgId: string;
      readonly userId: string;
      readonly source: MailConnection;
      readonly purpose: GmailReadPurpose;
    },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, source, snapshot, purpose } = args;
    const unavailable = { kind: "unavailable" } as const;
    if (!source.chatAllowed || source.connectorSlug === "outlook-mail") {
      return unavailable;
    }
    const permissions = [
      "get_message",
      "messages.get",
      "messages.attachments.get",
      "messages.read",
      ...(purpose === "draft" ? ["get_draft", "drafts.read"] : []),
      ...(purpose === "bounce" ? ["get_thread", "threads.read"] : []),
    ];
    const [denied] = await set(writeDb$)
      .select({ id: connectorPermissionGrants.id })
      .from(connectorPermissionGrants)
      .where(
        and(
          eq(connectorPermissionGrants.orgId, orgId),
          eq(connectorPermissionGrants.userId, userId),
          inArray(connectorPermissionGrants.connectorSlug, [
            "gmail",
            source.connectorSlug,
          ]),
          eq(connectorPermissionGrants.action, "deny"),
          inArray(connectorPermissionGrants.permission, permissions),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (denied) {
      return unavailable;
    }
    let connection = source;
    if (source.connectorSlug === "google-gmail-mcp") {
      if (!source.externalId) {
        return unavailable;
      }
      const [matched] = await set(loadMailConnections$, {
        connectorSlug: "gmail",
        snapshot,
        orgId,
        userId,
        googleIdentity: {
          subject: source.externalId,
          issuer: source.externalIssuer,
        },
      });
      signal.throwIfAborted();
      if (!matched) {
        return {
          kind: "connect",
          email: source.externalEmail,
          account: { intent: "add" },
        } as const;
      }
      connection = matched;
    }
    if (
      !connection.chatAllowed ||
      connection.connectorSlug !== "gmail" ||
      connection.runtimeMethod.authMethodId !== "oauth"
    ) {
      return unavailable;
    }
    if (connection.needsReconnect || !connection.scopesReady) {
      return gmailReconnect(connection);
    }
    return { kind: "ok", connection } as const;
  },
);

const accessForRow$ = command(
  async (
    { set },
    args: {
      readonly snapshot: ConnectorRuntimeSelection;
      readonly orgId: string;
      readonly userId: string;
      readonly row: MailDraftRow;
      readonly gmailRead?: GmailReadPurpose;
    },
    signal: AbortSignal,
  ): Promise<MailAccess | MailAccessFailure> => {
    let connection = await set(connectionForRow$, args);
    signal.throwIfAborted();
    if (!connection) {
      return reconnectMailError(args.row.provider);
    }
    const purpose = args.row.provider === "gmail" ? args.gmailRead : undefined;
    const policy = purpose
      ? await set(gmailReviewPolicy$, args, signal)
      : undefined;
    signal.throwIfAborted();
    if (purpose && policy?.reviewed) {
      const rest = await set(
        gmailRestAccount$,
        {
          ...args,
          source: connection,
          purpose,
        },
        signal,
      );
      if (rest.kind !== "ok") {
        return {
          kind: "conflict",
          message:
            rest.kind === "connect"
              ? "Connect Gmail for this mailbox before continuing"
              : "Gmail access is unavailable",
          gmailReadUnavailable: true,
        };
      }
      connection = rest.connection;
    }
    const access = await set(
      resolveMailAccessToken$,
      {
        connection,
        orgId: args.orgId,
        userId: args.userId,
      },
      signal,
    );
    if (access.kind !== "ok") {
      return {
        kind: "conflict",
        message: access.message,
        reconnectConnectionId: connection.connectorId,
      };
    }
    if (policy?.reviewed === false && args.row.connectorId) {
      return {
        ...access,
        connection,
        legacyGmailReadConnectionId: args.row.connectorId,
      };
    }
    return { ...access, connection };
  },
);

const cachedMailAccess$ = command(
  async (
    { set },
    args: {
      readonly cache: Map<string, MailAccess | MailAccessFailure>;
      readonly cacheKey: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly orgId: string;
      readonly userId: string;
      readonly row: MailDraftRow;
      readonly gmailRead?: "bounce";
    },
    signal: AbortSignal,
  ): Promise<MailAccess | MailAccessFailure> => {
    const cached = args.cache.get(args.cacheKey);
    if (cached) {
      return cached;
    }
    const access = await set(accessForRow$, args, signal);
    signal.throwIfAborted();
    args.cache.set(args.cacheKey, access);
    return access;
  },
);

const loadOwnedMailDraftAccess$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly requiredDraftConflictMessage?: string;
      readonly attachment?: boolean;
    },
    signal: AbortSignal,
  ): Promise<
    | MailDraftErrorResult
    | {
        readonly kind: "ok";
        readonly row: MailDraftRow;
        readonly access: MailAccess;
      }
  > => {
    const row = await set(loadOwnedMailDraft$, args);
    signal.throwIfAborted();
    if (!row) {
      return { kind: "not_found", message: "Mail draft not found" };
    }
    if (args.requiredDraftConflictMessage && row.status !== "draft") {
      return {
        kind: "conflict",
        message: args.requiredDraftConflictMessage,
      };
    }
    const snapshot = await set(loadMailCatalog$, row.provider);
    signal.throwIfAborted();
    const access = await set(
      accessForRow$,
      {
        snapshot,
        orgId: args.orgId,
        userId: args.userId,
        row,
        gmailRead: args.attachment
          ? row.status === "sent"
            ? "message"
            : "draft"
          : undefined,
      },
      signal,
    );
    return access.kind === "ok" ? { kind: "ok", row, access } : access;
  },
);

interface MailLinkTarget {
  readonly provider: MailProvider;
  readonly threadId: string;
  readonly connection: MailConnection;
  readonly boundConnectorSlug: MailDraftRow["boundConnectorSlug"];
}

function mailLinkTarget(
  args: MailLinkSource,
  connection: MailConnection,
): MailLinkTarget {
  return {
    threadId: args.threadId,
    provider: args.provider,
    connection,
    boundConnectorSlug:
      connection.connectorSlug === "google-gmail-mcp" ||
      (connection.connectorSlug === "gmail" && args.connectionId)
        ? connection.connectorSlug
        : null,
  };
}

const existingMailLink$ = command(
  async (
    { set },
    args: MailLinkTarget & { readonly draftId: string },
    signal: AbortSignal,
  ): Promise<MailDraftLinkResult | MailAccessFailure | null> => {
    const db = set(writeDb$);
    const identity = and(
      eq(mailDrafts.connectorId, args.connection.connectorId),
      args.provider === "gmail"
        ? eq(mailDrafts.gmailDraftId, args.draftId)
        : eq(mailDrafts.outlookMessageId, args.draftId),
    );
    const [row] = await db
      .select({
        id: mailDrafts.id,
        chatThreadId: mailDrafts.chatThreadId,
        boundConnectorSlug: mailDrafts.boundConnectorSlug,
      })
      .from(mailDrafts)
      .where(identity)
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    if (row.chatThreadId !== args.threadId) {
      const name = MAIL_PROVIDER_CONFIG[args.provider].name;
      return {
        kind: "conflict",
        message: `This ${name} draft is already linked to another chat`,
      };
    }
    if (
      row.boundConnectorSlug !== null &&
      row.boundConnectorSlug !== args.connection.connectorSlug
    ) {
      return reconnectMailError(args.provider);
    }
    // An explicit relink can pin a provider-selected draft, never unpin it.
    if (row.boundConnectorSlug === null && args.boundConnectorSlug) {
      const pinned = await db
        .update(mailDrafts)
        .set({ boundConnectorSlug: args.boundConnectorSlug })
        .where(
          and(
            identity,
            eq(mailDrafts.id, row.id),
            eq(mailDrafts.chatThreadId, args.threadId),
          ),
        );
      signal.throwIfAborted();
      if (!pinned.rowCount) {
        return reconnectMailError(args.provider);
      }
    }
    return linkResult(row.id);
  },
);

const persistLinkedDraft$ = command(
  async (
    { set },
    args: MailLinkTarget & { readonly mail: LinkMetadata },
    signal: AbortSignal,
  ): Promise<MailDraftLinkResult | MailAccessFailure> => {
    const db = set(writeDb$);
    const mailDraftId = randomUUID();
    const createdAt = nowDate();
    const inserted = await db
      .insert(mailDrafts)
      .values({
        id: mailDraftId,
        chatThreadId: args.threadId,
        connectorId: args.connection.connectorId,
        boundConnectorSlug: args.boundConnectorSlug,
        provider: args.provider,
        ...mailIdentityValues(args.provider, args.mail),
        status: "draft",
        senderName: args.mail.details.fromName ?? null,
        senderAddress: args.mail.details.from,
        subject: args.mail.details.subject,
        createdAt,
        updatedAt: createdAt,
      })
      .onConflictDoNothing({
        target: [
          mailDrafts.connectorId,
          args.provider === "gmail"
            ? mailDrafts.gmailDraftId
            : mailDrafts.outlookMessageId,
        ],
      });
    signal.throwIfAborted();
    if (inserted.rowCount) {
      return linkResult(mailDraftId);
    }
    const draftId =
      args.provider === "gmail" ? args.mail.draftId : args.mail.messageId;
    const existing = await set(existingMailLink$, { ...args, draftId }, signal);
    return existing ?? reconnectMailError(args.provider);
  },
);

const reconcileMissingDraft$ = command(
  async (
    { get, set },
    row: MailDraftRow,
    signal: AbortSignal,
  ): Promise<MailDraftRow> => {
    const db = set(writeDb$);
    if (row.status === "draft") {
      const updatedAt = nowDate();
      const deleted = await get(runMailQuery$)(
        db
          .update(mailDrafts)
          .set({ status: "deleted", updatedAt })
          .where(
            and(eq(mailDrafts.id, row.id), eq(mailDrafts.status, "draft")),
          ),
        signal,
      );
      signal.throwIfAborted();
      if ((deleted.rowCount ?? 0) > 0) {
        return { ...row, status: "deleted", updatedAt };
      }
    }
    // A send may start or finish during the lookup. Read its full receipt,
    // including the subject and thread Gmail returned at send time.
    const [current] = await get(runMailQuery$)(
      db
        .select(storedMailDraftColumns(mailDrafts.chatThreadId))
        .from(mailDrafts)
        .where(
          and(
            eq(mailDrafts.id, row.id),
            eq(mailDrafts.chatThreadId, row.chatThreadId),
          ),
        ),
      signal,
    );
    signal.throwIfAborted();
    if (!current) {
      return { ...row, status: "deleted", sentAt: null, sentMessageId: null };
    }
    const latest = mailDraftRow(current);
    if (!latest) {
      throw new Error("Invalid mail draft after a concurrent update");
    }
    return latest;
  },
);

const loadOutlookDraftDetails$ = command(
  async (
    { set },
    args: {
      readonly row: MailDraftRow;
      readonly access: MailAccess;
      readonly headersOnly?: boolean;
    },
    signal: AbortSignal,
  ): Promise<MailDraftMutationResult | MailDraftRateLimitedResult> => {
    const settled = await settle(
      outlookGetMessage(
        {
          headersOnly: args.headersOnly,
          accessToken: args.access.accessToken,
          messageId: args.row.messageId,
          fallbackSender: fallbackSenderFor(args.access.connection),
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      const failure = await set(
        handleMailProviderFailure$,
        {
          connection: args.access.connection,
          error: settled.error,
          catchRateLimit: true,
        },
        signal,
      );
      return failure.kind === "reconnect"
        ? reconnectDraftResult(args.row, args.access.connection.connectorId)
        : mailRateLimitedResult("outlook", failure.retryAfterSeconds);
    }
    const mail = settled.value;
    if (!mail) {
      // A sent copy may not exist yet after 202 Accepted. Never turn that
      // propagation delay into a deleted draft or another send attempt.
      const row =
        args.row.status === "draft"
          ? await set(reconcileMissingDraft$, args.row, signal)
          : args.row;
      signal.throwIfAborted();
      return okResult(
        row.id,
        responseDraft({ row, details: null, detailAvailable: false }),
      );
    }
    return await set(publishOutlookMessage$, { row: args.row, mail }, signal);
  },
);

const publishOutlookMessage$ = command(
  async (
    { get, set },
    args: { readonly row: MailDraftRow; readonly mail: OutlookMailValue },
    signal: AbortSignal,
  ): Promise<MailDraftMutationResult> => {
    const updatedAt = nowDate();
    const sentAt =
      !args.mail.isDraft && args.mail.sentAt
        ? new Date(args.mail.sentAt)
        : args.row.sentAt;
    const status = sentAt
      ? "sent"
      : !args.mail.isDraft
        ? "sending"
        : args.row.status;
    const [stored] = await get(runMailQuery$)(
      set(writeDb$)
        .update(mailDrafts)
        .set({
          ...mailIdentityValues("outlook", args.mail),
          senderName: args.mail.details.fromName ?? null,
          senderAddress: args.mail.details.from,
          subject: args.mail.details.subject,
          ...(status === "sent" || status === "sending"
            ? {
                status: sql`CASE WHEN ${mailDrafts.status} = 'sent' THEN 'sent' ELSE ${status} END`,
                sentAt: sql`COALESCE(${sql.param(sentAt, mailDrafts.sentAt)}, ${mailDrafts.sentAt})`,
              }
            : {}),
          updatedAt,
        })
        .where(
          and(
            eq(mailDrafts.id, args.row.id),
            inArray(mailDrafts.status, ["draft", "sending", "sent"]),
          ),
        )
        .returning({ status: mailDrafts.status, sentAt: mailDrafts.sentAt }),
      signal,
    );
    signal.throwIfAborted();
    const storedSentAt = stored?.sentAt ?? sentAt;
    const row: MailDraftRow = {
      ...args.row,
      status: stored?.status ?? "deleted",
      draftId: args.mail.draftId,
      messageId: args.mail.messageId,
      threadId: args.mail.threadId,
      sentAt: storedSentAt,
      sentMessageId: storedSentAt ? args.mail.messageId : null,
      webLink: args.mail.webLink ?? args.row.webLink,
      senderName: args.mail.details.fromName ?? null,
      senderAddress: args.mail.details.from,
      subject: args.mail.details.subject,
      updatedAt,
    };
    return okResult(
      row.id,
      responseDraft({ row, details: args.mail.details, detailAvailable: true }),
    );
  },
);

const sendOutlookDraft$ = command(
  async (
    { set },
    args: { readonly row: MailDraftRow; readonly access: MailAccess },
    signal: AbortSignal,
  ): Promise<MailDraftSendResult> => {
    const current = await set(loadOutlookDraftDetails$, args, signal);
    if (
      current.kind !== "ok" ||
      current.mailDraft.accessStatus === "reconnect" ||
      current.mailDraft.status !== "draft"
    ) {
      return current;
    }
    const accepted = await set(writeDb$)
      .update(mailDrafts)
      .set({ status: "sending", updatedAt: nowDate() })
      .where(
        and(eq(mailDrafts.id, args.row.id), eq(mailDrafts.status, "draft")),
      );
    signal.throwIfAborted();
    if (!accepted.rowCount) {
      return {
        kind: "conflict",
        message: "This mail draft can no longer be sent",
      };
    }
    // The business transition selects one sender. Unknown network/provider
    // outcomes remain sending and can only be reconciled by reading Outlook.
    const result = await settle(
      outlookSendDraft(
        { accessToken: args.access.accessToken, messageId: args.row.messageId },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      const error = result.error;
      const isRateLimited =
        error instanceof OutlookRequestError && error.status === 429;
      if (
        error instanceof OutlookAuthorizationError ||
        isRateLimited ||
        (error instanceof OutlookRequestError &&
          error.status >= 400 &&
          error.status < 500 &&
          error.status !== 408)
      ) {
        await set(writeDb$)
          .update(mailDrafts)
          .set({ status: "draft", updatedAt: nowDate() })
          .where(
            and(
              eq(mailDrafts.id, args.row.id),
              eq(mailDrafts.status, "sending"),
            ),
          );
        signal.throwIfAborted();
        if (error instanceof OutlookAuthorizationError) {
          await set(
            markMailNeedsReconnect$,
            {
              connection: args.access.connection,
            },
            signal,
          );
          signal.throwIfAborted();
          return reconnectDraftResult(
            args.row,
            args.access.connection.connectorId,
          );
        }
        if (isRateLimited) {
          return mailRateLimitedResult("outlook", error.retryAfterSeconds);
        }
        return {
          kind: "rejected",
          message:
            "Outlook rejected this draft. Open it in Outlook and check the recipients, content and account permissions before trying again.",
        };
      }
      return okResult(args.row.id, { ...current.mailDraft, status: "sending" });
    }
    // A 202 is a successful send submission, just as Gmail's 200 is. It does
    // not promise recipient delivery or require waiting for Sent Items.
    const sentAt = nowDate();
    await set(writeDb$)
      .update(mailDrafts)
      .set({ status: "sent", sentAt, updatedAt: sentAt })
      .where(
        and(eq(mailDrafts.id, args.row.id), eq(mailDrafts.status, "sending")),
      );
    signal.throwIfAborted();
    await set(mailSendReceipt$, args.row, signal);
    signal.throwIfAborted();
    return okResult(args.row.id, {
      ...current.mailDraft,
      status: "sent",
      sentAt: sentAt.toISOString(),
      updatedAt: sentAt.toISOString(),
    });
  },
);

const deleteOutlookDraft$ = command(
  async (
    { set },
    args: { readonly row: MailDraftRow; readonly access: MailAccess },
    signal: AbortSignal,
  ): Promise<MailDraftMutationResult> => {
    // The user may already have sent the draft from Outlook. Its immutable ID
    // now resolves to the sent copy, which deleting a stale draft must preserve.
    const current = await set(loadOutlookDraftDetails$, args, signal);
    if (current.kind === "rate_limited") {
      throw new OutlookRequestError(
        429,
        "get_message",
        undefined,
        current.retryAfterSeconds,
      );
    }
    if (
      current.kind !== "ok" ||
      current.mailDraft.accessStatus === "reconnect"
    ) {
      return current;
    }
    if (current.mailDraft.status !== "draft") {
      return {
        kind: "conflict",
        message: "Only an active draft can be deleted",
      };
    }
    const deleted = await set(writeDb$)
      .update(mailDrafts)
      .set({ status: "deleted", updatedAt: nowDate() })
      .where(
        and(eq(mailDrafts.id, args.row.id), eq(mailDrafts.status, "draft")),
      );
    signal.throwIfAborted();
    if (!deleted.rowCount) {
      return {
        kind: "conflict",
        message: "Only an active draft can be deleted",
      };
    }
    const result = mailOperationResult(
      await settle(
        outlookDeleteDraft(
          {
            accessToken: args.access.accessToken,
            messageId: args.row.messageId,
          },
          signal,
        ),
        signal,
      ),
    );
    if (result.kind !== "ok") {
      // DELETE is idempotent. Restore the review record on failure; the next
      // provider read distinguishes an existing draft from completed deletion.
      await set(writeDb$)
        .update(mailDrafts)
        .set({ status: "draft", updatedAt: nowDate() })
        .where(
          and(eq(mailDrafts.id, args.row.id), eq(mailDrafts.status, "deleted")),
        );
      signal.throwIfAborted();
      if (result.kind === "reconnect") {
        await set(
          markMailNeedsReconnect$,
          {
            connection: args.access.connection,
          },
          signal,
        );
        signal.throwIfAborted();
        return reconnectDraftResult(
          args.row,
          args.access.connection.connectorId,
        );
      }
      throw result.error;
    }
    return okResult(args.row.id, { ...current.mailDraft, status: "deleted" });
  },
);

function storedDraftResult(row: MailDraftRow) {
  return okResult(
    row.id,
    responseDraft({ row, details: null, detailAvailable: false }),
  );
}

const missingGmailPreview$ = command(
  async ({ set }, row: MailDraftRow, signal: AbortSignal) => {
    // Sending outside Okou removes the draft, but does not prove which message
    // was sent. Preserve any send already confirmed or in progress in Okou.
    const current =
      row.status === "sent"
        ? row
        : await set(reconcileMissingDraft$, row, signal);
    signal.throwIfAborted();
    return storedDraftResult(current);
  },
);

const loadGmailDraftDetails$ = command(
  async (
    { get, set },
    args: {
      readonly row: MailDraftRow;
      readonly access: MailAccess;
      readonly headersOnly?: boolean;
    },
    signal: AbortSignal,
  ): Promise<MailDraftReadResult> => {
    const settled = await settle(
      gmailGetDraft(
        {
          headersOnly: args.headersOnly,
          access: args.access,
          gmailDraftId: args.row.draftId,
          fallbackSender: fallbackSenderFor(args.access.connection),
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      if (!args.headersOnly && isGmailReadTimeout(settled.error)) {
        return { kind: "gmail_read_timeout" };
      }
      const failure = await set(
        handleMailProviderFailure$,
        {
          connection: args.access.connection,
          error: settled.error,
          catchRateLimit: true,
        },
        signal,
      );
      return failure.kind === "reconnect"
        ? reconnectDraftResult(args.row, args.access.connection.connectorId)
        : mailRateLimitedResult("gmail", failure.retryAfterSeconds);
    }
    const gmail = settled.value;
    if (!gmail) {
      return await set(missingGmailPreview$, args.row, signal);
    }
    const updatedAt = nowDate();
    await get(runMailQuery$)(
      set(writeDb$)
        .update(mailDrafts)
        .set({
          ...mailIdentityValues(args.row.provider, gmail),
          senderName: gmail.details.fromName ?? null,
          senderAddress: gmail.details.from,
          subject: gmail.details.subject,
          updatedAt,
        })
        .where(eq(mailDrafts.id, args.row.id)),
      signal,
    );
    const updatedRow: MailDraftRow = {
      ...args.row,
      threadId: gmail.threadId,
      messageId: gmail.messageId,
      webLink: gmail.webLink ?? args.row.webLink,
      senderName: gmail.details.fromName ?? null,
      senderAddress: gmail.details.from,
      subject: gmail.details.subject,
      updatedAt,
    };
    signal.throwIfAborted();
    return okResult(
      args.row.id,
      responseDraft({
        row: updatedRow,
        details: gmail.details,
        detailAvailable: true,
      }),
    );
  },
);

// A store is scoped to the current request and its authenticated user.
// Coalesce the first concurrent reads before waiting for the database.
const mailReadAccess$ = computed(() => {
  return {
    catalogs: new Map<MailProvider, ConnectorRuntimeSelection>(),
    accounts: new Map<string, Promise<MailAccess | MailAccessFailure>>(),
  };
});

interface MailReadInput {
  readonly orgId: string;
  readonly userId: string;
  readonly row: MailDraftRow;
  readonly headersOnly?: boolean;
  readonly gmailMcp?: boolean;
}

function mailAccountKey(row: MailDraftRow) {
  const account =
    row.connectorId ?? `sender:${row.senderAddress.toLowerCase()}`;
  return `${row.provider}:${row.boundConnectorSlug}:${account}`;
}

const accessForRead$ = command(
  async (
    { get, set },
    { orgId, userId, row }: MailReadInput,
    signal: AbortSignal,
  ) => {
    const { catalogs, accounts } = get(mailReadAccess$);
    const key = mailAccountKey(row);
    const cached = accounts.get(key);
    if (cached) {
      return await cached;
    }
    const queue = get(mailReadQueue$);
    const access = (async () => {
      await queue.pending;
      signal.throwIfAborted();
      let snapshot = catalogs.get(row.provider);
      if (!snapshot) {
        snapshot = await set(loadMailCatalog$, row.provider);
        signal.throwIfAborted();
        catalogs.set(row.provider, snapshot);
      }
      return await set(accessForRow$, { orgId, userId, row, snapshot }, signal);
    })();
    queue.pending = settleIncludingAbort(access);
    accounts.set(key, access);
    return await access;
  },
);

interface McpPreviewInput extends MailReadInput {
  readonly access: MailAccess;
  readonly review?: ReviewedSend;
}

const gmailPreviewAttachments$ = command(
  async (
    { set },
    args: McpPreviewInput,
    message: GmailMcpMessage & { messageId?: string },
    signal: AbortSignal,
  ) => {
    if (args.headersOnly) {
      return undefined;
    }
    const { row } = args;
    // Only MCP-bound drafts can reach this reader with remediation off.
    // Sent messages already expose their metadata in both modes.
    if (
      row.status !== "sent" &&
      row.boundConnectorSlug === "google-gmail-mcp" &&
      !(await set(gmailReviewPolicy$, args, signal)).reviewed
    ) {
      return undefined;
    }
    const metadata = gmailAttachmentMetadata(message);
    // A one-time grant for FULL_CONTENT cannot authorize another read.
    if (
      metadata !== undefined ||
      row.status !== "draft" ||
      args.review?.answer ||
      !message.messageId
    ) {
      return metadata;
    }
    const bodyOnly = await isBodyOnlyGmailDraft(
      {
        accessToken: args.access.accessToken,
        draftId: row.draftId,
        threadId: row.threadId,
        messageId: message.messageId,
      },
      signal,
    );
    return bodyOnly ? [] : undefined;
  },
);

function gmailPreview(
  m: GmailMcpMessage,
  connection: MailConnection,
): MailDetails {
  const sender = parseFromHeader(m.sender, fallbackSenderFor(connection));
  return {
    from: sender.address,
    fromName: sender.name,
    to: m.toRecipients,
    cc: m.ccRecipients,
    bcc: m.bccRecipients,
    subject: m.subject ?? "",
    body:
      m.plaintextBody ??
      (m.htmlBody ? convert(m.htmlBody, { wordwrap: false }).trim() : ""),
    bodyHtml: m.htmlBody,
    references: [],
    attachments: [],
    gmailReview: "ready",
  };
}

function metadataChanged(
  row: MailDraftRow,
  messageId: string,
  details: MailDetails,
) {
  return (
    messageId !== row.messageId ||
    details.subject !== row.subject ||
    details.from !== row.senderAddress ||
    (details.fromName ?? null) !== row.senderName
  );
}

function unavailableForReview(status: MailDraftRow["status"]) {
  return status === "deleted" || status === "trashing" || status === "trashed";
}

const loadMcpDetails$ = command(
  async ({ get, set }, args: McpPreviewInput, signal: AbortSignal) => {
    const { row, access } = args;
    const sent = row.status === "sent";
    const target = sent ? row.sentMessageId : row.messageId;
    if (
      !target ||
      !row.connectorId ||
      !canUseGmailMcp(access.connection) ||
      row.connectorId !== access.connection.connectorId ||
      (args.review && args.review.messageId !== row.messageId)
    ) {
      return {
        kind: "conflict" as const,
        message: "Refresh this Gmail review on the original account.",
      };
    }
    const result = await set(
      readReviewedGmail$,
      {
        kind: sent ? "gmail-read-sent" : "gmail-read-draft",
        userId: args.userId,
        orgId: args.orgId,
        chatThreadId: row.chatThreadId,
        connectorId: row.connectorId,
        mailDraftId: row.id,
        draftId: row.draftId,
        threadId: row.threadId,
        review: { messageId: target, answer: args.review?.answer },
        headersOnly: !!args.headersOnly,
        accessToken: access.accessToken,
      },
      signal,
    );
    if (
      result.kind === "open_member" ||
      (result.kind === "approval" && !args.review)
    ) {
      return okResult(
        row.id,
        responseDraft({
          row,
          details: null,
          detailAvailable: false,
          gmailReview: "approval",
        }),
      );
    }
    if (result.kind !== "read") {
      return result;
    }
    const m = result.message;
    const preview = safeSync(() => {
      return gmailPreview(m, access.connection);
    });
    if ("error" in preview) {
      return {
        kind: "conflict" as const,
        message: "Gmail returned an invalid preview.",
      };
    }
    const details = {
      ...preview.ok,
      gmailAttachmentMetadata: await set(
        gmailPreviewAttachments$,
        args,
        m,
        signal,
      ),
    };
    let current = row;
    if (!sent && m.messageId && metadataChanged(row, m.messageId, details)) {
      const updatedAt = nowDate();
      // A slower batch read must not overwrite a newer preview or a write.
      const [updated] = await get(runMailQuery$)(
        set(writeDb$)
          .update(mailDrafts)
          .set({
            gmailMessageId: m.messageId,
            subject: details.subject,
            senderAddress: details.from,
            senderName: details.fromName ?? null,
            updatedAt,
          })
          .where(
            and(
              eq(mailDrafts.id, row.id),
              eq(mailDrafts.status, row.status),
              eq(mailDrafts.connectorId, row.connectorId),
              eq(mailDrafts.gmailMessageId, row.messageId),
            ),
          )
          .returning({ id: mailDrafts.id }),
        signal,
      );
      signal.throwIfAborted();
      if (!updated) {
        return {
          kind: "conflict" as const,
          message: "This draft changed. Refresh it before continuing.",
        };
      }
      current = { ...row, messageId: m.messageId, updatedAt };
    }
    return okResult(
      row.id,
      responseDraft({ row: current, details, detailAvailable: true }),
    );
  },
);

// Passive previews use the same card states as regular Gmail. An explicit
// review answer still requires a successful read before it can show content.
const loadMcpPreview$ = command(
  async (
    { set },
    args: MailReadInput & { access: MailAccess },
    signal: AbortSignal,
  ): Promise<MailDraftReadResult> => {
    const result = await set(loadMcpDetails$, args, signal);
    if (result.kind === "ok" || result.kind === "conflict") {
      return result;
    }
    if (result.kind === "blocked" && "reason" in result) {
      switch (result.reason) {
        case "missing": {
          return await set(missingGmailPreview$, args.row, signal);
        }
        case "timeout":
        case "transient": {
          // The send receipt is authoritative even when Gmail can't return the message.
          if (args.row.status === "sent") {
            return storedDraftResult(args.row);
          }
          if (result.reason === "timeout") {
            return { kind: "gmail_read_timeout" };
          }
          break;
        }
        case "reconnect": {
          const { connection } = args.access;
          await set(markMailNeedsReconnect$, { connection }, signal);
          signal.throwIfAborted();
          return reconnectDraftResult(args.row, connection.connectorId);
        }
      }
    }
    return {
      kind: "conflict",
      message:
        result.kind === "blocked"
          ? result.message
          : "Gmail could not provide this email.",
    };
  },
);

const loadMailDraftDetails$ = command(
  async (
    { set },
    args: MailReadInput,
    signal: AbortSignal,
  ): Promise<MailDraftReadResult> => {
    if (unavailableForReview(args.row.status)) {
      return storedDraftResult(args.row);
    }
    const access = await set(accessForRead$, args, signal);
    signal.throwIfAborted();
    if (args.row.provider === "outlook") {
      return access.kind === "ok"
        ? await set(
            loadOutlookDraftDetails$,
            { row: args.row, access, headersOnly: args.headersOnly },
            signal,
          )
        : accessReconnectDraftResult(args.row, access);
    }

    if (
      args.row.boundConnectorSlug === "google-gmail-mcp" ||
      (args.gmailMcp ?? (await set(gmailReviewPolicy$, args, signal)).reviewed)
    ) {
      return access.kind === "ok"
        ? await set(loadMcpPreview$, { ...args, access }, signal)
        : accessReconnectDraftResult(args.row, access);
    }

    if (args.row.status === "sent") {
      const sentGmailMessageId = args.row.sentMessageId;
      const stored = storedDraftResult(args.row);
      if (access.kind !== "ok" || !sentGmailMessageId) {
        return access.kind === "ok"
          ? stored
          : accessReconnectDraftResult(args.row, access);
      }
      let sent: GmailSentValue | null = null;
      const sentResult = mailOperationResult(
        await settle(
          gmailGetMessage(
            {
              access,
              gmailMessageId: sentGmailMessageId,
              headersOnly: args.headersOnly,
              fallbackSender: {
                address: access.connection.externalEmail,
                name: access.connection.externalUsername,
              },
            },
            signal,
          ),
          signal,
        ),
      );
      signal.throwIfAborted();
      if (sentResult.kind === "reconnect") {
        await set(
          markMailNeedsReconnect$,
          { connection: access.connection },
          signal,
        );
        signal.throwIfAborted();
        return reconnectDraftResult(args.row, access.connection.connectorId);
      }
      if (sentResult.kind === "error") {
        L.warn("Failed to enrich sent Gmail draft card", {
          mailDraftId: args.row.id,
          gmailMessageId: sentGmailMessageId,
          error: sentResult.error,
        });
      } else {
        sent = sentResult.value;
      }
      return sent
        ? okResult(
            args.row.id,
            responseDraft({
              row: args.row,
              details: sent.details,
              detailAvailable: sent.details !== null,
            }),
          )
        : stored;
    }
    if (access.kind !== "ok") {
      return accessReconnectDraftResult(args.row, access);
    }
    return await set(
      loadGmailDraftDetails$,
      { row: args.row, access, headersOnly: args.headersOnly },
      signal,
    );
  },
);

async function gmailAttachmentMessage(
  { access, row }: { readonly access: MailAccess; readonly row: MailDraftRow },
  signal: AbortSignal,
) {
  if (unavailableForReview(row.status)) {
    return null;
  }
  if (row.status === "sent") {
    return row.sentMessageId
      ? await gmailGetMessageResource(
          { access, gmailMessageId: row.sentMessageId },
          signal,
        )
      : null;
  }
  const draft = await gmailGetDraftResource(
    { access, gmailDraftId: row.draftId },
    signal,
  );
  return draft?.message ?? null;
}

async function gmailAttachmentSource(
  args: {
    readonly access: MailAccess;
    readonly row: MailDraftRow;
    readonly partId: string;
  },
  signal: AbortSignal,
): Promise<{
  readonly messageId: string;
  readonly part: GmailMessagePart;
} | null> {
  const message = await gmailAttachmentMessage(args, signal);
  const part = message
    ? findAttachmentPart(message.payload, args.partId)
    : null;
  return message && part ? { messageId: message.id, part } : null;
}

async function gmailAttachmentContent(
  args: {
    readonly access: MailAccess;
    readonly messageId: string;
    readonly part: GmailMessagePart;
  },
  signal: AbortSignal,
): Promise<Uint8Array | null> {
  if (args.part.body.data !== undefined) {
    return new Uint8Array(Buffer.from(args.part.body.data, "base64url"));
  }
  const attachmentId = args.part.body.attachmentId;
  if (!attachmentId) {
    return null;
  }
  return await gmailGetAttachment(
    {
      access: args.access,
      gmailMessageId: args.messageId,
      attachmentId,
    },
    signal,
  );
}

type GmailSendWithAccessResult =
  | {
      readonly kind: "ok";
      readonly current: MailDraftValue;
      readonly sent: {
        readonly messageId: string;
        readonly threadId: string;
      };
    }
  | { readonly kind: "missing" }
  | { readonly kind: "reconnect" }
  | { readonly kind: "rate_limited"; readonly retryAfterSeconds?: number }
  | { readonly kind: "temporarily_rejected" }
  | GmailDraftRejection;

const sendGmailDraftWithAccess$ = command(
  async (
    { set },
    args: {
      readonly access: MailAccess;
      readonly row: MailDraftRow;
      readonly retryTransient?: boolean;
    },
    signal: AbortSignal,
  ): Promise<GmailSendWithAccessResult> => {
    const getDraft = () => {
      return gmailGetDraft(
        {
          access: args.access,
          gmailDraftId: args.row.draftId,
          fallbackSender: fallbackSenderFor(args.access.connection),
        },
        signal,
      );
    };
    const currentSettled = await settle(getDraft(), signal);
    signal.throwIfAborted();
    if (!currentSettled.ok) {
      return await set(
        handleMailProviderFailure$,
        {
          connection: args.access.connection,
          error: currentSettled.error,
          catchRateLimit: true,
        },
        signal,
      );
    }
    const current = currentSettled.value;
    if (!current) {
      return { kind: "missing" };
    }
    const retryDelays =
      args.retryTransient === false ? [] : GMAIL_TRANSIENT_SEND_RETRY_DELAYS_MS;
    for (let attempt = 0; attempt <= retryDelays.length; attempt += 1) {
      const sentSettled = await settle(
        gmailSendLinkedDraft(
          {
            access: args.access,
            gmailDraftId: args.row.draftId,
          },
          signal,
        ),
        signal,
      );
      signal.throwIfAborted();
      if (!sentSettled.ok) {
        return await set(
          handleMailProviderFailure$,
          {
            connection: args.access.connection,
            error: sentSettled.error,
            catchRateLimit: true,
          },
          signal,
        );
      }
      const sent = sentSettled.value;
      if (sent?.kind === "transient") {
        if (!sent.confirmedUnsent) {
          // Only a draft that still exists proves the failed send did not run.
          const readBack = mailOperationResult(
            await settle(getDraft(), signal),
          );
          signal.throwIfAborted();
          if (readBack.kind !== "ok" || !readBack.value) {
            throw sent.error;
          }
        }
        const retryDelay = retryDelays[attempt];
        if (retryDelay !== undefined) {
          await delay(retryDelay, { signal });
        }
        continue;
      }
      if (sent?.kind === "rejected") {
        return sent;
      }
      return sent ? { kind: "ok", current, sent } : { kind: "missing" };
    }
    return { kind: "temporarily_rejected" };
  },
);

interface MailLinkSource {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
  readonly runId?: string;
  readonly provider: MailProvider;
  readonly connectionId?: string;
}

const resolveMailLinkConnection$ = command(
  async (
    { set },
    args: MailLinkSource & {
      readonly linkMcpAccount: boolean;
      readonly attachment?: boolean;
      readonly snapshot: ConnectorRuntimeSelection;
    },
    signal: AbortSignal,
  ): Promise<
    | MailDraftErrorResult
    | { readonly kind: "ok"; readonly connection: MailConnection }
  > => {
    const db = set(writeDb$);
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(ownedMailThreadWhere(db, args))
      .limit(1);
    signal.throwIfAborted();
    if (!thread) {
      return { kind: "not_found", message: "Chat thread not found" };
    }
    const config = MAIL_PROVIDER_CONFIG[args.provider];
    const accounts = chatConnectorExecutionReadPlan({
      kind: "chat",
      chatThreadId: args.threadId,
      orgId: args.orgId,
      userId: args.userId,
    }).as("mail_chat_accounts");
    const rows = await db
      .select()
      .from(accounts)
      .where(inArray(accounts.connectorSlug, config.connectorSlugs));
    signal.throwIfAborted();
    // Draft IDs are mailbox-local. A denied, stale or gated grant must not
    // turn another connector into the implicit source of a draft.
    if (
      !args.connectionId &&
      rows.length > 1 &&
      rows.some((row) => {
        return row.connectorSlug === "google-gmail-mcp";
      })
    ) {
      return {
        kind: "conflict",
        message:
          "Multiple Gmail connections exist. Pass --connection-id with the exact account used to create the draft. Do not try another account.",
      };
    }
    const selection = chatConnectorExecutionFromRows(rows).selections.find(
      (candidate) => {
        return (
          !args.connectionId || candidate.connectionId === args.connectionId
        );
      },
    );
    const connectorSlug = config.connectorSlugs.find((slug) => {
      return (
        (slug !== "google-gmail-mcp" || args.linkMcpAccount) &&
        selection?.target.kind === "builtin" &&
        selection.target.connectorSlug === slug
      );
    });
    const [connection] =
      selection && connectorSlug
        ? await set(loadMailConnections$, {
            connectorSlug,
            snapshot: args.snapshot,
            orgId: args.orgId,
            userId: args.userId,
            sourceId: selection.connectionId,
          })
        : [];
    signal.throwIfAborted();

    if (
      !connection ||
      (!(args.attachment && connection.connectorSlug === "gmail") &&
        (connection.needsReconnect || !connection.scopesReady))
    ) {
      return {
        kind: "conflict",
        message: args.connectionId
          ? "Select and allow the original Gmail account in this Chat before linking this draft."
          : `Connect and allow ${config.name} in this Chat first`,
      };
    }
    return { kind: "ok", connection };
  },
);

// Resolve immutable message metadata again after the Web session approves.
// Never use an attachment ID, URL, or file content supplied by the assistant.
async function readRequestedParts(
  access: MailAccess,
  card: GmailAttachmentRequest,
  signal: AbortSignal,
) {
  const message = await gmailGetMessageResource(
    { access, gmailMessageId: card.messageId },
    signal,
  );
  if (!message || message.id !== card.messageId) {
    return null;
  }
  const from = headerValue(message.payload, "from");
  if (
    !from ||
    parseFromHeader(from, { address: "", name: null }).address.toLowerCase() !==
      card.sender.toLowerCase()
  ) {
    return null;
  }
  // Resolve the whole list before fetching a single attachment. A duplicated
  // filename cannot safely identify which MIME part the user reviewed.
  const parts = attachmentMetadata(message.payload, new Set());
  const approved: GmailMessagePart[] = [];
  let total = 0;
  for (const filename of card.filenames) {
    const matches = parts.filter((item) => {
      return item.filename === filename;
    });
    const partId = matches[0]?.partId;
    const part =
      matches.length === 1 && partId !== undefined
        ? findAttachmentPart(message.payload, partId)
        : null;
    if (
      !part ||
      !part.filename ||
      decodeHeader(part.filename) !== filename ||
      !part.body.size
    ) {
      return null;
    }
    total += part.body.size;
    if (total > GMAIL_ATTACHMENT_MAX_BYTES) {
      return null;
    }
    approved.push(part);
  }

  const files = [];
  for (const part of approved) {
    signal.throwIfAborted();
    const bytes = await gmailAttachmentContent(
      { access, messageId: message.id, part },
      signal,
    );
    if (!bytes || bytes.length !== part.body.size) {
      return null;
    }
    files.push(
      new File([new Uint8Array(bytes)], decodeHeader(part.filename), {
        type: part.mimeType,
      }),
    );
  }
  return files;
}

// The check only reads Okou metadata. The approval re-runs the same checks
// after any OAuth handoff, before loading secrets or touching Gmail.
export const gmailAttachmentAccount$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
      readonly card: GmailAttachmentRequest;
      readonly linkMcpAccount: boolean;
    },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, threadId, card, linkMcpAccount } = args;
    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();
    const selected = await set(
      resolveMailLinkConnection$,
      {
        orgId,
        userId,
        threadId,
        snapshot,
        linkMcpAccount,
        attachment: true,
        connectionId: card.connectionId,
        provider: "gmail",
      },
      signal,
    );
    signal.throwIfAborted();
    if (selected.kind !== "ok") {
      return { kind: "unavailable" } as const;
    }
    return set(
      gmailRestAccount$,
      {
        orgId,
        userId,
        snapshot,
        source: selected.connection,
        purpose: "message",
      },
      signal,
    );
  },
);

// The two callers have different authorization boundaries. Only the token
// refresh and provider error handling are shared after selecting the account.
function gmailAttachmentReader<Input, Output>(
  read: (
    access: MailAccess,
    input: Input,
    signal: AbortSignal,
  ) => Promise<Output | null>,
) {
  return command(
    async (
      { set },
      args: Input & {
        readonly orgId: string;
        readonly userId: string;
        readonly connection: MailConnection;
      },
      signal: AbortSignal,
    ) => {
      const { orgId, userId, connection } = args;
      const access = await set(
        resolveMailAccessToken$,
        { connection, orgId, userId },
        signal,
      );
      signal.throwIfAborted();
      if (access.kind !== "ok") {
        return access.needsReconnect
          ? gmailReconnect(connection)
          : ({ kind: "failed" } as const);
      }
      const result = await settle(
        read({ ...access, connection }, args, signal),
        signal,
      );
      signal.throwIfAborted();
      if (!result.ok) {
        if (result.error instanceof GmailAuthorizationError) {
          await set(markMailNeedsReconnect$, { connection }, signal);
          return gmailReconnect(connection);
        }
        return { kind: "failed" } as const;
      }
      return result.value ?? ({ kind: "unavailable" } as const);
    },
  );
}

export const readApprovedGmailAttachments$ = gmailAttachmentReader(
  async (
    access,
    { card }: { readonly card: GmailAttachmentRequest },
    signal,
  ) => {
    const files = await readRequestedParts(access, card, signal);
    return files ? { kind: "ok" as const, files } : null;
  },
);

const readPreviewAttachments$ = gmailAttachmentReader(
  async (
    access,
    {
      row,
      file,
    }: { readonly row: MailDraftRow; readonly file?: ReviewedAttachmentFile },
    signal,
  ) => {
    const message = await gmailAttachmentMessage({ access, row }, signal);
    const expected = row.status === "sent" ? row.sentMessageId : row.messageId;
    if (
      !message ||
      message.id !== expected ||
      message.threadId !== row.threadId
    ) {
      return null;
    }
    // MCP may supply only names, or no attachment metadata at all. Only
    // select real MIME attachments in this revision, never an arbitrary part.
    const { payload } = message;
    const rich = richMailBody(payload, findBodyPart(payload, "text/html"));
    const attachments = attachmentMetadata(
      payload,
      rich?.inlinePartIds ?? new Set(),
    ).filter((entry) => {
      return entry.partId !== undefined;
    });
    if (!file) {
      return { kind: "list" as const, attachments };
    }
    const matches = attachments.filter((entry) => {
      return (
        entry.filename === file.filename &&
        (file.partId === undefined || entry.partId === file.partId)
      );
    });
    const target = matches.length === 1 ? matches[0] : undefined;
    if (target?.partId === undefined) {
      return null;
    }
    const part = findAttachmentPart(payload, target.partId);
    if (!part) {
      return null;
    }
    const content = await gmailAttachmentContent(
      { access, messageId: message.id, part },
      signal,
    );
    return content
      ? {
          kind: "ok" as const,
          content,
          contentType: target.contentType,
          filename: target.filename,
        }
      : null;
  },
);

export const previewGmailAttachments$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly messageId: string;
      readonly authorizedConnectionId?: string;
      readonly file?: ReviewedAttachmentFile;
    },
    signal: AbortSignal,
  ) => {
    const unavailable = { kind: "unavailable" } as const;
    const policy = await set(gmailReviewPolicy$, args, signal);
    if (!policy.reviewed) {
      return unavailable;
    }
    const row = await set(loadOwnedMailDraft$, args);
    signal.throwIfAborted();
    if (
      row?.provider !== "gmail" ||
      !row.connectorId ||
      (row.status !== "draft" && row.status !== "sent") ||
      (row.status === "sent" ? row.sentMessageId : row.messageId) !==
        args.messageId
    ) {
      return unavailable;
    }
    const { orgId, userId, authorizedConnectionId, file } = args;
    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();
    const source = await set(connectionForRow$, {
      orgId,
      userId,
      row,
      snapshot,
    });
    signal.throwIfAborted();
    if (!source) {
      return unavailable;
    }
    const account = await set(
      gmailRestAccount$,
      {
        orgId,
        userId,
        snapshot,
        source,
        purpose: row.status === "sent" ? "message" : "draft",
      },
      signal,
    );
    signal.throwIfAborted();
    if (
      authorizedConnectionId &&
      (account.kind !== "ok" ||
        account.connection.connectorId !== authorizedConnectionId)
    ) {
      return unavailable;
    }
    if (account.kind !== "ok") {
      return account;
    }
    return set(
      readPreviewAttachments$,
      { orgId, userId, row, file, connection: account.connection },
      signal,
    );
  },
);

export const linkMailDraft$ = command(
  async (
    { set },
    args: MailLinkSource & { readonly draftId: string },
    signal: AbortSignal,
  ): Promise<MailDraftLinkMutationResult> => {
    const { provider, draftId } = args;
    const useGmailMcp =
      provider === "gmail" &&
      (await set(gmailReviewPolicy$, args, signal)).reviewed;
    const snapshot = await set(loadMailCatalog$, provider);
    signal.throwIfAborted();
    const selection = await set(
      resolveMailLinkConnection$,
      { ...args, linkMcpAccount: useGmailMcp, snapshot },
      signal,
    );
    if (selection.kind !== "ok") {
      return selection;
    }
    const connection = selection.connection;
    if (useGmailMcp && !canUseGmailMcp(connection)) {
      return gmailLinkConflict(
        "This Gmail connection cannot review drafts in Okou.",
      );
    }
    const providerName = MAIL_PROVIDER_CONFIG[provider].name;
    const target = mailLinkTarget(args, connection);
    const existing = await set(
      existingMailLink$,
      { ...target, draftId },
      signal,
    );
    if (existing) {
      return existing;
    }
    const access = await set(
      resolveMailAccessToken$,
      {
        connection,
        orgId: args.orgId,
        userId: args.userId,
      },
      signal,
    );
    if (access.kind !== "ok") {
      return { kind: "conflict", message: access.message };
    }
    const settled = await settle(
      mailGetProviderDraft(
        {
          useGmailMcp,
          provider,
          draftId,
          access: { ...access, connection },
          fallbackSender: fallbackSenderFor(connection),
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      if (useGmailMcp) {
        return gmailLinkConflict(
          settled.error instanceof HttpStatusError
            ? `Gmail returned HTTP ${settled.error.status} while reading this draft.`
            : "Gmail could not verify this draft.",
        );
      }
      if (
        settled.error instanceof OutlookRequestError &&
        settled.error.isInvalidMessageId
      ) {
        return {
          kind: "bad_request",
          message:
            "Invalid Outlook draft ID. Check for a typo or placeholder, then retry with the exact id returned by Microsoft Graph for the draft.",
        };
      }
      await set(
        handleMailProviderFailure$,
        { connection, error: settled.error },
        signal,
      );
      return reconnectMailError(provider);
    }
    const mail = settled.value;
    if (!mail) {
      return { kind: "not_found", message: `${providerName} draft not found` };
    }
    if ("kind" in mail) {
      return mail;
    }
    if ("isDraft" in mail && !mail.isDraft) {
      return {
        kind: "conflict",
        message: "Only an Outlook draft can be linked",
      };
    }
    return await set(persistLinkedDraft$, { ...target, mail }, signal);
  },
);

export const getMailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
    },
    signal: AbortSignal,
  ): Promise<MailDraftReadResult> => {
    const row = await set(loadOwnedMailDraft$, { ...args });
    signal.throwIfAborted();
    if (!row) {
      return { kind: "not_found", message: "Mail draft not found" };
    }
    return await set(loadMailDraftDetails$, { ...args, row }, signal);
  },
);

export const getMailDraftAttachment$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly partId: string;
    },
    signal: AbortSignal,
  ): Promise<MailDraftAttachmentResult> => {
    const loaded = await set(
      loadOwnedMailDraftAccess$,
      { ...args, attachment: true },
      signal,
    );
    if (loaded.kind !== "ok") {
      return loaded;
    }
    const { row, access } = loaded;
    const missingAttachment = {
      kind: "not_found" as const,
      message: "Mail draft attachment not found",
    };
    if (row.provider === "outlook") {
      const settled = await settle(
        outlookGetAttachment(
          {
            accessToken: access.accessToken,
            messageId: row.messageId,
            attachmentId: args.partId,
          },
          signal,
        ),
        signal,
      );
      signal.throwIfAborted();
      if (!settled.ok) {
        await set(
          handleMailProviderFailure$,
          { connection: access.connection, error: settled.error },
          signal,
        );
        return reconnectMailError(row.provider);
      }
      return settled.value
        ? { kind: "ok", ...settled.value }
        : missingAttachment;
    }
    const sourceSettled = await settle(
      gmailAttachmentSource({ access, row, partId: args.partId }, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!sourceSettled.ok) {
      await set(
        handleMailProviderFailure$,
        { connection: access.connection, error: sourceSettled.error },
        signal,
      );
      return reconnectMailError(row.provider);
    }
    const source = sourceSettled.value;
    if (!source) {
      return missingAttachment;
    }
    const contentSettled = await settle(
      gmailAttachmentContent(
        {
          access,
          messageId: source.messageId,
          part: source.part,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!contentSettled.ok) {
      await set(
        handleMailProviderFailure$,
        { connection: access.connection, error: contentSettled.error },
        signal,
      );
      return reconnectMailError(row.provider);
    }
    const content = contentSettled.value;
    if (!content) {
      return missingAttachment;
    }
    return {
      kind: "ok",
      content,
      contentType: source.part.mimeType,
      filename: decodeHeader(source.part.filename || "attachment"),
    };
  },
);

export const deleteMailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
    },
    signal: AbortSignal,
  ): Promise<MailDraftMutationResult> => {
    const loaded = await set(
      loadOwnedMailDraftAccess$,
      {
        ...args,
        requiredDraftConflictMessage: "Only an active draft can be deleted",
      },
      signal,
    );
    if (loaded.kind !== "ok") {
      return loaded;
    }
    const { row, access } = loaded;
    if (row.provider === "outlook") {
      return await set(deleteOutlookDraft$, { row, access }, signal);
    }
    if (
      row.boundConnectorSlug === "google-gmail-mcp" ||
      (await set(gmailReviewPolicy$, args, signal)).reviewed
    ) {
      return {
        kind: "conflict",
        message: "Open the draft in Okou to review the move to Gmail Trash.",
      };
    }
    const deletion = await settle(
      gmailDeleteDraft({ access, gmailDraftId: row.draftId }, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!deletion.ok) {
      await set(
        handleMailProviderFailure$,
        { connection: access.connection, error: deletion.error },
        signal,
      );
      return reconnectMailError(row.provider);
    }
    const updatedAt = nowDate();
    const deleted = await set(writeDb$)
      .update(mailDrafts)
      .set({ status: "deleted", updatedAt })
      .where(and(eq(mailDrafts.id, row.id), eq(mailDrafts.status, "draft")));
    signal.throwIfAborted();
    if (!deleted.rowCount) {
      return {
        kind: "conflict",
        message: "Only an active draft can be deleted",
      };
    }
    return okResult(
      row.id,
      responseDraft({
        row: { ...row, status: "deleted", updatedAt },
        details: null,
        detailAvailable: false,
      }),
    );
  },
);

const markDeletedAndPublish$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly row: MailDraftRow;
    },
    signal: AbortSignal,
  ): Promise<MailDraft> => {
    const deleted = await set(reconcileMissingDraft$, args.row, signal);
    signal.throwIfAborted();
    await set(
      publishMailDraftChangedSafely$,
      { orgId: args.orgId, userId: args.userId },
      args.row.id,
    );
    signal.throwIfAborted();
    return responseDraft({
      row: deleted,
      details: null,
      detailAvailable: false,
    });
  },
);

const markGmailSent$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly row: MailDraftRow;
      readonly current: MailDraftValue;
      readonly sent: {
        readonly messageId: string;
        readonly threadId: string;
      };
    },
    signal: AbortSignal,
  ): Promise<MailDraft> => {
    const sentAt = nowDate();
    await set(writeDb$)
      .update(mailDrafts)
      .set({
        status: "sent",
        gmailThreadId: args.sent.threadId,
        gmailMessageId: args.current.messageId,
        sentGmailMessageId: args.sent.messageId,
        senderName: args.current.details.fromName ?? null,
        senderAddress: args.current.details.from,
        subject: args.current.details.subject,
        sentAt,
        updatedAt: sentAt,
        bounceCheckAt: nextMailBounceCheckAt(sentAt, sentAt),
      })
      .where(eq(mailDrafts.id, args.row.id));
    signal.throwIfAborted();
    await set(mailSendReceipt$, args.row, signal);
    signal.throwIfAborted();
    await set(
      publishMailDraftChangedSafely$,
      { orgId: args.orgId, userId: args.userId },
      args.row.id,
    );
    signal.throwIfAborted();
    const sentRow: MailDraftRow = {
      ...args.row,
      status: "sent",
      threadId: args.sent.threadId,
      messageId: args.current.messageId,
      sentMessageId: args.sent.messageId,
      senderName: args.current.details.fromName ?? null,
      senderAddress: args.current.details.from,
      subject: args.current.details.subject,
      sentAt,
      updatedAt: sentAt,
    };
    return responseDraft({
      row: sentRow,
      details: args.current.details,
      detailAvailable: true,
    });
  },
);

export const reviewGmailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly action: "read" | "trash";
      readonly review: ReviewedSend;
    },
    signal: AbortSignal,
  ) => {
    const loaded = await set(
      loadOwnedMailDraftAccess$,
      {
        ...args,
        requiredDraftConflictMessage:
          args.action === "trash"
            ? "Only an active draft can be moved to Trash."
            : undefined,
      },
      signal,
    );
    if (loaded.kind !== "ok") {
      return loaded;
    }
    const { row, access } = loaded;
    if (
      row.provider !== "gmail" ||
      !row.connectorId ||
      !canUseGmailMcp(access.connection) ||
      access.connection.connectorId !== row.connectorId ||
      row.messageId !== args.review.messageId ||
      unavailableForReview(row.status) ||
      !(
        row.boundConnectorSlug === "google-gmail-mcp" ||
        (await set(gmailReviewPolicy$, args, signal)).reviewed
      )
    ) {
      return {
        kind: "blocked" as const,
        ...(row.provider === "gmail" && row.messageId !== args.review.messageId
          ? { code: GMAIL_REVIEW_STALE_CODE }
          : {}),
        message: "Gmail review unavailable. Refresh this email.",
      };
    }
    if (args.action === "read") {
      return await set(loadMcpDetails$, { ...args, row, access }, signal);
    }
    const result = await set(
      trashReviewedGmail$,
      {
        ...args,
        kind: "gmail-reviewed-trash",
        connectorId: row.connectorId,
        draftId: row.draftId,
        threadId: row.threadId,
        chatThreadId: row.chatThreadId,
        accessToken: access.accessToken,
      },
      signal,
    );
    if (result.kind !== "trashed") {
      return result;
    }
    await set(
      publishMailDraftChangedSafely$,
      { orgId: args.orgId, userId: args.userId },
      row.id,
    );
    signal.throwIfAborted();
    return okResult(
      row.id,
      responseDraft({
        row: { ...row, status: "trashed", updatedAt: result.updatedAt },
        details: null,
        detailAvailable: false,
      }),
    );
  },
);

export const sendReviewedMailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly review: ReviewedSend;
    },
    signal: AbortSignal,
  ) => {
    const loaded = await set(
      loadOwnedMailDraftAccess$,
      {
        ...args,
        requiredDraftConflictMessage: "This draft is no longer available",
      },
      signal,
    );
    if (loaded.kind !== "ok") {
      return loaded;
    }
    const { row, access } = loaded;
    if (
      row.provider !== "gmail" ||
      !row.connectorId ||
      !canUseGmailMcp(access.connection) ||
      row.messageId !== args.review.messageId ||
      !(await set(gmailReviewPolicy$, args, signal)).reviewed
    ) {
      return {
        kind: "blocked" as const,
        message: "Review unavailable. Refresh the draft before sending.",
      };
    }
    const sent = await set(
      reviewedGmailSend$,
      {
        ...args,
        kind: "gmail-reviewed-send",
        threadId: row.threadId,
        draftId: row.draftId,
        connectorId: row.connectorId,
        chatThreadId: row.chatThreadId,
        accessToken: access.accessToken,
      },
      signal,
    );
    if (sent.kind !== "sent") {
      return sent;
    }
    const m = sent.message;
    const current: MailDraftValue = {
      draftId: row.draftId,
      messageId: row.messageId,
      threadId: row.threadId,
      details: {
        from: row.senderAddress,
        fromName: row.senderName ?? undefined,
        subject: m.subject ?? row.subject,
        to: m.toRecipients,
        cc: m.ccRecipients,
        bcc: m.bccRecipients,
        body: m.plaintextBody ?? "",
        bodyHtml: m.htmlBody,
        gmailReview: "ready",
        gmailAttachmentMetadata: gmailAttachmentMetadata(m),
        references: [],
        attachments: [],
      },
    };
    const draft = await set(
      markGmailSent$,
      {
        orgId: args.orgId,
        userId: args.userId,
        row,
        current,
        sent: { messageId: m.id, threadId: m.threadId },
      },
      signal,
    );
    return okResult(row.id, draft);
  },
);

export const sendMailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
    },
    signal: AbortSignal,
  ): Promise<MailDraftSendResult> => {
    const loaded = await set(
      loadOwnedMailDraftAccess$,
      {
        ...args,
        requiredDraftConflictMessage: "This mail draft can no longer be sent",
      },
      signal,
    );
    if (loaded.kind !== "ok") {
      return loaded;
    }
    const { row, access } = loaded;
    if (row.provider === "outlook") {
      const outlookResult = await set(
        sendOutlookDraft$,
        { row, access },
        signal,
      );
      signal.throwIfAborted();
      if (outlookResult.kind === "ok") {
        await set(
          publishMailDraftChangedSafely$,
          { orgId: args.orgId, userId: args.userId },
          row.id,
        );
        signal.throwIfAborted();
      }
      return outlookResult;
    }
    if (
      row.boundConnectorSlug === "google-gmail-mcp" ||
      (await set(gmailReviewPolicy$, args, signal)).reviewed
    ) {
      return {
        kind: "conflict",
        message: "Open the draft in Okou to review this Gmail send.",
      };
    }
    const gmail = await set(sendGmailDraftWithAccess$, { access, row }, signal);
    signal.throwIfAborted();
    if (gmail.kind === "reconnect") {
      return reconnectMailError(row.provider);
    }
    if (gmail.kind === "rate_limited") {
      return mailRateLimitedResult("gmail", gmail.retryAfterSeconds);
    }
    if (gmail.kind === "temporarily_rejected") {
      return {
        kind: "temporarily_rejected",
        message: GMAIL_TEMPORARILY_REJECTED_MESSAGE,
      };
    }
    if (gmail.kind === "rejected") {
      return gmail;
    }
    if (gmail.kind === "missing") {
      return okResult(
        row.id,
        await set(
          markDeletedAndPublish$,
          { orgId: args.orgId, userId: args.userId, row },
          signal,
        ),
      );
    }
    const sentDraft = await set(
      markGmailSent$,
      {
        orgId: args.orgId,
        userId: args.userId,
        row,
        current: gmail.current,
        sent: gmail.sent,
      },
      signal,
    );
    signal.throwIfAborted();
    return okResult(row.id, sentDraft);
  },
);

const GMAIL_SEND_QUEUE_PER_ACCOUNT_LIMIT = 5;
const GMAIL_SEND_QUEUE_GLOBAL_LIMIT = 25;

const queuedDraftIdRowSchema = object({
  mail_draft_id: string(),
});

const claimedQueueRowSchema = object({
  id: string(),
  mail_draft_id: string(),
  connector_id: string(),
  org_id: string(),
  user_id: string(),
});

const revertQueuedDraftStatus$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly nextStatus: "draft" | "deleted";
    },
  ): Promise<void> => {
    const updatedAt = nowDate();
    await set(writeDb$)
      .update(mailDrafts)
      .set({
        status: args.nextStatus,
        updatedAt,
      })
      .where(
        and(
          eq(mailDrafts.id, args.mailDraftId),
          eq(mailDrafts.status, "queued"),
        ),
      );
    await set(
      publishMailDraftChangedSafely$,
      { orgId: args.orgId, userId: args.userId },
      args.mailDraftId,
    );
  },
);

const sendBatchOutlookDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly row: MailDraftRow;
    },
    signal: AbortSignal,
  ): Promise<SendMailDraftBatchItem> => {
    const access = await set(
      accessForRow$,
      {
        snapshot: args.snapshot,
        orgId: args.orgId,
        userId: args.userId,
        row: args.row,
      },
      signal,
    );
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      return {
        mailDraftId: args.row.id,
        outcome: "failed",
        message: access.message,
      };
    }
    const settled = await settle(
      set(sendOutlookDraft$, { row: args.row, access }, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      L.warn("Batch Outlook draft send failed", {
        mailDraftId: args.row.id,
        error: settled.error,
      });
      return {
        mailDraftId: args.row.id,
        outcome: "failed",
        message:
          settled.error instanceof Error
            ? settled.error.message
            : "Failed to send Outlook draft",
      };
    }
    const outlookResult = settled.value;
    if (outlookResult.kind !== "ok") {
      return {
        mailDraftId: args.row.id,
        outcome: "failed",
        message: outlookResult.message,
      };
    }
    await set(
      publishMailDraftChangedSafely$,
      { orgId: args.orgId, userId: args.userId },
      args.row.id,
    );
    signal.throwIfAborted();
    const outcome =
      outlookResult.mailDraft.status === "sent"
        ? "sent"
        : outlookResult.mailDraft.status === "deleted"
          ? "deleted"
          : "sending";
    return {
      mailDraftId: args.row.id,
      outcome,
      mailDraft: outlookResult.mailDraft,
    };
  },
);

const sendBatchImmediateGmailDraft$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly row: MailDraftRow;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly item: SendMailDraftBatchItem;
    readonly blockConnectorMessage?: string;
  }> => {
    const access = await set(
      accessForRow$,
      {
        snapshot: args.snapshot,
        orgId: args.orgId,
        userId: args.userId,
        row: args.row,
      },
      signal,
    );
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      return {
        item: {
          mailDraftId: args.row.id,
          outcome: "failed",
          message: access.message,
        },
        blockConnectorMessage: access.message,
      };
    }
    const settled = await settle(
      set(sendGmailDraftWithAccess$, { access, row: args.row }, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      L.warn("Immediate Gmail draft send in batch failed", {
        mailDraftId: args.row.id,
        error: settled.error,
      });
      return {
        item: {
          mailDraftId: args.row.id,
          outcome: "failed",
          message:
            settled.error instanceof Error
              ? settled.error.message
              : "Failed to send Gmail draft",
        },
      };
    }
    const gmail = settled.value;
    if (gmail.kind === "ok") {
      const mailDraft = await set(
        markGmailSent$,
        {
          orgId: args.orgId,
          userId: args.userId,
          row: args.row,
          current: gmail.current,
          sent: gmail.sent,
        },
        signal,
      );
      signal.throwIfAborted();
      return {
        item: { mailDraftId: args.row.id, outcome: "sent", mailDraft },
      };
    }
    if (gmail.kind === "missing") {
      const mailDraft = await set(
        markDeletedAndPublish$,
        { orgId: args.orgId, userId: args.userId, row: args.row },
        signal,
      );
      return {
        item: { mailDraftId: args.row.id, outcome: "deleted", mailDraft },
      };
    }
    if (gmail.kind === "reconnect") {
      const message = reconnectMailError("gmail").message;
      return {
        item: { mailDraftId: args.row.id, outcome: "failed", message },
        blockConnectorMessage: message,
      };
    }
    if (gmail.kind === "rate_limited") {
      const limited = mailRateLimitedResult("gmail", gmail.retryAfterSeconds);
      return {
        item: {
          mailDraftId: args.row.id,
          outcome: "rate_limited",
          message: limited.message,
        },
      };
    }
    const message =
      gmail.kind === "temporarily_rejected"
        ? GMAIL_TEMPORARILY_REJECTED_MESSAGE
        : gmail.message;
    return {
      item: { mailDraftId: args.row.id, outcome: "failed", message },
    };
  },
);

const enqueueGmailDrafts$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly candidates: readonly MailDraftRow[];
    },
    signal: AbortSignal,
  ): Promise<ReadonlySet<string>> => {
    const candidateIds = args.candidates.map((candidate) => {
      return candidate.id;
    });
    const queuedAt = nowDate();
    const queuedRows = parseRawRows(
      queuedDraftIdRowSchema,
      await set(writeDb$).execute(sql`
        WITH ordered AS (
          SELECT id, ord
          FROM unnest(${sql.param(candidateIds)}::uuid[]) WITH ORDINALITY AS u(id, ord)
        ),
        updated AS (
          UPDATE ${mailDrafts} AS m
          SET status = 'queued', updated_at = ${queuedAt}
          FROM ordered AS o
          WHERE m.id = o.id
            AND m.provider = 'gmail'
            AND m.status = 'draft'
            AND m.connector_id IS NOT NULL
          RETURNING m.id, m.connector_id, o.ord
        ),
        enqueued AS (
          INSERT INTO ${gmailSendQueue} (
            id,
            mail_draft_id,
            connector_id,
            org_id,
            user_id,
            created_at
          )
          SELECT
            gen_random_uuid(),
            u.id,
            u.connector_id,
            ${args.orgId},
            ${args.userId},
            ${queuedAt}::timestamp + ((u.ord - 1) * interval '1 millisecond')
          FROM updated AS u
          ON CONFLICT (mail_draft_id) DO NOTHING
          RETURNING mail_draft_id
        )
        SELECT mail_draft_id FROM enqueued
      `),
    );
    signal.throwIfAborted();
    const queuedSet = new Set(
      queuedRows.map((entry) => {
        return entry.mail_draft_id.toLowerCase();
      }),
    );
    for (const candidate of args.candidates) {
      if (queuedSet.has(candidate.id.toLowerCase())) {
        await set(
          publishMailDraftChangedSafely$,
          { orgId: args.orgId, userId: args.userId },
          candidate.id,
        );
        signal.throwIfAborted();
      }
    }
    return queuedSet;
  },
);

const loadOwnedMailDraftsById$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftIds: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, MailDraftRow>> => {
    const storedRows: readonly StoredMailDraftRow[] = await set(writeDb$)
      .select(storedMailDraftColumns())
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(chatThreads.id, mailDrafts.chatThreadId))
      .where(
        and(
          inArray(mailDrafts.id, [...args.mailDraftIds]),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      );
    signal.throwIfAborted();
    const rowById = new Map<string, MailDraftRow>();
    for (const stored of storedRows) {
      const parsed = mailDraftRow(stored);
      if (parsed) {
        rowById.set(parsed.id.toLowerCase(), parsed);
      }
    }
    return rowById;
  },
);

export const reviewMailDraftMember$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly batch: OwnedMailDraftBatch;
      readonly gmailMcp: boolean;
      readonly mailDraftId: string;
    },
    signal: AbortSignal,
  ): Promise<{
    mailDraftId: string;
    draft: MailReviewDraft | null;
    failed?: true;
  }> => {
    const { orgId, userId, mailDraftId, batch } = args;
    const row = batch.members.get(mailDraftId);
    if (!row) {
      return { mailDraftId, draft: null };
    }
    const result = await settle(
      set(
        loadMailDraftDetails$,
        { orgId, userId, row, headersOnly: true, gmailMcp: args.gmailMcp },
        signal,
      ),
      signal,
    );
    if (result.ok && result.value.kind === "ok") {
      return {
        mailDraftId,
        draft: mailReviewDraftSchema.parse({
          ...result.value.mailDraft,
          gmailMessageId: result.value.mailDraft.gmailReview
            ? result.value.mailDraft.gmailMessageId
            : undefined,
        }),
      };
    }
    if (!result.ok) {
      L.warn("Mail review member read failed", {
        mailDraftId,
        error: result.error,
      });
    }
    return { mailDraftId, draft: null, failed: true };
  },
);

/**
 * Server-side batch send: sends the first Gmail draft per account immediately
 * (keeping single-email sends instant and validating token access up front),
 * then enqueues remaining Gmail drafts into `gmail_send_queue` in order.
 */
export const sendMailDrafts$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftIds: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<readonly SendMailDraftBatchItem[]> => {
    const uniqueIds = normalizedMailIds(args.mailDraftIds);
    if (uniqueIds.length === 0) {
      return [];
    }
    const rowById = await set(
      loadOwnedMailDraftsById$,
      { orgId: args.orgId, userId: args.userId, mailDraftIds: uniqueIds },
      signal,
    );

    const catalogByProvider = new Map<
      MailProvider,
      ConnectorRuntimeSelection
    >();
    const loadCatalog = async (
      provider: MailProvider,
    ): Promise<ConnectorRuntimeSelection> => {
      const existing = catalogByProvider.get(provider);
      if (existing) {
        return existing;
      }
      const loaded = await set(loadMailCatalog$, provider);
      signal.throwIfAborted();
      catalogByProvider.set(provider, loaded);
      return loaded;
    };

    const policy = await set(gmailReviewPolicy$, args, signal);
    const resultsById = new Map<string, SendMailDraftBatchItem>();
    const sentImmediateForConnector = new Set<string>();
    const blockedGmailConnectors = new Map<string, string>();
    const queuedCandidates: MailDraftRow[] = [];

    for (const id of uniqueIds) {
      const row = rowById.get(id);
      if (!row || row.status !== "draft") {
        resultsById.set(id, { mailDraftId: id, outcome: "skipped" });
        continue;
      }
      if (row.provider === "outlook") {
        const snapshot = await loadCatalog("outlook");
        signal.throwIfAborted();
        const outlookItem = await set(
          sendBatchOutlookDraft$,
          { orgId: args.orgId, userId: args.userId, snapshot, row },
          signal,
        );
        signal.throwIfAborted();
        resultsById.set(id, outlookItem);
        continue;
      }
      if (policy.reviewed || row.boundConnectorSlug === "google-gmail-mcp") {
        resultsById.set(id, {
          mailDraftId: id,
          outcome: "not_started",
          message: "Open the draft in Okou to review this Gmail send.",
        });
        continue;
      }
      const connectorId = row.connectorId;
      if (!connectorId) {
        resultsById.set(id, {
          mailDraftId: id,
          outcome: "failed",
          message: reconnectMailError("gmail").message,
        });
        continue;
      }
      const blockedMessage = blockedGmailConnectors.get(connectorId);
      if (blockedMessage) {
        resultsById.set(id, {
          mailDraftId: id,
          outcome: "not_started",
          message: blockedMessage,
        });
        continue;
      }
      if (!sentImmediateForConnector.has(connectorId)) {
        sentImmediateForConnector.add(connectorId);
        const snapshot = await loadCatalog("gmail");
        signal.throwIfAborted();
        const immediate = await set(
          sendBatchImmediateGmailDraft$,
          { orgId: args.orgId, userId: args.userId, snapshot, row },
          signal,
        );
        signal.throwIfAborted();
        if (immediate.blockConnectorMessage) {
          blockedGmailConnectors.set(
            connectorId,
            immediate.blockConnectorMessage,
          );
        }
        resultsById.set(id, immediate.item);
        continue;
      }
      queuedCandidates.push(row);
    }

    if (queuedCandidates.length > 0) {
      const queuedSet = await set(
        enqueueGmailDrafts$,
        {
          orgId: args.orgId,
          userId: args.userId,
          candidates: queuedCandidates,
        },
        signal,
      );
      for (const candidate of queuedCandidates) {
        const key = candidate.id.toLowerCase();
        resultsById.set(key, {
          mailDraftId: candidate.id,
          outcome: queuedSet.has(key) ? "queued" : "skipped",
        });
      }
    }

    return uniqueIds.map((id) => {
      return resultsById.get(id) ?? { mailDraftId: id, outcome: "skipped" };
    });
  },
);

export interface GmailSendQueueProcessSummary {
  readonly picked: number;
  readonly sent: number;
  readonly deleted: number;
  readonly failed: number;
  readonly skipped: number;
}

type ClaimedGmailQueueRow = zInfer<typeof claimedQueueRowSchema>;

const claimGmailSendQueueBatch$ = command(
  async (
    { set },
    args: {
      readonly perAccountLimit: number;
      readonly globalLimit: number;
    },
    signal: AbortSignal,
  ): Promise<readonly ClaimedGmailQueueRow[]> => {
    const claimed = parseRawRows(
      claimedQueueRowSchema,
      await set(writeDb$).execute(sql`
        WITH ranked AS (
          SELECT
            id,
            ROW_NUMBER() OVER (
              PARTITION BY connector_id
              ORDER BY created_at ASC, id ASC
            ) AS rn
          FROM ${gmailSendQueue}
        ),
        picked AS (
          SELECT q.id
          FROM ${gmailSendQueue} AS q
          INNER JOIN ranked AS r ON r.id = q.id
          WHERE r.rn <= ${args.perAccountLimit}
          ORDER BY q.created_at ASC, q.id ASC
          LIMIT ${args.globalLimit}
          FOR UPDATE OF q SKIP LOCKED
        ),
        deleted AS (
          DELETE FROM ${gmailSendQueue} AS q
          USING picked AS p
          WHERE q.id = p.id
          RETURNING q.id, q.mail_draft_id, q.connector_id, q.org_id, q.user_id, q.created_at
        )
        SELECT id, mail_draft_id, connector_id, org_id, user_id
        FROM deleted
        ORDER BY created_at ASC, id ASC
      `),
    );
    signal.throwIfAborted();
    return claimed;
  },
);

function normalizedMailIds(ids: readonly string[]) {
  return [
    ...new Set(
      ids.map((id) => {
        return id.toLowerCase();
      }),
    ),
  ];
}

const retireReviewedQueueItem$ = command(
  async ({ set }, item: ClaimedGmailQueueRow, signal: AbortSignal) => {
    const owner = { orgId: item.org_id, userId: item.user_id };
    if (!(await set(gmailReviewPolicy$, owner, signal)).reviewed) {
      return false;
    }
    await set(revertQueuedDraftStatus$, {
      ...owner,
      mailDraftId: item.mail_draft_id,
      nextStatus: "draft",
    });
    signal.throwIfAborted();
    return true;
  },
);
const processClaimedGmailQueueItem$ = command(
  async (
    { set },
    args: {
      readonly item: ClaimedGmailQueueRow;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly accessCache: Map<string, MailAccess | MailAccessFailure>;
    },
    signal: AbortSignal,
  ): Promise<"sent" | "deleted" | "failed" | "skipped"> => {
    const { item, snapshot, accessCache } = args;
    const row = await set(loadOwnedMailDraft$, {
      orgId: item.org_id,
      userId: item.user_id,
      mailDraftId: item.mail_draft_id,
    });
    signal.throwIfAborted();
    if (!row || row.provider !== "gmail" || row.status !== "queued") {
      return "skipped";
    }

    if (await set(retireReviewedQueueItem$, item, signal)) {
      return "skipped";
    }
    const cacheKey = `${item.org_id}:${item.user_id}:${item.connector_id}`;
    const access = await set(
      cachedMailAccess$,
      {
        cache: accessCache,
        cacheKey,
        snapshot,
        orgId: item.org_id,
        userId: item.user_id,
        row,
      },
      signal,
    );

    if (access.kind !== "ok") {
      L.warn("Queued Gmail draft skipped due to unavailable connector access", {
        mailDraftId: row.id,
        connectorId: item.connector_id,
        message: access.message,
      });
      await set(revertQueuedDraftStatus$, {
        orgId: item.org_id,
        userId: item.user_id,
        mailDraftId: row.id,
        nextStatus: "draft",
      });
      signal.throwIfAborted();
      return "failed";
    }

    const settled = await settle(
      set(
        sendGmailDraftWithAccess$,
        {
          access,
          row,
          retryTransient: false,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      L.warn("Queued Gmail draft send threw an error", {
        mailDraftId: row.id,
        connectorId: item.connector_id,
        error: settled.error,
      });
      await set(revertQueuedDraftStatus$, {
        orgId: item.org_id,
        userId: item.user_id,
        mailDraftId: row.id,
        nextStatus: "draft",
      });
      signal.throwIfAborted();
      return "failed";
    }
    const gmail = settled.value;
    if (gmail.kind === "ok") {
      await set(
        markGmailSent$,
        {
          orgId: item.org_id,
          userId: item.user_id,
          row,
          current: gmail.current,
          sent: gmail.sent,
        },
        signal,
      );
      signal.throwIfAborted();
      return "sent";
    }
    if (gmail.kind === "missing") {
      await set(revertQueuedDraftStatus$, {
        orgId: item.org_id,
        userId: item.user_id,
        mailDraftId: row.id,
        nextStatus: "deleted",
      });
      signal.throwIfAborted();
      return "deleted";
    }
    if (gmail.kind === "reconnect") {
      accessCache.set(cacheKey, {
        kind: "conflict",
        message: reconnectMailError("gmail").message,
        reconnectConnectionId: access.connection.connectorId,
      });
    }
    L.warn("Queued Gmail draft send did not succeed", {
      mailDraftId: row.id,
      connectorId: item.connector_id,
      kind: gmail.kind,
    });
    await set(revertQueuedDraftStatus$, {
      orgId: item.org_id,
      userId: item.user_id,
      mailDraftId: row.id,
      nextStatus: "draft",
    });
    signal.throwIfAborted();
    return "failed";
  },
);

/**
 * Picks up to `perAccountLimit` queued Gmail drafts per connector (capped at
 * `globalLimit` total), atomically deletes them from the queue, and sends them
 * serially with fire-and-forget semantics (no retries, no idempotency).
 */
export const processGmailSendQueue$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<GmailSendQueueProcessSummary> => {
    const claimed = await set(
      claimGmailSendQueueBatch$,
      {
        perAccountLimit: GMAIL_SEND_QUEUE_PER_ACCOUNT_LIMIT,
        globalLimit: GMAIL_SEND_QUEUE_GLOBAL_LIMIT,
      },
      signal,
    );
    if (claimed.length === 0) {
      return { picked: 0, sent: 0, deleted: 0, failed: 0, skipped: 0 };
    }

    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();

    const accessCache = new Map<string, MailAccess | MailAccessFailure>();
    const counts = { sent: 0, deleted: 0, failed: 0, skipped: 0 };

    for (const item of claimed) {
      signal.throwIfAborted();
      const outcome = await set(
        processClaimedGmailQueueItem$,
        { item, snapshot, accessCache },
        signal,
      );
      counts[outcome] += 1;
    }

    return {
      picked: claimed.length,
      ...counts,
    };
  },
);

const MAIL_BOUNCE_CHECK_LIMIT = 100;
// A run stops starting checks after this; the rest stay due for the next run.
const MAIL_BOUNCE_CHECK_BUDGET_MS = 40_000;

interface DueMailBounceCheck {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly sentAt: Date;
}

interface SentThreadBounces {
  /** Lowercase addresses from the sent email's To, Cc and Bcc. */
  readonly recipients: readonly string[];
  readonly bounces: readonly MailBounce[];
}

const gmailThreadMetadataSchema = object({
  messages: array(
    object({
      id: string(),
      labelIds: array(string()).default([]),
      internalDate: string(),
      payload: object({
        headers: array(object({ name: string(), value: string() })).default([]),
      }),
    }),
  ).default([]),
});

async function gmailGetThreadMetadata(
  args: {
    readonly access: MailAccess;
    readonly gmailThreadId: string;
  },
  signal: AbortSignal,
): Promise<zInfer<typeof gmailThreadMetadataSchema> | null> {
  const url = new URL(
    `${GMAIL_API_BASE}/threads/${encodeURIComponent(args.gmailThreadId)}`,
  );
  url.searchParams.set("format", "metadata");
  for (const header of [
    "Content-Type",
    "To",
    "Cc",
    "Bcc",
    "Message-ID",
    "In-Reply-To",
    "References",
  ]) {
    url.searchParams.append("metadataHeaders", header);
  }
  return await gmailGetResource(
    {
      access: args.access,
      url,
      schema: gmailThreadMetadataSchema,
      errorSummary: "Failed to read sent Gmail thread",
    },
    signal,
  );
}

function findDeliveryStatusPart(
  part: GmailMessagePart,
): GmailMessagePart | null {
  return findGmailPart(part, (candidate) => {
    const mimeType = candidate.mimeType.toLowerCase();
    return (
      mimeType === "message/delivery-status" ||
      mimeType === "message/global-delivery-status"
    );
  });
}

async function deliveryStatusText(
  args: {
    readonly access: MailAccess;
    readonly gmailMessageId: string;
    readonly part: GmailMessagePart;
  },
  signal: AbortSignal,
): Promise<string> {
  const attachmentId = args.part.body.attachmentId;
  const attachment =
    !args.part.body.data && attachmentId
      ? await gmailGetAttachment({ ...args, attachmentId }, signal)
      : null;
  const body = attachment
    ? Buffer.from(attachment).toString("utf8")
    : (decodedPartBody(args.part) ?? "");
  // A MIME parser may lift the first status block into the part's headers.
  const lifted = args.part.headers
    .map((header) => {
      return `${header.name}: ${header.value}`;
    })
    .join("\n");
  const texts = [`${lifted}\n\n${body}`];
  // Gmail may expose the status body as child text/plain parts.
  for (const part of args.part.parts ?? []) {
    const text = await deliveryStatusText({ ...args, part }, signal);
    signal.throwIfAborted();
    texts.push(text);
  }
  return texts.join("\n\n");
}

/**
 * Reads the delivery status notifications in the sent email's thread that
 * report on it by its Message-ID, so a bounce of another email in the same
 * conversation is not attributed to it. Only recipients of the sent email are
 * reported. Null means the thread or the sent message no longer exists.
 */
async function gmailSentThreadBounces(
  args: {
    readonly access: MailAccess;
    readonly gmailThreadId: string;
    readonly sentMessageId: string;
  },
  signal: AbortSignal,
): Promise<SentThreadBounces | null> {
  const thread = await gmailGetThreadMetadata(args, signal);
  signal.throwIfAborted();
  const sent = thread?.messages.find((message) => {
    return message.id === args.sentMessageId;
  });
  if (!thread || !sent) {
    return null;
  }
  const sentHeaderId = messageIdOf(headerValue(sent.payload, "Message-ID"));
  if (!sentHeaderId) {
    throw new Error(
      `Sent Gmail message ${args.sentMessageId} has no Message-ID header`,
    );
  }
  const recipients = new Map(
    ["To", "Cc", "Bcc"]
      .flatMap((name) => {
        return parseAddressList(headerValue(sent.payload, name));
      })
      .map((address) => {
        return [address.toLowerCase(), address] as const;
      }),
  );
  const bounces: MailBounce[] = [];
  for (const message of thread.messages) {
    if (
      message.labelIds.includes("SENT") ||
      message.labelIds.includes("DRAFT") ||
      !isDeliveryStatusReport(headerValue(message.payload, "Content-Type"))
    ) {
      continue;
    }
    const report = await gmailGetMessageResource(
      { access: args.access, gmailMessageId: message.id },
      signal,
    );
    signal.throwIfAborted();
    const part = report ? findDeliveryStatusPart(report.payload) : null;
    if (!part) {
      continue;
    }
    const text = await deliveryStatusText(
      { access: args.access, gmailMessageId: message.id, part },
      signal,
    );
    signal.throwIfAborted();
    // A later email in the thread can go to the same recipient and bounce.
    const reported = reportedMessageIds({
      inReplyTo: headerValue(message.payload, "In-Reply-To"),
      references: headerValue(message.payload, "References"),
      deliveryStatus: text,
    });
    if (!reported.includes(sentHeaderId)) {
      continue;
    }
    for (const failure of failedDeliveryStatusRecipients(text)) {
      const recipient = failure.recipients
        .map((address) => {
          return recipients.get(address.toLowerCase());
        })
        .find((address) => {
          return address !== undefined;
        });
      if (recipient) {
        bounces.push({
          recipient,
          reason: failure.reason,
          bouncedAt: new Date(Number(message.internalDate)).toISOString(),
        });
      }
    }
  }
  return { recipients: [...recipients.keys()], bounces };
}

const loadDueMailBounceChecks$ = command(
  async (
    { set },
    currentTime: Date,
    signal: AbortSignal,
  ): Promise<readonly DueMailBounceCheck[]> => {
    const due = await set(writeDb$)
      .select({
        id: mailDrafts.id,
        orgId: chatThreads.orgId,
        userId: chatThreads.userId,
        sentAt: mailDrafts.sentAt,
      })
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(chatThreads.id, mailDrafts.chatThreadId))
      .where(
        and(
          eq(mailDrafts.status, "sent"),
          lte(mailDrafts.bounceCheckAt, currentTime),
        ),
      )
      .orderBy(asc(mailDrafts.bounceCheckAt), asc(mailDrafts.id))
      .limit(MAIL_BOUNCE_CHECK_LIMIT);
    signal.throwIfAborted();
    return due.map((item) => {
      // markGmailSent$ schedules the first check in the update that sets sentAt.
      if (!item.sentAt) {
        throw new Error(
          `Mail draft ${item.id} has a bounce check but no sentAt`,
        );
      }
      return { ...item, sentAt: item.sentAt };
    });
  },
);

/**
 * Moves a due check to the next scheduled time. Only the run whose update
 * still finds the check due performs it, so overlapping runs never read the
 * same email twice and nothing waits on another run.
 */
const claimMailBounceCheck$ = command(
  async (
    { set },
    args: { readonly item: DueMailBounceCheck; readonly currentTime: Date },
    signal: AbortSignal,
  ): Promise<{ readonly row: MailDraftRow | null } | null> => {
    const db = set(writeDb$);
    const [claimed] = await db
      .update(mailDrafts)
      .set({
        bounceCheckAt: nextMailBounceCheckAt(
          args.item.sentAt,
          args.currentTime,
        ),
      })
      .where(
        and(
          eq(mailDrafts.id, args.item.id),
          eq(mailDrafts.status, "sent"),
          lte(mailDrafts.bounceCheckAt, args.currentTime),
        ),
      )
      .returning({
        ...storedMailDraftColumns(mailDrafts.chatThreadId),
        hasThread: sql`${exists(
          db
            .select({ id: chatThreads.id })
            .from(chatThreads)
            .where(
              and(
                eq(chatThreads.id, mailDrafts.chatThreadId),
                eq(chatThreads.userId, args.item.userId),
                eq(chatThreads.orgId, args.item.orgId),
              ),
            ),
        )}`
          .mapWith(pgBooleanDecoder)
          .as("has_thread"),
      });
    signal.throwIfAborted();
    if (!claimed) {
      return null;
    }
    return { row: claimed.hasThread ? mailDraftRow(claimed) : null };
  },
);

// Checking the grant never reads a thread, claims a check, or resends mail.
// The existing scheduler remains the only consumer of bounce-check access.
export const gmailBounceAccess$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly mailDraftId: string;
      readonly sentMessageId: string;
      readonly authorizedConnectionId?: string;
    },
    signal: AbortSignal,
  ): Promise<GmailBounceAccess | null> => {
    const {
      orgId,
      userId,
      mailDraftId,
      sentMessageId,
      authorizedConnectionId,
    } = args;
    const policy = await set(gmailReviewPolicy$, { orgId, userId }, signal);
    signal.throwIfAborted();
    if (!policy.reviewed) {
      return null;
    }
    const row = await set(loadOwnedMailDraft$, {
      orgId,
      userId,
      mailDraftId,
      pendingBounceMessageId: sentMessageId,
    });
    signal.throwIfAborted();
    // A partial bounce keeps bounceCheckAt set. The scheduler clears it
    // when all recipients have bounced or the last check has been claimed.
    if (
      !row?.connectorId ||
      !row.sentAt ||
      !nextMailBounceCheckAt(row.sentAt, nowDate())
    ) {
      return null;
    }
    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();
    const source = await set(connectionForRow$, {
      orgId,
      userId,
      snapshot,
      row,
    });
    signal.throwIfAborted();
    if (!source) {
      return null;
    }
    const result = await set(
      gmailRestAccount$,
      { orgId, userId, snapshot, source, purpose: "bounce" },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "ok") {
      if (
        authorizedConnectionId &&
        result.connection.connectorId !== authorizedConnectionId
      ) {
        return null;
      }
      return { kind: "ready" } as const;
    }
    return result.kind === "connect" && !authorizedConnectionId ? result : null;
  },
);

const stopMailBounceChecks$ = command(
  async ({ set }, mailDraftId: string, signal: AbortSignal) => {
    await set(writeDb$)
      .update(mailDrafts)
      .set({ bounceCheckAt: null })
      .where(eq(mailDrafts.id, mailDraftId));
    signal.throwIfAborted();
  },
);

const writeMailBounces$ = command(
  async (
    { set },
    args: {
      readonly mailDraftId: string;
      readonly bounces: MailBounce[];
      readonly lastCheck: boolean;
    },
    signal: AbortSignal,
  ) => {
    await set(writeDb$)
      .update(mailDrafts)
      .set({
        bounces: args.bounces,
        updatedAt: nowDate(),
        ...(args.lastCheck ? { bounceCheckAt: null } : {}),
      })
      .where(eq(mailDrafts.id, args.mailDraftId));
    signal.throwIfAborted();
  },
);

type MailBounceCheckOutcome = "checked" | "bounced" | "skipped" | "failed";

/**
 * Runs one claimed check. The next check is already scheduled, so a failed
 * read waits for it instead of retrying.
 */
const checkMailDraftBounces$ = command(
  async (
    { set },
    args: {
      readonly item: DueMailBounceCheck;
      readonly claimedRow: MailDraftRow | null;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly accessCache: Map<string, MailAccess | MailAccessFailure>;
    },
    signal: AbortSignal,
  ): Promise<MailBounceCheckOutcome> => {
    const { item, accessCache, claimedRow: row } = args;
    signal.throwIfAborted();
    // The chat thread was deleted with its emails.
    if (!row) {
      await set(stopMailBounceChecks$, item.id, signal);
      return "skipped";
    }
    // Only markGmailSent$ schedules checks, and a sent email stays sent.
    if (
      row.provider !== "gmail" ||
      row.status !== "sent" ||
      !row.sentMessageId
    ) {
      throw new Error(
        `Mail draft ${row.id} has a bounce check but is not a sent Gmail email`,
      );
    }

    const cacheKey = `${item.orgId}:${item.userId}:${mailAccountKey(row)}`;
    const access = await set(
      cachedMailAccess$,
      {
        cache: accessCache,
        gmailRead: "bounce",
        cacheKey,
        snapshot: args.snapshot,
        orgId: item.orgId,
        userId: item.userId,
        row,
      },
      signal,
    );
    if (access.kind !== "ok") {
      return access.gmailReadUnavailable ? "skipped" : "failed";
    }

    const found = await settle(
      gmailSentThreadBounces(
        {
          access,
          gmailThreadId: row.threadId,
          sentMessageId: row.sentMessageId,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!found.ok) {
      if (found.error instanceof GmailAuthorizationError) {
        accessCache.set(cacheKey, {
          kind: "conflict",
          message: reconnectMailError("gmail").message,
          reconnectConnectionId: access.connection.connectorId,
        });
      }
      L.warn("Gmail bounce check failed", {
        mailDraftId: row.id,
        connectorId: access.connection.connectorId,
        error: found.error,
      });
      return "failed";
    }
    if (found.value === null) {
      await set(stopMailBounceChecks$, row.id, signal);
      return "skipped";
    }

    const bounces = mergeMailBounces(row.bounces ?? [], found.value.bounces);
    if (!bounces) {
      return "checked";
    }
    await set(
      writeMailBounces$,
      {
        mailDraftId: row.id,
        bounces,
        // Once every recipient has bounced, later checks cannot find more.
        lastCheck: everyRecipientBounced(found.value.recipients, bounces),
      },
      signal,
    );
    await set(
      publishMailDraftChangedSafely$,
      { orgId: item.orgId, userId: item.userId },
      row.id,
    );
    signal.throwIfAborted();
    return "bounced";
  },
);

export interface MailBounceCheckSummary {
  readonly due: number;
  readonly checked: number;
  readonly bounced: number;
  readonly skipped: number;
  readonly failed: number;
}

/**
 * Reads the sent thread of each Gmail email whose bounce check is due. Checks
 * not started within the time budget stay due for the next run.
 */
export const processMailBounceChecks$ = command(
  async ({ set }, signal: AbortSignal): Promise<MailBounceCheckSummary> => {
    const currentTime = nowDate();
    const due = await set(loadDueMailBounceChecks$, currentTime, signal);
    const counts = { checked: 0, bounced: 0, skipped: 0, failed: 0 };
    if (due.length === 0) {
      return { due: 0, ...counts };
    }
    const snapshot = await set(loadMailCatalog$, "gmail");
    signal.throwIfAborted();
    const accessCache = new Map<string, MailAccess | MailAccessFailure>();
    for (const item of due) {
      if (
        nowDate().getTime() - currentTime.getTime() >=
        MAIL_BOUNCE_CHECK_BUDGET_MS
      ) {
        break;
      }
      const claimed = await set(
        claimMailBounceCheck$,
        { item, currentTime },
        signal,
      );
      signal.throwIfAborted();
      if (!claimed) {
        continue;
      }
      const outcome = await set(
        checkMailDraftBounces$,
        { item, claimedRow: claimed.row, snapshot, accessCache },
        signal,
      );
      counts[outcome] += 1;
    }
    return { due: due.length, ...counts };
  },
);
