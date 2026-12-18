import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, desc, eq, gt } from "drizzle-orm";
import { array, boolean, literal, object, string, unknown } from "zod";
import { mailDrafts } from "@okouai/db/schema/mail-draft";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ReviewedSend } from "@okouai/api-contracts/contracts/mail";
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
interface Send extends Owner {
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
    const reviewed = isFeatureEnabled(
      FeatureSwitchKey.GoogleOAuthRemediation,
      features,
    );
    return {
      reviewed,
      linkMcpAccount:
        reviewed &&
        isFeatureEnabled(FeatureSwitchKey.GmailMcpConnector, features),
    };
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
  tool: literal(["get_draft", "send_message"]),
  payload: mcpElicitationPayloadSchema,
  priorSend: replaySchema.optional(),
  kind: literal("gmail-reviewed-send"),
  mailDraftId: string(),
  draftId: string(),
  messageId: string(),
  state: string(),
  choices: array(string()),
});
const promptSchema = object({
  resultType: literal("input_required"),
  requestState: string().min(1).max(65_536),
  inputRequests: object({
    approval_choice: object({
      method: literal("elicitation/create"),
      params: object({
        mode: literal("form").optional(),
        message: string(),
        requestedSchema: unknown(),
      }),
    }),
  }).strict(),
});
const messageSchema = object({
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
const resultSchema = object({
  isError: boolean().optional(),
  structuredContent: unknown().optional(),
  content: array(
    object({ type: string(), text: string().optional() }),
  ).optional(),
});
const stale = {
  kind: "blocked",
  message:
    "This review expired or the draft changed. Refresh the draft before sending.",
} as const;

function decodedResult(value: unknown) {
  const result = resultSchema.parse(value);
  if (result.isError) {
    return null;
  }
  if (result.structuredContent) {
    return result.structuredContent;
  }
  const text = result.content?.find((part) => {
    return part.type === "text";
  })?.text;
  return text ? (JSON.parse(text) as unknown) : null;
}

async function callGmail(
  args: Pick<Send, "draftId" | "accessToken">,
  name: "get_draft" | "send_message",
  replay: object,
  signal: AbortSignal,
  messageFormat: "METADATA_ONLY" | "MINIMAL" = "METADATA_ONLY",
) {
  const id = randomUUID();
  const version = "2026-07-28";
  const response = await fetch("https://gmailmcp.googleapis.com/mcp/v1", {
    method: "POST",
    redirect: "error",
    signal: AbortSignal.any([signal, AbortSignal.timeout(30_000)]),
    headers: {
      Authorization: "Bearer " + args.accessToken,
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      "MCP-Protocol-Version": version,
    },
    body: JSON.stringify({
      jsonrpc: "2.0",
      id,
      method: "tools/call",
      params: {
        name,
        arguments: {
          draftId: args.draftId,
          ...(name === "get_draft" ? { messageFormat } : {}),
        },
        ...replay,
        _meta: {
          "io.modelcontextprotocol/protocolVersion": version,
          "io.modelcontextprotocol/clientInfo": {
            name: "Okou",
            version: "1.0.0",
          },
          "io.modelcontextprotocol/clientCapabilities": {
            elicitation: { form: {} },
          },
        },
      },
    }),
  });
  if (!response.ok) {
    throw new Error("Gmail MCP request failed (" + response.status + ")");
  }
  const text = await response.text();
  const frames = response.headers
    .get("content-type")
    ?.includes("text/event-stream")
    ? text.split(/\r?\n\r?\n/u).map((frame) => {
        return frame
          .split(/\r?\n/u)
          .filter((line) => {
            return line.startsWith("data:");
          })
          .map((line) => {
            return line.slice(5);
          })
          .join("\n");
      })
    : [text];
  for (const frame of frames) {
    if (!frame.trim()) {
      continue;
    }
    const parsed = object({
      id: literal(id),
      result: object({}).passthrough(),
    }).safeParse(JSON.parse(frame));
    if (parsed.success) {
      return parsed.data.result;
    }
  }
  throw new Error("No matching Gmail MCP result");
}

// Linking persists only the draft identity and display metadata. Never treat
// an approval challenge, another draft or a missing revision as a valid link.
export async function readGmailLinkMetadata(
  args: Pick<Send, "draftId" | "accessToken">,
  signal: AbortSignal,
) {
  const result = await callGmail(args, "get_draft", {}, signal, "MINIMAL");
  signal.throwIfAborted();
  if (
    result.resultType === "input_required" ||
    result.inputRequests !== undefined
  ) {
    throw new Error("Gmail requires approval to read this draft");
  }
  return object({
    id: literal(args.draftId),
    messageId: string().trim().min(1),
    threadId: string().trim().min(1),
    sender: string().optional(),
    subject: string().default(""),
  }).parse(decodedResult(result));
}

function activeReview(args: Send) {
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
  async ({ set }, args: Send, signal: AbortSignal) => {
    const rows = await set(writeDb$)
      .select()
      .from(mcpElicitations)
      .where(activeReview(args))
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
  async ({ set }, args: Send, signal: AbortSignal) => {
    const answer = args.review.answer;
    if (!answer) {
      return { read: {}, send: {} };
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
    return p.tool === "get_draft"
      ? { read: replay, send: p.priorSend ?? {} }
      : { read: {}, send: replay };
  },
);

const saveApproval$ = command(
  async (
    { set },
    args: Send,
    challenge: {
      result: unknown;
      tool: "get_draft" | "send_message";
      priorSend?: object;
    },
    signal: AbortSignal,
  ) => {
    const request = promptSchema.parse(challenge.result);
    const params = request.inputRequests.approval_choice.params;
    const payload = mcpElicitationPayloadSchema.parse({
      v: 1,
      source: "gmail",
      message: params.message,
      requestedSchema: params.requestedSchema,
    });
    const properties = payload.requestedSchema.properties;
    const field = properties.approval_choice;
    if (
      !field ||
      Object.keys(properties).length !== 1 ||
      !isSingleSelectEnumField(field)
    ) {
      return stale;
    }
    const choices =
      mcpElicitationFieldOptions(field)?.map((option) => {
        return option.value;
      }) ?? [];
    if (
      !choices.includes("ALLOW_ONCE") ||
      !choices.includes("DENY_ONCE") ||
      choices.some((value) => {
        return !/^(?:(?:ALLOW|DENY)_ONCE|ALLOW_(?:AUDIENCE|RESOURCE|OWNER|TOOL)_ALWAYS)$/u.test(
          value,
        );
      })
    ) {
      return stale;
    }
    const requestId = randomUUID();
    const encryptedInvocation = await encryptPersistentSecretValue(
      JSON.stringify(
        pendingSchema.parse({
          kind: "gmail-reviewed-send",
          tool: challenge.tool,
          payload,
          priorSend: challenge.priorSend,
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
        expiresAt: new Date(nowDate().getTime() + 600_000),
      });
    signal.throwIfAborted();
    return { kind: "approval" as const, approval: { requestId, payload } };
  },
);

const verifyReview$ = command(
  async ({ set }, args: Send, signal: AbortSignal) => {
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
    const [snapshot] = await Promise.allSettled([
      callGmail(args, "get_draft", replay.read, signal),
    ]);
    signal.throwIfAborted();
    if (
      args.review.answer?.choice === "DENY_ONCE" &&
      "requestState" in replay.read
    ) {
      return { kind: "declined" as const };
    }
    if (
      snapshot.status === "fulfilled" &&
      snapshot.value.resultType === "input_required" &&
      !snapshot.value.isError
    ) {
      if (args.review.answer?.choice === "DENY_ONCE") {
        return { kind: "declined" as const };
      }
      return await set(
        saveApproval$,
        args,
        {
          result: snapshot.value,
          tool: "get_draft",
          priorSend: "requestState" in replay.send ? replay.send : undefined,
        },
        signal,
      );
    }
    if (snapshot.status === "rejected" || snapshot.value.isError === true) {
      return {
        kind: "blocked" as const,
        message: "Gmail could not verify the draft. Review it in Gmail.",
      };
    }
    const current = object({
      id: literal(args.draftId),
      messageId: literal(args.review.messageId),
    }).safeParse(decodedResult(snapshot.value));
    if (!current.success) {
      return stale;
    }
    return { kind: "verified" as const, send: replay.send };
  },
);

// Claim before dispatch. An ambiguous write stays in sending and is never replayed.
export const reviewedGmailSend$ = command(
  async ({ set }, args: Send, signal: AbortSignal) => {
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
    const result = await callGmail(args, "send_message", replay.send, signal);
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
