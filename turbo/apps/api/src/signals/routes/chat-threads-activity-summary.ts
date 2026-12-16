import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { requestActivitySummary$ } from "../services/chat-activity-summary.service";

const body$ = bodyResultOf(chatThreadActivitySummaryContract.summarize);
const summarize$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadActivitySummaryContract.summarize));
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  const panel =
    auth.tokenType === "session" &&
    get(queryOf(chatThreadActivitySummaryContract.summarize))?.panel === "1" &&
    isFeatureEnabled(
      FeatureSwitchKey.ChatRunActivity,
      await set(loadUserFeatureSwitchContext$, auth.orgId, auth.userId, signal),
    );
  const result = await set(
    requestActivitySummary$,
    {
      panel,
      threadId: params.id,
      runId: body.data.runId,
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
  if (result.kind === "not-found") {
    return notFound("Chat run not found");
  }
  if (!panel) {
    delete result.response.panel;
  }
  return { status: 200 as const, body: result.response };
});
export const chatThreadActivitySummaryRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadActivitySummaryContract.summarize,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      summarize$,
    ),
  },
];
