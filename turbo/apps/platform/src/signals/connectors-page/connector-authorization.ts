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

function startConfirmed(
  client: ApiClientFactory,
  { attemptId, pending }: ConnectorConfirmation,
  signal: AbortSignal,
) {
  const { target, account, authMethod, family } = pending;
  const completion = { mode: "web" as const, confirmationId: attemptId };
  const fetchOptions = { signal };
  if (target.kind === "custom") {
    return accept(
      client(customConnectorOAuth2Contract).start({
        params: { id: target.customConnectorId },
        body: { account, completion },
        fetchOptions,
      }),
      [200],
      signal,
    );
  }
  const request = {
    params: { connectorSlug: target.connectorSlug },
    body: { account, authMethod, completion },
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
    // Desktop sends external top-level navigation to the system browser.
    // Reserve its shared-session popup before consuming the confirmation.
    const popup = window.okouDesktop ? openIsolatedWindow() : null;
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
