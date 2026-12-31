import { command, computed, state } from "ccstate";
import { mcpConsentRequest } from "../mcp-request.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { searchParams$ } from "../route.ts";

export const MCP_EXAMPLES = ["computer", "agents", "files", "apps"] as const;
export type McpExampleId = (typeof MCP_EXAMPLES)[number];

const mcpExampleTabState$ = state<McpExampleId>("computer");
const mcpExampleAutoPlayState$ = state(true);

export const mcpExampleTab$ = computed((get) => {
  return get(mcpExampleTabState$);
});

export const mcpExampleAutoPlay$ = computed((get) => {
  return get(mcpExampleAutoPlayState$);
});

export const selectMcpExample$ = command(({ set }, id: McpExampleId) => {
  set(mcpExampleTabState$, id);
  set(mcpExampleAutoPlayState$, false);
});

export const advanceMcpExample$ = command(({ get, set }) => {
  if (!get(mcpExampleAutoPlayState$)) {
    return;
  }
  const current = get(mcpExampleTabState$);
  const nextIndex = (MCP_EXAMPLES.indexOf(current) + 1) % MCP_EXAMPLES.length;
  set(mcpExampleTabState$, MCP_EXAMPLES[nextIndex]);
});

export const stopMcpExampleAutoPlay$ = command(({ set }) => {
  set(mcpExampleAutoPlayState$, false);
});

export const mcpConsentRequest$ = computed(async (get) => {
  const request = mcpConsentRequest(get(searchParams$));
  if (!request || !get(authenticatedSessionKey$)) {
    return null;
  }
  return (await get(onboardingStatus$)).needsOnboarding ? request : null;
});
