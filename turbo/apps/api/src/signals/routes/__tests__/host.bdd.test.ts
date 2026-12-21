import { createHash, randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { createBddApi } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { uploadHostedTextFiles } from "./helpers/api-bdd-host-files";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";

const context = testContext();
const bdd = createBddApi(context);
const host = createHostBddApi(context);
function hostedFile(path: string, content: string, contentType: string) {
  return {
    path,
    size: Buffer.byteLength(content),
    sha256: createHash("sha256").update(content).digest("hex"),
    contentType,
  };
}

function htmlFile(content: string) {
  return hostedFile("/index.html", content, "text/html; charset=utf-8");
}

function siteName(): string {
  return `site-${randomUUID().slice(0, 8)}`;
}

describe("hosted-site deployments through host APIs", () => {
  it("host.bdd-002 refuses completion by another member of the owner's workspace", async () => {
    host.captureHostedSitesS3();
    const owner = bdd.user();
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const prepared = await host.prepareHostedSite(owner, {
      site: siteName(),
      title: "Team page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Team</h1>")],
    });

    await uploadHostedTextFiles(prepared, { "/index.html": "<h1>Team</h1>" });
    await host.requestCompleteHostedSite(peer, prepared.deploymentId, [404]);
    const completed = await host.completeHostedSite(
      owner,
      prepared.deploymentId,
    );

    expect(completed).toMatchObject({ isActive: true });
  });

  it("host.bdd-004 redeploys a site while old publication URLs and completion retries stay stable", async () => {
    mockEnv("OKOU_PUBLIC_HOST_DOMAIN", "okou-public-sites.test");
    mockEnv("OKOU_HOST_SCHEME", "http");
    host.captureHostedSitesS3();
    const member = bdd.user();
    const site = siteName();
    const firstFile = htmlFile("<h1>First</h1>");
    const secondFile = htmlFile("<h1>Second</h1>");

    const first = await host.prepareHostedSite(member, {
      site,
      title: "Launch page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [firstFile],
    });
    const siteUrl = `http://${first.publicSlug}.okou-public-sites.test`;
    expect(first).toMatchObject({
      url: siteUrl,
      aliasUrl: siteUrl,
      deploymentVersion: 1,
      artifactUrl: `http://dpl-${first.deploymentId}.okou-public-sites.test`,
    });
    await uploadHostedTextFiles(first, { "/index.html": "<h1>First</h1>" });
    const firstCompletion = await host.completeHostedSite(
      member,
      first.deploymentId,
    );
    await expect(
      host.completeHostedSite(member, first.deploymentId),
    ).resolves.toStrictEqual(firstCompletion);

    const second = await host.prepareHostedSite(member, {
      site,
      title: "Launch page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [secondFile],
    });
    expect(second).toMatchObject({
      siteId: first.siteId,
      publicSlug: first.publicSlug,
      aliasUrl: siteUrl,
      deploymentVersion: 2,
      artifactUrl: `http://dpl-${second.deploymentId}.okou-public-sites.test`,
    });
    await uploadHostedTextFiles(second, { "/index.html": "<h1>Second</h1>" });
    await host.completeHostedSite(member, second.deploymentId);
    await expect(
      host.completeHostedSite(member, first.deploymentId),
    ).resolves.toMatchObject({ isActive: false, activeDeploymentVersion: 2 });

    const history = await host.readHostedSiteDeployments(member, site);
    expect(
      history.deployments.map((deployment) => {
        return {
          deploymentId: deployment.deploymentId,
          deploymentVersion: deployment.deploymentVersion,
          artifactUrl: deployment.artifactUrl,
          isActive: deployment.isActive,
        };
      }),
    ).toStrictEqual([
      {
        deploymentId: second.deploymentId,
        deploymentVersion: 2,
        artifactUrl: second.artifactUrl,
        isActive: true,
      },
      {
        deploymentId: first.deploymentId,
        deploymentVersion: 1,
        artifactUrl: first.artifactUrl,
        isActive: false,
      },
    ]);
  });

  it("host.bdd-007 adds a four-character suffix only when the simple alias is occupied", async () => {
    const storage = host.captureHostedSitesS3();
    const site = siteName();
    const occupant = bdd.user();
    const occupied = await host.prepareHostedSite(occupant, {
      site,
      title: "First claim",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>First</h1>")],
    });
    const member = bdd.user();
    await bdd.completeOnboarding(member);

    const prepared = await host.prepareHostedSite(member, {
      site,
      title: "Second claim",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Second</h1>")],
    });
    await uploadHostedTextFiles(prepared, { "/index.html": "<h1>Second</h1>" });
    await host.completeHostedSite(member, prepared.deploymentId);

    expect(prepared.publicSlug).toMatch(
      new RegExp(`^${occupied.publicSlug}-[a-z0-9]{4}$`, "u"),
    );
    expect(prepared.deploymentVersion).toBe(1);
    expect(prepared.artifactUrl).toContain(`dpl-${prepared.deploymentId}.`);
    expect(
      storage.puts.filter((put) => {
        return (
          put.key.endsWith("manifest.json") &&
          put.body.includes(prepared.deploymentId)
        );
      }),
    ).not.toHaveLength(0);
  });

  it("keeps a single-page site pending until the uploaded document matches its declared size", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const site = siteName();
    const html = "<h1>Café</h1>";
    const prepared = await host.prepareHostedSite(owner, {
      site,
      title: "Landing page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile(html)],
    });

    await host.requestCompleteHostedSite(owner, prepared.deploymentId, [400]);
    await uploadHostedTextFiles(prepared, { "/index.html": "<h1>" });
    const mismatch = await host.requestCompleteHostedSite(
      owner,
      prepared.deploymentId,
      [400],
    );
    expect(mismatch.body).toMatchObject({
      error: {
        message: "Hosted deployment file size does not match: /index.html",
      },
    });
    const pending = await host.readHostedSiteDeployments(owner, site);
    expect(pending.activeDeploymentId).toBeNull();
    expect(pending.deployments[0]?.status).toBe("uploading");

    await uploadHostedTextFiles(prepared, { "/index.html": html });
    const completed = await host.completeHostedSite(
      owner,
      prepared.deploymentId,
    );
    expect(completed).toMatchObject({ status: "ready", isActive: true });
  });

  it("host.bdd-008 (1/3) rejects completion for a missing file, succeeds on retry, and serves owner file metadata", async () => {
    mockEnv("OKOU_PUBLIC_HOST_DOMAIN", "okou.app");
    mockEnv("OKOU_HOST_SCHEME", "https");
    host.captureHostedSitesS3({ pageSize: 1 });
    const owner = bdd.user();
    await publicPlanLifecycle(context, owner, "pro").update("active");
    const html = "<!doctype html><html><body>App</body></html>";
    const script = "console.log('ready');";
    const indexFile = htmlFile(html);
    const scriptFile = hostedFile(
      "/assets/app-4f3a9c12.js",
      script,
      "application/javascript; charset=utf-8",
    );

    const prepared = await host.prepareHostedSite(owner, {
      site: siteName(),
      title: "SPA app",
      artifactKind: "hosted-site",
      visibility: "public",
      spaFallback: true,
      files: [indexFile, scriptFile],
    });
    expect(prepared.publicSlug).toBeTruthy();
    expect(prepared.deploymentVersion).toBe(1);
    expect(
      prepared.uploads.map((upload) => {
        return upload.path;
      }),
    ).toStrictEqual(["/index.html", "/assets/app-4f3a9c12.js"]);

    await uploadHostedTextFiles(
      { uploads: prepared.uploads.slice(0, 1) },
      { "/index.html": html },
    );

    const missing = await host.requestCompleteHostedSite(
      owner,
      prepared.deploymentId,
      [400],
    );
    expect(missing.body).toMatchObject({
      error: {
        message:
          "Hosted deployment file was not uploaded: /assets/app-4f3a9c12.js",
      },
    });

    const assets = { uploads: prepared.uploads.slice(1) };
    await uploadHostedTextFiles(assets, { [scriptFile.path]: "truncated" });
    const mismatch = await host.requestCompleteHostedSite(
      owner,
      prepared.deploymentId,
      [400],
    );
    expect(mismatch.body).toMatchObject({
      error: {
        message:
          "Hosted deployment file size does not match: /assets/app-4f3a9c12.js",
      },
    });
    await uploadHostedTextFiles(assets, { [scriptFile.path]: script });
    const completed = await host.completeHostedSite(
      owner,
      prepared.deploymentId,
    );
    expect(completed).toMatchObject({
      status: "ready",
      isActive: true,
      activeDeploymentVersion: 1,
    });

    await expect(
      host.completeHostedSite(owner, prepared.deploymentId),
    ).resolves.toStrictEqual(completed);
    const ownerListing = await host.readHostedSiteFiles(
      owner,
      prepared.publicSlug,
    );
    expect(ownerListing).toMatchObject({
      fileCount: 2,
      size: indexFile.size + scriptFile.size,
    });
    expect(
      ownerListing.files.map((file) => {
        return {
          path: file.path,
          size: file.size,
          contentType: file.contentType,
        };
      }),
    ).toStrictEqual([
      {
        path: "/assets/app-4f3a9c12.js",
        size: scriptFile.size,
        contentType: scriptFile.contentType,
      },
      {
        path: "/index.html",
        size: indexFile.size,
        contentType: indexFile.contentType,
      },
    ]);
  });

  it("host.bdd-008 (2/3) serves sorted file metadata and deployment download URLs to a Pro outsider", async () => {
    mockEnv("OKOU_PUBLIC_HOST_DOMAIN", "okou.app");
    mockEnv("OKOU_HOST_SCHEME", "https");
    host.captureHostedSitesS3();
    const owner = bdd.user();
    const outsider = bdd.user();
    await publicPlanLifecycle(context, outsider, "pro").update("active");
    const html = "<!doctype html><html><body>App</body></html>";
    const script = "console.log('ready');";
    const indexFile = htmlFile(html);
    const scriptFile = hostedFile(
      "/assets/app-4f3a9c12.js",
      script,
      "application/javascript; charset=utf-8",
    );

    const prepared = await host.prepareHostedSite(owner, {
      site: siteName(),
      title: "Public SPA",
      artifactKind: "hosted-site",
      visibility: "public",
      spaFallback: true,
      files: [indexFile, scriptFile],
    });
    await uploadHostedTextFiles(prepared, {
      "/index.html": html,
      [scriptFile.path]: script,
    });
    await host.completeHostedSite(owner, prepared.deploymentId);

    const outsiderListing = await host.readHostedSiteFiles(
      outsider,
      prepared.publicSlug,
    );
    expect(outsiderListing).toMatchObject({
      fileCount: 2,
      size: indexFile.size + scriptFile.size,
    });
    expect(
      outsiderListing.files.map((file) => {
        return {
          path: file.path,
          size: file.size,
          contentType: file.contentType,
        };
      }),
    ).toStrictEqual([
      {
        path: "/assets/app-4f3a9c12.js",
        size: scriptFile.size,
        contentType: scriptFile.contentType,
      },
      {
        path: "/index.html",
        size: indexFile.size,
        contentType: indexFile.contentType,
      },
    ]);
    for (const file of outsiderListing.files) {
      const parsed = new URL(file.downloadUrl);
      expect(parsed.origin).toBe(
        `https://dpl-${prepared.deploymentId}.okou.app`,
      );
      expect(parsed.pathname.startsWith("/.okou/download/")).toBeTruthy();
      expect(parsed.searchParams.get("path")).toBe(file.path);
    }
  });

  it("host.bdd-008 (3/3) rejects hosted-site completion and prepare with 402 INSUFFICIENT_CREDITS when suspended", async () => {
    host.captureHostedSitesS3();
    const owner = bdd.user();
    const plan = publicPlanLifecycle(context, owner, "pro");
    await plan.update("active");

    const prepared = await host.prepareHostedSite(owner, {
      site: siteName(),
      title: "Suspended site",
      artifactKind: "hosted-site",
      spaFallback: true,
      files: [htmlFile("<h1>Suspended</h1>")],
    });
    await plan.update("canceled");

    const completedWhileSuspended = await host.requestCompleteHostedSite(
      owner,
      prepared.deploymentId,
      [402],
    );
    expect(completedWhileSuspended.body).toMatchObject({
      error: { code: "INSUFFICIENT_CREDITS" },
    });

    const preparedWhileSuspended = await host.requestPrepareHostedSite(
      owner,
      {
        site: siteName(),
        title: "Blocked site",
        artifactKind: "hosted-site",
        spaFallback: true,
        files: [htmlFile("<h1>Blocked</h1>")],
      },
      [402],
    );
    expect(preparedWhileSuspended.body).toMatchObject({
      error: { code: "INSUFFICIENT_CREDITS" },
    });
  });
});
