import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { command } from "ccstate";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";

const BUILTIN_TEMPLATES_RESPONSE = buildBuiltinTemplatesResponse();

const getBuiltinTemplates$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "private, max-age=300");
  return {
    status: 200 as const,
    body: BUILTIN_TEMPLATES_RESPONSE,
  };
});

export const builtinTemplatesRoutes: readonly RouteEntry[] = [
  {
    route: builtinTemplatesContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        acceptAnySandboxCapability: true,
      },
      getBuiltinTemplates$,
    ),
  },
];
