import { chatResponseFeedbackContract } from "@okouai/api-contracts/contracts/chat-response-feedback";
import { command, computed } from "ccstate";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import {
  chatResponseFeedbackForThread,
  removeChatResponseFeedback$,
  upsertChatResponseFeedback$,
} from "../services/chat-response-feedback.service";
import { captureChatResponseDownvote$ } from "../services/chat-response-feedback-telemetry";

const listOwner$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatResponseFeedbackContract.list));
  return { orgId: auth.orgId, userId: auth.userId, threadId: params.threadId };
});
const threadFeedback$ = chatResponseFeedbackForThread(listOwner$);

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const feedback = await get(threadFeedback$);
  signal.throwIfAborted();
  return feedback === null
    ? notFound("Chat thread not found")
    : { status: 200 as const, body: { feedback } };
});

const upsert$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatResponseFeedbackContract.upsert));
  const body = await get(bodyResultOf(chatResponseFeedbackContract.upsert));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const feedback = await set(
    upsertChatResponseFeedback$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      threadId: params.threadId,
      runId: params.runId,
      feedback: body.data,
    },
    signal,
  );
  if (feedback === null) {
    return notFound("Run not found");
  }
  if (feedback.rating === "down") {
    waitUntil(
      "capture_chat_downvote",
      set(
        captureChatResponseDownvote$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          threadId: params.threadId,
          runId: params.runId,
          comment: feedback.comment,
        },
        signal,
      ),
    );
  }
  return { status: 200 as const, body: feedback };
});

const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatResponseFeedbackContract.remove));
  const removed = await set(
    removeChatResponseFeedback$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      threadId: params.threadId,
      runId: params.runId,
    },
    signal,
  );
  if (!removed) {
    return notFound("Run not found");
  }
  return { status: 204 as const, body: undefined };
});

export const chatResponseFeedbackRoutes: readonly RouteEntry[] = [
  {
    route: chatResponseFeedbackContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:read",
        oauthScope: "okou:chat:read",
      },
      list$,
    ),
  },
  {
    route: chatResponseFeedbackContract.upsert,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:write",
        oauthScope: "okou:chat:manage",
      },
      upsert$,
    ),
  },
  {
    route: chatResponseFeedbackContract.remove,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-thread:write",
        oauthScope: "okou:chat:manage",
      },
      remove$,
    ),
  },
];
