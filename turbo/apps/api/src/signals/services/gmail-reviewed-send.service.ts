import { randomUUID } from "node:crypto";
import { safeSync, settle } from "../utils";
import { command } from "ccstate";
import { HttpStatusError } from "@okouai/connectors/accept";
import { and, desc, eq, gt, sql } from "drizzle-orm";
import {
  array,
  email,
  literal,
  object,
  string,
  tuple,
  type infer as zInfer,
} from "zod";
import { callGmailMcp } from "./gmail-mcp";
import { decodedResult, workspacePromptSchema } from "./google-workspace-mcp";
import {
  gmailResponseRequiresReconnect,
  isGmailReadTimeout,
} from "./gmail-error";
import { mailDrafts } from "@okouai/db/schema/mail-draft";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { workspaceMcpOnly } from "./google-workspace-access";
import type { ReviewedSend } from "@okouai/api-contracts/contracts/mail";
import {
  GMAIL_DRAFT_UNVERIFIED_CODE,
  GMAIL_REVIEW_STALE_CODE,
} from "@okouai/api-contracts/validators/mail";
import {
  mcpElicitationPayloadSchema,
  mcpElicitationFieldOptions,
  isSingleSelectEnumField,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  encryptPersistentSecretValue,
  decryptPersistentSecretValue,
} from "./crypto.utils";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
interface Review extends Owner {
  readonly kind:
    | "gmail-reviewed-send"
    | "gmail-reviewed-trash"
    | "gmail-read-draft"
    | "gmail-read-sent";
  readonly mailDraftId: string;
  readonly draftId: string;
  readonly chatThreadId: string;
  readonly connectorId: string;
  readonly accessToken: string;
  readonly review: ReviewedSend;
}
export const gmailReviewPolicy$ = command(
  async ({ set }, owner: Owner, signal: AbortSignal) => {
    const features = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    return { reviewed: workspaceMcpOnly(features) };
  },
);

const replaySchema = object({
  requestState: string(),
  inputResponses: object({
    approval_choice: object({
      action: literal("accept"),
      content: object({ approval_choice: string() }),
    }),
  }),
});
const pendingSchema = object({
  tool: literal(["get_draft", "send_message", "get_message", "trash_message"]),
  payload: mcpElicitationPayloadSchema,
  priorSend: replaySchema.optional(),
  priorTrash: replaySchema.optional(),
  kind: literal([
    "gmail-reviewed-send",
    "gmail-reviewed-trash",
    "gmail-read-draft",
    "gmail-read-sent",
  ]),
  mailDraftId: string(),
  draftId: string(),
  messageId: string(),
  state: string(),
  choices: array(string()),
});
const messageSchema = object({
  attachments: array(
    object({
      id: string().optional(),
      filename: string().optional(),
      mimeType: string().optional(),
      partId: string().optional(),
    }),
  ).optional(),
  attachmentIds: array(string()).optional(),
  id: string().min(1),
  threadId: string().min(1),
  sender: string().optional(),
  subject: string().optional(),
  toRecipients: array(string()).default([]),
  ccRecipients: array(string()).default([]),
  bccRecipients: array(string()).default([]),
  plaintextBody: string().optional(),
  htmlBody: string().optional(),
});
export type GmailMcpMessage = zInfer<typeof messageSchema>;

// Google can return only attachment IDs. Keep unknown names unknown and
// never synthesize a downloadable MIME part or size from the message body.
export function gmailAttachmentMetadata(message: GmailMcpMessage) {
  if (message.attachmentIds === undefined) {
    return message.attachments;
  }
  const metadata = message.attachments ?? [];
  const known = new Set(
    metadata.map((attachment) => {
      return attachment.id;
    }),
  );
  return [
    ...metadata,
    ...message.attachmentIds
      .filter((id) => {
        return !known.has(id);
      })
      .map((id) => {
        return { id };
      }),
  ];
}

const stale = {
  kind: "blocked",
  code: GMAIL_REVIEW_STALE_CODE,
  message:
    "This review expired or the message changed. Refresh it before continuing.",
} as const;

const unverified = {
  kind: "blocked",
  code: GMAIL_DRAFT_UNVERIFIED_CODE,
  message: "Gmail could not verify the draft. Review it in Gmail.",
} as const;

