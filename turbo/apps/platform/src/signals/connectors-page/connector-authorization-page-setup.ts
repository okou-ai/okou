import { connectorAccountTargetKey } from "@okouai/api-contracts/validators/connector-accounts";
import type { PendingConnectorAuthorization } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import { command } from "ccstate";
import { createElement } from "react";
import { accept } from "../../lib/accept.ts";
import {
  ConnectorAuthorizationPage,
  ConnectorRecoveryPage,
} from "../../views/okou-page/connector-authorization-page.tsx";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { clerk$ } from "../auth.ts";
import { updatePage$ } from "../react-router.ts";

export const showConnectorRecovery$ = command(
  async (
    { set },
    context: {
      readonly threadId?: string | null;
      readonly connectorSlug?: string | null;
    },
    signal: AbortSignal,
  ) => {
    set(
      updatePage$,
      createElement(ConnectorRecoveryPage, context),
      "standalone",
    );
    await set(hideAppSkeleton$, signal);
  },
);

async function readConfirmationAccount(
  createClient: ApiClientFactory,
  pending: PendingConnectorAuthorization,
  signal: AbortSignal,
) {
  const { account, target, authMethod } = pending;
  if (account.intent === "add") {
    return {};
  }
  const client = createClient(connectorAccountsContract);
  const params = { connectionId: account.connectionId };
  const fetchOptions = { signal };
  const result = await accept(
    client.connection({ params, query: target, fetchOptions }),
    [200, 404],
    signal,
  );
  if (
    result.status === 404 ||
    result.body.id !== account.connectionId ||
    result.body.authMethod !== authMethod ||
    connectorAccountTargetKey(result.body.target) !==
      connectorAccountTargetKey(target)
  ) {
    return null;
  }
  const selected = result.body;
  if (target.kind !== "builtin" || !selected.scopeMismatch) {
    return { selected };
  }
  const changes = await accept(
    client.scopeDiff({
      params,
      query: { connectorSlug: target.connectorSlug },
      fetchOptions,
    }),
    [200, 404],
    signal,
  );
  return changes.status === 200 ? { selected, changes: changes.body } : null;
}

export const setupConnectorAuthorizationPage$ = command(
  async (
    { get, set },
    actionId: string,
    attemptId: string,
    threadId: string | null,
    signal: AbortSignal,
  ) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const result = await accept(
      get(apiClient$)(connectorAccountsContract).inspect({
        body: { selections: [], oauthAttemptId: attemptId },
        fetchOptions: { signal },
      }),
      [200, 400, 401, 403],
      signal,
    );
    signal.throwIfAborted();
    const pending =
      result.status === 200 ? result.body.pendingAuthorization : undefined;
    if (!pending || !clerk.user || !clerk.organization) {
      await set(showConnectorRecovery$, { threadId }, signal);
      return;
    }
    const account = await readConfirmationAccount(
      get(apiClient$),
      pending,
      signal,
    );
    signal.throwIfAborted();
    if (!account) {
      await set(
        showConnectorRecovery$,
        {
          threadId,
          connectorSlug:
            pending.target.kind === "builtin"
              ? pending.target.connectorSlug
              : null,
        },
        signal,
      );
      return;
    }
    set(
      updatePage$,
      createElement(ConnectorAuthorizationPage, {
        actionId,
        attemptId,
        threadId,
        pending,
        ...account,
        workspace: clerk.organization.name,
        user:
          clerk.user.primaryEmailAddress?.emailAddress ??
          clerk.user.fullName ??
          clerk.user.id,
      }),
      "standalone",
    );
    await set(hideAppSkeleton$, signal);
  },
);
