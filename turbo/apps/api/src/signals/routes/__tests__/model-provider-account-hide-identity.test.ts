import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const CLOCK = "2026-10-09T14:00:00.000Z";

const SEED_ORG_ID = "org_hidden_subscription_identity_seed";
const SEED_USER_ID = "user_hidden_subscription_identity_seed";
const HIDDEN_CODEX_ID = "00000000-0000-4000-8000-000000009111";
const VISIBLE_CODEX_ID = "00000000-0000-4000-8000-000000009112";
const HIDDEN_CLAUDE_ID = "00000000-0000-4000-8000-000000009113";
const HIDDEN_ANTIGRAVITY_ID = "00000000-0000-4000-8000-000000009114";

function signInSeedOwner() {
  createRouteMocks(context).clerk.session(SEED_USER_ID, SEED_ORG_ID);
}

describe("subscription account name visibility toggle", () => {
  it("returns null accountEmail and workspaceName for hidden accounts across list, detail, and activate routes", async () => {
    mockNow(new Date(CLOCK));
    signInSeedOwner();

    const app = setupApp({
      context,
      routes: [
        ...meModelProvidersListRoutes,
        ...meThirdPartySubscriptionsListRoutes,
        ...meModelProviderAccountRoutes,
      ],
    });

    const providersResponse = await accept(
      app(personalModelProvidersMainContract).list({ headers }),
      [200],
    );
    const byId = new Map(
      providersResponse.body.modelProviders.map((provider) => {
        return [provider.id, provider] as const;
      }),
    );

    for (const hiddenId of [
      HIDDEN_CODEX_ID,
      HIDDEN_CLAUDE_ID,
      HIDDEN_ANTIGRAVITY_ID,
    ]) {
      const hidden = byId.get(hiddenId);
      expect(hidden).toMatchObject({
        id: hiddenId,
        accountEmail: null,
        workspaceName: null,
      });
    }

    expect(byId.get(VISIBLE_CODEX_ID)).toMatchObject({
      id: VISIBLE_CODEX_ID,
      accountEmail: "visible-codex@example.test",
      workspaceName: "Visible Codex Team",
    });

    const subscriptionsResponse = await accept(
      app(thirdPartySubscriptionsMainContract).list({ headers }),
      [200],
    );
    const subscriptionsById = new Map(
      subscriptionsResponse.body.subscriptions.map((subscription) => {
        return [subscription.id, subscription] as const;
      }),
    );

    expect(subscriptionsById.get(HIDDEN_CODEX_ID)).toMatchObject({
      accountEmail: null,
      workspaceName: null,
      planType: "pro",
    });
    expect(subscriptionsById.get(HIDDEN_CLAUDE_ID)).toMatchObject({
      accountEmail: null,
      workspaceName: null,
      planType: "max",
    });
    expect(subscriptionsById.get(HIDDEN_ANTIGRAVITY_ID)).toMatchObject({
      accountEmail: null,
      workspaceName: null,
      planType: "pro",
    });
    expect(subscriptionsById.get(VISIBLE_CODEX_ID)).toMatchObject({
      accountEmail: "visible-codex@example.test",
      workspaceName: "Visible Codex Team",
    });

    const detailResponse = await accept(
      app(personalSubscriptionsContract).get({
        headers,
        params: { id: HIDDEN_CODEX_ID },
      }),
      [200],
    );
    expect(detailResponse.body).toMatchObject({
      id: HIDDEN_CODEX_ID,
      accountEmail: null,
      workspaceName: null,
    });

    const activatedResponse = await accept(
      app(personalModelProviderAccountsByIdContract).activate({
        headers,
        params: { id: HIDDEN_CODEX_ID },
        body: {},
      }),
      [200],
    );
    expect(activatedResponse.body).toMatchObject({
      id: HIDDEN_CODEX_ID,
      isActive: true,
      accountEmail: null,
      workspaceName: null,
    });
  });
});
