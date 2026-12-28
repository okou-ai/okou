import { isDeepStrictEqual } from "node:util";
import { command } from "ccstate";
import { mcpEndpointFirewallBase } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import type { FirewallAuth } from "../../types/auth";
import type { FirewallAuthBody } from "./agent-webhook-firewall-auth.service";
import { runningToolAccount$ } from "./connector-tool-access.service";
import { consumeToolForm$, refused } from "./connector-tool-form.service";

function matchesEndpoint(base: string | undefined, endpoint: string) {
  return URL.canParse(endpoint) && base === mcpEndpointFirewallBase(endpoint);
}

// The host enforces tool permissions before any credential lookup. Bind a
// credential to the selected account and consume any one-time provider answer.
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
      allowThreadlessRun: true as const,
    };
    const account = await set(runningToolAccount$, owner, undefined, signal);
    signal.throwIfAborted();
    if (!account) {
      return false;
    }
    const { view, chatThreadId } = account;
    const server = view.servers.find(({ endpoint }) => {
      return endpoint === request.endpoint;
    });
    if (!server) {
      return false;
    }
    const call = request.confirmation;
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
    if (!chatThreadId) {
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
      ({ state, answer }) => {
        return (
          !refused(answer) &&
          state.prompt.kind === "provider" &&
          state.server === server.id &&
          state.binding === view.binding &&
          state.catalogHash === view.catalogHash &&
          state.prompt.state === requestState &&
          isDeepStrictEqual(state.arguments, input) &&
          isDeepStrictEqual(inputResponses, { [state.prompt.key]: answer })
        );
      },
      signal,
    );
    return approved !== null;
  },
);
