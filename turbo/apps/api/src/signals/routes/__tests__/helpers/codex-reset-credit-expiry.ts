import { randomUUID } from "node:crypto";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { now } from "../../../../lib/time";
import { meModelProvidersListRoutes } from "../../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../../me-model-providers-upsert";
import { meModelProvidersResetSubscriptionRoutes } from "../../me-model-providers-reset-subscription";
import { meModelProviderAccountRoutes } from "../../me-model-provider-accounts";
import { createRouteMocks } from "./route-test";

export const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes = Object.freeze([
  ...meModelProvidersListRoutes,
  ...meModelProvidersUpsertRoutes,
]);

export function jwt(payload: Record<string, unknown>): string {
  return `${Buffer.from('{"alg":"RS256","typ":"JWT"}').toString("base64url")}.${Buffer.from(JSON.stringify(payload)).toString("base64url")}.signature`;
}

export function credentials(accountId = randomUUID(), accessToken?: string) {
  const token =
    accessToken ??
    jwt({ exp: Math.floor(now() / 1000) + 7200, jti: randomUUID() });
  return {
    accountId,
    accessToken: token,
    raw: JSON.stringify({
      tokens: {
        access_token: token,
        refresh_token: `refresh-${randomUUID()}`,
        account_id: accountId,
        id_token: jwt({
          email: "expiry@example.com",
          "https://api.openai.com/auth": {
            chatgpt_account_id: accountId,
            chatgpt_plan_type: "plus",
          },
        }),
      },
    }),
  };
}

export function createCodexExpiryFixture(context: TestContext) {
  const mocks = createRouteMocks(context);
  return async function fixture(
    options: {
      accountRoute?: boolean;
      auth?: ReturnType<typeof credentials>;
      orgId?: string;
      userId?: string;
    } = {},
  ) {
    const owner = {
      orgId: options.orgId ?? `org_expiry_${randomUUID()}`,
      userId: options.userId ?? `user_expiry_${randomUUID()}`,
    };
    const auth = options.auth ?? credentials();
    const session = () => {
      return mocks.clerk.session(owner.userId, owner.orgId);
    };
    session();
    const client = (signal?: AbortSignal) => {
      return setupApp({ context, routes, signal, rethrowErrors: true })(
        personalModelProvidersMainContract,
      );
    };
    const connect = async (next = auth) => {
      session();
      return await accept(
        client().upsert({
          headers,
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: { CODEX_AUTH_JSON: next.raw },
          },
        }),
        [200, 201],
      );
    };
    const connected = await connect();
    return {
      ...owner,
      id: connected.body.provider.id,
      auth,
      connect,
      session,
      list: async (signal?: AbortSignal) => {
        session();
        const result = await accept(
          client(signal).list({ headers, query: { refresh: "true" } }),
          [200],
        );
        return result.body.modelProviders;
      },
      consume: async () => {
        session();
        const idempotencyKey = randomUUID();
        if (options.accountRoute) {
          return await setupApp({
            context,
            routes: meModelProviderAccountRoutes,
          })(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
            headers,
            params: { id: connected.body.provider.id },
            body: { idempotencyKey },
          });
        }
        return await setupApp({
          context,
          routes: meModelProvidersResetSubscriptionRoutes,
        })(personalModelProvidersByTypeContract).resetSubscriptionUsage({
          headers,
          params: { type: "codex-oauth-token" },
          body: { idempotencyKey },
        });
      },
    };
  };
}
