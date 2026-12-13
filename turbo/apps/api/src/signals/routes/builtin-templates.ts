import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { command } from "ccstate";
import { bindOrgAuth } from "../auth/auth-route";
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

const getBuiltinTemplatesRoute = bindOrgAuth({
  acceptAnySandboxCapability: true,
});

export const builtinTemplatesRoutes: readonly RouteEntry[] = [
  getBuiltinTemplatesRoute(builtinTemplatesContract.get, getBuiltinTemplates$),
];
