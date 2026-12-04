import { onTestFinished, type Mock } from "vitest";
import type { TestContext } from "../../../../__tests__/test-context";
import {
  env,
  mockEnv,
  optionalEnv,
  mockOptionalEnv,
} from "../../../../lib/env";
import {
  getSecretKmsClient,
  setSecretKmsClientForTests,
} from "../../../../lib/secret-kms-client";
import { mockStripeClient } from "../../../external/stripe-client";
import { server } from "../../../../mocks/server";
import { settleIncludingAbort } from "../../../utils";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { createBddApi } from "./api-bdd";
import { createFixtureOperationOwner } from "./fixture-operation-owner";
import { deleteFeatureSwitchesForUser } from "./feature-switches";
import { captureSessionStorageMocks } from "./prepared-session-history";

function captureExternalMock<T extends (...args: never[]) => unknown>(
  mock: Mock<T>,
) {
  const implementation = mock.getMockImplementation();
  return () => {
    mock.mockReset();
    if (implementation) {
      mock.mockImplementation(implementation);
    }
  };
}

export function captureConnectorExternalState(
  context: TestContext,
  optionalEnvironmentNames: readonly string[] = [],
) {
  const names = [
    "APP_URL",
    "OKOU_API_BACKEND_URL",
    "R2_USER_STORAGES_BUCKET_NAME",
    "SECRETS_KMS_KEY_ID",
  ] as const;
  const values = names.map((name) => {
    return [name, env(name)] as const;
  });
  const optionalValues = [
    "STRIPE_WEBHOOK_SECRET",
    "CLERK_WEBHOOK_SIGNING_SECRET",
    "OPENROUTER_API_KEY",
    "RUNNER_DEFAULT_GROUP",
    "VAPID_PUBLIC_KEY",
    "VAPID_PRIVATE_KEY",
    ...optionalEnvironmentNames,
  ].map((name) => {
    return [name, optionalEnv(name)] as const;
  });
  const priceValues = (
    ["OKOU_PRICE_PRO", "OKOU_PRICE_TEAM", "OKOU_PRICE_CONCURRENCY"] as const
  ).map((name) => {
    return [name, env(name)] as const;
  });
  const campaign = env("OKOU_ONE_TIME_CAMPAIGN");
  const kms = getSecretKmsClient();
  const storage = captureSessionStorageMocks(context);
  const handlers = server.listHandlers();
  const restoreProviders = [
    captureExternalMock(context.mocks.stripe.customers.retrieve),
    captureExternalMock(context.mocks.stripe.subscriptions.retrieve),
    captureExternalMock(context.mocks.stripe.subscriptions.list),
    captureExternalMock(context.mocks.stripe.invoices.list),
    captureExternalMock(context.mocks.clerk.verifyWebhook),
    captureExternalMock(context.mocks.stripe.webhooks.constructEventAsync),
    captureExternalMock(context.mocks.axiom.ingest),
    captureExternalMock(context.mocks.axiom.query),
  ];
  const restoreIdentity = [
    context.mocks.clerk.authenticateRequest,
    context.mocks.clerk.users.getUser,
    context.mocks.clerk.users.getUserList,
    context.mocks.clerk.users.getOrganizationMembershipList,
    context.mocks.clerk.organizations.getOrganizationMembershipList,
    context.mocks.clerk.organizations.getOrganization,
    context.mocks.clerk.organizations.updateOrganization,
    context.mocks.ably.publish,
  ].map((mock) => {
    const implementation = mock.getMockImplementation();
    return () => {
      if (implementation) {
        mock.mockImplementation(implementation);
      } else {
        mock.mockReset();
      }
    };
  });
  return () => {
    for (const [name, value] of values) {
      mockEnv(name, value);
    }
    for (const [name, value] of optionalValues) {
      mockOptionalEnv(name, value);
    }
    for (const [name, value] of priceValues) {
      mockEnv(name, value?.join(","));
    }
    mockEnv("OKOU_ONE_TIME_CAMPAIGN", JSON.stringify(campaign));
    setSecretKmsClientForTests(kms);
    mockStripeClient(context.mocks.stripe);
    for (const restore of restoreProviders) {
      restore();
    }
    storage();
    server.resetHandlers(...handlers);
    for (const restore of restoreIdentity) {
      restore();
    }
  };
}
