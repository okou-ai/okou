import { isDeepStrictEqual } from "node:util";
import { command } from "ccstate";
import {
  productAllowsTool,
  toolNameSchema,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { mcpEndpointFirewallBase } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import type { FirewallAuth } from "../../types/auth";
import type { FirewallAuthBody } from "./agent-webhook-firewall-auth.service";
import { nowDate } from "../../lib/time";
import { runningToolAccount$ } from "./connector-tool-access.service";
import { consumeToolForm$, refused } from "./connector-tool-form.service";
import {
  effectiveToolRule,
  permitsToolArguments,
} from "./connector-tool-policy";

function matchesEndpoint(base: string | undefined, endpoint: string) {
  return URL.canParse(endpoint) && base === mcpEndpointFirewallBase(endpoint);
}

// Only the host firewall token can reach this decision. The host extracts the
// method, name and arguments from the exact request it has buffered.
export const admitMcpFirewallRequest$ = command(
  async (
    { set },
    auth: FirewallAuth,
    match: FirewallAuthBody["matchedFirewall"],
    request: FirewallMcpRequest,
    signal: AbortSignal,
  ) => {
    if (!match) {
      return false;
    }
    const { connectorSlug: slug, sourceId: connectionId } = match;
    if (
      !slug ||
      !connectionId ||
      match.name !== slug ||
      !matchesEndpoint(match.base, request.endpoint)
    ) {
      return false;
    }
    const owner = {
      ...auth,
      slug,
      connectionId,
      liveSelection: "chat" as const,
    };
    const call = request.method === "tools/call" ? request.call : undefined;
    const account = await set(runningToolAccount$, owner, call?.name);
    signal.throwIfAborted();
    if (!account) {
      return false;
    }
    const { view, grant, chatThreadId } = account;
    const server = Object.keys(view.policy.servers).find((id) => {
      return view.policy.servers[id]?.endpoint === request.endpoint;
    });
    if (!server) {
      return false;
    }
    if (!call) {
      return true;
    }
    const {
      name,
      arguments: input,
      confirmationId,
      inputResponses,
      requestState,
    } = call;
    if (
      !toolNameSchema.safeParse(name).success ||
      !productAllowsTool(slug, name) ||
      !permitsToolArguments(slug, input) ||
      effectiveToolRule(view, { name, server }, grant, nowDate()) !== "allow"
    ) {
      return false;
    }
    if (!confirmationId) {
      return inputResponses === undefined && requestState === undefined;
    }
    if (!chatThreadId || !inputResponses) {
      return false;
    }
    const approved = await set(
      consumeToolForm$,
      { orgId: auth.orgId, userId: auth.userId, chatThreadId },
      {
        action: "resume",
        slug,
        connectionId,
        toolName: name,
        requestId: confirmationId,
      },
      signal,
      ({ state, answer }) => {
        return (
          !refused(answer) &&
          state.prompt.kind === "provider" &&
          state.server === server &&
          state.binding === view.binding &&
          state.catalogHash === view.catalogHash &&
          state.prompt.state === requestState &&
          isDeepStrictEqual(state.arguments, input) &&
          isDeepStrictEqual(inputResponses, { [state.prompt.key]: answer })
        );
      },
    );
    return approved !== null;
  },
);