function callGmail(
  args: Pick<Review, "draftId" | "accessToken">,
  name: "get_draft" | "send_message",
  replay: object,
  signal: AbortSignal,
  messageFormat: "METADATA_ONLY" | "MINIMAL" | "RAW" = "METADATA_ONLY",
) {
  return callGmailMcp(
    args.accessToken,
    name,
    {
      draftId: args.draftId,
      ...(name === "get_draft" ? { messageFormat } : {}),
    },
    replay,
    signal,
  );
}

export function gmailLinkConflict(reason: string) {
  return {
    kind: "conflict" as const,
    message: `${reason} Ask the user to review it in Gmail. Do not recreate the draft or retry via REST.`,
  };
}

// Linking persists only the draft identity and display metadata. Never treat
// an approval challenge, another draft or a missing revision as a valid link.
export async function readGmailLinkMetadata(
  args: Pick<Review, "draftId" | "accessToken">,
  signal: AbortSignal,
) {
  const result = await callGmail(args, "get_draft", {}, signal, "MINIMAL");
  signal.throwIfAborted();
  if (
    result.resultType === "input_required" ||
    result.inputRequests !== undefined
  ) {
    return gmailLinkConflict("Gmail requires approval to read this draft.");
  }
  if (result.isError === true) {
    return gmailLinkConflict(
      "Gmail reported an error while reading this draft.",
    );
  }
  const draft = object({
    id: literal(args.draftId),
    messageId: string().trim().min(1),
    threadId: string().trim().min(1),
    sender: string().optional(),
    subject: string().default(""),
  }).safeParse(decodedResult(result));
  return draft.success
    ? draft.data
    : gmailLinkConflict(
        "Gmail returned incomplete or mismatched draft metadata.",
      );
}

function activeReview(args: Review) {
  return and(
    eq(mcpElicitations.userId, args.userId),
    eq(mcpElicitations.orgId, args.orgId),
    eq(mcpElicitations.chatThreadId, args.chatThreadId),
    eq(mcpElicitations.connectionId, args.connectorId),
    gt(mcpElicitations.expiresAt, nowDate()),
  );
}

// Only an explicit review action can restore a pending prompt. Never replay
// approval on page load or expose Google's continuation state to the browser.
const restoreApproval$ = command(
  async ({ set }, args: Review, signal: AbortSignal) => {
    const rows = await set(writeDb$)
      .select()
      .from(mcpElicitations)
      .where(
        and(
          activeReview(args),
          // The UUID version nibble starts the third group. Exclude forward
          // receipts and forms (v5) before limiting the draft review window.
          sql`substring(${mcpElicitations.id}::text from 15 for 1) <> '5'`,
        ),
      )
      .orderBy(desc(mcpElicitations.expiresAt))
      .limit(20);
    signal.throwIfAborted();
    for (const row of rows) {
      const parsed = pendingSchema.safeParse(
        JSON.parse(
          await decryptPersistentSecretValue(row.encryptedInvocation, args),
        ),
      );
      signal.throwIfAborted();
      if (!parsed.success) {
        continue;
      }
      const p = parsed.data;
      if (
        p.kind === args.kind &&
        p.mailDraftId === args.mailDraftId &&
        p.draftId === args.draftId &&
        p.messageId === args.review.messageId
      ) {
        return {
          kind: "approval" as const,
          approval: { requestId: row.id, payload: p.payload },
        };
      }
    }
    return null;
  },
);

const consumeAnswer$ = command(
  async ({ set }, args: Review, signal: AbortSignal) => {
    const answer = args.review.answer;
    if (!answer) {
      return { read: {}, write: {} };
    }
    const [stored] = await set(writeDb$)
      .select()
      .from(mcpElicitations)
      .where(and(eq(mcpElicitations.id, answer.requestId), activeReview(args)));
    signal.throwIfAborted();
    if (!stored) {
      return null;
    }
    const parsed = pendingSchema.safeParse(
      JSON.parse(
        await decryptPersistentSecretValue(stored.encryptedInvocation, args),
      ),
    );
    signal.throwIfAborted();
    if (!parsed.success) {
      return null;
    }
    const p = parsed.data;
    if (
      p.kind !== args.kind ||
      p.mailDraftId !== args.mailDraftId ||
      p.draftId !== args.draftId ||
      p.messageId !== args.review.messageId ||
      !p.choices.includes(answer.choice)
    ) {
      return null;
    }
    const [consumed] = await set(writeDb$)
      .delete(mcpElicitations)
      .where(
        and(
          eq(mcpElicitations.id, stored.id),
          eq(mcpElicitations.encryptedInvocation, stored.encryptedInvocation),
          gt(mcpElicitations.expiresAt, nowDate()),
        ),
      )
      .returning({ id: mcpElicitations.id });
    signal.throwIfAborted();
    if (!consumed) {
      return null;
    }
    const replay = replaySchema.parse({
      requestState: p.state,
      inputResponses: {
        approval_choice: {
          action: "accept",
          content: { approval_choice: answer.choice },
        },
      },
    });
    return p.tool === "get_draft" || p.tool === "get_message"
      ? {
          read: replay,
          write: p.priorSend ?? p.priorTrash ?? {},
          expiresAt: stored.expiresAt,
        }
      : { read: {}, write: replay, expiresAt: stored.expiresAt };
  },
);

