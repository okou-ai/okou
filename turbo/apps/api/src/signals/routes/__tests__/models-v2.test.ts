import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { readBuildTemplateCliVersions } from "../../../../scripts/subscription-usage-cli-capture.mjs";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { modelsV2Routes } from "../models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function identity() {
  const suffix = randomUUID();
  return {
    orgId: `org_v2_models_${suffix}`,
    userId: `user_v2_models_${suffix}`,
  };
}

function listV2() {
  return setupApp({ context, routes: modelsV2Routes })(modelsV2Contract).list({
    headers,
  });
}

describe("GET /api/v2/models", () => {
  it("returns sandbox CLI versions alongside Auto before any subscriptions are linked", async () => {
    const member = identity();
    mocks.clerk.session(member.userId, member.orgId);

    const response = await accept(listV2(), [200]);

    expect(response.headers.get("cache-control")).toBe("private, no-store");
    const pinned = await readBuildTemplateCliVersions();
    expect(response.body).toStrictEqual({
      providerClis: {
        codex: { name: "Codex", version: pinned.codexCliVersion },
        claude: { name: "Claude Code", version: pinned.claudeCodeVersion },
        antigravity: { name: "Antigravity", version: pinned.agyVersion },
        grok: { name: "Grok", version: pinned.grokVersion },
      },
      preference: {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
      },
      models: [
        {
          id: "auto",
          name: "Okou",
          shortName: "Okou",
          provider: "built-in",
        },
      ],
    });
  });

  it("returns connected subscription models with narrowed efforts and saved preference", async () => {
    const member = identity();
    mocks.clerk.session(member.userId, member.orgId);
    mockClaudeCodeTokenEndpoint();

    await accept(
      setupApp({ context, routes: meModelProvidersUpsertRoutes })(
        personalModelProvidersMainContract,
      ).upsert({
        headers,
        body: { type: "claude-code-oauth-token", secret: "sk-ant-test" },
      }),
      [200, 201],
    );

    const first = await accept(listV2(), [200]);
    const claudeModel = first.body.models.find((model) => {
      return model.provider === "claude";
    });
    if (!claudeModel) {
      throw new Error("Expected a connected Claude subscription model");
    }
    expect(first.body.providerClis?.[claudeModel.provider]).toStrictEqual({
      name: "Claude Code",
      version: (await readBuildTemplateCliVersions()).claudeCodeVersion,
    });
    expect(claudeModel.availability).toBe("plan_restricted");
    expect(claudeModel.shortName).toBe(
      claudeModel.name.replace(/^Claude /u, ""),
    );
    expect(claudeModel.efforts).not.toContain("ultracode");
    expect(claudeModel.defaultEffort).toBeDefined();
    expect(claudeModel.efforts).toContain(claudeModel.defaultEffort);

    const preferredEffort = claudeModel.efforts?.[0];
    await accept(
      setupApp({ context, routes: userModelPreferenceRoutes })(
        userModelPreferenceContract,
      ).update({
        headers,
        body: {
          selectedModel: claudeModel.id,
          serviceTier: null,
          ...(preferredEffort
            ? {
                modelSettingsPatch: {
                  model: claudeModel.id,
                  effort: preferredEffort,
                },
              }
            : {}),
          selectedImageModel: "gpt-image-2",
        },
      }),
      [200],
    );

    const updated = await accept(listV2(), [200]);
    expect(updated.body.preference).toStrictEqual({
      selectedModel: claudeModel.id,
      serviceTier: null,
      modelSettings: preferredEffort
        ? { [claudeModel.id]: { effort: preferredEffort } }
        : {},
      selectedImageModel: null,
      selectedExpandedImageModel: "openai/gpt-image-2.6-sunburst",
      updatedAt: expect.any(String),
    });

    // Another member in the same org must not see this member's personal subscription models.
    mocks.clerk.session(`user_other_${randomUUID()}`, member.orgId);
    const other = await accept(listV2(), [200]);
    expect(
      other.body.models.map((model) => {
        return model.id;
      }),
    ).toStrictEqual(["auto"]);
  });

  it("requires authentication", async () => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
      toAuth: () => {
        return {};
      },
    });
    const response = await accept(listV2(), [401]);
    expect(response.body.error.code).toBe("UNAUTHORIZED");
  });
});
