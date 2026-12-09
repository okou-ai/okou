import { randomUUID } from "node:crypto";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { hostRoutes } from "../host";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createFirewallApi } from "./helpers/api-bdd-firewall";
import { hostedTextFile } from "./helpers/api-bdd-host-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const host = setupApp({ context, routes: hostRoutes })(hostContract);
const favorites = setupApp({ context, routes: artifactFavoritesRoutes })(
  artifactFavoritesContract,
);
const catalog = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);
const uploads = setupApp({
  context,
  routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
})(uploadsContract);
const mocks = createRouteMocks(context);

function session(actor: ApiTestUser) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { authorization: "Bearer clerk-session" };
}

test(
  "pf-224 opens only the latest deployment that the member can still read",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    installSharedThreadStorage(context);
    if (!owner.actor.orgId) {
      throw new Error("Expected the publisher's workspace");
    }
    owner.ownsFeatureSwitches();
    await updateFeatureSwitchesForUser(
      context,
      { ...owner.actor, orgId: owner.actor.orgId },
      { [FeatureSwitchKey.ArtifactLibrary]: true },
    );
    const viewer = createBddApi(context).user({
      orgId: owner.actor.orgId,
      orgRole: "org:member",
    });
    if (!viewer.orgId) {
      throw new Error("Expected a member of a separate workspace");
    }
    const viewerWorkspace = { ...viewer, orgId: viewer.orgId };
    await updateFeatureSwitchesForUser(context, viewerWorkspace, {
      [FeatureSwitchKey.ArtifactLibrary]: true,
    });
    onTestFinished(() => {
      return deleteFeatureSwitchesForUser(context, viewerWorkspace);
    });
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Publish the maintenance guide.",
    });
    const execution = await owner.executionInput(run.runId);
    const bearer = {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    };
    const site = `maintenance-${randomUUID().slice(0, 8)}`;

    async function publish(
      visibility: "private" | "organization",
      version: string,
    ) {
      const html = `<!doctype html><h1>Maintenance guide ${version}</h1>`;
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      const pending = await accept(
        host.prepare({
          headers: bearer,
          body: {
            site,
            title: "Maintenance guide",
            visibility,
            artifactKind: "presentation-html",
            spaFallback: false,
            files: [hostedTextFile("/index.html", html)],
          },
        }),
        [200],
      );
      const index = pending.body.uploads.find((file) => {
        return file.path === "/index.html";
      });
      if (!index) {
        throw new Error("Expected a storage URL for the homepage");
      }
      expect(
        (
          await fetch(index.uploadUrl, {
            method: "PUT",
            headers: { "content-type": "text/html; charset=utf-8" },
            body: html,
          })
        ).status,
      ).toBe(200);
      const published = await accept(
        host.complete({
          headers: bearer,
          params: { deploymentId: pending.body.deploymentId },
          body: {},
        }),
        [200],
      );
      expect(published.body.status).toBe("ready");
      return published.body;
    }

    const first = await publish("organization", "v1");
    const rows = await accept(
      catalog.list({
        headers: session(owner.actor),
        query: { kind: "presentation" },
      }),
      [200],
    );
    const available = rows.body.artifacts.find((entry) => {
      return entry.title === "Maintenance guide";
    });
    if (!available) {
      throw new Error("Expected the first deployment in the owner's catalog");
    }
    createFirewallApi(context).seedClerkDirectory(viewer);
    const thirdPartyFavorite = await accept(
      favorites.create({
        headers: session(viewer),
        body: { artifactId: available.id },
      }),
      [200],
    );
    const params = { artifactId: thirdPartyFavorite.body.artifactId };
    const earlier = await accept(
      favorites.get({ headers: session(viewer), params }),
      [200],
    );
    expect(earlier.body).toMatchObject({
      kind: "presentation",
      isOwner: false,
      site: { deploymentVersion: 1 },
    });

    const latest = await publish("private", "v2");
    expect(latest.siteId).toBe(first.siteId);
    expect(latest.deploymentId).not.toBe(first.deploymentId);
    const current = await accept(
      favorites.get({ headers: session(owner.actor), params }),
      [200],
    );
    expect(current.body).toMatchObject({
      isOwner: true,
      site: { deploymentVersion: 2 },
      sourceChatThreadId: run.threadId,
    });
    await accept(favorites.get({ headers: session(viewer), params }), [404]);
    await accept(
      favorites.resolve({
        headers: session(viewer),
        query: { url: first.artifactUrl ?? first.url },
      }),
      [404],
    );
    const hidden = await accept(
      favorites.list({ headers: session(viewer), query: {} }),
      [200],
    );
    expect(hidden.body.favorites).toContainEqual(
      expect.objectContaining({ ...params, artifact: null }),
    );
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 0,
        completion: {
          cliAgentType: execution.cliAgentType,
          cliAgentSessionId: `hosting-${run.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
  },
);

test(
  "pf-217 favorites a supported CDN upload after the workspace Run registers it",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const publisher = await publicChatActor(context, {
      stripeTransport: "http",
    });
    installSharedThreadStorage(context);
    mockEnv("OKOU_PUBLIC_ARTIFACTS_BASE_URL", "https://cdn.okou.io");
    const viewer = createBddApi(context).user();
    if (!viewer.orgId) {
      throw new Error("Expected the member's workspace");
    }
    const viewerWorkspace = { ...viewer, orgId: viewer.orgId };
    await updateFeatureSwitchesForUser(context, viewerWorkspace, {
      [FeatureSwitchKey.ArtifactLibrary]: true,
    });
    onTestFinished(() => {
      return deleteFeatureSwitchesForUser(context, viewerWorkspace);
    });
    const content = "Release readiness report.";
    const run = await publisher.sendChatRun(publisher.actor, {
      prompt: "Publish the readiness report.",
    });
    const execution = await publisher.executionInput(run.runId);
    const prepared = await accept(
      uploads.prepare({
        headers: session({
          ...publisher.actor,
          orgId: null,
          orgRole: undefined,
        }),
        body: {
          filename: "readiness.pdf",
          contentType: "application/pdf",
          size: Buffer.byteLength(content),
        },
      }),
      [200],
    );
    if (!("uploadUrl" in prepared.body)) {
      throw new Error("Expected the direct public storage upload");
    }
    const put = await fetch(prepared.body.uploadUrl, {
      method: "PUT",
      headers: prepared.body.uploadHeaders,
      body: content,
    });
    expect(put.status).toBe(200);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const finished = await accept(
      uploads.complete({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        body: { id: prepared.body.id },
      }),
      [200],
    );
    expect(finished.body.url).toMatch(/^https:\/\/cdn\.okou\.io\/artifacts\//u);

    const listing = await accept(
      catalog.list({
        headers: session(publisher.actor),
        query: { kind: "file" },
      }),
      [200],
    );
    const report = listing.body.artifacts.find((entry) => {
      return entry.title === "readiness.pdf";
    });
    if (!report) {
      throw new Error("Expected the published report in the workspace catalog");
    }
    const alternate = new URL(
      new URL(finished.body.url).pathname.slice("/artifacts".length),
      env("PUBLIC_ARTIFACT_SHARES_BASE_URL"),
    ).href;
    for (const url of [finished.body.url, alternate]) {
      const resolved = await accept(
        favorites.resolve({ headers: session(viewer), query: { url } }),
        [200],
      );
      expect(resolved.body).toStrictEqual({
        artifactId: report.id,
        favorited: false,
      });
    }
    const favorite = await accept(
      favorites.create({ headers: session(viewer), body: { url: alternate } }),
      [200],
    );
    expect(favorite.body).toStrictEqual({
      artifactId: report.id,
      favorited: true,
    });
    const detail = await accept(
      favorites.get({
        headers: session(viewer),
        params: { artifactId: favorite.body.artifactId },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({
      kind: "file",
      isOwner: false,
      title: "readiness.pdf",
    });
  },
);
