import { connectorCatalogReleaseSchema } from "@okouai/api-contracts/contracts/connector-catalog";
import { randomUUID } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  DRIVE_MCP,
  workspaceMcpService,
  workspaceMcpOnly,
} from "./google-workspace-access";
import { v5 as uuidv5 } from "uuid";
import { command } from "ccstate";
import { and, eq, gt, sql } from "drizzle-orm";
import {
  discriminatedUnion,
  literal,
  object,
  strictObject,
  string,
  uuid,
  json,
  record,
  type infer as Infer,
} from "zod";
import {
  mcpUploadReferenceSchema,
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
  toolCallbackMessage,
  validateElicitationContent,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { mcpElicitations as forms } from "@okouai/db/schema/mcp-elicitation";
import { userPermissionGrantExpiresInSchema } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  productAllowsTool,
  toolNameSchema,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { parseRawRows } from "../../lib/db-raw-rows";
import { publishConnectorPermissionChanges$ } from "./connector-permissions.service";
import { connectorPermissionMutationSql } from "./connector-permissions-sql";
import {
  toolApprovalMatches$,
  type ToolView,
} from "./connector-tool-access.service";
import { checkReverification$ } from "../auth/reverification";
import { writeDb$ } from "../external/db";
import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { createChatAction$ } from "./chat-actions";
import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import { decisionWrite$, type ActionRow } from "./chat-action-continuation";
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
  slug: string(),
  toolName: toolNameSchema,
  server: string(),
  connectionId: uuid(),
  // Only the trusted Gmail path stamps a non-idempotent forward.
  forwardRunId: uuid().optional(),
  binding: string().regex(/^[0-9a-f]{64}$/u),
  catalogHash: connectorCatalogReleaseSchema.shape.catalogDigest,
  arguments: record(string(), json()),
  prompt: discriminatedUnion("kind", [
    object({ kind: literal("okou") }),
    object({
      kind: literal("provider"),
      payload: toolConfirmationPayloadSchema,
      key: elicitationRequestKeySchema,
      state: elicitationRequestStateSchema.optional(),
    }),
  ]),
});
export type PendingToolCall = Infer<typeof formState>;

// Direct MCP forms keep their own invocation shape. A tool approval replaces
// the one-time member token with the validated answer in encrypted_invocation.
const toolFormSchema = discriminatedUnion("kind", [
  strictObject({
    kind: literal("tool-pending"),
    state: formState,
    token: uuid(),
  }),
  strictObject({
    kind: literal("tool-answered"),
    state: formState,
    answer: mcpElicitationConsumedSchema.shape.answer,
  }),
]);
type ToolForm = Infer<typeof toolFormSchema>;

const idRowSchema = object({ id: uuid() });
const formTooLarge = badRequestMessage(
  "MCP confirmation state exceeds the 256 KiB limit",
);

// A valid request can exceed the storage limit after adding the account
// binding or the member's answer. Keep the pending form usable on rejection.
async function encryptToolForm(
  form: ToolForm,
  owner: Owner,
  signal: AbortSignal,
) {
  const value = JSON.stringify(form);
  if (Buffer.byteLength(value) > MCP_ELICITATION_MAX_INVOCATION_BYTES) {
    return null;
  }
  return await encryptPersistentSecretValue(value, owner, signal);
}

function grantTarget({ slug, toolName, prompt }: PendingToolCall) {
  return prompt.kind === "okou" ? { slug, toolName } : undefined;
}

function confirmationPayload(state: PendingToolCall) {
  if (state.prompt.kind === "provider") {
    return state.prompt.payload;
  }
  return toolConfirmationPayloadSchema.parse({
    v: 1,
    grant: grantTarget(state),
    source: "Okou",
    title: "Allow connector tool?",
    message: `Allow ${workspaceMcpService(state.slug)?.label ?? state.slug} to use ${state.toolName} across all your accounts and chats in this workspace? This covers all routes with this name and lets the current request continue.`,
    requestedSchema: {
      type: "object",
      properties: {
        duration: {
          type: "string",
          title: "Allow for",
          enum: userPermissionGrantExpiresInSchema.options,
          enumNames: ["1 hour", "24 hours", "7 days", "Always"],
          default: "1h",
        },
      },
      required: ["duration"],
    },
  });
}

