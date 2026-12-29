import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type { ScopeDiffResponse } from "@okouai/api-contracts/contracts/connector-schemas";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorOauthStartContract,
  builtinConnectorOpenIdStartContract,
} from "@okouai/api-contracts/client/connectors";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/client/custom-connectors";
import type {
  PendingConnectorAuthorization,
  ConnectorAccountConnection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { openIsolatedWindow } from "@okouai/ui";
import {
  authorizeDesktopConnector,
  connectorStartHeaders,
} from "./desktop-connector-authorization.ts";
import { command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { reverify$ } from "../reverification.ts";
import { clearConfirmation$ } from "./connector-oauth-continuation.ts";

export interface ConnectorConfirmation {
  readonly attemptId: string;
  readonly pending: PendingConnectorAuthorization;
  readonly selected?: ConnectorAccountConnection;
  readonly changes?: ScopeDiffResponse;
  readonly workspace: string;
  readonly user: string;
}

/** The chat card and confirmation page resolve the same workspace-owned attempt. */
export async function readPendingAuthorization(
  createClient: ApiClientFactory,
  attemptId: string,
  signal?: AbortSignal,
) {
  const result = await accept(
    createClient(connectorAccountsContract).inspect({
      body: { selections: [], oauthAttemptId: attemptId },
      ...(signal ? { fetchOptions: { signal } } : {}),
    }),
    [200, 400, 401, 403],
    signal,
  );
  signal?.throwIfAborted();
  return result.status === 200 ? result.body.pendingAuthorization : undefined;
}

function startConfirmed(
  client: ApiClientFactory,
  { attemptId, pending }: ConnectorConfirmation,
  signal: AbortSignal,
) {
  const { target, account, authMethod, family } = pending;
  const completion = { mode: "web" as const, confirmationId: attemptId };
  const fetchOptions = { signal };
  const extraHeaders = connectorStartHeaders();
  if (target.kind === "custom") {
    return accept(
      client(customConnectorOAuth2Contract).start({
        params: { id: target.customConnectorId },
        body: { account, completion },
        extraHeaders,
        fetchOptions,
      }),
      [200],
      signal,
    );
  }
  const request = {
    params: { connectorSlug: target.connectorSlug },
    body: { account, authMethod, completion },
    extraHeaders,
    fetchOptions,
  };
  if (family === "automatic") {
    return accept(
      client(builtinConnectorAutomaticContract).start(request),
      [200],
      signal,
    );
  }
  if (family === "openid") {
    return accept(
      client(builtinConnectorOpenIdStartContract).start(request),
      [200],
      signal,
    );
  }
  return accept(
    client(builtinConnectorOauthStartContract).start(request),
    [200],
    signal,
  );
}

export const confirmConnectorAuthorization$ = command(
  async ({ get, set }, details: ConnectorConfirmation, signal: AbortSignal) => {
    if (!(await set(reverify$, signal))) {
      return;
    }
    // Older Desktop versions still need their shared-session popup.
    const popup =
      window.okouDesktop && !window.okouDesktop.connector
        ? openIsolatedWindow()
        : null;
    if (popup && popup.kind !== "opened") {
      return "blocked" as const;
    }
    let pendingWindow = popup?.window;
    const launch = async () => {
      const { body } = await startConfirmed(get(apiClient$), details, signal);
      signal.throwIfAborted();
      if (
        !("authorizationUrl" in body) ||
        body.oauthAttemptId !== details.attemptId
      ) {
        throw new Error("Unexpected connector confirmation");
      }
      set(clearConfirmation$);
      if (window.okouDesktop?.connector) {
        const connectionId = await authorizeDesktopConnector(
          get(apiClient$),
          body,
          details.pending.target,
          details.pending.account,
          signal,
        );
        return connectionId ? ("connected" as const) : ("expired" as const);
      }
      if (!pendingWindow) {
        window.location.assign(body.authorizationUrl);
        return;
      }
      if (pendingWindow.closed) {
        throw new Error("Authorization window closed");
      }
      pendingWindow.location.href = body.authorizationUrl;
      pendingWindow = undefined;
      return "opened" as const;
    };
    return await launch().finally(() => {
      pendingWindow?.close();
    });
  },
);
