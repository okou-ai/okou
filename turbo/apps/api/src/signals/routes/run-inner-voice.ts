import { runInnerVoiceContract } from "@okouai/api-contracts/contracts/runners";
import { command, computed } from "ccstate";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createConnectorWhisper } from "../services/connector-whisper.service";

const sandbox$ = computed((get) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "sandbox") {
    throw new Error("Inner Voice requires a sandbox token");
  }
  return auth;
});
const generate$ = createConnectorWhisper(sandbox$);
const body$ = bodyResultOf(runInnerVoiceContract.connectors);
const connectors$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const prompt = await set(generate$, signal);
  return { status: 200 as const, body: { prompt } };
});

export const runInnerVoiceRoutes: readonly RouteEntry[] = [
  {
    route: runInnerVoiceContract.connectors,
    handler: authRoute(
      { accept: ["sandbox"], acceptAnySandboxCapability: true },
      connectors$,
    ),
  },
];
