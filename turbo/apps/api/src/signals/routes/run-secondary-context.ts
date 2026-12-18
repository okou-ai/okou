import { runSecondaryContextContract } from "@okouai/api-contracts/contracts/runners";
import { command, computed } from "ccstate";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createSecondaryContext } from "../services/run-secondary-context.service";

const sandbox$ = computed((get) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "sandbox") {
    throw new Error("Secondary context requires a sandbox token");
  }
  return auth;
});
const generate$ = createSecondaryContext(sandbox$);
const body$ = bodyResultOf(runSecondaryContextContract.generate);
const secondaryContext$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const prompt = await set(generate$, signal);
  return { status: 200 as const, body: { prompt } };
});

export const runSecondaryContextRoutes: readonly RouteEntry[] = [
  {
    route: runSecondaryContextContract.generate,
    handler: authRoute(
      { accept: ["sandbox"], acceptAnySandboxCapability: true },
      secondaryContext$,
    ),
  },
];
