import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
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
  providerUnavailable,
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
import { connectorToolCredential$ } from "./connector-tool-credential.service";
import {
  type ToolContinuation,
  type PendingToolCall,
  consumeToolForm$,
  permissionPrompt,
  refused,
  saveToolForm$,
} from "./connector-tool-form.service";
import {
  canDispatchTool$,
  runningToolAccount$,
  type ToolRun,
} from "./connector-tool-access.service";
import {
  discoverConnectorTools,
  invokeConnectorTool,
  validToolInput,
  permitsToolArguments,
  type DiscoveredTool,
} from "./connector-tool-mcp";

function ok(body: ToolResult) {
  return { status: 200 as const, body };
}
const unavailable = notFound(
  "Tool or selected account is unavailable for this Run",
);
const stale = conflict(
  "Tool access changed or the confirmation is unavailable. Check the outcome before any new call.",
);
const noForm = resourceUnavailable(
  "This tool requires an authenticated Chat confirmation",
);
const failed = providerUnavailable(
  "MCP outcome unknown. Do not retry a write. Check the account first.",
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
          catalogHash: invocation.catalogHash,
          binding: invocation.binding,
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
    context: ToolContext & { rules: readonly StoredToolRule[] },
    selected: DiscoveredTool,
    invocation: Invocation,
    signal: AbortSignal,
  ) => {
    const {
      owner,
      previous,
      view,
      threadId,
      chat,
      credential: { stateRevision },
    } = context;
    const { toolName, server, schema, arguments: input } = invocation;
    const prompt = previous?.state.prompt;
    // Only a newly approved grant changes the rules during this request.
    const latest =
      invocation.revision === view.revision
        ? context.rules
        : await get(db$).select().from(grants).where(toolRulesWhere(owner));
    signal.throwIfAborted();
    const at = nowDate();
    if (
      effectiveToolRule(
        view,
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
    const allowed = await set(canDispatchTool$, {
      owner,
      view: { ...view, revision: invocation.revision },
      threadId,
      expiresAt,
      stateRevision,
    });
    signal.throwIfAborted();
    if (!allowed) {
      return stale;
    }
    const outcome = await invokeConnectorTool(
      owner.slug,
      selected,
      input,
      signal,
      replay,
    );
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
              toolContext: [
                owner.slug,
                toolName,
                context.credential.email ?? owner.connectionId,
              ].join(" · "),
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
  if (!input || !validToolInput(tool, input)) {
    return badRequestMessage("Tool arguments do not match the current schema");
  }
  if (
    previous &&
    (previous.state.server !== server || previous.state.schema !== schema)
  ) {
    return stale;
  }

  return { input };
}
const executeTool$ = command(
  async (
    { get, set },
    context: ToolContext,
    clients: Client[],
    signal: AbortSignal,
  ) => {
    const { owner, view, request, previous, credential, chat } = context;
    if (!view.binding) {
      return stale;
    }
    const { slug, connectionId } = owner;
    const discovered = await discoverConnectorTools(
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
    const { input } = validated;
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
      arguments: input,
      binding: view.binding,
      catalogHash: view.catalogHash,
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
      invocation.revision = revision;
    } else if (decision !== "allow") {
      return stale;
    }
    return set(dispatch$, { ...context, rules }, selected, invocation, signal);
  },
);

// Propagate cancellation only after every API-owned client has closed.
async function withToolClients<T>(invoke: (clients: Client[]) => Promise<T>) {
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

export const runConnectorTool$ = command(
  async (
    { set },
    owner: ToolRun,
    request: ToolRequest,
    formsEnabled: boolean,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug } = owner;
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
        ? await set(consumeToolForm$, chat, request, signal)
        : null;
    signal.throwIfAborted();
    if (request.action === "resume") {
      if (!previous) {
        return stale;
      }
      const { state, answer } = previous;
      if (
        state.binding !== view.binding ||
        state.revision !== view.revision ||
        state.catalogHash !== view.catalogHash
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
    const credential = await set(connectorToolCredential$, owner, signal);
    signal.throwIfAborted();
    if (!credential) {
      return resourceUnavailable(
        "The selected account cannot authorize this service",
      );
    }
    const deadline = AbortSignal.any([signal, AbortSignal.timeout(60_000)]);
    const outcome = await withToolClients((clients) => {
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
    // SDK errors may contain credentials or provider response data.
    return outcome.ok ? outcome.value : failed;
  },
);
