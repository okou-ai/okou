import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { antigravityDeviceAuthRoutes } from "../antigravity-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { modelsV2Routes } from "../models";
import { runModelsRoutes } from "../run-models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  makeCodexAuthJson,
  mockClaudeCodeTokenEndpoint,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...modelsV2Routes,
    ...runModelsRoutes,
    ...meModelProvidersUpsertRoutes,
    ...meModelProvidersListRoutes,
    ...meModelProviderAccountRoutes,
    ...userModelPreferenceRoutes,
    ...antigravityDeviceAuthRoutes,
  ],
});

function member(orgId = createUniqueStaffOrgIdFixture()) {
  const actor = createBddApi(context).user({
    orgId,
  });
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  return { ...actor, orgId: actor.orgId };
}

function codexInventory(tiers: readonly string[] = ["priority"]) {
  return ["gpt-6-luna", "gpt-6.1-sol", "gpt-6-astra"].map((slug) => {
    return {
      slug,
      visibility: "list",
      service_tiers: tiers.map((id) => {
        return { id };
      }),
    };
  });
}

function mockCodexAccount(state: {
  plan: string;
  models: ReturnType<typeof codexInventory>;
  unavailable?: boolean;
  omitPlan?: boolean;
}) {
  server.use(
    http.get("https://chatgpt.com/backend-api/wham/usage", () => {
      return HttpResponse.json({
        ...(state.omitPlan ? {} : { plan_type: state.plan }),
        rate_limit: {
          primary_window: { used_percent: 100, limit_window_seconds: 18_000 },
        },
      });
    }),
    http.get("https://chatgpt.com/backend-api/codex/models", () => {
      return state.unavailable
        ? new HttpResponse(null, { status: 503 })
        : HttpResponse.json({ models: state.models });
    }),
  );
}

async function connectCodex(accountId = randomUUID()) {
  return await accept(
    app(personalModelProvidersMainContract).upsert({
      headers,
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({ accountId }),
        },
      },
    }),
    [200, 201],
  );
}

async function listModels() {
  return (await accept(app(modelsV2Contract).list({ headers }), [200])).body;
}

async function refreshSubscriptions() {
  await accept(
    app(personalModelProvidersMainContract).list({
      headers,
      query: { refresh: "true" },
    }),
    [200],
  );
}