const saveApproval$ = command(
  async (
    { set },
    args: Review,
    challenge: {
      result: unknown;
      tool: "get_draft" | "send_message" | "get_message" | "trash_message";
      priorWrite?: object;
      expiresAt?: Date;
    },
    signal: AbortSignal,
  ) => {
    // An unusable preflight prompt gives us no draft revision to compare.
    const invalidPrompt =
      args.kind === "gmail-reviewed-trash" && challenge.tool === "get_draft"
        ? unverified
        : stale;
    const request = workspacePromptSchema.safeParse(challenge.result).data;
    if (!request) {
      return invalidPrompt;
    }
    const params = request.inputRequests.approval_choice.params;
    const payload = mcpElicitationPayloadSchema.safeParse({
      v: 1,
      source: "gmail",
      message: params.message,
      requestedSchema: params.requestedSchema,
    }).data;
    if (!payload?.requestedSchema.required?.includes("approval_choice")) {
      return invalidPrompt;
    }
    const properties = payload.requestedSchema.properties;
    const field = properties.approval_choice;
    if (
      !field ||
      Object.keys(properties).length !== 1 ||
      !isSingleSelectEnumField(field)
    ) {
      return invalidPrompt;
    }
    const choices =
      mcpElicitationFieldOptions(field)?.map((option) => {
        return option.value;
      }) ?? [];
    if (
      !choices.includes("ALLOW_ONCE") ||
      !choices.includes("DENY_ONCE") ||
      (challenge.tool === "trash_message" && choices.length !== 2) ||
      choices.some((value) => {
        return !/^(?:(?:ALLOW|DENY)_ONCE|ALLOW_(?:AUDIENCE|RESOURCE|OWNER|TOOL)_ALWAYS)$/u.test(
          value,
        );
      })
    ) {
      return invalidPrompt;
    }
    const requestId = randomUUID();
    const encryptedInvocation = await encryptPersistentSecretValue(
      JSON.stringify(
        pendingSchema.parse({
          kind: args.kind,
          tool: challenge.tool,
          payload,
          priorSend:
            args.kind === "gmail-reviewed-send"
              ? challenge.priorWrite
              : undefined,
          priorTrash:
            args.kind === "gmail-reviewed-trash"
              ? challenge.priorWrite
              : undefined,
          mailDraftId: args.mailDraftId,
          draftId: args.draftId,
          messageId: args.review.messageId,
          state: request.requestState,
          choices,
        }),
      ),
      args,
      signal,
    );
    await set(writeDb$)
      .insert(mcpElicitations)
      .values({
        id: requestId,
        userId: args.userId,
        orgId: args.orgId,
        chatThreadId: args.chatThreadId,
        connectionId: args.connectorId,
        encryptedInvocation,
        // A separate read grant cannot extend the original trash confirmation.
        expiresAt:
          challenge.expiresAt ?? new Date(nowDate().getTime() + 600_000),
      });
    signal.throwIfAborted();
    return { kind: "approval" as const, approval: { requestId, payload } };
  },
);

interface WriteReview extends Review {
  readonly kind: "gmail-reviewed-send" | "gmail-reviewed-trash";
  readonly threadId: string;
}

function isCompleteRead(result: Record<string, unknown>) {
  return (
    result.inputRequests === undefined &&
    result.requestState === undefined &&
    (result.resultType === undefined || result.resultType === "complete")
  );
}

