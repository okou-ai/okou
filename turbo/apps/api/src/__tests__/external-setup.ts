import { syncBuiltinESMExports } from "node:module";
import { resetApiTestMocks } from "./mocks";
import { apiTestRewardCatalog } from "../test-fixtures/reward-catalog";
import { installClerkAuthorityHttp } from "./clerk-authority-http";
import {
  afterAll,
  afterEach,
  beforeAll,
  beforeEach,
  onTestFinished,
} from "vitest";

import { clearMockedEnv, mockEnv } from "../lib/env";
import { closeS3Clients } from "../lib/s3-client";
import { setSecretKmsClientForTests } from "../lib/secret-kms-client";
import { createApiTestKmsClient } from "./secret-kms";
import { clearMockNow } from "../lib/time";
import { handlers as defaultHandlers } from "../mocks/handlers/index";
import { server } from "../mocks/server";
import { clearAllDetached } from "../signals/utils";
import {
  API_TEST_CONNECTOR_CATALOG_SOURCE,
  mockApiTestConnectorProviderConfiguration,
} from "../test-fixtures/connector-catalog";

// Install the same defaults for the first case as afterEach installs thereafter.
resetApiTestMocks();

beforeAll(() => {
  server.listen({ onUnhandledRequest: "error" });
  // SDK transports can import named HTTP exports instead of the CJS module.
  syncBuiltinESMExports();
  mockApiTestConnectorProviderConfiguration();
});

beforeEach(() => {
  // Run owners can issue public cancellation requests during teardown.
  onTestFinished(() => {
    // Fixture snapshots can replace MSW's initial handlers during cleanup.
    server.resetHandlers(...defaultHandlers);
  });
  // Fixture teardown can reopen S3 after the environment resets in afterEach.
  // Register first so these clients close after the case finishes its API cleanup.
  onTestFinished(closeS3Clients);
  installClerkAuthorityHttp();
  setSecretKmsClientForTests(createApiTestKmsClient());
  mockEnv(
    "R2_USER_STORAGES_BUCKET_NAME",
    API_TEST_CONNECTOR_CATALOG_SOURCE.bucket,
  );
  mockEnv("SECRETS_KMS_KEY_ID", "alias/okou-secrets-test");
  mockEnv("OKOU_REWARD_CATALOG_PRODUCT_ID", apiTestRewardCatalog.id);
  mockApiTestConnectorProviderConfiguration();
});

afterEach(async () => {
  await clearAllDetached();
  closeS3Clients();
  clearMockNow();
  clearMockedEnv();
  resetApiTestMocks();
});

afterAll(() => {
  setSecretKmsClientForTests(undefined);
  server.close();
  syncBuiltinESMExports();
});
