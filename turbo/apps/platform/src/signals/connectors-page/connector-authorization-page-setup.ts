import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import { command } from "ccstate";
import { createElement } from "react";
import { accept } from "../../lib/accept.ts";
import {
  ConnectorAuthorizationPage,
  ConnectorRecoveryPage,
} from "../../views/okou-page/connector-authorization-page.tsx";
import { apiClient$ } from "../api-client.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { clerk$ } from "../auth.ts";
import { updatePage$ } from "../react-router.ts";
import { setupAuthPageWrapper } from "../route.ts";
import { readConfirmationId$ } from "./connector-oauth-continuation.ts";

export const showConnectorRecovery$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(updatePage$, createElement(ConnectorRecoveryPage), "standalone");
    await set(hideAppSkeleton$, signal);
  },
);

export const setupConnectorAuthorizationPage$ = setupAuthPageWrapper(
  command(async ({ get, set }, signal: AbortSignal) => {
    const attemptId = set(readConfirmationId$);
    if (!attemptId) {
      await set(showConnectorRecovery$, signal);
      return;
    }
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
      await set(showConnectorRecovery$, signal);
      return;
    }
    set(
      updatePage$,
      createElement(ConnectorAuthorizationPage, {
        attemptId,
        pending,
        workspace: clerk.organization.name,
        user:
          clerk.user.primaryEmailAddress?.emailAddress ??
          clerk.user.fullName ??
          clerk.user.id,
      }),
      "standalone",
    );
    await set(hideAppSkeleton$, signal);
  }),
);
