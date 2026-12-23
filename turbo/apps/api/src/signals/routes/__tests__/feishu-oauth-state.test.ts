import { randomBytes, randomUUID } from "node:crypto";
import { feishuOauthContract } from "@okouai/api-contracts/contracts/feishu-oauth";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { feishuConnectContract } from "@okouai/api-contracts/contracts/feishu-connect";
import { feishuConnectRoutes } from "../feishu-connect";
import { createArtifactFeishuInstaller } from "./helpers/feishu-artifact-install";
import { feishuOauthRoutes } from "../feishu-oauth";

const context = testContext();

async function issuedConnectState(): Promise<string> {
  await createArtifactFeishuInstaller(context).install(
    {
      userId: `user_${randomUUID()}`,
      orgId: `org_${randomUUID()}`,
      orgRole: "org:admin",
      email: `feishu-oauth-${randomUUID()}@example.test`,
    },
    "feishu",
    { bindOwner: false },
  );
  const status = await accept(
    setupApp({ context, routes: feishuConnectRoutes })(
      feishuConnectContract,
    ).getStatus({
      headers: { authorization: "Bearer clerk-session" },
    }),
    [200],
  );
  const state = status.body.connectUrl
    ? new URL(status.body.connectUrl).searchParams.get("state")
    : null;
  if (!state) {
    throw new Error("Expected the custom bot connect URL to carry a state");
  }
  return state;
}

describe("Feishu OAuth state", () => {
  it("feishu-oauth-state-002 rejects a current state signed with a key other than the deployment key", async () => {
    const state = await issuedConnectState();
    mockEnv("SECRETS_ENCRYPTION_KEY", randomBytes(32).toString("hex"));

    const response = await accept(
      setupApp({ context, routes: feishuOauthRoutes })(
        feishuOauthContract,
      ).connect({ query: { state } }),
      [400],
    );
    expect(response.body).toStrictEqual({
      error: "Invalid or expired connect state",
    });
  });
});
