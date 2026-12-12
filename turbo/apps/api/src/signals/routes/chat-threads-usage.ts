import { readDiagnostics$ } from "../services/run-diagnostics.service";
import { chatThreadUsageContract } from "@okouai/api-contracts/contracts/chat-threads";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { readChatThreadUsage$ } from "../services/chat-run-usage.service";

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
  const result = await set(
    readChatThreadUsage$,
    {
      threadId: id,
      orgId: auth.orgId,
      userId: auth.userId,
      chatEventIds,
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
  return result === null
    ? notFound("Run diagnostics unavailable")
    : { status: 200 as const, body: result };
});
export const chatThreadUsageRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadUsageContract.diagnostics,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "chat-event:read",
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
        requiredCapability: "chat-event:read",
      },
      readUsage$,
    ),
  },
];