export const saveToolForm$ = command(
  async (
    { set },
    owner: Owner,
    pending: PendingToolCall,
    signal: AbortSignal,
    presentation?: ApprovalPresentation,
  ) => {
    // Keep native forward forms in the same UUIDv5 space as their receipts
    // so neither can displace a pending draft in restoreApproval$.
    const requestId = pending.forwardRunId
      ? uuidv5(randomUUID(), pending.forwardRunId)
      : randomUUID();
    // Neither the invocation nor the member's answer token belongs in Chat.
    const encryptedInvocation = await encryptToolForm(
      {
        kind: "tool-pending",
        state: formState.parse(pending),
        token: randomUUID(),
      },
      owner,
      signal,
    );
    signal.throwIfAborted();
    if (encryptedInvocation === null) {
      return formTooLarge;
    }
    await set(writeDb$)
      .insert(forms)
      .values({
        id: requestId,
        orgId: owner.orgId,
        userId: owner.userId,
        chatThreadId: owner.chatThreadId,
        connectionId: pending.connectionId,
        encryptedInvocation,
        expiresAt: new Date(nowDate().getTime() + 3_600_000),
      });
    signal.throwIfAborted();
    const action = await set(
      createChatAction$,
      {
        schemaVersion: 1,
        presentation,
        request: {
          actionType: "mcp.elicitation",
          arguments: {
            elicitationId: requestId,
            payload: {
              v: 1,
              confirmation: "member",
              grant: grantTarget(pending),
            },
          },
        },
      },
      signal,
      true,
    );
    signal.throwIfAborted();
    if (!action) {
      return conflict("Unable to create tool confirmation");
    }
    const actionUrl = action.url;
    return {
      status: 200 as const,
      body: {
        kind: "approval",
        source: pending.prompt.kind,
        requestId,
        actionUrl,
      } satisfies ToolResult,
    };
  },
);

function formOwner(owner: Owner, requestId: string) {
  return and(
    eq(forms.id, requestId),
    eq(forms.orgId, owner.orgId),
    eq(forms.userId, owner.userId),
    eq(forms.chatThreadId, owner.chatThreadId),
    gt(forms.expiresAt, nowDate()),
  );
}

const loadToolForm$ = command(
  async ({ set }, owner: Owner, requestId: string, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .select()
      .from(forms)
      .where(formOwner(owner, requestId));
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const form = toolFormSchema.safeParse(
      JSON.parse(
        await decryptPersistentSecretValue(row.encryptedInvocation, owner),
      ),
    );
    signal.throwIfAborted();
    if (!form.success || row.connectionId !== form.data.state.connectionId) {
      return null;
    }
    // Rollback invalidates open forms, but an answered form is still a receipt.
    if (
      form.data.kind === "tool-pending" &&
      workspaceMcpService(form.data.state.slug) &&
      !workspaceMcpOnly(
        await set(
          loadUserFeatureSwitchContext$,
          owner.orgId,
          owner.userId,
          signal,
        ),
        form.data.state.slug,
      )
    ) {
      return null;
    }
    return { row, ...form.data };
  },
);

// The answer and the Chat event are separate writes. Recover only the same
// callback for the owner, never a new answer token or the provider response.
function toolCallback(
  state: PendingToolCall,
  requestId: string,
  answer: McpElicitationResult,
) {
  const declined = refused(answer);
  const message = toolCallbackMessage(state, requestId, declined);
  return { message, refused: declined };
}

const unavailable = notFound("Confirmation is no longer available");
export const readToolForm$ = command(
  async ({ set }, owner: Owner, requestId: string, signal: AbortSignal) => {
    const form = await set(loadToolForm$, owner, requestId, signal);
    if (!form) {
      return unavailable;
    }
    const payload = confirmationPayload(form.state);
    if (form.kind === "tool-answered") {
      return {
        status: 200 as const,
        body: {
          payload,
          callback: toolCallback(form.state, requestId, form.answer),
        },
      };
    }
    return {
      status: 200 as const,
      body: {
        source: form.state.prompt.kind,
        payload,
        token: form.token,
      },
    };
  },
);

