import { workspaceMcpOnly } from "./google-workspace-access";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { command } from "ccstate";
import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  productAllowsTool,
  toolNameSchema,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type {
  ToolRequest,
  ToolResult,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { nowDate } from "../../lib/time";
import { notFound, conflict, resourceUnavailable } from "../../lib/error";
import {
  allowedMcpTools,
  isGmailTrashTool,
  needsGmailAttachmentCheck,
  permitsToolArguments,
  type StoredToolRule,
} from "./connector-tool-policy";
import {
  type ToolContinuation,
  consumeToolForm$,
  refused,
  saveToolForm$,
} from "./connector-tool-form.service";
import {
  runningToolAccount$,
  type ToolRun,
  type ToolView,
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

function defaultToolServer(servers: ToolView["servers"], toolName: string) {
  if (servers.length === 1) {
    return servers[0]?.id;
  }
  const candidates = servers.filter(({ toolPermissions }) => {
    return Object.hasOwn(toolPermissions, toolName);
  });
  return candidates.length === 1 ? candidates[0]?.id : undefined;
}

function prepareCall(
  request: ToolRequest,
  view: ToolView,
  grant: StoredToolRule | null,
  previous: ToolContinuation | null,
  remediation: boolean,
) {
  const { slug, toolName } = request;
  if (request.action === "resume") {
    if (!previous) {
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
  const server =
    request.action === "resume"
      ? previous?.state.server
      : (request.server ?? defaultToolServer(view.servers, toolName));
  if (!server) {
    return conflict(
      "Multiple MCP servers are available. Specify --server <id>.",
    );
  }
  const target = view.servers.find(({ id }) => {
    return id === server;
  });
  if (!target) {
    return unavailable;
  }
  const overrides =
    grant && (!grant.expiresAt || grant.expiresAt > nowDate())
      ? { [grant.permission]: grant.action }
      : undefined;
  const allowed = allowedMcpTools(
    slug,
    target.toolPermissions,
    overrides,
    remediation,
  ).includes(toolName);
  return {
    input,
    server,
    allowed,
    preset: Object.hasOwn(target.toolPermissions, toolName),
  };
}

function providerReplay(previous: ToolContinuation | null) {
  if (!previous || previous.state.prompt.kind !== "provider") {
    return undefined;
  }
  const { key, state, payload } = previous.state.prompt;
  return { key, state, payload, answer: previous.answer };
}

function permitsRemediatedGmailRequest(request: ToolRequest) {
  const { slug, toolName } = request;
  if (needsGmailAttachmentCheck(slug, toolName)) {
    return false;
  }
  if (request.action !== "confirm" || !isGmailTrashTool(slug, toolName)) {
    return true;
  }
  const { prompt } = request;
  const { properties, required } = prompt.payload.requestedSchema;
  const field = properties.approval_choice;
  if (
    !prompt.state ||
    prompt.key !== "approval_choice" ||
    !required?.includes("approval_choice") ||
    Object.keys(properties).length !== 1 ||
    !field ||
    !isSingleSelectEnumField(field)
  ) {
    return false;
  }
  const options = mcpElicitationFieldOptions(field)?.map(({ value }) => {
    return value;
  });
  return (
    options?.length === 2 &&
    options.includes("ALLOW_ONCE") &&
    options.includes("DENY_ONCE")
  );
}

// Only approval requests and saved answers need the API. Recheck the grant
// before opening a prompt or returning a continuation to the CLI.
export const runConnectorTool$ = command(
  async (
    { set },
    owner: ToolRun,
    request: ToolRequest,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug, connectionId } = owner;
    const run = await set(runningToolAccount$, owner, request.toolName, signal);
    signal.throwIfAborted();
    if (!run) {
      return unavailable;
    }
    const { view, grant, chatThreadId } = run;
    const { toolName } = request;
    if (
      !toolNameSchema.safeParse(toolName).success ||
      !productAllowsTool(slug, toolName)
    ) {
      return unavailable;
    }
    const remediation =
      (needsGmailAttachmentCheck(slug, toolName) ||
        isGmailTrashTool(slug, toolName)) &&
      workspaceMcpOnly(
        await set(loadUserFeatureSwitchContext$, orgId, userId, signal),
      );
    if (remediation && !permitsRemediatedGmailRequest(request)) {
      return unavailable;
    }
    const chat = chatThreadId ? { orgId, userId, chatThreadId } : null;
    const previous =
      request.action === "resume" && chat
        ? await set(
            consumeToolForm$,
            chat,
            { ...request, view },
            undefined,
            signal,
          )
        : null;
    const call = prepareCall(request, view, grant, previous, remediation);
    if ("status" in call) {
      return call;
    }
    const { input, server, allowed, preset } = call;
    const binding = {
      slug,
      connectionId,
      toolName,
      server,
      arguments: input,
      binding: view.binding,
      catalogHash: view.catalogHash,
    };
    if (!allowed) {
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
          prompt: { kind: "okou" },
        },
        signal,
        request.presentation,
      );
      // Verify an unlisted name before showing a prompt. This is a CLI
      // discovery hint only. The host always enforces the member's grant.
      return approval.status !== 200 || preset
        ? approval
        : ok({ ...approval.body, verifyToolOn: server });
    }
    if (request.action === "confirm") {
      if (!chat) {
        return noForm;
      }
      const { key, state, payload } = request.prompt;
      return await set(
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
              toolContext: [
                slug,
                toolName,
                server,
                run.email ?? connectionId,
              ].join(" · "),
            },
          },
        },
        signal,
        request.presentation,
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
