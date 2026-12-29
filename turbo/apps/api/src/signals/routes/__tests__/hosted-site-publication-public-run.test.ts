import { createHash, randomUUID } from "node:crypto";
import { PutObjectCommand } from "@aws-sdk/client-s3";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { chatThreadArtifactsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { chatThreadRoutes } from "../chat-threads";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createHostBddApi } from "./helpers/api-bdd-host";
import {
  hostedTextFile,
  installHostedUploadTransport,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { createPublicAutomationRunApi } from "./helpers/public-automation-run";
import {
  taskProgress,
  useCreationRewards,
} from "./helpers/get-started-progress";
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

function requestBody(
  html: string,
  site = `release-${randomUUID().slice(0, 8)}`,
) {
  return {
    site,
    title: "Release notes",
    visibility: "public" as const,
    artifactKind: "hosted-site" as const,
    spaFallback: false,
    files: [hostedTextFile("/index.html", html)],
  };
}

function storage() {
  const transport = createChatCallbacksApi(context).acceptChatObjectStorage();
  installHostedUploadTransport(context, transport);
  return transport;
}

async function publishInput(
  owner: Awaited<ReturnType<typeof publicChatActor>>,
  prompt: string,
) {
  const run = await owner.sendChatRun(owner.actor, { prompt });
  const execution = await owner.executionInput(run.runId);
  const bearerToken = execution.platformEnvironment.OKOU_TOKEN;
  if (!bearerToken) {
    throw new Error("Expected an issued site publication credential");
  }
  return { run, bearer: { bearerToken } };
}

test(
  "host.bdd-006 publishes a Runner site under its immutable URL and browser alias",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    storage();
    const documents = new Map<string, string>();
    const original = context.mocks.s3.send.getMockImplementation();
    if (!original) {
      throw new Error("Expected an object storage transport");
    }
    context.mocks.s3.send.mockImplementation((...args) => {
      const [command] = args;
      if (
        command instanceof PutObjectCommand &&
        command.input.Key &&
        typeof command.input.Body === "string"
      ) {
        documents.set(command.input.Key, command.input.Body);
      }
      return original(...args);
    });
    const { bearer } = await publishInput(owner, "Publish the release notes");
    const html = "<main>Notes from the Runner</main>";
    const browser = await host.prepareHostedSite(
      owner.actor,
      requestBody("<p>Browser draft</p>"),
    );
    expect(browser.url).toBe(`https://${browser.publicSlug}.okou.app`);
    const staged = await host.prepareHostedSite(bearer, requestBody(html));
    expect(staged.url).toBe(`https://${staged.publicSlug}.okou.app`);
    expect(staged.artifactUrl).toBe(
      `https://dpl-${staged.deploymentId}.okou.app`,
    );
    await uploadHostedTextFiles(staged, { "/index.html": html });
    const complete = await host.completeHostedSite(bearer, staged.deploymentId);
    expect(complete).toMatchObject({
      status: "ready",
      isActive: true,
      url: staged.url,
      artifactUrl: staged.artifactUrl,
    });
    const records = [...documents].filter(([key]) => {
      return (
        key.endsWith("/active.json") ||
        key.endsWith("/manifest.json") ||
        key.includes(staged.deploymentId)
      );
    });
    expect(
      records.map(([key]) => {
        return key;
      }),
    ).toStrictEqual(
      expect.arrayContaining([
        expect.stringContaining("/active.json"),
        expect.stringContaining("/manifest.json"),
        expect.stringContaining(staged.deploymentId),
      ]),
    );
    const pointers = records.filter(([, body]) => {
      return (
        body.includes('"publicBrand":"okou"') &&
        body.includes(staged.publicSlug) &&
        body.includes(staged.deploymentId)
      );
    });
    expect(pointers).toHaveLength(2);
  },
);

test(
  "hosted-site-scope-001 prepares successive versions of one site from separate chats",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    storage();
    const first = requestBody("<main>Original notes</main>");
    const initial = await host.prepareHostedSite(owner.actor, first);
    const one = await publishInput(owner, "Update the annual notes");
    const version2 = await host.prepareHostedSite(
      one.bearer,
      requestBody("<main>V2</main>", first.site),
    );
    await createPublicAutomationRunApi(context).complete(
      owner.actor,
      one.run.runId,
      owner.runnerGroup,
    );
    const two = await publishInput(owner, "Publish the latest version");
    const version3 = await host.prepareHostedSite(
      two.bearer,
      requestBody("<main>V3</main>", first.site),
    );
    expect(two.run.threadId).not.toBe(one.run.threadId);
    const identity = {
      siteId: initial.siteId,
      publicSlug: initial.publicSlug,
      url: initial.url,
    };
    expect([initial, version2, version3]).toMatchObject([
      { ...identity, deploymentVersion: 1 },
      { ...identity, deploymentVersion: 2 },
      { ...identity, deploymentVersion: 3 },
    ]);
  },
);

test(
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
    await uploadHostedTextFiles(prepared, { "/index.html": indexHtml });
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
        completion: {},
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    expect(done.status).toBe(200);
  },
);

test("credits a published website once and distinguishes it from a slide deck", async () => {
  const owner = await publicChatActor(context);
  storage();
  const { bearer } = await publishInput(owner, "Build a website");
  useCreationRewards(context);
  const html = "<main>Release</main>";
  const staged = await host.prepareHostedSite(bearer, requestBody(html));
  await expect(
    taskProgress(context, owner.actor, "website"),
  ).resolves.toMatchObject({ completedCount: 0, rewardAmount: 200 });
  await uploadHostedTextFiles(staged, { "/index.html": html });
  await host.completeHostedSite(bearer, staged.deploymentId);
  await expect(
    taskProgress(context, owner.actor, "website"),
  ).resolves.toMatchObject({
    completedCount: 1,
    canEarnMore: false,
    earnedCredits: 0,
  });
  await expect(
    taskProgress(context, owner.actor, "presentation"),
  ).resolves.toMatchObject({ completedCount: 0 });
  await expect(
    taskProgress(context, owner.actor, "connector"),
  ).resolves.toBeUndefined();
});
