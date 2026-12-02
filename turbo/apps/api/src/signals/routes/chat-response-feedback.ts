import { chatResponseFeedbackContract } from "@okouai/api-contracts/contracts/chat-response-feedback";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";

import { notFound, resourceUnavailable } from "../../lib/error";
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
import { captureChatResponseFeedback$ } from "../services/chat-response-feedback-telemetry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const feedbackEnabled$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.ChatResponseFeedback,
    await get(featureContext$),
  );
});
const listOwner$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(chatResponseFeedbackContract.list));
  return { orgId: auth.orgId, userId: auth.userId, threadId: params.threadId };
});
const threadFeedback$ = chatResponseFeedbackForThread(listOwner$);

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const enabled = await get(feedbackEnabled$);
  signal.throwIfAborted();
  if (!enabled) {
    return resourceUnavailable("Response feedback is not available");
  }
  const feedback = await get(threadFeedback$);
  signal.throwIfAborted();
  return feedback === null
    ? notFound("Chat thread not found")
    : { status: 200 as const, body: { feedback } };
});

const upsert$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const enabled = await get(feedbackEnabled$);
  signal.throwIfAborted();
  if (!enabled) {
    return resourceUnavailable("Response feedback is not available");
  }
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
  waitUntil(
    set(
      captureChatResponseFeedback$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        threadId: params.threadId,
        runId: params.runId,
        feedback,
      },
      signal,
    ),
  );
  return { status: 200 as const, body: feedback };
});

const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const enabled = await get(feedbackEnabled$);
  signal.throwIfAborted();
  if (!enabled) {
    return resourceUnavailable("Response feedback is not available");
  }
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
  waitUntil(
    set(
      captureChatResponseFeedback$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        threadId: params.threadId,
        runId: params.runId,
        feedback: null,
      },
      signal,
    ),
  );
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
