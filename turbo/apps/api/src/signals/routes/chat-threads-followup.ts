import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { requestChatThreadFollowup$ } from "../services/chat-thread-followup.service";

const body$ = bodyResultOf(chatThreadFollowupContract.suggest);
const suggest$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatThreadFollowupContract.suggest));
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  const result = await set(
    requestChatThreadFollowup$,
    {
      threadId: params.id,
      userEventId: body.data.userEventId,
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
  if (result.kind === "not-found") {
    return notFound("Chat thread not found");
  }
  return { status: 200 as const, body: result.response };
});

export const chatThreadFollowupRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadFollowupContract.suggest,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
        oauthScope: "okou:chat:read",
      },
      suggest$,
    ),
  },
];
