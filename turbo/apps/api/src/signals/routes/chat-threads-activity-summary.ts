import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { lastThreadRunMeta as meta } from "@okouai/db/schema/last-thread-run-meta";
import { and, eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { requestActivitySummary$ } from "../services/chat-activity-summary.service";

const readActivity$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const { id } = get(
    pathParamsOf(chatThreadActivitySummaryContract.readActivity),
  );
  set(setResHeader$, "Cache-Control", "private, no-store");
  // The terminal event can arrive before a replica has replayed the upsert.
  const [row] = await set(writeDb$)
    .select({
      runId: meta.lastRunId,
      activity: meta.activity,
      completedAt: meta.completedAt,
    })
    .from(meta)
    .where(
      and(
        eq(meta.chatThreadId, id),
        eq(meta.userId, auth.userId),
        eq(meta.orgId, auth.orgId),
      ),
    );
  const activity = row?.activity;
  return {
    status: 200 as const,
    body: row
      ? {
          runId: row.runId,
          completedAt: row.completedAt.toISOString(),
          // An older writer can advance last_run_id without touching activity.
          activity:
            activity?.runId === row.runId
              ? {
                  panel: activity.panel,
                  plan: activity.plan,
                  subagents: activity.subagents,
                }
              : null,
        }
      : null,
  };
});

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
  const result = await set(
    requestActivitySummary$,
    {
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
  return { status: 200 as const, body: result.response };
});
export const chatThreadActivitySummaryRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadActivitySummaryContract.readActivity,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      readActivity$,
    ),
  },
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
