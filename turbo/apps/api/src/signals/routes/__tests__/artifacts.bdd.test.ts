import { createHash, randomUUID } from "node:crypto";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { chatThreadArtifactsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { chatThreadRoutes } from "../chat-threads";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const host = createHostBddApi(context);
const callbacks = createWebhookCallbackApi(context);
const catalogApi = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);
const threadArtifactsApi = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadArtifactsContract,
);
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

describe("hosted artifacts without a supplied cover", () => {
  it(
    "artifacts.bdd-002 publishes a coverless hosted site via Run token in catalog and thread-scoped catalog while legacy thread artifacts returns empty runs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context, { stripeTransport: "http" });
      const { actor } = owner;
      const run = await owner.sendChatRun(actor, {
        prompt: "Publish the hosted dashboard without a cover",
      });
      const execution = await owner.executionInput(run.runId);
      const agent = { bearerToken: okouTokenFromExecution(execution) };
      host.captureHostedSitesS3();

      const indexHtml = "<!doctype html><html><body>Dashboard</body></html>";
      const prepared = await host.prepareHostedSite(agent, {
        site: `coverless-${randomUUID().slice(0, 8)}`,
        title: "Coverless Dashboard",
        artifactKind: "hosted-site",
        visibility: "public",
        spaFallback: false,
        files: [
          {
            path: "/index.html",
            size: Buffer.byteLength(indexHtml),
            sha256: createHash("sha256").update(indexHtml).digest("hex"),
            contentType: "text/html; charset=utf-8",
          },
        ],
      });
      const completed = await host.completeHostedSite(
        agent,
        prepared.deploymentId,
      );
      expect(completed).toMatchObject({
        status: "ready",
        isActive: true,
        activeDeploymentVersion: 1,
      });

      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );
      const [catalogAll, catalogForThread, legacyThreadArtifacts] =
        await Promise.all([
          accept(
            catalogApi.list({
              headers: sessionHeaders,
              query: {},
            }),
            [200],
          ),
          accept(
            catalogApi.list({
              headers: sessionHeaders,
              query: { chatThreadId: run.threadId },
            }),
            [200],
          ),
          accept(
            threadArtifactsApi.list({
              headers: sessionHeaders,
              params: { threadId: run.threadId },
            }),
            [200],
          ),
        ]);

      const expectedEntry = expect.objectContaining({
        kind: "hosted-site",
        thumbnail: null,
        sourceUrl: completed.artifactUrl,
        aliasUrl: completed.aliasUrl,
      });
      expect(catalogAll.body.artifacts).toContainEqual(expectedEntry);
      expect(catalogForThread.body.artifacts).toContainEqual(expectedEntry);
      expect(legacyThreadArtifacts.body).toStrictEqual({ runs: [] });

      const done = await callbacks.requestAgentComplete(
        {
          runId: run.runId,
          exitCode: 0,
          completion: {
            cliAgentType: execution.cliAgentType,
            cliAgentSessionId: execution.piSessionId ?? run.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      expect(done.status).toBe(200);
      await flushWaitUntilForTest();
    },
  );
});
