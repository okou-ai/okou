import { readDiagnostics$ } from "../services/run-diagnostics.service";
import { chatThreadUsageContract } from "@okouai/api-contracts/contracts/chat-threads";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { readChatThreadUsage$ } from "../services/chat-run-usage.service";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const body$ = bodyResultOf(chatThreadUsageContract.read);
const readUsage$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(chatThreadUsageContract.read));
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  // Rollout fallback (old web/app -> API): accept legacy `runIds` alongside
  // `chatEventIds` while already-open Web pages and installed native clients
  // can send it. Remove after client-version floors exclude `runIds` callers.
  const chatEventIds = body.data.chatEventIds ?? body.data.runIds ?? [];
  const includeReasoningEffort =
    body.data.includeReasoningEffort === true &&
    isFeatureEnabled(
      FeatureSwitchKey.ChatReplyModelAvatar,
      await get(features$),
    );
  signal.throwIfAborted();
  const result = await set(
    readChatThreadUsage$,
    {
      threadId: id,
      orgId: auth.orgId,
      userId: auth.userId,
      chatEventIds,
      includeReasoningEffort,
    },
    signal,
  );
  return result === null
    ? notFound("Chat thread not found")
    : { status: 200 as const, body: result };
});

const diagnosticsBody$ = bodyResultOf(chatThreadUsageContract.diagnostics);
const diagnostics$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(chatThreadUsageContract.diagnostics));
  const body = await get(diagnosticsBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  set(setResHeader$, "Cache-Control", "private, no-store");
  const result = await set(
    readDiagnostics$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      threadId: id,
      runIds: body.data.runIds,
    },
    signal,
  );
  return { status: 200 as const, body: result };
});
export const chatThreadUsageRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadUsageContract.diagnostics,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      diagnostics$,
    ),
  },
  {
    route: chatThreadUsageContract.read,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      readUsage$,
    ),
  },
];
