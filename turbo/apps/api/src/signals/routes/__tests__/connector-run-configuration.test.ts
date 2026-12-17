import { expect, test } from "vitest";
import { createBddApi } from "./helpers/api-bdd";
import { testContext } from "../../../__tests__/test-context";
import {
  createChatEventsFixture,
  executionEnvironment,
} from "./helpers/chat-events-fixture";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();

async function runWithJiraEmail(email: string) {
  const fixture = createChatEventsFixture(context);
  const bdd = createBddApi(context);
  const actor = bdd.user();
  const owner = publicRunOwner(context, actor);
  fixture.chatCallbacks.acceptChatObjectStorage();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  fixture.chatCallbacks.disableVapid();
  await Promise.all([
    fixture.api.configureRunnerGroup(),
    owner.run(() => {
      return bdd.bootstrapLimitedFreeOnboarding(actor);
    }),
  ]);
  await fixture.connectors.requestManualGrant(
    actor,
    "jira",
    "api-token",
    {
      apiToken: "jira-token",
      domain: "acme.atlassian.net",
      email,
    },
    { statuses: [200] },
  );
  // GitLab's missing optional host should not exclude its token.
  await fixture.connectors.requestManualGrant(
    actor,
    "gitlab",
    "api-token",
    {
      accessToken: "gitlab-token",
    },
    { statuses: [200] },
  );
  const run = await owner.run(() => {
    return fixture.sendChatRun(actor, {
      prompt: "Unrelated chat prompt",
      model: null,
    });
  });
  const execution = await owner.executionInput(run.runId);
  await createWebhookCallbackApi(context).requestAgentComplete(
    { runId: run.runId, exitCode: 0, completion: { storageOutputs: [] } },
    { authorization: "Bearer " + execution.sandboxToken },
    [200],
  );
  const environment = executionEnvironment(execution);
  expect(environment.GITLAB_TOKEN).toBe("fixture-gitlab-token");
  expect(environment.GITLAB_HOST).toBeUndefined();
  return { execution, environment };
}

// Linux counts KEY=VALUE in UTF-8 bytes plus the terminating NUL.
const maxEmail = "é".repeat(65_526) + "@ab.test";
test("connector-run-configuration-001 admits a connector at the CLI environment entry limit", async () => {
  const { environment } = await runWithJiraEmail(maxEmail);
  expect(environment.JIRA_EMAIL).toBe(maxEmail);
});

test("connector-run-configuration-002 skips the entire connector one byte above the CLI environment entry limit", async () => {
  const { execution, environment } = await runWithJiraEmail("a" + maxEmail);
  expect(environment.JIRA_EMAIL).toBeUndefined();
  expect(environment.JIRA_API_TOKEN).toBeUndefined();
  expect(execution.vars?.JIRA_EMAIL).toBeUndefined();
  expect(execution.connectorRuntimeTargets).not.toContainEqual(
    expect.objectContaining({ connectorSlug: "jira" }),
  );
});
