import { waitUntil } from "../context/wait-until";
import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import { builtinConnectorExternalCodeSessionContract } from "@okouai/api-contracts/contracts/connectors";
import type {
  AppRoute,
  SchemaOutput,
} from "@okouai/api-contracts/contracts/trpc-contract";
import { command, type Command } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  completeBuiltinConnectorExternalCodeSession$,
  startBuiltinConnectorExternalCodeSession$,
} from "../services/builtin-connector-external-code.service";

const connectorWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

export function builtinConnectorSessionRoute<
  TRoute extends AppRoute & {
    readonly pathParams: unknown;
    readonly body: unknown;
  },
  TArgs,
  TResult extends object,
>(
  route: TRoute,
  target$: Command<Promise<TResult>, [TArgs, AbortSignal]>,
  mapInput: (input: {
    readonly orgId: string;
    readonly userId: string;
    readonly params: SchemaOutput<TRoute["pathParams"]>;
    readonly body: SchemaOutput<TRoute["body"]>;
  }) => TArgs,
  reverify = true,
): RouteEntry {
  const handler$ = command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(route));
    const body = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      target$,
      mapInput({
        orgId: auth.orgId,
        userId: auth.userId,
        params,
        body: body.data,
      }),
      signal,
    );
    if ("getStartedTaskEventId" in result) {
      const { getStartedTaskEventId, ...response } = result;
      if (typeof getStartedTaskEventId === "string" && getStartedTaskEventId) {
        waitUntil(
          "refresh_get_started_task",
          set(refreshGetStartedTask$, getStartedTaskEventId, signal),
        );
      }
      return response;
    }
    return result;
  });
  return {
    route,
    handler: authRoute(
      {
        ...connectorWriteAuth,
        ...(reverify ? { reverify: "connectorAuthorization" as const } : {}),
      },
      handler$,
    ),
  };
}

export const builtinConnectorsExternalCodeRoutes: readonly RouteEntry[] = [
  builtinConnectorSessionRoute(
    builtinConnectorExternalCodeSessionContract.create,
    startBuiltinConnectorExternalCodeSession$,
    (input) => {
      return {
        orgId: input.orgId,
        userId: input.userId,
        connectorSlug: input.params.connectorSlug,
        authMethod: input.body.authMethod,
        account: input.body.account,
      };
    },
  ),
  builtinConnectorSessionRoute(
    builtinConnectorExternalCodeSessionContract.complete,
    completeBuiltinConnectorExternalCodeSession$,
    (input) => {
      return {
        orgId: input.orgId,
        userId: input.userId,
        connectorSlug: input.params.connectorSlug,
        sessionId: input.params.sessionId,
        sessionToken: input.body.sessionToken,
        code: input.body.code,
      };
    },
  ),
];
