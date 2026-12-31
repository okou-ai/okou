import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { uploadHostedTextFiles } from "./helpers/api-bdd-host-files";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactOgContract } from "@okouai/api-contracts/contracts/artifact-og";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import {
  hostedSiteOwnerDownloadGrantSchema,
  type HostedSiteVisibility,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { describe, expect, it } from "vitest";

import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactOgRoutes } from "../artifact-og";
import { hostRoutes } from "../host";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { mockClerkUsers } from "./helpers/clerk-users";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const host = createHostBddApi(context);

function hostApi() {
  return setupApp({ context, routes: hostRoutes })(hostContract);
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

/** A real App browser session: Clerk reports a live session id for the user. */
function signInWithAppSession(actor: ApiTestUser) {
  const sessionId = `sess_${actor.userId}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return {
        userId: actor.userId,
        orgId: actor.orgId,
        orgRole: actor.orgRole,
        sessionId,
      };
    },
  });
  context.mocks.clerk.sessions.getSession.mockImplementation((id) => {
    return Promise.resolve({
      id,
      userId: String(id).slice("sess_".length),
      status: "active",
      expireAt: Date.parse("2100-01-01T00:00:00Z"),
      lastActiveOrganizationId: actor.orgId,
    });
  });
  return { authorization: "Bearer clerk-session" };
}

function anonymous() {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return {};
}

function htmlFile(content: string) {
  return {
    path: "/index.html",
    size: Buffer.byteLength(content),
    sha256: createHash("sha256").update(content).digest("hex"),
    contentType: "text/html; charset=utf-8",
  };
}

interface Storage {
  readonly puts: readonly { readonly key: string; readonly body: string }[];
}

interface Published {
  readonly siteId: string;
  readonly deploymentId: string;
  readonly publicSlug: string;
  readonly site: string;
  readonly visibility: HostedSiteVisibility | undefined;
}

async function publishSite(
  owner: ApiTestUser,
  options: {
    readonly site?: string;
    readonly visibility?: HostedSiteVisibility;
    readonly content?: string;
  } = {},
): Promise<Published> {
  const site = options.site ?? `site-${randomUUID().slice(0, 8)}`;
  const prepared = await host.prepareHostedSite(owner, {
    site,
    title: "Hosted page",
    ...(options.visibility ? { visibility: options.visibility } : {}),
    artifactKind: "hosted-site",
    spaFallback: false,
    files: [htmlFile(options.content ?? "<h1>Hello</h1>")],
  });
  await uploadHostedTextFiles(prepared, {
    "/index.html": options.content ?? "<h1>Hello</h1>",
  });
  await host.completeHostedSite(owner, prepared.deploymentId);
  return {
    siteId: prepared.siteId,
    deploymentId: prepared.deploymentId,
    publicSlug: prepared.publicSlug,
    site,
    visibility: prepared.visibility,
  };
}

/** The delivery pointer the Worker reads from hosted-sites storage. */
function deliveryPointer(storage: Storage, deploymentId: string) {
  for (const put of storage.puts) {
    if (!put.key.endsWith(".json")) {
      continue;
    }
    const parsed: unknown = JSON.parse(put.body);
    if (
      typeof parsed === "object" &&
      parsed !== null &&
      "deploymentId" in parsed &&
      parsed.deploymentId === deploymentId &&
      "prefix" in parsed &&
      typeof parsed.prefix === "string" &&
      "manifestKey" in parsed &&
      typeof parsed.manifestKey === "string" &&
      "publicSlug" in parsed &&
      typeof parsed.publicSlug === "string"
    ) {
      return {
        prefix: parsed.prefix,
        manifestKey: parsed.manifestKey,
        publicSlug: parsed.publicSlug,
      };
    }
  }
  throw new Error(`Expected a delivery pointer for ${deploymentId}`);
}

interface DeliveryOptions {
  readonly alias?: string;
  readonly deploymentId?: string;
  readonly presentation?: "banner";
  readonly publicBrand?: "okou" | "vm0";
  readonly sessionToken?: string;
}

function deliveryRequest(
  storage: Storage,
  site: Published,
  options: DeliveryOptions = {},
) {
  const deploymentId = options.deploymentId ?? site.deploymentId;
  const pointer = deliveryPointer(storage, deploymentId);
  return hostApi().deliveryAuthorization({
    headers: options.sessionToken
      ? (anonymous(), { authorization: `Bearer ${options.sessionToken}` })
      : anonymous(),
    params: { siteId: site.siteId, deploymentId },
    query: {
      alias: options.alias ?? site.publicSlug,
      publicSlug: pointer.publicSlug,
      publicBrand: options.publicBrand ?? "okou",
      prefix: pointer.prefix,
      manifestKey: pointer.manifestKey,
      ...(options.presentation ? { presentation: options.presentation } : {}),
    },
  });
}

async function deliveryDecision(
  storage: Storage,
  site: Published,
  options: DeliveryOptions = {},
) {
  const response = await accept(deliveryRequest(storage, site, options), [200]);
  return response.body;
}

async function proOwner() {
  const owner = bdd.user();
  await publicPlanLifecycle(context, owner, "pro").update("active");
  return owner;
}

/** The owner's download URL for `/index.html` of an immutable deployment. */
async function indexDownloadUrl(owner: ApiTestUser, deploymentId: string) {
  const listed = await host.readHostedSiteFiles(owner, `dpl-${deploymentId}`);
  const index = listed.files.find((file) => {
    return file.path === "/index.html";
  });
  if (!index) {
    throw new Error("Expected /index.html in the listed files");
  }
  return new URL(index.downloadUrl);
}

async function redeemDownload(
  downloadUrl: URL,
  deploymentId: string,
  path = "/index.html",
) {
  const token = downloadUrl.pathname.split("/").at(-1) ?? "";
  const response = await accept(
    hostApi().downloadAuthorization({
      params: { token },
      query: { deploymentId, path },
    }),
    [200],
  );
  return response.body.file;
}

function clerkLists(orgId: string, members: readonly string[]) {
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: members.map((userId) => {
        return {
          role: "org:member",
          organization: { id: orgId },
          publicUserData: { userId },
        };
      }),
      totalCount: members.length,
    },
  );
}

/** Clerk's list of the workspaces a user belongs to. */
function clerkWorkspaces(userId: string, orgIds: readonly string[]) {
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: orgIds.map((orgId) => {
      return {
        role: "org:member",
        organization: { id: orgId },
        publicUserData: { userId },
      };
    }),
    totalCount: orgIds.length,
  });
}

function clerkProfile(user: ApiTestUser) {
  const emailId = `email_${user.userId}`;
  return {
    id: user.userId,
    username: null,
    banned: false,
    firstName: "Site",
    lastName: "Viewer",
    primaryEmailAddressId: emailId,
    emailAddresses: [
      {
        id: emailId,
        emailAddress: user.email,
        verification: { status: "verified" },
      },
    ],
  };
}

async function bannerFavorite(
  storage: Storage,
  site: Published,
  sessionToken: string,
) {
  const decision = await deliveryDecision(storage, site, {
    presentation: "banner",
    sessionToken,
  });
  return decision.allowed ? decision.presentation?.favorite : undefined;
}

function favoriteSite(site: Published, favorited: boolean, token: string) {
  anonymous();
  return hostApi().siteFavorite({
    headers: { authorization: `Bearer ${token}` },
    params: { siteId: site.siteId },
    query: { origin: `https://${site.publicSlug}.okou.app` },
    body: { favorited },
  });
}

