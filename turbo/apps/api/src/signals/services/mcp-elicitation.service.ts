import { command } from "ccstate";
import type { infer as zInfer } from "zod";
import { and, eq, gt } from "drizzle-orm";
import { connectorAccountTargetKey } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  MCP_ELICITATION_MAX_INVOCATION_BYTES,
  mcpElicitationInvocationSchema,
  type mcpElicitationConsumeSchema,
  type mcpElicitationCreateSchema,
} from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import {
  validateElicitationContent,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  decryptPersistentSecretValue,
  encryptPersistentSecretValue,
} from "./crypto.utils";

const ELICITATION_TTL_MS = 60 * 60 * 1000;

interface RunOwner {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
}

export const mcpElicitationRunThread$ = command(
  async ({ get }, owner: RunOwner): Promise<string | null> => {
    const [run] = await get(db$)
      .select({ chatThreadId: agentRuns.chatThreadId })
      .from(agentRuns)
      .where(
        and(
          eq(agentRuns.id, owner.runId),
          eq(agentRuns.orgId, owner.orgId),
          eq(agentRuns.userId, owner.userId),
          eq(agentRuns.status, "running"),
        ),
      )
      .limit(1);
    return run?.chatThreadId ?? null;
  },
);

interface ChatOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
}

export const createMcpElicitation$ = command(
  async (
    { set },
    owner: ChatOwner,
    { requestId, invocation }: zInfer<typeof mcpElicitationCreateSchema>,
    signal: AbortSignal,
  ) => {
    const serialized = JSON.stringify(invocation);
    if (
      Buffer.byteLength(serialized, "utf8") >
      MCP_ELICITATION_MAX_INVOCATION_BYTES
    ) {
      return badRequestMessage(
        "MCP elicitation state exceeds the 256 KiB limit",
      );
    }
    const encryptedInvocation = await encryptPersistentSecretValue(
      serialized,
      owner,
      signal,
    );
    signal.throwIfAborted();
    const [inserted] = await set(writeDb$)
      .insert(mcpElicitations)
      .values({
        ...owner,
        id: requestId,
        connectionId: invocation.connectionId,
        encryptedInvocation,
        expiresAt: new Date(nowDate().getTime() + ELICITATION_TTL_MS),
      })
      .onConflictDoNothing({ target: mcpElicitations.id })
      .returning({ requestId: mcpElicitations.id });
    signal.throwIfAborted();
    if (!inserted) {
      return conflict("MCP elicitation request ID is already in use");
    }
    return { status: 201 as const, body: inserted };
  },
);

function ownedPendingElicitation(
  owner: ChatOwner,
  requestId: string,
  connectionId: string,
) {
  return and(
    eq(mcpElicitations.id, requestId),
    eq(mcpElicitations.orgId, owner.orgId),
    eq(mcpElicitations.userId, owner.userId),
    eq(mcpElicitations.chatThreadId, owner.chatThreadId),
    eq(mcpElicitations.connectionId, connectionId),
    gt(mcpElicitations.expiresAt, nowDate()),
  );
}

export const consumeMcpElicitation$ = command(
  async (
    { set },
    owner: ChatOwner,
    { requestId, binding, answer }: zInfer<typeof mcpElicitationConsumeSchema>,
    signal: AbortSignal,
  ) => {
    const unavailable = notFound(
      "MCP elicitation is unavailable. Check the previous tool outcome before starting a new call.",
    );
    const db = set(writeDb$);
    const [row] = await db
      .select({ encryptedInvocation: mcpElicitations.encryptedInvocation })
      .from(mcpElicitations)
      .where(ownedPendingElicitation(owner, requestId, binding.connectionId));
    signal.throwIfAborted();
    if (!row) {
      return unavailable;
    }
    const plaintext = await decryptPersistentSecretValue(
      row.encryptedInvocation,
      owner,
    );
    signal.throwIfAborted();
    const invocation = mcpElicitationInvocationSchema.parse(
      JSON.parse(plaintext),
    );
    if (
      invocation.endpoint !== binding.endpoint ||
      invocation.toolName !== binding.toolName ||
      invocation.protocolEra !== binding.protocolEra ||
      invocation.connectionId !== binding.connectionId ||
      connectorAccountTargetKey(invocation.connectorTarget) !==
        connectorAccountTargetKey(binding.connectorTarget)
    ) {
      return conflict(
        "MCP elicitation does not match the current tool or protocol",
      );
    }

    let validatedAnswer: McpElicitationResult;
    if (answer.action === "accept") {
      const validation = validateElicitationContent(
        invocation.requestedSchema,
        answer.content,
      );
      if (!validation.valid) {
        return badRequestMessage(
          "Invalid --elicitation-content for the pending MCP form",
        );
      }
      validatedAnswer = { action: "accept", content: validation.content };
    } else {
      validatedAnswer = answer;
    }
    const [claimed] = await db
      .delete(mcpElicitations)
      .where(
        and(
          ownedPendingElicitation(owner, requestId, binding.connectionId),
          eq(mcpElicitations.encryptedInvocation, row.encryptedInvocation),
        ),
      )
      .returning({ id: mcpElicitations.id });
    signal.throwIfAborted();
    return claimed
      ? { status: 200 as const, body: { invocation, answer: validatedAnswer } }
      : unavailable;
  },
);
