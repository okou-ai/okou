import { randomUUID } from "node:crypto";
import { settleIncludingAbort } from "../utils";
import type { Client } from "@modelcontextprotocol/client";
import { command } from "ccstate";
import { json } from "zod";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import type {
  ToolRequest,
  ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { userPermissionGrantExpiresInSchema } from "@okouai/api-contracts/validators/user-permission-grants";
import { db$ } from "../external/db";
import { publishConnectorPermissionUpdatedSafely } from "../external/realtime";
import { nowDate } from "../../lib/time";
import {
  badRequestMessage,
  notFound,
  conflict,
  resourceUnavailable,
} from "../../lib/error";
import {
  currentToolRoute$,
  effectiveToolRule,
  toolRulesWhere,
  type StoredToolRule,
} from "./connector-tool-policy";
import type { ToolView } from "./connector-tool-route";
import { applyConnectorPermissions$ } from "./connector-permissions.service";
import { workspaceCredential$ } from "./workspace-credential.service";
import {
  type ToolContinuation,
  type PendingToolCall,
  answeredToolForm$,
  permissionPrompt,
  refused,
  saveToolForm$,
} from "./workspace-tool-form.service";
import {
  claimToolDispatch$,
  runningToolAccount$,
  type ToolRun,
} from "./workspace-tool-access.service";
import {
  discoverWorkspaceTools,
  invokeWorkspaceTool,
  validToolInput,
  productAllowsTool,
  permitsToolArguments,
  digest,
  type DiscoveredTool,
} from "./workspace-mcp";

function ok(body: ToolResult) {
  return { status: 200 as const, body };
}
const unavailable = notFound(
  "Tool or selected account is unavailable for this Run",
);
const stale = conflict(
  "Tool access changed or the operation was claimed. Check its outcome before any new call.",
);
const noForm = resourceUnavailable(
  "This tool requires an authenticated Chat confirmation",
);
const failed = conflict(
  "Google MCP did not confirm the outcome. Do not retry a write. Check the account first.",
);

function describeTools(
  slug: string,
  tools: Map<string, DiscoveredTool>,
  view: ToolView,
  rules: readonly StoredToolRule[],
) {
  const at = nowDate();
  return ok({
    kind: "list",
    tools: [...tools.values()].flatMap(({ tool, server, schema }) => {
      const rule = effectiveToolRule(
        view,
        { name: tool.name, server, schema },
        rules,
        at,
      );
      if (rule === "unavailable" || !productAllowsTool(slug, tool.name)) {
        return [];
      }
      return [
        {
          name: tool.name,
          description: tool.description,
          inputSchema: json().parse(tool.inputSchema),
          permission:
            rule === "allow" ? ("allowed" as const) : ("requestable" as const),
        },
      ];
    }),
  });
}

type Invocation = Omit<PendingToolCall, "prompt">;
interface ToolContext {
  owner: ToolRun;
  request: ToolRequest;
  previous: ToolContinuation | null;
  view: ToolView;
  threadId: string | null;
  chat: { orgId: string; userId: string; chatThreadId: string } | null;
  credential: { stateRevision: string; token: string; email: string | null };
}

const grantTool$ = command(
  async (
    { set },
    owner: ToolRun,
    invocation: Invocation,
    { duration, answeredAt }: { duration: unknown; answeredAt: Date },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug } = owner;
    const { toolName, server, schema } = invocation;
    const expiresIn = userPermissionGrantExpiresInSchema.parse(duration);
    const target = { kind: "builtin" as const, connectorSlug: slug };
    const nextRevision = randomUUID();
    const applied = await set(
      applyConnectorPermissions$,
      {
        orgId,
        userId,
        target,
        verifiedTool: {
          orgId,
          userId,
          slug,
          name: toolName,
          server,
          schema,
          nextRevision,
          epoch: invocation.epoch,
          answeredAt,
        },
      },
      {
        target,
        toolRevision: invocation.revision,
        mode: "patch",
        grants: [{ permission: toolName, action: "allow", expiresIn }],
      },
      signal,
    );
    signal.throwIfAborted();
    if (applied !== "updated") {
      return null;
    }
    await publishConnectorPermissionUpdatedSafely(userId);

    signal.throwIfAborted();
    return nextRevision;
  },
);