// Gmail only returns RAW for simple body-only drafts. A failed read can
// also mean an inline image or a large body, so it proves nothing either way.
export async function isBodyOnlyGmailDraft(
  args: Pick<Review, "accessToken" | "draftId"> & {
    readonly threadId: string;
    readonly messageId: string;
  },
  signal: AbortSignal,
) {
  const check = await settle(
    callGmail(
      args,
      "get_draft",
      {},
      AbortSignal.any([signal, AbortSignal.timeout(1500)]),
      "RAW",
    ),
    signal,
  );
  if (!check.ok || !isCompleteRead(check.value)) {
    return false;
  }
  const proof = safeSync(() => {
    return object({
      id: literal(args.draftId),
      threadId: literal(args.threadId),
      messageId: literal(args.messageId),
      raw: string().trim().min(1),
      attachments: tuple([]).optional(),
      attachmentIds: tuple([]).optional(),
    }).parse(decodedResult(check.value));
  });
  return !("error" in proof);
}

function reviewedDraftBlock(
  args: WriteReview,
  result: Record<string, unknown>,
) {
  const current = safeSync(() => {
    return object({
      id: string().min(1),
      messageId: string().min(1),
      threadId:
        args.kind === "gmail-reviewed-trash"
          ? string().min(1)
          : string().optional(),
      labelIds: array(string()).optional(),
    }).parse(decodedResult(result));
  });
  if ("error" in current || !isCompleteRead(result)) {
    return args.kind === "gmail-reviewed-trash" ? unverified : stale;
  }
  const { id, messageId, threadId, labelIds } = current.ok;
  if (
    id !== args.draftId ||
    messageId !== args.review.messageId ||
    (args.kind === "gmail-reviewed-trash" &&
      (threadId !== args.threadId ||
        (labelIds &&
          (!labelIds.includes("DRAFT") || labelIds.includes("TRASH")))))
  ) {
    return stale;
  }
  return null;
}

const verifyReview$ = command(
  async ({ set }, args: WriteReview, signal: AbortSignal) => {
    if (!args.review.answer) {
      const existing = await set(restoreApproval$, args, signal);
      if (existing) {
        return existing;
      }
    }
    const replay = await set(consumeAnswer$, args, signal);
    if (!replay) {
      return stale;
    }
    const denied = args.review.answer?.choice === "DENY_ONCE";
    // A denial ends the exact paused call. It never needs a fresh read grant.
    if (
      args.kind === "gmail-reviewed-trash" &&
      denied &&
      !("requestState" in replay.read)
    ) {
      await settle(
        callGmailMcp(
          args.accessToken,
          "trash_message",
          { messageId: args.review.messageId },
          replay.write,
          signal,
        ),
        signal,
      );
      signal.throwIfAborted();
      return { kind: "declined" as const };
    }
    const [snapshot] = await Promise.allSettled([
      callGmail(args, "get_draft", replay.read, signal),
    ]);
    signal.throwIfAborted();
    if (denied && "requestState" in replay.read) {
      return { kind: "declined" as const };
    }
    if (
      snapshot.status === "fulfilled" &&
      snapshot.value.resultType === "input_required" &&
      !snapshot.value.isError
    ) {
      if (denied) {
        return { kind: "declined" as const };
      }
      return await set(
        saveApproval$,
        args,
        {
          result: snapshot.value,
          tool: "get_draft",
          priorWrite: "requestState" in replay.write ? replay.write : undefined,
          expiresAt:
            args.kind === "gmail-reviewed-trash" ? replay.expiresAt : undefined,
        },
        signal,
      );
    }
    if (snapshot.status === "rejected" || snapshot.value.isError === true) {
      return unverified;
    }
    const block = reviewedDraftBlock(args, snapshot.value);
    if (block) {
      return block;
    }
    return { kind: "verified" as const, write: replay.write };
  },
);