const validateToolAnswer$ = command(
  async (
    { set },
    state: PendingToolCall,
    body: ToolAnswer,
    signal: AbortSignal,
  ) => {
    const expectedGrant = grantTarget(state);
    if (
      body.grant?.slug !== expectedGrant?.slug ||
      body.grant?.toolName !== expectedGrant?.toolName
    ) {
      return conflict("Confirmation does not match the requested tool");
    }
    let answer: McpElicitationResult;
    if (body.answer.action === "accept") {
      // Only this member-session write may authorize a new connector grant.
      // A provider confirmation never changes the member's permission.
      if (state.prompt.kind === "okou") {
        const denied = await set(checkReverification$, "connectorPermissions");
        signal.throwIfAborted();
        if (denied) {
          return denied;
        }
      }
      const result = validateElicitationContent(
        confirmationPayload(state).requestedSchema,
        body.answer.content,
      );
      if (!result.valid) {
        return badRequestMessage("Invalid confirmation answer");
      }
      answer = { action: "accept", content: result.content };
    } else {
      answer = body.answer;
    }
    return { answer };
  },
);

function providerScope(value: unknown) {
  if (typeof value !== "string") {
    return;
  }
  const choice: string = value;
  return [
    "ALLOW_ONCE",
    "ALLOW_TOOL_ALWAYS",
    "ALLOW_RESOURCE_ALWAYS",
    "ALLOW_AUDIENCE_ALWAYS",
    "ALLOW_OWNER_ALWAYS",
  ].includes(choice)
    ? sql`jsonb_build_object('providerScope',${choice}::text)`
    : undefined;
}