const dispatch$ = command(
  async (
    { get, set },
    context: ToolContext,
    selected: DiscoveredTool,
    invocation: Invocation,
    signal: AbortSignal,
  ) => {
    const {
      owner,
      request,
      previous,
      view,
      threadId,
      chat,
      credential: { stateRevision },
    } = context;
    const {
      toolName,
      server,
      schema,
      operationId,
      arguments: input,
    } = invocation;
    const prompt = previous?.state.prompt;
    const current = await set(currentToolRoute$, owner);
    signal.throwIfAborted();
    if (
      current.kind !== "tools" ||
      current.generation !== view.generation ||
      current.epoch !== view.epoch ||
      current.revision !== invocation.revision
    ) {
      return stale;
    }
    const latest = await get(db$)
      .select()
      .from(grants)
      .where(toolRulesWhere(owner));
    signal.throwIfAborted();
    const at = nowDate();
    if (
      effectiveToolRule(
        current,
        { name: toolName, server, schema },
        latest,
        at,
      ) !== "allow"
    ) {
      return stale;
    }
    const grant = latest.find((row) => {
      return row.permission === toolName;
    });
    const expiresAt =
      grant?.expiresAt && grant.expiresAt > at ? grant.expiresAt : null;
    const replay =
      prompt?.kind === "provider" && previous
        ? { key: prompt.key, state: prompt.state, answer: previous.answer }
        : undefined;
    const claimed = await set(
      claimToolDispatch$,
      {
        owner,
        view: current,
        threadId: threadId,
        expiresAt,
        stateRevision: stateRevision,
        operationId,
        requestId: request.action === "resume" ? request.requestId : undefined,
        providerResume: Boolean(replay),
        inputDigest: digest([operationId, server, toolName, input]),
      },
      signal,
    );
    signal.throwIfAborted();
    if (!claimed) {
      return stale;
    }
    const outcome = await invokeWorkspaceTool(selected, input, signal, replay);
    signal.throwIfAborted();
    if (outcome.kind === "completed") {
      return ok(outcome);
    }
    if (!chat) {
      return noForm;
    }
    return ok(
      await set(
        saveToolForm$,
        chat,
        {
          ...invocation,
          prompt: {
            ...outcome,
            payload: {
              ...outcome.payload,
              message:
                owner.slug +
                " · " +
                toolName +
                " · " +
                (context.credential.email ?? owner.connectionId) +
                "\n" +
                outcome.payload.message,
            },
          },
        },
        signal,
      ),
    );
  },
);