// Claim before dispatch. An ambiguous write stays in sending and is never replayed.
export const reviewedGmailSend$ = command(
  async (
    { set },
    args: WriteReview & { kind: "gmail-reviewed-send" },
    signal: AbortSignal,
  ) => {
    const replay = await set(verifyReview$, args, signal);
    if (replay.kind !== "verified") {
      return replay;
    }
    const db = set(writeDb$);
    const [claimed] = await db
      .update(mailDrafts)
      .set({ status: "sending", updatedAt: nowDate() })
      .where(
        and(
          eq(mailDrafts.id, args.mailDraftId),
          eq(mailDrafts.status, "draft"),
          eq(mailDrafts.connectorId, args.connectorId),
          eq(mailDrafts.gmailDraftId, args.draftId),
          eq(mailDrafts.gmailMessageId, args.review.messageId),
        ),
      )
      .returning({ id: mailDrafts.id });
    signal.throwIfAborted();
    if (!claimed) {
      return stale;
    }
    const result = await callGmail(args, "send_message", replay.write, signal);
    if (
      result.resultType === "input_required" ||
      result.isError === true ||
      args.review.answer?.choice === "DENY_ONCE"
    ) {
      await db
        .update(mailDrafts)
        .set({ status: "draft", updatedAt: nowDate() })
        .where(
          and(
            eq(mailDrafts.id, args.mailDraftId),
            eq(mailDrafts.status, "sending"),
          ),
        );
      signal.throwIfAborted();
      if (args.review.answer?.choice === "DENY_ONCE") {
        return { kind: "declined" as const };
      }
      if (result.resultType === "input_required") {
        return await set(
          saveApproval$,
          args,
          { result, tool: "send_message" },
          signal,
        );
      }
      return {
        kind: "blocked" as const,
        message: "Gmail rejected this send. Review the draft in Gmail.",
      };
    }
    return {
      kind: "sent" as const,
      message: messageSchema.parse(decodedResult(result)),
    };
  },
);

const readFailure = {
  kind: "blocked",
  message: "Gmail could not provide this email. Check access in Gmail.",
} as const;

// Gmail reports these lookup misses as a single MCP text error without a
// status code. An HTTP 404 refers to the MCP endpoint, not the linked draft.
const previewErrorContent = tuple([
  object({ type: literal("text"), text: string() }),
]);

interface PreviewReview extends Review {
  readonly kind: "gmail-read-draft" | "gmail-read-sent";
  readonly headersOnly: boolean;
  readonly threadId: string;
}

function decodePreview(args: PreviewReview, result: Record<string, unknown>) {
  const sent = args.kind === "gmail-read-sent";
  if (!isCompleteRead(result)) {
    return readFailure;
  }
  if (result.isError === true) {
    const missingText = sent
      ? "Requested entity was not found."
      : "The requested draft could not be found.";
    return result.structuredContent === undefined &&
      previewErrorContent.safeParse(result.content).data?.[0].text ===
        missingText
      ? { ...readFailure, reason: "missing" as const }
      : readFailure;
  }
  const parsed = safeSync(() => {
    return messageSchema
      .extend({
        id: literal(sent ? args.review.messageId : args.draftId),
        threadId: literal(args.threadId),
        messageId: sent ? string().optional() : string().trim().min(1),
        toRecipients: array(email()).default([]),
        ccRecipients: array(email()).default([]),
        bccRecipients: array(email()).default([]),
        labelIds: array(string()).optional(),
      })
      .parse(decodedResult(result));
  });
  if ("error" in parsed) {
    return readFailure;
  }
  const labels = parsed.ok.labelIds;
  if (
    labels &&
    (sent
      ? labels.includes("DRAFT")
      : !labels.includes("DRAFT") || labels.includes("TRASH"))
  ) {
    return readFailure;
  }
  return { kind: "read" as const, message: parsed.ok };
}

