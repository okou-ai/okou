import { connectorOAuthCompletionContract } from "@okouai/api-contracts/client/connector-oauth-completion";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorOAuthReturnTarget } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { connectorNativePlatformSchema } from "@okouai/api-contracts/validators/connectors";
import { integrationOAuthCallbackProvider } from "@okouai/core/integration-routes";
import { command, state } from "ccstate";
import { literal, number, object, string, uuid } from "zod";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { sessionStorageSignals } from "../external/session-storage.ts";
import {
  integrationPath,
  isConnectorOAuthPath,
} from "../integration-continuation.ts";
import { ROUTES } from "../route-paths.ts";
import { jsonParseOr } from "../utils.ts";

const providerQuery$ = state<URLSearchParams | null>(null);
const confirmation = sessionStorageSignals("connector_oauth_confirmation");
const receipt = sessionStorageSignals("connector_oauth_return");
const attempt = object({ attemptId: uuid(), expires: number() });
const staged = attempt.extend({
  ticket: string().regex(/^[A-Za-z0-9_-]{43}$/u),
  platform: connectorNativePlatformSchema.or(literal("desktop")).optional(),
  slug: connectorSlugSchema.or(literal("custom")).optional(),
});
const lifetime = 15 * 60_000;

// Capture once before telemetry or Clerk can read the current URL. Only an
// opaque, time-limited continuation can cross a sign-in in this tab.
export const captureConnectorOAuth$ = command(({ set }) => {
  const path = integrationPath(location.pathname);
  const params = new URLSearchParams(location.search);
  if (isConnectorOAuthPath(path)) {
    const confirm = path === ROUTES.connectorOAuthConfirm;
    if (confirm ? !params.has("attemptId") : !location.hash) {
      return;
    }
    const fragment = new URLSearchParams(location.hash.slice(1));
    window.history.replaceState(window.history.state, "", location.pathname);
    const storage = confirm ? confirmation : receipt;
    set(storage.clear$);
    const parsed = (confirm ? attempt : staged).safeParse({
      attemptId: (confirm ? params : fragment).get("attemptId"),
      expires: now() + lifetime,
      ticket: fragment.get("ticket"),
      platform: fragment.get("platform") ?? undefined,
    });
    if (parsed.success) {
      set(storage.set$, JSON.stringify(parsed.data));
    }
    return;
  }
  if (
    (path === ROUTES.larkOAuthCallback ||
      /^\/connectors\/[^/]+\/callback$/u.test(path)) &&
    !integrationOAuthCallbackProvider(path, params) &&
    params.size
  ) {
    window.history.replaceState(window.history.state, "", location.pathname);
    set(providerQuery$, params);
  }
});

export const takeConnectorProviderQuery$ = command(({ get, set }) => {
  const query = get(providerQuery$);
  set(providerQuery$, null);
  return query;
});

export const readConfirmationId$ = command(({ set }) => {
  const value = attempt.safeParse(
    jsonParseOr(set(confirmation.readFresh$) ?? "null", null),
  );
  if (value.success && value.data.expires > now()) {
    return value.data.attemptId;
  }
  set(confirmation.clear$);
  return null;
});
export const clearConfirmation$ = confirmation.clear$;

export const readConnectorReturn$ = command(({ set }) => {
  const value = staged.safeParse(
    jsonParseOr(set(receipt.readFresh$) ?? "null", null),
  );
  if (value.success && value.data.expires > now()) {
    return value.data;
  }
  set(receipt.clear$);
  return null;
});
export const clearConnectorReturn$ = receipt.clear$;

export const stageConnectorReturn$ = command(
  async (
    { get, set },
    target: ConnectorOAuthReturnTarget,
    query: Record<string, string>,
    signal: AbortSignal,
  ) => {
    // A new callback supersedes the previous attempt in this tab, even if
    // it fails validation. A clean reload after sign-in never stages again.
    set(receipt.clear$);
    const result = await accept(
      get(apiClient$)(connectorOAuthCompletionContract).submitReturn({
        body: { target, query },
        fetchOptions: { signal },
      }),
      [200, 400, 409],
      signal,
    );
    signal.throwIfAborted();
    if (result.status !== 200) {
      return result.status === 409 ? "feishu-installation" : "invalid";
    }
    const { attemptId, ticket, nativeAppReturn } = result.body;
    set(
      receipt.set$,
      JSON.stringify({
        attemptId,
        ticket,
        platform: result.body.desktopReturn
          ? "desktop"
          : nativeAppReturn?.platform,
        slug: target.kind === "builtin" ? target.connectorSlug : "custom",
        expires: now() + lifetime,
      }),
    );
    return "staged";
  },
);
