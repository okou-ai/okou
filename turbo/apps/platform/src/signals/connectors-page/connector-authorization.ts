import { ConnectorConnectionError } from "../okou-page/settings/connector-accounts.ts";
import { i18n } from "../../i18n/index.ts";
import type { ScopeDiffResponse } from "@okouai/api-contracts/contracts/connector-schemas";
import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";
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
import { apiClient$ } from "../api-client.ts";
import { reverifyWithPrompt$ } from "../reverification.ts";

export interface ConnectorConfirmation {
  readonly actionId: string;
  readonly attemptId: string;
  readonly pending: PendingConnectorAuthorization;
  readonly selected?: ConnectorAccountConnection;
  readonly changes?: ScopeDiffResponse;
  readonly workspace: string;
  readonly user: string;
}

function unavailableAuthorization() {
  return new ConnectorConnectionError(
    i18n.t(($) => {
      return $.connectors.callback.oauthRecovery;
    }),
  );
}

export const confirmConnectorAuthorization$ = command(
  async ({ get, set }, details: ConnectorConfirmation, signal: AbortSignal) => {
    signal.throwIfAborted();
    const desktop = window.okouDesktop?.connector;
    const popup = desktop ? null : openIsolatedWindow();
    if (popup && popup.kind !== "opened") {
      return "blocked" as const;
    }
    let pendingWindow = popup?.window;
    const closeWindow = () => {
      pendingWindow?.close();
      pendingWindow = undefined;
    };
    const launch = async () => {
      // A Clerk challenge needs the original page. After the prompt, a fresh
      // click can open another window without consuming this attempt.
      const verified = await set(reverifyWithPrompt$, closeWindow, signal);
      signal.throwIfAborted();
      if (!verified) {
        return;
      }
      if (!desktop && (!pendingWindow || pendingWindow.closed)) {
        return "ready" as const;
      }
      const response = await accept(
        get(apiClient$)(chatActionsContract).decide({
          params: { actionId: details.actionId },
          body: { choice: "open" },
          extraHeaders: connectorStartHeaders(),
          fetchOptions: { signal },
        }),
        [200, 202, 404, 409],
        signal,
      );
      signal.throwIfAborted();
      if (response.status !== 202) {
        if (response.status === 200 && response.body.status === "completed") {
          return "connected" as const;
        }
        throw unavailableAuthorization();
      }
      const destination = new URL(response.body.url);
      if (
        destination.protocol !== "https:" ||
        destination.username ||
        destination.password
      ) {
        throw new Error("Invalid connector authorization destination");
      }
      if (desktop) {
        const connectionId = await authorizeDesktopConnector(
          get(apiClient$),
          {
            oauthAttemptId: details.attemptId,
            authorizationUrl: response.body.url,
          },
          details.pending.target,
          details.pending.account,
          signal,
        );
        // Starting the native sheet already consumed the confirmation ID.
        return connectionId ? ("connected" as const) : ("cancelled" as const);
      }
      if (!pendingWindow || pendingWindow.closed) {
        throw unavailableAuthorization();
      }
      pendingWindow.location.href = response.body.url;
      pendingWindow = undefined;
      return "opened" as const;
    };
    return await launch().finally(closeWindow);
  },
);
