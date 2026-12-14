import { chatThreadEstimatesContract } from "@okouai/api-contracts/contracts/chat-threads";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { readChatThreadRunEstimates$ } from "../services/run-estimate.service";

const body$ = bodyResultOf(chatThreadEstimatesContract.read);
const readEstimates$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(chatThreadEstimatesContract.read));
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  const result = await set(
    readChatThreadRunEstimates$,
    {
      threadId: id,
      orgId: auth.orgId,
      userId: auth.userId,
      runIds: body.data.runIds,
    },
    signal,
  );
  return result === null
    ? notFound("Chat thread not found")
    : { status: 200 as const, body: result };
});

export const chatThreadEstimatesRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadEstimatesContract.read,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
      },
      readEstimates$,
    ),
  },
];