/** Whether the App's favorites in a workspace include the site. */
async function favoritedInWorkspace(
  viewer: ApiTestUser,
  orgId: string,
  site: Published,
) {
  const resolved = await accept(
    setupApp({ context, routes: artifactFavoritesRoutes })(
      artifactFavoritesContract,
    ).resolve({
      headers: signIn({ ...viewer, orgId }),
      query: { url: `https://${site.publicSlug}.okou.app/` },
    }),
    [200],
  );
  return resolved.body.favorited;
}

async function anonymousAccess(site: Published) {
  const response = await accept(
    hostApi().siteAccess({
      headers: anonymous(),
      params: { siteId: site.siteId },
      query: { origin: `https://${site.publicSlug}.okou.app` },
    }),
    [200],
  );
  return response.body;
}

function accessApi() {
  return setupApp({ context, routes: artifactAccessRoutes })(
    artifactAccessContract,
  );
}

async function readVisibility(owner: ApiTestUser, siteId: string) {
  const response = await accept(
    accessApi().getVisibility({
      headers: signIn(owner),
      params: { artifactId: siteId },
    }),
    [200],
  );
  return response.body;
}

async function setVisibility(
  owner: ApiTestUser,
  siteId: string,
  visibility: HostedSiteVisibility,
) {
  const response = await accept(
    accessApi().updateVisibility({
      headers: signIn(owner),
      params: { artifactId: siteId },
      body: { visibility },
    }),
    [200],
  );
  return response.body;
}

async function makePrivate(owner: ApiTestUser, siteId: string) {
  return await setVisibility(owner, siteId, "private");
}

function pkce() {
  const verifier = randomBytes(32).toString("base64url");
  return {
    verifier,
    challenge: createHash("sha256").update(verifier).digest("base64url"),
    state: randomBytes(32).toString("base64url"),
  };
}

async function authorizationCode(viewer: ApiTestUser, site: Published) {
  const proof = pkce();
  const origin = `https://${site.publicSlug}.okou.app`;
  const authorized = await accept(
    hostApi().authorizeSiteSession({
      headers: signInWithAppSession(viewer),
      params: { siteId: site.siteId },
      body: { origin, codeChallenge: proof.challenge, state: proof.state },
    }),
    [200],
  );
  const callback = new URL(authorized.body.callbackUrl);
  expect(callback.origin).toBe(origin);
  expect(callback.pathname).toBe("/.okou/auth/callback");
  expect(callback.searchParams.get("state")).toBe(proof.state);
  return {
    code: callback.searchParams.get("code") ?? "",
    origin,
    verifier: proof.verifier,
  };
}

