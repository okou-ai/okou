import { runInnerVoiceContract } from "@okouai/api-contracts/contracts/runners";
import { command, computed } from "ccstate";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createConnectorWhisper } from "../services/connector-whisper.service";
import { createSubscriptionUsageWhisper } from "../services/runner-subscription-usage.service";
import { createSuggestionWhisper } from "../services/suggestion-whisper.service";

const sandbox$ = computed((get) => {
  const auth = get(authContext$);
  if (auth.tokenType !== "sandbox") {
    throw new Error("Inner Voice requires a sandbox token");
  }
  return auth;
});
const connectorPrompt$ = createConnectorWhisper(sandbox$);
const readOnlyPrompts = Object.freeze({
  suggestions: createSuggestionWhisper(sandbox$),
  subscriptionUsage: createSubscriptionUsageWhisper(sandbox$),
});

function innerVoiceRoute(
  source: keyof typeof runInnerVoiceContract,
): RouteEntry {
  const route = runInnerVoiceContract[source];
  const body$ = bodyResultOf(route);
  const handler$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const prompt =
      source === "connectors"
        ? await set(connectorPrompt$, signal)
        : await get(readOnlyPrompts[source]);
    signal.throwIfAborted();
    return { status: 200 as const, body: { prompt } };
  });
  return {
    route,
    handler: authRoute(
      { accept: ["sandbox"], acceptAnySandboxCapability: true },
      handler$,
    ),
  };
}

export const runInnerVoiceRoutes: readonly RouteEntry[] = [
  innerVoiceRoute("connectors"),
  innerVoiceRoute("suggestions"),
  innerVoiceRoute("subscriptionUsage"),
];
