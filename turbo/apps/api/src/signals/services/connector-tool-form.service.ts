import { connectorCatalogReleaseSchema } from "@okouai/api-contracts/contracts/connector-catalog";
import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, gt, isNull } from "drizzle-orm";
import {
  discriminatedUnion,
  literal,
  object,
  string,
  uuid,
  json,
  record,
  type infer as Infer,
} from "zod";
import {
  toolConfirmationPayloadSchema,
  type ToolAnswer,
  type ToolRequest,
  type ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  MCP_ELICITATION_MAX_INVOCATION_BYTES,
  mcpElicitationConsumedSchema,
  elicitationRequestKeySchema,
  elicitationRequestStateSchema,
} from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import {
  mcpElicitationPayloadSchema,
  validateElicitationContent,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { toolNameSchema } from "@okouai/connectors/connector-catalog/artifacts/v5";
import { mcpElicitations as forms } from "@okouai/db/schema/mcp-elicitation";
import { userPermissionGrantExpiresInSchema } from "@okouai/api-contracts/validators/user-permission-grants";
import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { parseRawRows } from "../../lib/db-raw-rows";
import { publishConnectorPermissionUpdatedSafely } from "../external/realtime";
import { connectorPermissionMutationSql } from "./connector-permissions-sql";
import { reverificationDenied$ } from "../auth/reverification";
import { writeDb$ } from "../external/db";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import {
  decryptPersistentSecretValue,
  encryptPersistentSecretValue,
} from "./crypto.utils";

interface Owner {
  orgId: string;
  userId: string;
  chatThreadId: string;
}
const formState = object({
  token: uuid(),
  slug: string(),
  toolName: toolNameSchema,
  server: string(),
  schema: string(),
  connectionId: uuid(),
  binding: string().regex(/^[0-9a-f]{64}$/u),
  catalogHash: connectorCatalogReleaseSchema.shape.catalogDigest,
  arguments: record(string(), json()),
  prompt: discriminatedUnion("kind", [
    object({ kind: literal("okou"), payload: mcpElicitationPayloadSchema }),
    object({
      kind: literal("provider"),
      payload: toolConfirmationPayloadSchema,
      key: elicitationRequestKeySchema,
      state: elicitationRequestStateSchema.optional(),
    }),
  ]),
});
export type PendingToolCall = Omit<Infer<typeof formState>, "token">;

export function permissionPrompt(
  slug: string,
  name: string,
  account: string,
  input: PendingToolCall["arguments"],
) {
  return {
    kind: "okou" as const,
    payload: mcpElicitationPayloadSchema.parse({
      v: 1,
      source: "Okou",
      title: "Allow connector tool?",
      message:
        "Allow " +
        slug +
        " to use " +
        name +
        " across your accounts and chats? This request uses " +
        account +
        ".\n" +
        JSON.stringify(input).slice(0, 1200),
      requestedSchema: {
        type: "object",
        properties: {
          duration: {
            type: "string",
            title: "Allow for",
            enum: ["1h", "24h", "7d", "always"],
            enumNames: ["1 hour", "24 hours", "7 days", "Always"],
            default: "1h",
          },
        },
        required: ["duration"],
      },
    }),
  };
}

export const saveToolForm$ = command(
  async (
    { set },
    owner: Owner,
    pending: PendingToolCall,
    signal: AbortSignal,
  ): Promise<ToolResult> => {
    const requestId = randomUUID();
    const value = JSON.stringify(
      formState.parse({ ...pending, token: randomUUID() }),
    );
    if (Buffer.byteLength(value) > MCP_ELICITATION_MAX_INVOCATION_BYTES) {
      throw new Error("MCP confirmation is too large");
    }
    const encryptedInvocation = await encryptPersistentSecretValue(
      value,
      owner,
      signal,
    );
    signal.throwIfAborted();
    await set(writeDb$)
      .insert(forms)
      .values({
        id: requestId,
        orgId: owner.orgId,
        userId: owner.userId,
        chatThreadId: owner.chatThreadId,
        isToolApproval: true,
        connectionId: pending.connectionId,
        encryptedInvocation,
        expiresAt: new Date(nowDate().getTime() + 3_600_000),
      });
    signal.throwIfAborted();
    const link = new URL("/mcp-tool-approval/" + requestId, env("APP_URL"));
    link.searchParams.set("threadId", owner.chatThreadId);
    return {
      kind: "approval",
      source: pending.prompt.kind,
      requestId,
      actionUrl: link.toString(),
    };
  },
);

function formOwner(owner: Owner, requestId: string) {
  return and(
    eq(forms.id, requestId),
    eq(forms.orgId, owner.orgId),
    eq(forms.userId, owner.userId),
    eq(forms.chatThreadId, owner.chatThreadId),
    eq(forms.isToolApproval, true),
    gt(forms.expiresAt, nowDate()),
  );
}

const pendingForm$ = command(
  async ({ set }, owner: Owner, requestId: string, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .select()
      .from(forms)
      .where(formOwner(owner, requestId));
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const state = formState.parse(
      JSON.parse(
        await decryptPersistentSecretValue(row.encryptedInvocation, owner),
      ),
    );
    signal.throwIfAborted();
    if (row.connectionId !== state.connectionId) {
      return null;
    }
    return { row, state };
  },
);

async function readAnswer(value: string, owner: Owner, signal: AbortSignal) {
  const decoded = await decryptPersistentSecretValue(value, owner);
  signal.throwIfAborted();
  return mcpElicitationConsumedSchema.shape.answer.parse(JSON.parse(decoded));
}

// The answer and the Chat event are separate writes. Recover only the same
// callback for the owner, never a new answer token or the provider response.
function toolCallback(
  state: PendingToolCall,
  requestId: string,
  answer: McpElicitationResult,
) {
  const declined = refused(answer);
  const message = declined
    ? "Declined the " +
      state.slug +
      " tool " +
      state.toolName +
      ". Do not retry."
    : "Resume the saved operation once with okou mcp call builtin:" +
      state.slug +
      " " +
      state.toolName +
      " --elicitation-id " +
      requestId +
      ". Do not start a new call.";
  return { message, refused: declined };
}

const unavailable = notFound("Confirmation is no longer available");
export const readToolForm$ = command(
  async ({ set }, owner: Owner, requestId: string, signal: AbortSignal) => {
    const pending = await set(pendingForm$, owner, requestId, signal);
    if (!pending) {
      return unavailable;
    }
    if (pending.row.encryptedAnswer) {
      const answer = await readAnswer(
        pending.row.encryptedAnswer,
        owner,
        signal,
      );
      return {
        status: 200 as const,
        body: {
          payload: pending.state.prompt.payload,
          callback: toolCallback(pending.state, requestId, answer),
        },
      };
    }
    return {
      status: 200 as const,
      body: {
        source: pending.state.prompt.kind,
        payload: pending.state.prompt.payload,
        token: pending.state.token,
      },
    };
  },
);

// Only a member session can obtain the token and submit this answer. Agents
// receive a reference, never a bearer capability or the provider requestState.
export const answerToolForm$ = command(
  async ({ get, set }, owner: Owner, body: ToolAnswer, signal: AbortSignal) => {
    const pending = await set(pendingForm$, owner, body.requestId, signal);
    if (
      !pending ||
      pending.state.token !== body.token ||
      pending.row.encryptedAnswer
    ) {
      return unavailable;
    }
    const { state } = pending;
    let answer: McpElicitationResult;
    if (body.answer.action === "accept") {
      // Only this member-session write may authorize a new connector grant.
      // A provider confirmation never changes the member's permission.
      if (state.prompt.kind === "okou") {
        const denied = await get(reverificationDenied$);
        signal.throwIfAborted();
        if (denied) {
          return denied;
        }
      }
      const result = validateElicitationContent(
        state.prompt.payload.requestedSchema,
        body.answer.content,
      );
      if (!result.valid) {
        return badRequestMessage("Invalid confirmation answer");
      }
      answer = { action: "accept", content: result.content };
    } else {
      answer = body.answer;
    }
    const encryptedAnswer = await encryptPersistentSecretValue(
      JSON.stringify(answer),
      owner,
      signal,
    );
    signal.throwIfAborted();
    const answerable = and(
      formOwner(owner, body.requestId),
      isNull(forms.encryptedAnswer),
      eq(forms.encryptedInvocation, pending.row.encryptedInvocation),
    );
    const db = set(writeDb$);
    if (state.prompt.kind === "okou" && answer.action === "accept") {
      if (!productAllowsTool(state.slug, state.toolName)) {
        return unavailable;
      }
      const target = { kind: "builtin" as const, connectorSlug: state.slug };
      const expiresIn = userPermissionGrantExpiresInSchema.parse(
        answer.content.duration,
      );
      const mutation = connectorPermissionMutationSql(
        { orgId: owner.orgId, userId: owner.userId, target },
        {
          target,
          mode: "patch",
          permissionType: "tool",
          grants: [{ permission: state.toolName, action: "allow", expiresIn }],
        },
        nowDate(),
        {
          catalogHash: state.catalogHash,
          approval: {
            connectionId: state.connectionId,
            binding: state.binding,
            answerable,
            encryptedAnswer,
          },
        },
      );
      const [saved] = parseRawRows(
        object({ id: uuid() }),
        await db.execute(mutation),
      );
      signal.throwIfAborted();
      if (!saved) {
        return conflict(
          "Tool access changed or confirmation was already answered",
        );
      }
      await publishConnectorPermissionUpdatedSafely(owner.userId);
      signal.throwIfAborted();
    } else {
      const [saved] = await db
        .update(forms)
        .set({ encryptedAnswer })
        .where(answerable)
        .returning({ id: forms.id });
      signal.throwIfAborted();
      if (!saved) {
        return conflict("Confirmation was already answered");
      }
    }
    return {
      status: 200 as const,
      body: toolCallback(state, body.requestId, answer),
    };
  },
);

export function refused(answer: McpElicitationResult) {
  return (
    answer.action !== "accept" ||
    Object.values(answer.content).some((value) => {
      return [value].flat().some((v) => {
        return typeof v === "string" && /^deny(?:_|$)/iu.test(v);
      });
    })
  );
}

export type ToolContinuation = {
  state: PendingToolCall;
  answer: McpElicitationResult;
};
export const consumeToolForm$ = command(
  async (
    { set },
    owner: Owner,
    request: Extract<ToolRequest, { action: "resume" }>,
    signal: AbortSignal,
  ) => {
    const { requestId } = request;
    const pending = await set(pendingForm$, owner, requestId, signal);
    if (
      !pending?.row.encryptedAnswer ||
      pending.state.connectionId !== request.connectionId ||
      pending.state.slug !== request.slug ||
      pending.state.toolName !== request.toolName
    ) {
      return null;
    }
    const answer = await readAnswer(pending.row.encryptedAnswer, owner, signal);
    // Keep the saved answer recoverable until a matching Run resumes it.
    // Only the winner of this delete may contact the provider.
    const [consumed] = await set(writeDb$)
      .delete(forms)
      .where(
        and(
          formOwner(owner, requestId),
          eq(forms.encryptedInvocation, pending.row.encryptedInvocation),
          eq(forms.encryptedAnswer, pending.row.encryptedAnswer),
        ),
      )
      .returning({ id: forms.id });
    signal.throwIfAborted();
    return consumed ? { state: pending.state, answer } : null;
  },
);
