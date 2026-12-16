import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { settleIncludingAbort } from "../utils";
import type { Client } from "@modelcontextprotocol/client";
import { command } from "ccstate";
import { json } from "zod";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import type {
  ToolRequest,
  ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { db$ } from "../external/db";
import { nowDate } from "../../lib/time";
import {
  notFound,
  conflict,
  providerUnavailable,
  resourceUnavailable,
} from "../../lib/error";
import {
  knownToolServer,
  effectiveToolRule,
  toolRulesWhere,
  type StoredToolRule,
} from "./connector-tool-policy";
import type { ToolView } from "./connector-tool-route";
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
  currentToolDecision$,
  runningToolAccount$,
  type ToolRun,
} from "./connector-tool-access.service";
import {
  discoverConnectorTools,
  invokeConnectorTool,
  selectConnectorTool,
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
  const byName = new Map(
    rules.map((rule) => {
      return [rule.permission, rule];
    }),
  );
  return ok({
    kind: "list",
    tools: [...tools.values()].flatMap(({ tool, server }) => {
      const rule = effectiveToolRule(
        view,
        { name: tool.name, server },
        byName.get(tool.name),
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
type ToolCall = Omit<Invocation, "server"> & { server: string | undefined };
interface ToolContext {
  owner: ToolRun;
  previous: ToolContinuation | null;
  view: ToolView & { binding: string };
  chat: { orgId: string; userId: string; chatThreadId: string } | null;
  accountLabel: string;
}

function resolveCall(
  { owner, view, previous }: ToolContext,
  request: ToolRequest,
  grant: StoredToolRule | null,
): ToolCall | typeof unavailable | null {
  if (request.action === "list") {
    return null;
  }
  const { slug, connectionId } = owner;
  const { toolName } = request;
  const input =
    request.action === "call" ? request.arguments : previous?.state.arguments;
  if (
    !input ||
    !productAllowsTool(slug, toolName) ||
    !permitsToolArguments(slug, input)
  ) {
    return unavailable;
  }
  return {
    slug,
    connectionId,
    toolName,
    // A continuation already has a verified server in the encrypted request.
    server:
      previous?.state.server ?? knownToolServer(view.policy, toolName, grant),
    arguments: input,
    binding: view.binding,
    catalogHash: view.catalogHash,
  };
}

const requestPermission$ = command(
  async (
    { set },
    { chat, previous, accountLabel }: ToolContext,
    invocation: Invocation,
    signal: AbortSignal,
  ) => {
    if (previous) {
      return stale;
    }
    if (!chat) {
      return noForm;
    }
    const { slug, toolName, arguments: input } = invocation;
    return ok(
      await set(
        saveToolForm$,
        chat,
        {
          ...invocation,
          prompt: permissionPrompt(slug, toolName, accountLabel, input),
        },
        signal,
      ),
    );
  },
);

const executeTool$ = command(
  async (
    { get, set },
    context: ToolContext & {
      call: ToolCall | null;
      credential: { stateRevision: string; token: string };
    },
    clients: Client[],
    signal: AbortSignal,
  ) => {
    const { owner, view, chat, previous, accountLabel, call, credential } =
      context;
    const { slug } = owner;
    const { token, stateRevision } = credential;
    if (!call) {
      const tools = await discoverConnectorTools(view, token, clients, signal);
      signal.throwIfAborted();
      const rules = await get(db$)
        .select()
        .from(grants)
        .where(toolRulesWhere(owner));
      signal.throwIfAborted();
      return describeTools(slug, tools, view, rules);
    }

    const { toolName } = call;
    const selected = await selectConnectorTool(
      view,
      call,
      token,
      clients,
      signal,
    );
    signal.throwIfAborted();
    if (!selected) {
      return unavailable;
    }
    const { server, client } = selected;
    // Refresh, connection negotiation and discovery may outlive an account or grant.
    const decision = await set(currentToolDecision$, {
      owner,
      view,
      threadId: chat?.chatThreadId ?? null,
      name: toolName,
      server,
      stateRevision,
    });
    signal.throwIfAborted();
    if (!decision) {
      return stale;
    }
    if (decision === "unavailable") {
      return unavailable;
    }
    const invocation = { ...call, server };
    if (decision === "deny") {
      return set(requestPermission$, context, invocation, signal);
    }

    const prompt = previous?.state.prompt;
    const replay =
      prompt?.kind === "provider" && previous
        ? { key: prompt.key, state: prompt.state, answer: previous.answer }
        : undefined;
    const outcome = await invokeConnectorTool(
      client,
      invocation,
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
              toolContext: [slug, toolName, accountLabel].join(" · "),
            },
          },
        },
        signal,
      ),
    );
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
    signal: AbortSignal,
  ) => {
    const { orgId, userId, connectionId } = owner;
    const run = await set(
      runningToolAccount$,
      owner,
      request.action === "list" ? undefined : request.toolName,
    );
    signal.throwIfAborted();
    if (!run) {
      return unavailable;
    }
    const { view, grant, chatThreadId } = run;
    const chat = chatThreadId ? { orgId, userId, chatThreadId } : null;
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
        state.catalogHash !== view.catalogHash
      ) {
        return stale;
      }
      if (refused(answer)) {
        return ok({ kind: "refused" });
      }
    }
    const context = {
      owner,
      view,
      previous,
      chat,
      accountLabel: run.email ?? connectionId,
    };
    const call = resolveCall(context, request, grant);
    if (call && "status" in call) {
      return call;
    }
    if (call?.server) {
      const { server, toolName } = call;
      const decision = effectiveToolRule(
        view,
        { name: toolName, server },
        grant,
        nowDate(),
      );
      if (decision === "unavailable") {
        return unavailable;
      }
      if (decision === "deny") {
        return set(requestPermission$, context, { ...call, server }, signal);
      }
    }
    const credential = await set(
      connectorToolCredential$,
      owner,
      view.policy.servers,
      call,
      signal,
    );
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
        { ...context, call, credential },
        clients,
        deadline,
      );
    });
    signal.throwIfAborted();
    // SDK errors may contain credentials or provider response data.
    return outcome.ok ? outcome.value : failed;
  },
);
