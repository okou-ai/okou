import {
  CONNECTOR_CHECK_AWS_CONTEXT_HEADER,
  CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
  connectorCheckContract,
} from "@okouai/api-contracts/contracts/connector-check";
import { command } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { resolveConnectorCheck$ } from "../services/connector-check.service";
import { notFound } from "../../lib/error";

const checkInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(bodyResultOf(connectorCheckContract.check));
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const result = await set(
    resolveConnectorCheck$,
    {
      request: bodyResult.data,
      includeRunAccount:
        auth.tokenType === "agent" &&
        get(queryOf(connectorCheckContract.check)).includeRunAccount === "true",
      orgId: auth.orgId,
      userId: auth.userId,
      stateSource:
        auth.tokenType === "agent"
          ? { kind: "run", runId: auth.runId }
          : { kind: "stored" },
    },
    signal,
  );
  signal.throwIfAborted();
  if (result.kind === "not-found") {
    return notFound("Agent run not found");
  }
  if (result.awsContextIncomplete === true) {
    set(
      setResHeader$,
      CONNECTOR_CHECK_AWS_CONTEXT_HEADER,
      CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
    );
  }
  return { status: 200 as const, body: result.diagnostic };
});

export const connectorCheckRoutes: readonly RouteEntry[] = [
  {
    route: connectorCheckContract.check,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      checkInner$,
    ),
  },
];
