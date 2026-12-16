import type { ToolView } from "./connector-tool-route";
import { command } from "ccstate";
import {
  productAllowsTool,
  toolNameSchema,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type {
  ToolRequest,
  ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { db$ } from "../external/db";
import { nowDate } from "../../lib/time";
import { notFound, conflict, resourceUnavailable } from "../../lib/error";
import {
  effectiveToolRule,
  permitsToolArguments,
  presetServers,
  toolRulesWhere,
  type StoredToolRule,
} from "./connector-tool-policy";
import {
  type ToolContinuation,
  consumeToolForm$,
  permissionPrompt,
  refused,
  saveToolForm$,
} from "./connector-tool-form.service";
import {
  runningToolAccount$,
  type ToolRun,
} from "./connector-tool-access.service";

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

const listToolPermissions$ = command(
  async (
    { get },
    owner: ToolRun,
    request: Extract<ToolRequest, { action: "list" }>,
    view: ToolView,
    signal: AbortSignal,
  ) => {
    const { slug } = owner;
    const { server } = request;
    if (!Object.hasOwn(view.policy.servers, server)) {
      return unavailable;
    }
    const rules = await get(db$)
      .select()
      .from(grants)
      .where(toolRulesWhere(owner));
    signal.throwIfAborted();
    const byName = new Map(
      rules.map((rule) => {
        return [rule.permission, rule];
      }),
    );
    const at = nowDate();
    const tools = request.names
      .filter((name) => {
        return (
          toolNameSchema.safeParse(name).success &&
          productAllowsTool(slug, name)
        );
      })
      .map((name) => {
        const rule = effectiveToolRule(
          view,
          { name, server },
          byName.get(name),
          at,
        );
        return {
          name,
          permission:
            rule === "allow" ? ("allowed" as const) : ("requestable" as const),
        };
      });
    return ok({ kind: "list", tools });
  },
);
function prepareCall(
  request: Exclude<ToolRequest, { action: "list" }>,
  view: ToolView,
  grant: StoredToolRule | null,
  previous: ToolContinuation | null,
) {
  const { slug, toolName } = request;
  if (request.action === "resume") {
    if (
      !previous ||
      previous.state.binding !== view.binding ||
      previous.state.catalogHash !== view.catalogHash
    ) {
      return stale;
    }
    if (refused(previous.answer)) {
      return ok({ kind: "refused" });
    }
  }
  const input =
    request.action === "resume" ? previous?.state.arguments : request.arguments;
  if (!input || !permitsToolArguments(slug, input)) {
    return unavailable;
  }
  const candidates =
    presetServers(view.policy, toolName) ?? Object.keys(view.policy.servers);
  const server =
    request.action === "resume"
      ? previous?.state.server
      : (request.server ??
        (candidates.length === 1 ? candidates[0] : undefined));
  if (!server) {
    return conflict(
      "Multiple MCP servers are available. Specify --server <id>.",
    );
  }
  const decision = effectiveToolRule(
    view,
    { name: toolName, server },
    grant,
    nowDate(),
  );
  if (decision === "unavailable") {
    return unavailable;
  }
  return { input, server, decision };
}

function providerReplay(previous: ToolContinuation | null) {
  if (!previous || previous.state.prompt.kind !== "provider") {
    return undefined;
  }
  const { key, state, payload } = previous.state.prompt;
  return { key, state, payload, answer: previous.answer };
}

// A preview is useful for the CLI and permission editor. It never authorizes
// a network request. The host checks the real operation at the Firewall.
export const runConnectorTool$ = command(
  async (
    { set },
    owner: ToolRun,
    request: ToolRequest,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug, connectionId } = owner;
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
    if (request.action === "list") {
      return await set(listToolPermissions$, owner, request, view, signal);
    }
    const { toolName } = request;
    if (
      !toolNameSchema.safeParse(toolName).success ||
      !productAllowsTool(slug, toolName)
    ) {
      return unavailable;
    }
    const chat = chatThreadId ? { orgId, userId, chatThreadId } : null;
    const previous =
      request.action === "resume" && chat
        ? await set(consumeToolForm$, chat, request, signal)
        : null;
    const call = prepareCall(request, view, grant, previous);
    if ("status" in call) {
      return call;
    }
    const { input, server, decision } = call;
    const binding = {
      slug,
      connectionId,
      toolName,
      server,
      arguments: input,
      binding: view.binding,
      catalogHash: view.catalogHash,
    };
    const account = run.email ?? connectionId;
    if (decision !== "allow") {
      if (request.action !== "call") {
        return stale;
      }
      if (!chat) {
        return noForm;
      }
      const approval = await set(
        saveToolForm$,
        chat,
        {
          ...binding,
          prompt: permissionPrompt(slug, toolName, server, account, input),
        },
        signal,
      );
      // Verify an unlisted name before showing a prompt. This is a CLI
      // discovery hint only. The host always enforces the member's grant.
      return ok(
        presetServers(view.policy, toolName)?.includes(server)
          ? approval
          : { ...approval, verifyToolOn: server },
      );
    }
    if (request.action === "confirm") {
      if (!chat) {
        return noForm;
      }
      const { key, state, payload } = request.prompt;
      return ok(
        await set(
          saveToolForm$,
          chat,
          {
            ...binding,
            prompt: {
              kind: "provider",
              key,
              state,
              payload: {
                ...payload,
                source: slug,
                toolContext: [slug, toolName, server, account].join(" · "),
              },
            },
          },
          signal,
        ),
      );
    }
    return ok({
      kind: "ready",
      server,
      arguments: input,
      replay: providerReplay(previous),
    });
  },
);