function resolveInvocation(
  request: Exclude<ToolRequest, { action: "list" }>,
  previous: ToolContinuation | null,
  selected: DiscoveredTool,
) {
  const { tool, server, schema } = selected;
  const input =
    request.action === "call" ? request.arguments : previous?.state.arguments;
  const operationId =
    request.action === "call"
      ? request.operationId
      : previous?.state.operationId;
  if (!input || !operationId || !validToolInput(tool, input)) {
    return badRequestMessage("Tool arguments do not match the current schema");
  }
  if (
    previous &&
    (previous.state.server !== server || previous.state.schema !== schema)
  ) {
    return stale;
  }

  return { input, operationId };
}
const executeTool$ = command(
  async (
    { get, set },
    context: ToolContext,
    clients: Client[],
    signal: AbortSignal,
  ) => {
    const { owner, view, request, previous, credential, chat } = context;
    const { slug, connectionId } = owner;
    const discovered = await discoverWorkspaceTools(
      slug,
      view,
      credential.token,
      clients,
      signal,
    );
    signal.throwIfAborted();
    const rules = await get(db$)
      .select()
      .from(grants)
      .where(toolRulesWhere(owner));
    signal.throwIfAborted();
    if (request.action === "list") {
      return describeTools(slug, discovered, view, rules);
    }
    const { toolName } = request;
    const selected = discovered.get(toolName);
    if (!selected) {
      return unavailable;
    }
    const { server, schema } = selected;
    const validated = resolveInvocation(request, previous, selected);
    if ("status" in validated) {
      return validated;
    }
    const { input, operationId } = validated;
    if (!permitsToolArguments(slug, input)) {
      return unavailable;
    }
    const decision = effectiveToolRule(
      view,
      { name: toolName, server, schema },
      rules,
      nowDate(),
    );
    if (decision === "unavailable") {
      return unavailable;
    }
    const invocation = {
      slug,
      connectionId,
      toolName,
      server,
      schema,
      operationId,
      arguments: input,
      generation: view.generation,
      epoch: view.epoch,
      revision: view.revision,
    };
    const prompt = previous?.state.prompt;
    if (decision === "deny" && !previous) {
      if (!chat) {
        return noForm;
      }
      return ok(
        await set(
          saveToolForm$,
          chat,
          {
            ...invocation,
            prompt: permissionPrompt(
              slug,
              toolName,
              credential.email ?? connectionId,
              input,
            ),
          },
          signal,
        ),
      );
    }

    if (prompt?.kind === "okou" && previous?.answer.action === "accept") {
      const revision = await set(
        grantTool$,
        owner,
        invocation,
        {
          duration: previous.answer.content.duration,
          answeredAt: previous.answeredAt,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!revision) {
        return stale;
      }
      return set(
        dispatch$,
        context,
        selected,
        { ...invocation, revision },
        signal,
      );
    }
    if (decision !== "allow") {
      return stale;
    }
    return set(dispatch$, context, selected, invocation, signal);
  },
);

// Propagate cancellation only after every API-owned client has closed.
async function withWorkspaceClients<T>(
  invoke: (clients: Client[]) => Promise<T>,
) {
  const clients: Client[] = [];
  const outcome = await settleIncludingAbort(() => {
    return invoke(clients);
  });
  await Promise.allSettled(
    clients.map((client) => {
      return client.close();
    }),
  );
  return outcome;
}

export const runWorkspaceTool$ = command(
  async (
    { set },
    owner: ToolRun,
    request: ToolRequest,
    formsEnabled: boolean,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug, connectionId } = owner;
    const run = await set(runningToolAccount$, owner);
    signal.throwIfAborted();
    const view = await set(currentToolRoute$, owner);
    signal.throwIfAborted();
    if (!run || view.kind !== "tools") {
      return unavailable;
    }
    const chat =
      formsEnabled && run.chatThreadId
        ? { orgId, userId, chatThreadId: run.chatThreadId }
        : null;
    const previous =
      request.action === "resume" && chat
        ? await set(answeredToolForm$, chat, request.requestId, signal)
        : null;
    signal.throwIfAborted();
    if (request.action === "resume") {
      if (!previous) {
        return stale;
      }
      const { state, answer } = previous;
      if (
        state.connectionId !== connectionId ||
        state.slug !== slug ||
        state.toolName !== request.toolName ||
        state.generation !== view.generation ||
        state.revision !== view.revision ||
        state.epoch !== view.epoch
      ) {
        return stale;
      }
      if (refused(answer)) {
        return ok({ kind: "refused" });
      }
    }
    if (
      request.action !== "list" &&
      !productAllowsTool(slug, request.toolName)
    ) {
      return unavailable;
    }
    const credential = await set(workspaceCredential$, owner, signal);
    signal.throwIfAborted();
    if (!credential) {
      return resourceUnavailable(
        "The selected account cannot authorize this service",
      );
    }
    const deadline = AbortSignal.any([signal, AbortSignal.timeout(60_000)]);
    const outcome = await withWorkspaceClients((clients) => {
      return set(
        executeTool$,
        {
          owner,
          view,
          request,
          previous,
          chat,
          threadId: run.chatThreadId,
          credential,
        },
        clients,
        deadline,
      );
    });
    signal.throwIfAborted();
    // SDK errors may contain credentials or Google response data.
    return outcome.ok ? outcome.value : failed;
  },
);