// Only a member session can obtain the token and submit this answer. Agents
// receive a reference, never a bearer capability or the provider requestState.
export const answerToolForm$ = command(
  async (
    { set },
    owner: Owner,
    body: ToolAnswer,
    signal: AbortSignal,
    action?: ActionRow,
  ) => {
    const pending = await set(loadToolForm$, owner, body.requestId, signal);
    if (pending?.kind !== "tool-pending" || pending.token !== body.token) {
      return unavailable;
    }
    const { state } = pending;
    const checked = await set(validateToolAnswer$, state, body, signal);
    signal.throwIfAborted();
    if (!("answer" in checked)) {
      return checked;
    }
    const { answer } = checked;
    const encryptedInvocation = await encryptToolForm(
      { kind: "tool-answered", state, answer },
      owner,
      signal,
    );
    signal.throwIfAborted();
    if (encryptedInvocation === null) {
      return formTooLarge;
    }
    const receipt = toolCallback(state, body.requestId, answer);
    const write = action
      ? await set(
          decisionWrite$,
          { ...action, resumePrompt: receipt.message },
          receipt.refused
            ? { choice: "deny" }
            : {
                choice: "approve",
                duration:
                  state.prompt.kind === "okou" && answer.action === "accept"
                    ? userPermissionGrantExpiresInSchema.parse(
                        answer.content.duration,
                      )
                    : undefined,
              },
          signal,
        )
      : undefined;
    signal.throwIfAborted();
    if (action && !write) {
      return unavailable;
    }
    // Only the first submission can replace the pending ciphertext we read.
    const answerable = and(
      formOwner(owner, body.requestId),
      eq(forms.encryptedInvocation, pending.row.encryptedInvocation),
      action
        ? undefined
        : sql`NOT EXISTS (SELECT 1 FROM ${chatActionRequests} WHERE action_type='mcp.elicitation' AND chat_thread_id=${owner.chatThreadId} AND arguments->>'elicitationId'=${body.requestId} AND arguments->'payload'->>'confirmation'='member')`,
    );
    const db = set(writeDb$);
    if (state.prompt.kind === "okou" && answer.action === "accept") {
      if (!productAllowsTool(state.slug, state.toolName)) {
        return unavailable;
      }
      const target = { kind: "builtin" as const, connectorSlug: state.slug };
      const grantOwner = { orgId: owner.orgId, userId: owner.userId, target };
      const expiresIn = userPermissionGrantExpiresInSchema.parse(
        answer.content.duration,
      );
      const mutation = connectorPermissionMutationSql(
        grantOwner,
        {
          target,
          mode: "patch",
          grants: [{ permission: state.toolName, action: "allow", expiresIn }],
        },
        nowDate(),
        {
          catalogHash: state.catalogHash,
          connectionId: state.connectionId,
          binding: state.binding,
          answerable,
          write,
          encryptedInvocation,
        },
      );
      const [saved] = parseRawRows(idRowSchema, await db.execute(mutation));
      signal.throwIfAborted();
      if (!saved) {
        return conflict(
          "Tool access changed or confirmation was already answered",
        );
      }
      await set(publishConnectorPermissionChanges$, grantOwner, signal);
    } else {
      // Only known scope codes belong on the receipt. The rest of the
      // provider response stays in the encrypted invocation.
      const choice =
        answer.action === "accept" ? answer.content.approval_choice : undefined;
      const scope = providerScope(choice);
      const [saved] = write
        ? parseRawRows(
            idRowSchema,
            await db.execute(sql`WITH claimed AS (${write.claim(sql`EXISTS (SELECT 1 FROM ${forms} WHERE ${answerable})`, scope)}),
      answered AS (UPDATE ${forms} SET encrypted_invocation=${encryptedInvocation} WHERE ${answerable} AND EXISTS (SELECT 1 FROM claimed) RETURNING id)
      ${write.continuation} SELECT id FROM answered`),
          )
        : await db
            .update(forms)
            .set({ encryptedInvocation })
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
  // Google returns a refusal as an accepted choice. Other form fields are
  // provider data and can contain arbitrary text.
  return (
    answer.action !== "accept" || answer.content.approval_choice === "DENY_ONCE"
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
    request: Extract<ToolRequest, { action: "resume" }> & { view: ToolView },
    matchesRequest: ((continuation: ToolContinuation) => boolean) | undefined,
    signal: AbortSignal,
  ) => {
    const { requestId, view } = request;
    const form = await set(loadToolForm$, owner, requestId, signal);
    if (
      form?.kind !== "tool-answered" ||
      form.state.connectionId !== request.connectionId ||
      form.state.slug !== request.slug ||
      form.state.toolName !== request.toolName ||
      !(await set(toolApprovalMatches$, request.slug, form.state, view, signal))
    ) {
      return null;
    }
    // A missing or changed local file must not spend a saved grant. Firewall
    // admission below checks the complete projected call, including its digest.
    if (!matchesRequest) {
      const upload =
        request.slug === DRIVE_MCP &&
        (request.toolName === "create_file" ||
          request.toolName === "upload_file_revision")
          ? mcpUploadReferenceSchema.safeParse(
              form.state.arguments.base64Content,
            ).data
          : undefined;
      if (!isDeepStrictEqual(request.upload, upload)) {
        return null;
      }
    }
    // The CLI needs the answer to build a provider continuation. Only the
    // Firewall can consume that approval, once it observes the actual request.
    if (matchesRequest && !matchesRequest(form)) {
      return null;
    }
    if (
      !matchesRequest &&
      form.state.prompt.kind === "provider" &&
      !refused(form.answer)
    ) {
      return { state: form.state, answer: form.answer };
    }
    // Keep the saved answer recoverable until a matching Run resumes it.
    // Only the winner of this delete may contact the provider.
    const [consumed] = await set(writeDb$)
      .delete(forms)
      .where(
        and(
          formOwner(owner, requestId),
          eq(forms.encryptedInvocation, form.row.encryptedInvocation),
        ),
      )
      .returning({ id: forms.id });
    signal.throwIfAborted();
    return consumed ? { state: form.state, answer: form.answer } : null;
  },
);
