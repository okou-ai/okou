import { randomUUID } from "node:crypto";
import { withAuditContext } from "../../lib/audit-context";
import { route$ } from "../context/hono";
import { command, type Command } from "ccstate";

import type { RouteEntry, SignalRouteHandler } from "../route-entry";
import type { AuthTokenType } from "../../types/auth";
import {
  requiredAuthContext$,
  setAuthContext$,
  type AuthErrorResponse,
  type AuthOptions,
} from "./auth-context";

interface AuthRouteOptions extends AuthOptions {
  readonly accept?: readonly AuthTokenType[];
}

const FORBIDDEN_TOKEN_TYPE: AuthErrorResponse = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "This endpoint does not accept the provided credential type",
      code: "FORBIDDEN",
    }),
  }),
});

function isCommand<T>(
  handler$: SignalRouteHandler<T>,
): handler$ is Command<T, [AbortSignal]> {
  return "write" in handler$;
}

export function authRoute<T>(
  options: AuthRouteOptions,
  handler$: SignalRouteHandler<T>,
): Command<Promise<T | AuthErrorResponse>, [AbortSignal]> {
  return command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<T | AuthErrorResponse> => {
      const result = await set(requiredAuthContext$, options, signal);
      if ("status" in result) {
        return result;
      }

      if (options.accept && !options.accept.includes(result.tokenType)) {
        return FORBIDDEN_TOKEN_TYPE;
      }

      set(setAuthContext$, result);

      return await withAuditContext(
        { auth: result, requestId: randomUUID(), source: get(route$).path },
        async () => {
          return isCommand(handler$)
            ? await set(handler$, signal)
            : await get(handler$);
        },
      );
    },
  );
}

// Bind only the static policy. Each registration still gets its own auth command.
export function bindAuth(options: AuthRouteOptions) {
  return (
    route: RouteEntry["route"],
    handler$: SignalRouteHandler<unknown>,
  ): RouteEntry => {
    return { route, handler: authRoute(options, handler$) };
  };
}

// Only for endpoints that return 401 for a missing organization.
// Routes using the default 400 keep their explicit policy in bindAuth.
export function bindOrgAuth(
  options: Omit<
    AuthRouteOptions,
    "requireOrganization" | "missingOrganizationStatus"
  >,
) {
  return bindAuth({
    ...options,
    requireOrganization: true,
    missingOrganizationStatus: 401,
  });
}

export const orgRoute = bindOrgAuth({});
export const orgSessionRoute = bindOrgAuth({ accept: ["session"] });
