import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { cronRefreshCodexTokensRoutes } from "../../cron-refresh-codex-tokens";
import { meModelProvidersListRoutes } from "../../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../../me-model-providers-upsert";
import { createRouteMocks } from "./route-test";

export function createCodexRefreshFixture(context: TestContext) {
  const mocks = createRouteMocks(context);
  const CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
  const HOUR_MS = 60 * 60 * 1000;
  const DAY_MS = 24 * HOUR_MS;
  const BASE_TIME = Date.parse("2030-06-01T12:00:00Z");
  const routes = Object.freeze([
    ...cronRefreshCodexTokensRoutes,
    ...meModelProvidersListRoutes,
    ...meModelProvidersUpsertRoutes,
  ]);

  type TestApp = Awaited<ReturnType<typeof setupApp>>;

  function encodeJwt(payload: Record<string, unknown>): string {
    const header = Buffer.from(
      JSON.stringify({ alg: "RS256", typ: "JWT" }),
    ).toString("base64url");
    const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
    return `${header}.${body}.sig`;
  }

  function buildAuthJson(args: {
    readonly accountId: string;
    readonly email: string;
    readonly accessToken: string;
    readonly refreshToken: string;
    readonly expSeconds: number;
  }): string {
    const idToken = encodeJwt({
      exp: args.expSeconds,
      email: args.email,
      "https://api.openai.com/auth": {
        chatgpt_account_id: args.accountId,
        chatgpt_plan_type: "pro",
      },
    });
    return JSON.stringify({
      tokens: {
        access_token: args.accessToken,
        refresh_token: args.refreshToken,
        account_id: args.accountId,
        id_token: idToken,
      },
    });
  }

  async function connectCodexMember(
    app: TestApp,
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly email: string;
      readonly accessToken: string;
      readonly refreshToken: string;
      readonly expSeconds: number;
    },
  ): Promise<string> {
    mocks.clerk.session(args.userId, args.orgId, "org:member");
    const created = await accept(
      app(personalModelProvidersMainContract).upsert({
        headers: { authorization: "Bearer clerk-session" },
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: {
            CODEX_AUTH_JSON: buildAuthJson(args),
          },
        },
      }),
      [200, 201],
    );
    return created.body.provider.id;
  }

  async function listCodexProviders(
    app: TestApp,
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly refresh?: boolean;
    },
  ) {
    mocks.clerk.session(args.userId, args.orgId, "org:member");
    const listed = await accept(
      app(personalModelProvidersMainContract).list({
        headers: { authorization: "Bearer clerk-session" },
        query: args.refresh ? { refresh: "true" } : {},
      }),
      [200],
    );
    return listed.body.modelProviders.filter((provider) => {
      return provider.type === "codex-oauth-token";
    });
  }

  return {
    CODEX_USAGE_URL,
    HOUR_MS,
    DAY_MS,
    BASE_TIME,
    routes,
    encodeJwt,
    connectCodexMember,
    listCodexProviders,
  };
}
