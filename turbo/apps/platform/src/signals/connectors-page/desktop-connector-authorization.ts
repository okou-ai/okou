import { CONNECTOR_RETURN_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/client/connector-oauth-completion";
import type {
  ConnectorAccountTarget,
  ConnectorAccountMutationIntent,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import type { ApiClientFactory } from "../api-client.ts";
import { isChatActionLocation } from "../integration-continuation.ts";
import {
  ConnectorConnectionError,
  readConnectorOAuthCompletion,
} from "../okou-page/settings/connector-accounts.ts";

export function connectorStartHeaders(): Record<string, string> {
  const actionId = /^\/actions\/([a-f0-9-]{36})$/u.exec(
    window.location.pathname,
  )?.[1];
  return {
    ...(window.okouDesktop?.connector
      ? { [CONNECTOR_RETURN_HEADER]: "desktop" }
      : {}),
    ...(actionId ? { "X-Okou-Chat-Action": actionId } : {}),
  };
}

// Standalone connection pages render failures next to the retry action.
// Directory and settings launches keep their existing transient notice.
function connectionFailure(message: string) {
  if (isChatActionLocation(window.location)) {
    throw new ConnectorConnectionError(message);
  }
  toast.error(message);
  return null;
}

// The system browser can hand back a ticket, but only this window has
// the start cookie and authenticated session required to redeem it.
export async function authorizeDesktopConnector(
  client: ApiClientFactory,
  start: { readonly oauthAttemptId: string; readonly authorizationUrl: string },
  target: ConnectorAccountTarget,
  account: ConnectorAccountMutationIntent,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const bridge = window.okouDesktop?.connector;
  if (!bridge) {
    throw new Error("Desktop connector unavailable");
  }
  const attemptId = start.oauthAttemptId;
  const cancel = () => {
    bridge.cancel(attemptId);
  };
  signal.addEventListener("abort", cancel, { once: true });
  const notice = toast.info(
    i18n.t(($) => {
      return $.connectors.callback.finishing;
    }),
    {
      duration: Number.POSITIVE_INFINITY,
      dismissible: false,
      action: {
        label: i18n.t(($) => {
          return $.connectors.actions.cancel;
        }),
        onClick: cancel,
      },
    },
  );
  const ticket = await bridge
    .open(attemptId, start.authorizationUrl)
    .finally(() => {
      signal.removeEventListener("abort", cancel);
      toast.dismiss(notice);
    });
  signal.throwIfAborted();
  if (ticket === null) {
    return null;
  }
  if (ticket === "failed" || ticket === "expired") {
    return connectionFailure(
      ticket === "failed"
        ? i18n.t(($) => {
            return $.connectors.connectDialog.errors.authorizationWindow;
          })
        : i18n.t(($) => {
            return $.connectors.connectDialog.errors.expired;
          }),
    );
  }
  const response = await accept(
    client(connectorOAuthCompletionContract).complete({
      body: { kind: "return", attemptId, ticket },
      fetchOptions: { signal },
    }),
    [200, 400, 401, 403],
    signal,
  );
  signal.throwIfAborted();
  if (response.status !== 200 || response.body.status !== "success") {
    return connectionFailure(
      response.status === 200 && response.body.status === "error"
        ? response.body.message
        : i18n.t(($) => {
            return $.connectors.callback.oauthRecovery;
          }),
    );
  }
  const connectionId = await readConnectorOAuthCompletion(
    client,
    target,
    account,
    attemptId,
    signal,
  );
  signal.throwIfAborted();
  if (!connectionId && isChatActionLocation(window.location)) {
    throw new ConnectorConnectionError(
      i18n.t(($) => {
        return $.connectors.callback.oauthRecovery;
      }),
    );
  }
  return connectionId;
}
