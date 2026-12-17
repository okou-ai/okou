import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { userModelPreferenceRoutes } from "../../user-model-preference";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { mockClerkUsers } from "./clerk-users";
import { tokenRequest } from "./public-image-run";
import { createRouteMocks } from "./route-test";

export function createImageResponseFixture(context: TestContext) {
  const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });
  const PRIVATE_BUCKET = "private-artifacts-test";
  const ONE_DAY_MS = 24 * 60 * 60 * 1000;
  const userModelPreference = setupApp({
    context,
    routes: userModelPreferenceRoutes,
  })(userModelPreferenceContract);

  function signIn(actor: ApiTestUser): void {
    if (!actor.orgId) {
      throw new Error("Expected an org-scoped actor");
    }
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole ?? "org:admin",
    );
  }

  function configureOpenAiImageEnv(): void {
    mockEnv("OPENAI_API_KEY", "test-openai-key");
    mockEnv("R2_PRIVATE_ARTIFACTS_BUCKET_NAME", PRIVATE_BUCKET);
    context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    context.mocks.s3.send.mockResolvedValue({});
  }

  async function createFundedOpenAiAdmin(): Promise<
    ApiTestUser & { readonly orgId: string }
  > {
    configureOpenAiImageEnv();
    const bdd = createBddApi(context);
    const admin = bdd.user({ orgRole: "org:admin" });
    if (!admin.orgId) {
      throw new Error("Expected an org-scoped admin");
    }
    await createRunsApi(context).grantProEntitlement(admin, {
      stripeTransport: "http",
    });
    await flushWaitUntilForTest();
    mockClerkUsers(context, [{ id: admin.userId, createdAt: now() }]);

    signIn(admin);
    await accept(
      userModelPreference.update({
        headers: AUTH_HEADERS,
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: "gpt-image-2.5-flare",
        },
      }),
      [200],
    );
    context.mocks.s3.send.mockClear();
    context.mocks.ably.publish.mockClear();
    return { ...admin, orgId: admin.orgId };
  }

  return {
    AUTH_HEADERS,
    PRIVATE_BUCKET,
    ONE_DAY_MS,
    signIn,
    createFundedOpenAiAdmin,
  };
}