export const readReviewedGmail$ = command(
  async ({ set }, args: PreviewReview, signal: AbortSignal) => {
    const sent = args.kind === "gmail-read-sent";
    const tool = sent ? "get_message" : "get_draft";
    if (!args.headersOnly && !args.review.answer) {
      const existing = await set(restoreApproval$, args, signal);
      if (existing) {
        return existing;
      }
    }
    const replay = await set(consumeAnswer$, args, signal);
    if (!replay) {
      return stale;
    }
    const target = sent
      ? { messageId: args.review.messageId }
      : { draftId: args.draftId };
    const call = await settle(
      callGmailMcp(
        args.accessToken,
        tool,
        {
          ...target,
          messageFormat: args.headersOnly ? "MINIMAL" : "FULL_CONTENT",
        },
        replay.read,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (args.review.answer?.choice === "DENY_ONCE") {
      return { kind: "declined" as const };
    }
    if (!call.ok) {
      if (isGmailReadTimeout(call.error)) {
        return { ...readFailure, reason: "timeout" as const };
      }
      if (call.error instanceof HttpStatusError) {
        const { response } = call.error;
        if (response.status === 429 || response.status >= 500) {
          return { ...readFailure, reason: "transient" as const };
        }
        const reconnect = await settle(
          gmailResponseRequiresReconnect(response, signal),
          signal,
        );
        signal.throwIfAborted();
        if (reconnect.ok && reconnect.value) {
          return { ...readFailure, reason: "reconnect" as const };
        }
      }
      return readFailure;
    }
    const result = call.value;
    if (result.isError !== true && result.resultType === "input_required") {
      // A header-only challenge cannot authorize a different FULL_CONTENT
      // request. Open this member to review Google's exact full-read prompt.
      if (args.headersOnly) {
        return { kind: "open_member" as const };
      }
      return await set(saveApproval$, args, { result, tool }, signal);
    }
    return decodePreview(args, result);
  },
);

const unconfirmedTrash = {
  kind: "conflict",
  message:
    "The move to Trash could not be confirmed. Check Gmail before taking any further action.",
} as const;

function confirmedTrash(result: Record<string, unknown>, write: object) {
  if (
    !("requestState" in write) ||
    result.resultType !== "complete" ||
    result.inputRequests !== undefined ||
    result.requestState !== undefined
  ) {
    return false;
  }
  // TrashMessage has an empty response schema. Accept the structured
  // object or an empty MCP content list, never a free-form success string.
  const receipt = safeSync(() => {
    return decodedResult(result);
  });
  return (
    !("error" in receipt) &&
    (object({}).strict().safeParse(receipt.ok).success ||
      (Array.isArray(result.content) &&
        result.content.length === 0 &&
        result.structuredContent === undefined))
  );
}

// Trash always requires a per-call decision. A missing confirmation or
// ambiguous completion leaves the revision locked, including after reload.
export const trashReviewedGmail$ = command(
  async (
    { set },
    args: WriteReview & { kind: "gmail-reviewed-trash" },
    signal: AbortSignal,
  ) => {
    if (args.review.messageId === args.draftId) {
      return stale;
    }
    const replay = await set(verifyReview$, args, signal);
    if (replay.kind !== "verified") {
      return replay;
    }
    const target = and(
      eq(mailDrafts.id, args.mailDraftId),
      eq(mailDrafts.connectorId, args.connectorId),
      eq(mailDrafts.chatThreadId, args.chatThreadId),
      eq(mailDrafts.gmailDraftId, args.draftId),
      eq(mailDrafts.gmailThreadId, args.threadId),
      eq(mailDrafts.gmailMessageId, args.review.messageId),
    );
    const db = set(writeDb$);
    const [claimed] = await db
      .update(mailDrafts)
      .set({ status: "trashing", updatedAt: nowDate() })
      .where(and(target, eq(mailDrafts.status, "draft")))
      .returning({ id: mailDrafts.id });
    signal.throwIfAborted();
    if (!claimed) {
      return stale;
    }
    const call = await settle(
      callGmailMcp(
        args.accessToken,
        "trash_message",
        { messageId: args.review.messageId },
        replay.write,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    // A concrete access denial cannot have moved the draft. A timeout,
    // transport failure or malformed result must leave the claim in place.
    if (
      !call.ok &&
      !(
        call.error instanceof HttpStatusError &&
        [401, 403].includes(call.error.status)
      )
    ) {
      return unconfirmedTrash;
    }
    const result: Record<string, unknown> = call.ok
      ? call.value
      : { isError: true };
    const paused = result.resultType === "input_required";
    const rejected = result.isError === true;
    if (!paused && !rejected && !confirmedTrash(result, replay.write)) {
      return unconfirmedTrash;
    }
    const updatedAt = nowDate();
    const [updated] = await db
      .update(mailDrafts)
      .set({ status: paused || rejected ? "draft" : "trashed", updatedAt })
      .where(and(target, eq(mailDrafts.status, "trashing")))
      .returning({ id: mailDrafts.id });
    signal.throwIfAborted();
    if (!updated) {
      return unconfirmedTrash;
    }
    if (rejected) {
      return {
        kind: "blocked" as const,
        message: "Gmail rejected the move to Trash. Check the draft in Gmail.",
      };
    }
    if (paused) {
      return await set(
        saveApproval$,
        args,
        { tool: "trash_message", result },
        signal,
      );
    }
    return { kind: "trashed" as const, updatedAt };
  },
);