async function siteSession(viewer: ApiTestUser, site: Published) {
  const grant = await authorizationCode(viewer, site);
  const exchanged = await accept(
    hostApi().exchangeSiteSession({
      headers: anonymous(),
      params: { siteId: site.siteId },
      body: {
        origin: grant.origin,
        code: grant.code,
        codeVerifier: grant.verifier,
      },
    }),
    [200],
  );
  expect(exchanged.body.sessionToken).toMatch(/^okou_site_[a-f0-9]{64}$/u);
  return exchanged.body.sessionToken;
}

describe("hosted site access", () => {
  it("hosted-site-access-001 creates a private site when visibility is omitted", async () => {
    installArtifactStorageHttp(context);
    const member = bdd.user();
    const prepared = await host.prepareHostedSite(member, {
      site: `site-${randomUUID().slice(0, 8)}`,
      title: "Hosted page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Hello</h1>")],
    });
    expect(prepared.visibility).toBe("private");
    const site = {
      siteId: prepared.siteId,
      deploymentId: prepared.deploymentId,
      publicSlug: prepared.publicSlug,
      site: "",
      visibility: prepared.visibility,
    };
    await expect(anonymousAccess(site)).resolves.toMatchObject({
      decision: "authenticate",
    });
    await uploadHostedTextFiles(prepared, { "/index.html": "<h1>Hello</h1>" });
    await host.completeHostedSite(member, prepared.deploymentId);

    const current = await readVisibility(member, prepared.siteId);
    expect(current.visibility).toBe("private");
    await expect(
      setVisibility(member, prepared.siteId, "public"),
    ).resolves.toMatchObject({ visibility: "public" });
  });

  it("hosted-site-access-004 creates a public site when public visibility is requested", async () => {
    installArtifactStorageHttp(context);
    const member = bdd.user();
    const prepared = await host.prepareHostedSite(member, {
      site: `site-${randomUUID().slice(0, 8)}`,
      title: "Hosted page",
      visibility: "public",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Hello</h1>")],
    });
    expect(prepared.visibility).toBe("public");
    const site = {
      siteId: prepared.siteId,
      deploymentId: prepared.deploymentId,
      publicSlug: prepared.publicSlug,
      site: "",
      visibility: prepared.visibility,
    };
    await expect(anonymousAccess(site)).resolves.toMatchObject({
      decision: "allow",
    });
    await uploadHostedTextFiles(prepared, { "/index.html": "<h1>Hello</h1>" });
    await host.completeHostedSite(member, prepared.deploymentId);

    const current = await readVisibility(member, prepared.siteId);
    expect(current.visibility).toBe("public");
    await expect(
      setVisibility(member, prepared.siteId, "public"),
    ).resolves.toMatchObject({ visibility: "public" });
  });

  it("hosted-site-access-005 keeps a public site public across a redeployment", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const first = await publishSite(owner, { visibility: "public" });

    const redeployed = await host.prepareHostedSite(owner, {
      site: first.site,
      title: "Hosted page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Updated</h1>")],
    });
    await uploadHostedTextFiles(redeployed, {
      "/index.html": "<h1>Updated</h1>",
    });
    await host.completeHostedSite(owner, redeployed.deploymentId);

    expect(redeployed.visibility).toBe("public");
    await expect(anonymousAccess(first)).resolves.toMatchObject({
      decision: "allow",
    });
  });

  it("hosted-site-access-008 hides banner management from other members and presentation from anonymous viewers", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const site = await publishSite(owner, { visibility: "public" });

    await accept(
      hostApi().siteBanner({
        headers: signIn(peer),
        params: { siteId: site.siteId },
      }),
      [404],
    );
    await accept(
      hostApi().updateSiteBanner({
        headers: signIn(peer),
        params: { siteId: site.siteId },
        body: { showBanner: false, expectedRevision: null },
      }),
      [404],
    );
    await makePrivate(owner, site.siteId);

    await expect(
      deliveryDecision(storage, site, { presentation: "banner" }),
    ).resolves.toStrictEqual({ allowed: false, decision: "authenticate" });
    await expect(deliveryDecision(storage, site)).resolves.toMatchObject({
      decision: "authenticate",
    });
  });

  it("hosted-site-access-012 keeps an explicit private policy for immutable addresses after redeployment", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const first = await publishSite(owner, { visibility: "public" });
    await makePrivate(owner, first.siteId);

    const redeployed = await host.prepareHostedSite(owner, {
      site: first.site,
      title: "Hosted page",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>Updated</h1>")],
    });
    await uploadHostedTextFiles(redeployed, {
      "/index.html": "<h1>Updated</h1>",
    });
    await host.completeHostedSite(owner, redeployed.deploymentId);

    await expect(
      deliveryDecision(storage, first, {
        alias: `dpl-${first.deploymentId}`,
      }),
    ).resolves.toMatchObject({ decision: "authenticate" });
    await expect(readVisibility(owner, first.siteId)).resolves.toMatchObject({
      visibility: "private",
    });
  });

  it("hosted-site-access-016 stops anonymous OG metadata once a site becomes private", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    const og = setupApp({ context, routes: artifactOgRoutes })(
      artifactOgContract,
    );

    const before = await accept(
      og.metadata({ query: { kind: "host", id: site.deploymentId } }),
      [200],
    );
    expect(before.body.available).toBeTruthy();
    await makePrivate(owner, site.siteId);
    const after = await accept(
      og.metadata({ query: { kind: "host", id: site.deploymentId } }),
      [200],
    );
    expect(after.body.available).toBeFalsy();
  });

  it("hosted-site-access-028 gives owners a preview capability and strangers the public address", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const stranger = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    const hostname = `${site.publicSlug}.okou.app`;

    const ownerPreview = await accept(
      hostApi().sitePreview({
        headers: signIn(owner),
        params: { publicSlug: site.publicSlug },
        query: { hostname },
      }),
      [200],
    );
    expect(ownerPreview.body.url).toMatch(
      /^https:\/\/pv-[a-f0-9]{48}\.okou\.app\/$/u,
    );
    expect(ownerPreview.body.expiresAt).not.toBeNull();
    const strangerPreview = await accept(
      hostApi().sitePreview({
        headers: signIn(stranger),
        params: { publicSlug: site.publicSlug },
        query: { hostname },
      }),
      [200],
    );
    expect(strangerPreview.body).toStrictEqual({
      url: `https://${hostname}/`,
      expiresAt: null,
    });
  });
  it("hosted-site-access-010 lets only the owner change visibility and rejects stale edits", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const outsider = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    const outsiderSession = await siteSession(outsider, site);
    const ownerSession = await siteSession(owner, site);
    await accept(
      accessApi().updateVisibility({
        headers: signIn(outsider),
        params: { artifactId: site.siteId },
        body: { visibility: "private" },
      }),
      [404],
    );
    const hidden = await setVisibility(owner, site.siteId, "private");
    expect(hidden.visibility).toBe("private");

    const editPublicRole = () => {
      return accessApi().updateVisibility({
        headers: signIn(owner),
        params: { artifactId: site.siteId },
        body: {
          visibility: "public",
          expectedVisibility: "public",
          audienceRole: "editor",
        },
      });
    };
    await accept(editPublicRole(), [409]);
    await expect(readVisibility(owner, site.siteId)).resolves.toMatchObject({
      visibility: "private",
      shareUrl: null,
    });
    await expect(deliveryDecision(storage, site)).resolves.toStrictEqual({
      allowed: false,
      decision: "authenticate",
    });
    await expect(
      deliveryDecision(storage, site, { sessionToken: outsiderSession }),
    ).resolves.toMatchObject({ decision: "deny" });
    const ownerAllowed = await accept(
      deliveryRequest(storage, site, { sessionToken: ownerSession }),
      [200],
    );
    expect(ownerAllowed.body).toMatchObject({ decision: "allow" });
    expect(ownerAllowed.headers.get("X-Okou-Site-Viewer")).toBe("session");
    await expect(
      deliveryDecision(storage, site, { publicBrand: "vm0" }),
    ).resolves.toMatchObject({ decision: "deny" });

    await expect(
      setVisibility(owner, site.siteId, "public"),
    ).resolves.toMatchObject({ visibility: "public", audienceRole: "viewer" });
    const edited = await accept(editPublicRole(), [200]);
    expect(edited.body.audienceRole).toBe("editor");
    const publicAllowed = await accept(deliveryRequest(storage, site), [200]);
    expect(publicAllowed.body).toMatchObject({ decision: "allow" });
    expect(publicAllowed.headers.get("X-Okou-Site-Viewer")).toBe("anonymous");
    await expect(
      deliveryDecision(storage, site, { publicBrand: "vm0" }),
    ).resolves.toMatchObject({ decision: "deny" });
  });

  it("hosted-site-access-018 accepts an authorization code once with the right proof, site and origin", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    const grant = await authorizationCode(owner, site);
    const exchange = (
      body: { origin: string; codeVerifier: string },
      siteId = site.siteId,
    ) => {
      return hostApi().exchangeSiteSession({
        headers: anonymous(),
        params: { siteId },
        body: { ...body, code: grant.code },
      });
    };

    await accept(
      exchange({
        origin: grant.origin,
        codeVerifier: randomBytes(32).toString("base64url"),
      }),
      [401],
    );
    await accept(
      exchange({
        origin: "https://other.okou.app",
        codeVerifier: grant.verifier,
      }),
      [401],
    );
    await accept(
      exchange(
        { origin: grant.origin, codeVerifier: grant.verifier },
        randomUUID(),
      ),
      [401],
    );
    const correct = { origin: grant.origin, codeVerifier: grant.verifier };
    const concurrent = await Promise.all([
      exchange(correct),
      exchange(correct),
    ]);
    expect(
      concurrent
        .map((response) => {
          return response.status;
        })
        .slice()
        .sort((left, right) => {
          return left - right;
        }),
    ).toStrictEqual([200, 401]);
    await accept(exchange(correct), [401]);
  });

  it("issues restricted preview links only for this environment's hostname and storage", async () => {
    mockEnv("ENV", "preview");
    mockEnv("OKOU_PUBLIC_HOST_DOMAIN", "sites.vm7.io");
    mockOptionalEnv("OKOU_PREVIEW_JOB_REF", "pr-60216");
    const storage = host.captureHostedSitesS3();
    const owner = bdd.user();
    const site = await publishSite(owner, {
      site: "a".repeat(63),
      visibility: "public",
    });
    await makePrivate(owner, site.siteId);
    const preview = (ref: string) => {
      return hostApi().sitePreview({
        headers: signIn(owner),
        params: { publicSlug: site.publicSlug },
        query: { hostname: `${site.publicSlug}--${ref}.sites.vm7.io` },
      });
    };
    expect(`${site.publicSlug}--pr-60216`.length).toBeLessThanOrEqual(63);
    await accept(preview("staging"), [404]);
    const result = await accept(preview("pr-60216"), [200]);
    const grant =
      /^https:\/\/pv-([a-f0-9]{48})--pr-60216\.sites\.vm7\.io\/$/u.exec(
        result.body.url,
      );
    expect(grant).not.toBeNull();
    expect(
      storage.objects.has(
        `previews/pr-60216/private-previews/okou/${grant?.[1]}.json`,
      ),
    ).toBeTruthy();
    expect(
      [...storage.objects.keys()].every((key) => {
        return key.startsWith("previews/pr-60216/");
      }),
    ).toBeTruthy();
  });

  it("hosted-site-access-027 reuses a restricted preview until it nears expiry and only after current access checks", async () => {
    const issuedAt = Date.parse("2026-10-22T00:00:00Z");
    mockNow(issuedAt);
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const outsider = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    await makePrivate(owner, site.siteId);
    const preview = (
      actor: ApiTestUser,
      publicSlug: string,
      hostname: string,
    ) => {
      return hostApi().sitePreview({
        headers: signIn(actor),
        params: { publicSlug },
        query: { hostname },
      });
    };
    const hostname = `${site.publicSlug}.okou.app`;

    const first = await accept(
      preview(owner, site.publicSlug, hostname),
      [200],
    );
    expect(first.body.url).toMatch(/^https:\/\/pv-[a-f0-9]{48}\.okou\.app\/$/u);
    expect(first.body.expiresAt).toBe(
      new Date(issuedAt + 48 * 3_600_000).toISOString(),
    );
    await expect(
      preview(owner, site.publicSlug, hostname),
    ).resolves.toMatchObject({ status: 200, body: first.body });
    await accept(preview(outsider, site.publicSlug, hostname), [404]);
    await accept(preview(owner, site.publicSlug, "unrelated.okou.app"), [404]);
    await accept(
      preview(owner, "dpl-not-a-deployment", `dpl-not-a-deployment.okou.app`),
      [404],
    );
    const immutable = `dpl-${site.deploymentId}`;
    await expect(
      preview(owner, immutable, `${immutable}.okou.app`),
    ).resolves.toMatchObject({ status: 200, body: first.body });

    mockNow(issuedAt + 47 * 3_600_000 - 1);
    await expect(
      preview(owner, site.publicSlug, hostname),
    ).resolves.toMatchObject({ status: 200, body: first.body });
    const renewedAt = issuedAt + 47 * 3_600_000;
    mockNow(renewedAt);
    const renewed = await accept(
      preview(owner, site.publicSlug, hostname),
      [200],
    );
    expect(renewed.body.url).not.toBe(first.body.url);
    expect(renewed.body.expiresAt).toBe(
      new Date(renewedAt + 48 * 3_600_000).toISOString(),
    );
  });

  it("hosted-site-access-011 grants organization access only while Clerk lists the viewer as a member", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const viewer = bdd.user();
    const site = await publishSite(owner, { visibility: "public" });
    await setVisibility(owner, site.siteId, "organization");
    clerkLists(owner.orgId ?? "", [viewer.userId]);
    const session = await siteSession(viewer, site);
    const hostname = `${site.publicSlug}.okou.app`;
    const preview = () => {
      return hostApi().sitePreview({
        headers: signIn(viewer),
        params: { publicSlug: site.publicSlug },
        query: { hostname },
      });
    };

    await expect(
      deliveryDecision(storage, site, { sessionToken: session }),
    ).resolves.toMatchObject({ allowed: true, decision: "allow" });
    const granted = await accept(preview(), [200]);
    expect(granted.body.expiresAt).not.toBeNull();

    clerkLists(owner.orgId ?? "", []);
    await accept(preview(), [404]);
    await expect(
      deliveryDecision(storage, site, { sessionToken: session }),
    ).resolves.toMatchObject({ decision: "deny" });

    context.mocks.clerk.organizations.getOrganizationMembershipList.mockRejectedValue(
      new Error("Clerk is unavailable"),
    );
    await accept(
      deliveryRequest(storage, site, { sessionToken: session }),
      [500],
    );
  });

  it("keeps the correct preview and page position when access to one of two favorite sites ends", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const viewer = bdd.user();
    const first = await publishSite(owner, { visibility: "public" });
    const second = await publishSite(owner, { visibility: "public" });
    const favorites = setupApp({ context, routes: artifactFavoritesRoutes })(
      artifactFavoritesContract,
    );
    const ids: string[] = [];
    for (const site of [first, second]) {
      mockNow(now() + 1000);
      const added = await accept(
        favorites.create({
          headers: signIn(viewer),
          body: { url: `https://${site.publicSlug}.okou.app/` },
        }),
        [200],
      );
      ids.unshift(added.body.artifactId);
    }
    const list = async () => {
      const result = await accept(
        favorites.list({ headers: signIn(viewer), query: {} }),
        [200],
      );
      return result.body.favorites;
    };
    const before = await list();
    expect(
      before.map((item) => {
        return item.artifactId;
      }),
    ).toStrictEqual(ids);
    const firstUrl = before[1]?.artifact?.sourceUrl;
    expect(firstUrl).toMatch(/^https:\/\/pv-/u);
    expect(before[0]?.artifact?.sourceUrl).toMatch(/^https:\/\/pv-/u);
    expect(before[0]?.artifact?.sourceUrl).not.toBe(firstUrl);
    await makePrivate(owner, second.siteId);
    await expect(list()).resolves.toMatchObject([
      { artifactId: ids[0], artifact: null },
      { artifactId: ids[1], artifact: { sourceUrl: firstUrl } },
    ]);
  });

  it("hosted-site-access-029 collects a workspace-shared site in that workspace from its banner", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const viewer = bdd.user();
    const siteWorkspace = owner.orgId ?? "";
    // The viewer has their own workspace open in the App.
    const openWorkspace = viewer.orgId ?? "";
    const site = await publishSite(owner, { visibility: "public" });
    await setVisibility(owner, site.siteId, "organization");
    clerkLists(siteWorkspace, [viewer.userId]);
    clerkWorkspaces(viewer.userId, [siteWorkspace, openWorkspace]);
    const session = await siteSession(viewer, site);
    const banner = () => {
      return bannerFavorite(storage, site, session);
    };
    const favorite = (favorited: boolean, token = session) => {
      return favoriteSite(site, favorited, token);
    };
    const sync = async (orgId: string, favoritesSince: number) => {
      const client = setupApp({ context, routes: artifactCatalogRoutes })(
        artifactSyncContract,
      );
      const { body } = await accept(
        client.read({
          headers: signIn({ ...viewer, orgId }),
          query: { favoritesSince },
        }),
        [200],
      );
      return body;
    };

    await expect(banner()).resolves.toStrictEqual({ favorited: false });
    const added = await accept(favorite(true), [200]);
    expect(added.body).toStrictEqual({ favorited: true });
    await expect(banner()).resolves.toStrictEqual({ favorited: true });
    await expect(
      favoritedInWorkspace(viewer, siteWorkspace, site),
    ).resolves.toBeTruthy();
    await expect(
      favoritedInWorkspace(viewer, openWorkspace, site),
    ).resolves.toBeFalsy();
    const saved = await sync(siteWorkspace, 0);
    expect(saved.upserts).toStrictEqual([]);
    expect(saved.favorites).toStrictEqual({
      reset: false,
      more: false,
      throughSeq: 1,
      upserts: [
        { artifactId: expect.any(String), createdAt: expect.any(String) },
      ],
      deletes: [],
    });
    expect((await sync(openWorkspace, -1)).favorites?.upserts).toStrictEqual(
      [],
    );

    const removed = await accept(favorite(false), [200]);
    expect(removed.body).toStrictEqual({ favorited: false });
    expect((await sync(siteWorkspace, 1)).favorites?.deletes).toStrictEqual([
      saved.favorites?.upserts[0]?.artifactId,
    ]);
    await expect(banner()).resolves.toStrictEqual({ favorited: false });
    await expect(
      favoritedInWorkspace(viewer, siteWorkspace, site),
    ).resolves.toBeFalsy();

    await accept(favorite(true, `okou_site_${"0".repeat(64)}`), [401]);
    await expect(
      favoritedInWorkspace(viewer, siteWorkspace, site),
    ).resolves.toBeFalsy();

    // Leaving the workspace ends the share, so nothing can collect the site.
    clerkLists(siteWorkspace, []);
    clerkWorkspaces(viewer.userId, [openWorkspace]);
    mockNow(now() + 2 * 60_000);
    await accept(favorite(true), [404]);
  });

  it("hosted-site-access-030 collects a personally shared site in the viewer's open workspace", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const viewer = bdd.user();
    const siteWorkspace = owner.orgId ?? "";
    const openWorkspace = viewer.orgId ?? "";
    const site = await publishSite(owner);
    // Owners share a site with members of its workspace.
    clerkLists(siteWorkspace, [viewer.userId]);
    mockClerkUsers(context, [clerkProfile(viewer)]);
    context.mocks.resend.send.mockResolvedValue({
      data: { id: randomUUID() },
      error: null,
    });
    await accept(
      accessApi().addShare({
        headers: signIn(owner),
        params: { artifactId: site.siteId },
        body: { userId: viewer.userId },
      }),
      [200],
    );
    clerkWorkspaces(viewer.userId, [siteWorkspace, openWorkspace]);
    const session = await siteSession(viewer, site);
    const banner = () => {
      return bannerFavorite(storage, site, session);
    };
    const favorite = (favorited: boolean) => {
      return favoriteSite(site, favorited, session);
    };

    await expect(banner()).resolves.toStrictEqual({ favorited: false });
    const added = await accept(favorite(true), [200]);
    expect(added.body).toStrictEqual({ favorited: true });
    await expect(banner()).resolves.toStrictEqual({ favorited: true });
    await expect(
      favoritedInWorkspace(viewer, openWorkspace, site),
    ).resolves.toBeTruthy();
    await expect(
      favoritedInWorkspace(viewer, siteWorkspace, site),
    ).resolves.toBeFalsy();

    // A workspace the viewer has since left is no collection to write to.
    clerkWorkspaces(viewer.userId, [siteWorkspace]);
    mockNow(now() + 2 * 60_000);
    await expect(banner()).resolves.toBeUndefined();
    await accept(favorite(false), [403]);
  });

  it("hosted-site-access-031 collects the owner's own site in its workspace while another is open", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = bdd.user();
    const siteWorkspace = owner.orgId ?? "";
    // The owner has another of their workspaces open in the App.
    const openWorkspace = `org_${randomUUID()}`;
    const site = await publishSite(owner);
    clerkWorkspaces(owner.userId, [siteWorkspace, openWorkspace]);
    const session = await siteSession({ ...owner, orgId: openWorkspace }, site);
    const banner = () => {
      return bannerFavorite(storage, site, session);
    };

    await expect(banner()).resolves.toStrictEqual({ favorited: false });
    const added = await accept(favoriteSite(site, true, session), [200]);
    expect(added.body).toStrictEqual({ favorited: true });
    await expect(
      favoritedInWorkspace(owner, siteWorkspace, site),
    ).resolves.toBeTruthy();
    await expect(
      favoritedInWorkspace(owner, openWorkspace, site),
    ).resolves.toBeFalsy();
  });

  it("issues a thirty-minute owner capability bound to the listing and a server-owned deployment prefix", async () => {
    const storage = installArtifactStorageHttp(context);
    const owner = await proOwner();
    const site = await publishSite(owner);
    const start = now();
    mockNow(start);
    const listed = await host.readHostedSiteFiles(
      owner,
      `dpl-${site.deploymentId}`,
    );
    expect(Date.parse(listed.downloadExpiresAt) - start).toBe(30 * 60 * 1000);
    const written = storage.puts
      .filter((put) => {
        return put.key.includes("site-downloads/");
      })
      .at(-1);
    if (!written) {
      throw new Error("Expected an emitted download grant");
    }
    const grant = hostedSiteOwnerDownloadGrantSchema.parse(
      JSON.parse(written.body),
    );
    expect(grant).toMatchObject({
      deploymentId: site.deploymentId,
      siteId: site.siteId,
      prefix: deliveryPointer(storage, site.deploymentId).prefix,
      manifestHash: listed.manifestHash,
      expiresAt: listed.downloadExpiresAt,
      viewerId: owner.userId,
    });
    mockNow(start + 6 * 60 * 1000);
    const url = new URL(listed.files[0]!.downloadUrl);
    await expect(
      redeemDownload(url, site.deploymentId),
    ).resolves.not.toBeNull();
    mockNow(start + 30 * 60 * 1000);
    await expect(redeemDownload(url, site.deploymentId)).resolves.toBeNull();
  });

  it("keeps public readers on five-minute, live-revocable download grants", async () => {
    installArtifactStorageHttp(context);
    const owner = await proOwner();
    const reader = await proOwner();
    const site = await publishSite(owner, { visibility: "public" });
    const start = now();
    mockNow(start);
    const listed = await host.readHostedSiteFiles(
      reader,
      `dpl-${site.deploymentId}`,
    );
    expect(Date.parse(listed.downloadExpiresAt) - start).toBe(5 * 60 * 1000);
    const url = new URL(listed.files[0]!.downloadUrl);
    await expect(
      redeemDownload(url, site.deploymentId),
    ).resolves.not.toBeNull();
    await setVisibility(owner, site.siteId, "private");
    await expect(redeemDownload(url, site.deploymentId)).resolves.toBeNull();
  });

  it("renews the same deployment and manifest and rejects changed selectors", async () => {
    installArtifactStorageHttp(context);
    const owner = await proOwner();
    const site = await publishSite(owner);
    const listed = await host.readHostedSiteFiles(
      owner,
      `dpl-${site.deploymentId}`,
    );
    const read = (
      expectedDeploymentId: string,
      expectedManifestHash: string | undefined,
    ) => {
      return hostApi().files({
        headers: signIn(owner),
        params: { publicSlug: `dpl-${site.deploymentId}` },
        query: { expectedDeploymentId, expectedManifestHash },
      });
    };
    mockNow(now() + 29 * 60 * 1000);
    const renewed = await accept(
      read(site.deploymentId, listed.manifestHash),
      [200],
    );
    expect(renewed.body.manifestHash).toBe(listed.manifestHash);
    expect(renewed.body.downloadExpiresAt).not.toBe(listed.downloadExpiresAt);
    await accept(read(randomUUID(), listed.manifestHash), [409]);
    await accept(read(site.deploymentId, "f".repeat(64)), [409]);
    await host.deleteHostedSite(owner, site.publicSlug);
    await accept(read(site.deploymentId, listed.manifestHash), [409]);
  });

  it.each(["files", "download"] as const)(
    "pins artifact %s renewal to its original manifest",
    async (operation) => {
      installArtifactStorageHttp(context);
      const owner = await proOwner();
      const site = await publishSite(owner);
      const client = setupApp({ context, routes: artifactDownloadRoutes })(
        artifactDownloadsContract,
      );
      const params = {
        reference: site.deploymentId.replaceAll("-", "") + ".html",
      };
      const listed = await client[operation]({
        headers: signIn(owner),
        params,
        query: {},
      });
      expect(listed.status).toBe(200);
      if (listed.status !== 200) {
        throw new Error("Expected hosted artifact listing");
      }
      const body =
        "kind" in listed.body
          ? listed.body.kind === "html"
            ? listed.body.site
            : null
          : listed.body;
      if (!body) {
        throw new Error("Expected hosted artifact files");
      }
      expect(body.deploymentId).toBe(site.deploymentId);
      const renewed = await client[operation]({
        headers: signIn(owner),
        params,
        query: {
          expectedDeploymentId: site.deploymentId,
          expectedManifestHash: body.manifestHash,
        },
      });
      expect(renewed.status).toBe(200);
      const changed = await client[operation]({
        headers: signIn(owner),
        params,
        query: {
          expectedDeploymentId: site.deploymentId,
          expectedManifestHash: "f".repeat(64),
        },
      });
      expect(changed.status).toBe(operation === "download" ? 400 : 409);
      const changedDeployment = await client[operation]({
        headers: signIn(owner),
        params,
        query: {
          expectedDeploymentId: randomUUID(),
          expectedManifestHash: body.manifestHash,
        },
      });
      expect(changedDeployment.status).toBe(
        operation === "download" ? 400 : 409,
      );
    },
  );

  it("hosted-site-access-013 stops honoring an issued download grant after the policy revision changes", async () => {
    installArtifactStorageHttp(context);
    const owner = await proOwner();
    const site = await publishSite(owner, { visibility: "public" });
    await setVisibility(owner, site.siteId, "public");
    const downloadUrl = await indexDownloadUrl(owner, site.deploymentId);

    await expect(
      redeemDownload(downloadUrl, site.deploymentId),
    ).resolves.toMatchObject({ contentType: "text/html; charset=utf-8" });
    await setVisibility(owner, site.siteId, "private");
    await expect(
      redeemDownload(downloadUrl, site.deploymentId),
    ).resolves.toBeNull();
  });

  it("hosted-site-access-017 keeps private downloads bound to their deployment and path until deletion", async () => {
    installArtifactStorageHttp(context);
    const owner = await proOwner();
    const site = await publishSite(owner, { visibility: "public" });
    await makePrivate(owner, site.siteId);
    const downloadUrl = await indexDownloadUrl(owner, site.deploymentId);

    expect(downloadUrl.host).toBe(`dpl-${site.deploymentId}.okou.app`);
    await expect(
      redeemDownload(downloadUrl, site.deploymentId),
    ).resolves.not.toBeNull();
    await expect(redeemDownload(downloadUrl, randomUUID())).resolves.toBeNull();
    await expect(
      redeemDownload(downloadUrl, site.deploymentId, "/missing.html"),
    ).resolves.toBeNull();
    await host.deleteHostedSite(owner, site.publicSlug);
    await expect(
      redeemDownload(downloadUrl, site.deploymentId),
    ).resolves.toBeNull();
  });
  it("lists only anonymously readable original files and re-authorizes renewal after expiry", async () => {
    installArtifactStorageHttp(context);
    const owner = await proOwner();
    const site = await publishSite(owner);
    const read = () => {
      return hostApi().publicFiles({
        params: { publicSlug: site.publicSlug },
        query: { hostname: `${site.publicSlug}.okou.app` },
      });
    };
    anonymous();
    await accept(read(), [404]);
    await setVisibility(owner, site.siteId, "organization");
    anonymous();
    await accept(read(), [404]);
    await setVisibility(owner, site.siteId, "public");
    const start = new Date("2026-12-10T00:00:00Z");
    mockNow(start);
    anonymous();
    const listed = await accept(read(), [200]);
    expect(
      listed.body.files.map((file) => {
        return file.path;
      }),
    ).toStrictEqual(["/index.html"]);
    expect(listed.body.downloadExpiresAt).toBe("2026-12-10T00:05:00.000Z");
    expect(listed.headers.get("cache-control")).toBe("private, no-store");
    const first = new URL(listed.body.files[0]!.downloadUrl);
    await expect(
      redeemDownload(first, site.deploymentId),
    ).resolves.not.toBeNull();
    mockNow(new Date("2026-12-10T00:05:01Z"));
    await expect(redeemDownload(first, site.deploymentId)).resolves.toBeNull();
    const renewed = await accept(read(), [200]);
    expect(renewed.body.deploymentId).toBe(listed.body.deploymentId);
    expect(renewed.body.files[0]!.sha256).toBe(listed.body.files[0]!.sha256);
    await expect(
      redeemDownload(
        new URL(renewed.body.files[0]!.downloadUrl),
        site.deploymentId,
      ),
    ).resolves.not.toBeNull();
    await setVisibility(owner, site.siteId, "private");
    anonymous();
    await accept(read(), [404]);
    await expect(
      redeemDownload(
        new URL(renewed.body.files[0]!.downloadUrl),
        site.deploymentId,
      ),
    ).resolves.toBeNull();
  });
});
