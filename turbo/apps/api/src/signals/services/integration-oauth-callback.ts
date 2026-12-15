import { command, type Command, type Computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  INTEGRATION_OAUTH_CALLBACK_PATHS,
  type IntegrationOAuthProvider,
} from "@okouai/core/integration-routes";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";

import { env } from "../../lib/env";
import { authRoute } from "../auth/auth-route";
import { authorization$, setResHeader$ } from "../context/hono";
import { db$, writeDb$ } from "../external/db";
import { publishUserSignal } from "../external/realtime";
import { settle } from "../utils";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";

export function noStoreRedirect(url: string): Response {
  return new Response(null, {
    status: 307,
    headers: { location: url, "Cache-Control": "no-store" },
  });
}

export function jsonErrorMessageResponse(
  error: string,
  status: number,
): Response {
  return new Response(JSON.stringify({ error }), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

/** Provider redirects carry no application bearer token. Authenticate in App first. */
export function integrationOAuthAppRedirect(
  integration: IntegrationOAuthProvider,
  query: Readonly<Record<string, string | undefined>>,
): Response {
  const url = new URL(
    INTEGRATION_OAUTH_CALLBACK_PATHS[integration],
    env("APP_URL"),
  );
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && key !== "responseMode") {
      url.searchParams.set(key, value);
    }
  }
  url.searchParams.set("integration", integration);
  return new Response(null, {
    status: 307,
    headers: {
      location: url.toString(),
      "Cache-Control": "no-store",
      "Referrer-Policy": "no-referrer",
    },
  });
}

export const setIntegrationOAuthCallbackHeaders$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  set(setResHeader$, "Referrer-Policy", "no-referrer");
});

export function integrationOAuthCallbackResponse(
  response: Response,
  responseMode: "json" | undefined,
) {
  const redirectUrl = response.headers.get("location");
  return responseMode === "json" && redirectUrl
    ? { status: 200 as const, body: { redirectUrl } }
    : response;
}

export function createIntegrationOAuthCallbackHandler(args: {
  readonly integration: IntegrationOAuthProvider;
  readonly query$: Computed<
    {
      readonly responseMode?: "json";
      readonly state?: string;
    } & Readonly<Record<string, string | undefined>>
  >;
  readonly requiresAppAuthState: (state: string | undefined) => boolean;
  readonly complete$: Command<Promise<Response>, [AbortSignal]>;
}) {
  const callbackAuthenticated$ = authRoute(
    { requireOrganization: true, missingOrganizationStatus: 401 },
    command(async ({ get, set }, signal: AbortSignal) => {
      const response = await set(args.complete$, signal);
      return integrationOAuthCallbackResponse(
        response,
        get(args.query$).responseMode,
      );
    }),
  );

  return command(async ({ get, set }, signal: AbortSignal) => {
    set(setIntegrationOAuthCallbackHeaders$);
    const query = get(args.query$);
    if (query.responseMode === "json") {
      return await set(callbackAuthenticated$, signal);
    }
    if (!args.requiresAppAuthState(query.state)) {
      return await set(args.complete$, signal);
    }
    return get(authorization$)
      ? await set(callbackAuthenticated$, signal)
      : integrationOAuthAppRedirect(args.integration, query);
  });
}

export const publishOrgAdminSignal$ = command(
  async (
    { get, set },
    args: {
      readonly orgId?: string | null;
      readonly topic: string;
      readonly userIds?: readonly string[];
      readonly payload?: unknown;
      readonly useWriteDb?: boolean;
      readonly skipWhenEmpty?: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const userIds = new Set(args.userIds ?? []);
    if (args.orgId) {
      const db = args.useWriteDb ? set(writeDb$) : get(db$);
      const admins = await db
        .select({ userId: orgMembersCache.userId })
        .from(orgMembersCache)
        .where(
          and(
            eq(orgMembersCache.orgId, args.orgId),
            eq(orgMembersCache.role, "admin"),
          ),
        );
      signal.throwIfAborted();
      for (const admin of admins) {
        userIds.add(admin.userId);
      }
    }
    if (args.skipWhenEmpty && userIds.size === 0) {
      return;
    }
    await publishUserSignal([...userIds], args.topic, args.payload);
    signal.throwIfAborted();
  },
);

export function createPendingConnectWelcomeDeliverer<TPayload>(config: {
  readonly deliver$: Command<Promise<void>, [TPayload, AbortSignal]>;
  readonly onError: (connectionId: string, error: unknown) => void;
}) {
  return command(
    async (
      { set },
      args: {
        readonly orgId: string;
        readonly entries: readonly {
          readonly connectionId: string;
          readonly userId: string;
          readonly payload: TPayload;
        }[];
      },
      signal: AbortSignal,
    ): Promise<void> => {
      for (const entry of args.entries) {
        const result = await settle(
          (async () => {
            const membership = await set(
              getMemberRoleAndUpdateCache$,
              args.orgId,
              entry.userId,
              signal,
            );
            if (membership.kind === "member") {
              await set(config.deliver$, entry.payload, signal);
            }
          })(),
          signal,
        );
        if (!result.ok) {
          config.onError(entry.connectionId, result.error);
        }
      }
    },
  );
}