describe("subscription model availability", () => {
  it("preserves the existing catalog for non-staff without fetching account model permissions", async () => {
    member(`org_external_${randomUUID()}`);
    mockCodexAccount({ plan: "free", models: codexInventory() });
    let catalogRequests = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/codex/models", () => {
        catalogRequests++;
        return HttpResponse.json({ models: codexInventory() });
      }),
    );

    await connectCodex();
    await refreshSubscriptions();

    const models = await listModels();
    expect(
      models.models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual([
      "auto",
      "gpt-6-astra",
      "gpt-6.1-sol",
      "gpt-6-sol",
      "gpt-6-luna",
    ]);
    expect(models.models[1]?.tiers).toStrictEqual(["priority"]);
    const legacy = await accept(
      app(runModelsMainContract).list({ headers }),
      [200],
    );
    expect(
      legacy.body.models.map((model) => {
        return model.model;
      }),
    ).toStrictEqual(
      models.models.map((model) => {
        return model.id;
      }),
    );
    expect(catalogRequests).toBe(0);
  });

  it("restores the existing catalog when staff disable the switch despite cached restrictions", async () => {
    const actor = member();
    mockCodexAccount({ plan: "free", models: codexInventory() });
    let catalogRequests = 0;
    server.use(
      http.get("https://chatgpt.com/backend-api/codex/models", () => {
        catalogRequests++;
        return HttpResponse.json({ models: codexInventory() });
      }),
    );
    await connectCodex();
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
    expect(catalogRequests).toBeGreaterThan(0);
    const enabledRequests = catalogRequests;

    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.SubscriptionModelAvailability]: false,
    });
    await refreshSubscriptions();

    const models = await listModels();
    expect(
      models.models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual([
      "auto",
      "gpt-6-astra",
      "gpt-6.1-sol",
      "gpt-6-sol",
      "gpt-6-luna",
    ]);
    expect(models.models[1]?.tiers).toStrictEqual(["priority"]);
    const legacy = await accept(
      app(runModelsMainContract).list({ headers }),
      [200],
    );
    expect(
      legacy.body.models.map((model) => {
        return model.model;
      }),
    ).toStrictEqual(
      models.models.map((model) => {
        return model.id;
      }),
    );
    expect(catalogRequests).toBe(enabledRequests);
  });

  it("keeps Plus Astra at an exhausted quota and filters both model APIs by account inventory", async () => {
    member();
    mockCodexAccount({ plan: "plus", models: codexInventory() });
    await connectCodex();

    const models = await listModels();
    expect(
      models.models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-astra", "gpt-6.1-sol", "gpt-6-luna"]);
    expect(
      models.models.find((model) => {
        return model.id === "gpt-6-astra";
      })?.tiers,
    ).toStrictEqual(["priority"]);
    const legacy = await accept(
      app(runModelsMainContract).list({ headers }),
      [200],
    );
    expect(
      legacy.body.models.map((model) => {
        return model.model;
      }),
    ).toStrictEqual(
      models.models.map((model) => {
        return model.id;
      }),
    );
  });

  it.each(["free", "go"])(
    "lists only Standard Luna after a change to %s and preserves the saved Astra preference",
    async (plan) => {
      const actor = member();
      await createBddApi(context).bootstrapLimitedFreeOnboarding(actor);
      const state = { plan: "plus", models: codexInventory() };
      mockCodexAccount(state);
      await connectCodex();
      await accept(
        app(userModelPreferenceContract).update({
          headers,
          body: { selectedModel: "gpt-6-astra", serviceTier: "priority" },
        }),
        [200],
      );

      state.plan = plan;
      await refreshSubscriptions();

      const result = await listModels();
      expect(
        result.models.map((model) => {
          return model.id;
        }),
      ).toStrictEqual(["auto", "gpt-6-luna"]);
      expect(result.models[1]?.tiers).toBeUndefined();
      expect(result.preference).toMatchObject({
        selectedModel: "gpt-6-astra",
        serviceTier: "priority",
      });
    },
  );

  it("uses account-specific Ultrafast permissions instead of treating every Pro account equally", async () => {
    const actor = member();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.CodexSubscriptionUltrafast]: true,
    });
    const state = { plan: "pro", models: codexInventory() };
    mockCodexAccount(state);
    await connectCodex();
    const standard = await listModels();
    expect(
      standard.models.find((model) => {
        return model.id === "gpt-6-astra";
      })?.tiers,
    ).toStrictEqual(["priority"]);

    state.models = codexInventory(["priority", "ultrafast"]);
    await refreshSubscriptions();
    const upgraded = await listModels();
    expect(
      upgraded.models.find((model) => {
        return model.id === "gpt-6-astra";
      })?.tiers,
    ).toStrictEqual(["priority", "ultrafast"]);
    const legacy = await accept(
      app(runModelsMainContract).list({ headers }),
      [200],
    );
    expect(
      legacy.body.models.find((model) => {
        return model.model === "gpt-6-astra";
      })?.subscriptionOptions?.ultrafastAvailable,
    ).toBeTruthy();
  });

  it("keeps the known plan restrictions when a later usage response omits the plan", async () => {
    member();
    const state = { plan: "free", models: codexInventory(), omitPlan: false };
    mockCodexAccount(state);
    await connectCodex();
    state.omitPlan = true;
    await refreshSubscriptions();
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
  });

  it("uses the active account when another connected account has a broader plan", async () => {
    const actor = member();
    const state = { plan: "free", models: codexInventory() };
    mockCodexAccount(state);
    await connectCodex();
    state.plan = "pro";
    mockCodexDeviceAuthProvider({ accountId: randomUUID() });
    const device = createAuthDeviceApiActions(context);
    const started = await device.requestCodexStart(actor, "personal", [200], {
      mode: "add",
    });
    if (started.status !== 200) {
      throw new Error("Expected authentication");
    }
    const completed = await device.requestCodexComplete(
      actor,
      started.body.sessionToken,
      [200],
    );
    if (!("status" in completed.body) || completed.body.status !== "complete") {
      throw new Error("Expected a connected second account");
    }

    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
    await accept(
      app(personalModelProviderAccountsByIdContract).activate({
        headers,
        params: { id: completed.body.provider.id },
        body: {},
      }),
      [200],
    );
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toContain("gpt-6-astra");
  });

  it("retains confirmed permissions when catalog discovery fails during quota refresh or reconnect", async () => {
    member();
    const state = {
      plan: "plus",
      models: codexInventory().filter((model) => {
        return model.slug === "gpt-6-luna";
      }),
      unavailable: false,
    };
    mockCodexAccount(state);
    const accountId = randomUUID();
    await connectCodex(accountId);
    state.unavailable = true;
    await refreshSubscriptions();
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
    await connectCodex(accountId);
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
  });

  it("retains model permissions when the member resets their Codex usage window", async () => {
    member();
    mockCodexAccount({
      plan: "pro",
      models: codexInventory().filter((model) => {
        return model.slug === "gpt-6-luna";
      }),
    });
    const connected = await connectCodex();
    server.use(
      http.post(
        "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume",
        () => {
          return HttpResponse.json({ code: "reset", windows_reset: 1 });
        },
      ),
    );
    await accept(
      app(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers,
        params: { id: connected.body.provider.id },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    expect(
      (await listModels()).models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto", "gpt-6-luna"]);
  });

  it.each(["pro", "max", "ultra"])(
    "keeps Fable selectable on Claude %s regardless of included versus extra usage",
    async (plan) => {
      member();
      mockClaudeCodeTokenEndpoint();
      server.use(
        http.get("https://api.anthropic.com/api/oauth/profile", () => {
          return HttpResponse.json({
            account: { uuid: randomUUID(), email: "claude@example.test" },
            organization: {
              uuid: randomUUID(),
              organization_type: `claude_${plan}`,
              rate_limit_tier:
                plan === "ultra"
                  ? "default_claude_max_20x"
                  : "default_claude_max_5x",
            },
          });
        }),
      );
      await accept(
        app(personalModelProvidersMainContract).upsert({
          headers,
          body: { type: "claude-code-oauth-token", secret: "sk-ant-plan-test" },
        }),
        [201],
      );
      expect(
        (await listModels()).models.map((model) => {
          return model.id;
        }),
      ).toContain("claude-fable-5-1");
    },
  );

  it("hides a Claude model disabled by the organization while retaining other paid models", async () => {
    member();
    mockClaudeCodeTokenEndpoint();
    server.use(
      http.get("https://api.anthropic.com/api/claude_cli/bootstrap", () => {
        return HttpResponse.json({
          model_access: [
            { api_name: "claude-fable-5-1", entitled: false },
            { api_name: "claude-sonnet-5-5", entitled: true },
          ],
        });
      }),
    );
    await accept(
      app(personalModelProvidersMainContract).upsert({
        headers,
        body: {
          type: "claude-code-oauth-token",
          secret: "sk-ant-enterprise-test",
        },
      }),
      [201],
    );
    const models = (await listModels()).models.map((model) => {
      return model.id;
    });
    expect(models).toContain("claude-sonnet-5-5");
    expect(models).not.toContain("claude-fable-5-1");
  });

  it.each([
    { plan: "ultra", models: [], picker: true },
    { plan: "free", models: ["gemini-4-hydrogen"], picker: true },
    { plan: "plus", models: ["gemini-4-hydrogen"], picker: true },
    { plan: "pro", models: ["gemini-4-hydrogen"], picker: true },
    { plan: "pro", models: ["gemini-4-hydrogen"], picker: false },
    {
      plan: "pro",
      models: ["gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen"],
      picker: true,
    },
    {
      plan: "ultra",
      models: ["gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen"],
      picker: true,
    },
  ])(
    "lists Google $plan models according to account permissions (picker: $picker): $models",
    async ({ plan, models, picker }) => {
      const actor = member();
      await updateFeatureSwitchesForUser(context, actor, {
        [FeatureSwitchKey.GeminiAntigravity]: true,
      });
      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-secret");
      server.use(
        http.post("https://oauth2.googleapis.com/token", () => {
          return HttpResponse.json({
            access_token: "google-test-access",
            refresh_token: "google-test-refresh",
            expires_in: 3600,
            scope: "https://www.googleapis.com/auth/aicode",
          });
        }),
        http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
          return HttpResponse.json({
            id: randomUUID(),
            email: "google@example.test",
          });
        }),
        http.post(
          /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/,
          () => {
            return HttpResponse.json({
              paidTier: { id: `g1-${plan}-tier`, name: plan },
              cloudaicompanionProject: "plan-project",
            });
          },
        ),
        http.post(
          /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/,
          () => {
            return HttpResponse.json({ groups: [] });
          },
        ),
        http.post(
          /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:fetchAvailableModels$/,
          () => {
            return HttpResponse.json({
              // The account picker is narrower than Google's full model catalog.
              ...(picker
                ? {
                    agentModelSorts: [
                      {
                        groups: [
                          {
                            modelIds: models.map((model) => {
                              return `${model}-high`;
                            }),
                          },
                        ],
                      },
                    ],
                  }
                : {}),
              models: Object.fromEntries(
                ["gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen"].map(
                  (model) => {
                    return [
                      `${model}-high`,
                      { quotaInfo: { remainingFraction: 0 } },
                    ];
                  },
                ),
              ),
            });
          },
        ),
      );
      const client = app(antigravityDeviceAuthContract);
      const started = await accept(client.start({ headers, body: {} }), [200]);
      const redirect = new URL("http://localhost:51121/oauth-callback");
      redirect.searchParams.set(
        "state",
        new URL(started.body.browserUrl).searchParams.get("state") ?? "",
      );
      redirect.searchParams.set("code", "google-auth-code");
      await accept(
        client.complete({
          headers,
          body: {
            sessionToken: started.body.sessionToken,
            authorizationCode: redirect.toString(),
          },
        }),
        [200],
      );
      expect(
        (await listModels()).models.map((model) => {
          return model.id;
        }),
      ).toStrictEqual(["auto", ...models]);
    },
  );
});
