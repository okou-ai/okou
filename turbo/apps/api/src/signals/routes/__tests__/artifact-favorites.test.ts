import { readPersonalArtifacts } from "./helpers/personal-artifacts";
import { randomUUID } from "node:crypto";
import { GetObjectCommand, HeadObjectCommand } from "@aws-sdk/client-s3";
import { array, object, string } from "zod";
import { beforeEach, describe, expect, it } from "vitest";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import type { RouteEntry } from "../../route-entry";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactReferenceRoutes } from "../artifact-references";
import { artifactAccessRoutes } from "../artifact-access";
import { hostRoutes } from "../host";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import { mockClerkUsers } from "./helpers/clerk-users";

const context = testContext();
const bdd = createBddApi(context);
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes: readonly RouteEntry[] = [
  ...artifactFavoritesRoutes,
  ...artifactReferenceRoutes,
  ...artifactCatalogRoutes,
  ...artifactAccessRoutes,
  ...hostRoutes,
  ...sharedThreadRoutes,
  ...uploadsPrepareRoutes,
  ...uploadsCompleteRoutes,
];

function api(actor: ApiTestUser) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return setupApp({ context, routes });
}

async function syncFavorites(
  actor: ApiTestUser,
  favoritesSince = -1,
  since?: number,
) {
  const result = await accept(
    api(actor)(artifactSyncContract).read({
      headers,
      query: { since, favoritesSince },
    }),
    [200],
  );
  return result.body;
}

async function upload(
  actor: ApiTestUser,
  filename = "private-report.pdf",
  contentType = "application/pdf",
) {
  const content = "favorite content";
  const prepared = await accept(
    api(actor)(uploadsContract).preparePrivate({
      headers,
      body: {
        filename,
        contentType,
        size: Buffer.byteLength(content),
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected single upload");
  }
  const stored = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    headers: {
      ...prepared.body.uploadHeaders,
      "Content-Type": prepared.body.contentType,
    },
    body: content,
  });
  expect(stored.status).toBe(200);
  const complete = await accept(
    api(actor)(uploadsContract).complete({
      headers,
      body: { id: prepared.body.id },
    }),
    [200],
  );
  const catalog = await readPersonalArtifacts(context, headers);
  const artifact = catalog.artifacts.find((row) => {
    return row.title === filename;
  });
  if (!artifact) {
    throw new Error("Expected catalog entry");
  }
  return {
    artifactId: artifact.id,
    fileId: prepared.body.id,
    url: complete.body.url,
    artifact,
  };
}

function directory(
  users: readonly ApiTestUser[],
  members: readonly ApiTestUser[] = users,
) {
  mockClerkUsers(
    context,
    users.map((user) => {
      return {
        id: user.userId,
        firstName: "Favorite",
        lastName: "Viewer",
        banned: false,
        primaryEmailAddressId: `email_${user.userId}`,
        emailAddresses: [
          {
            id: `email_${user.userId}`,
            emailAddress: user.email,
            verification: { status: "verified" },
          },
        ],
      };
    }),
  );
  context.mocks.clerk.organizations.getOrganization.mockImplementation(
    (input) => {
      const params = object({ organizationId: string() }).parse(input);
      return Promise.resolve({
        id: params.organizationId,
        name: "Source workspace",
      });
    },
  );
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
    (input) => {
      const params = object({
        organizationId: string(),
        userId: array(string()).optional(),
        emailAddress: array(string()).optional(),
      }).parse(input);
      return Promise.resolve({
        data: members
          .filter((user) => {
            return (
              user.orgId === params.organizationId &&
              (!params.userId || params.userId.includes(user.userId)) &&
              (!params.emailAddress || params.emailAddress.includes(user.email))
            );
          })
          .map((user) => {
            return {
              organization: { id: user.orgId, name: "Source workspace" },
              publicUserData: { userId: user.userId },
              role: user.orgRole,
            };
          }),
      });
    },
  );
}

beforeEach(() => {
  installSharedThreadStorage(context);
  context.mocks.resend.send.mockResolvedValue({
    data: { id: randomUUID() },
    error: null,
  });
});

describe("artifact favorites", () => {
  it("pf-285 authenticates reads and writes and requires an active workspace", async () => {
    const actor = bdd.user({ orgId: null });
    await accept(
      api(actor)(artifactFavoritesContract).list({ headers, query: {} }),
      [401],
    );
    await accept(
      api(actor)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: randomUUID() },
      }),
      [401],
    );
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const client = setupApp({ context, routes })(artifactFavoritesContract);
    const unauthenticated = await accept(
      client.status({ query: { artifactIds: randomUUID() } }),
      [401],
    );
    expect(unauthenticated.body).not.toHaveProperty("favorites");
    await accept(
      client.remove({ params: { artifactId: randomUUID() } }),
      [401],
    );
  });

  it("captures writes before the first production favorite checkpoint", async () => {
    const owner = bdd.user();
    const { artifactId } = await upload(owner);
    const original = env("ENV");
    mockEnv("ENV", "production");
    const before = await syncFavorites(owner);
    expect(before).not.toHaveProperty("favorites");
    const favorites = api(owner)(artifactFavoritesContract);
    await accept(favorites.create({ headers, body: { artifactId } }), [200]);
    const saved = await accept(
      favorites.status({ headers, query: { artifactIds: artifactId } }),
      [200],
    );
    expect(saved.body.favorites).toStrictEqual({ [artifactId]: true });
    mockEnv("ENV", original);
    const after = await syncFavorites(owner, -1, before.throughSeq);
    expect(after.favorites).toMatchObject({
      reset: true,
      throughSeq: 1,
      upserts: [{ artifactId }],
    });
  });

  it("replays only changed relations on their own cursor and resets independently", async () => {
    const owner = bdd.user();
    const { artifactId } = await upload(owner);
    const before = await syncFavorites(owner);
    expect(before.favorites).toStrictEqual({
      throughSeq: 0,
      reset: true,
      more: false,
      upserts: [],
      deletes: [],
    });
    const legacy = await accept(
      api(owner)(artifactSyncContract).read({ headers, query: {} }),
      [200],
    );
    expect(legacy.body).not.toHaveProperty("favorites");

    const favorites = api(owner)(artifactFavoritesContract);
    mockNow(new Date("2026-11-27T08:00:00Z"));
    for (let i = 0; i < 2; i++) {
      await accept(favorites.create({ headers, body: { artifactId } }), [200]);
    }
    const added = await syncFavorites(owner, 0, before.throughSeq);
    expect(added).toMatchObject({
      reset: false,
      throughSeq: before.throughSeq,
      upserts: [],
      deletes: [],
    });
    expect(added.favorites).toStrictEqual({
      throughSeq: 1,
      reset: false,
      more: false,
      deletes: [],
      upserts: [{ artifactId, createdAt: "2026-11-27T08:00:00.000000Z" }],
    });
    const reset = await syncFavorites(owner, 2, before.throughSeq);
    expect(reset).toStrictEqual({
      ...added,
      favorites: { ...added.favorites, reset: true },
    });
    for (let i = 0; i < 2; i++) {
      await accept(
        favorites.remove({ headers, params: { artifactId } }),
        [200],
      );
    }
    expect((await syncFavorites(owner, 0)).favorites).toStrictEqual({
      throughSeq: 2,
      reset: false,
      more: false,
      deletes: [artifactId],
      upserts: [],
    });
    mockNow(new Date("2026-11-27T09:00:00Z"));
    await accept(favorites.create({ headers, body: { artifactId } }), [200]);
    expect((await syncFavorites(owner, 1)).favorites).toStrictEqual({
      throughSeq: 3,
      reset: false,
      more: false,
      deletes: [],
      upserts: [{ artifactId, createdAt: "2026-11-27T09:00:00.000000Z" }],
    });
  });

  it("pf-216 (1/2) is idempotent, orders by favorite time and UUID, and batches status", async () => {
    const owner = bdd.user();

    const first = await upload(owner, "one.md", "text/markdown");
    const second = await upload(owner, "two.csv", "text/csv");
    mockNow(new Date("2026-11-27T08:00:00Z"));
    for (const artifactId of [first.artifactId, second.artifactId]) {
      await accept(
        api(owner)(artifactFavoritesContract).create({
          headers,
          body: { artifactId },
        }),
        [200],
      );
    }
    const initial = await accept(
      api(owner)(artifactFavoritesContract).list({ headers, query: {} }),
      [200],
    );
    expect(
      initial.body.favorites.map((favorite) => {
        return favorite.artifactId;
      }),
    ).toStrictEqual([first.artifactId, second.artifactId].sort().reverse());
    mockNow(new Date("2026-11-27T09:00:00Z"));
    await accept(
      api(owner)(artifactFavoritesContract).create({
        headers,
        body: { url: first.url },
      }),
      [200],
    );
    const repeated = await accept(
      api(owner)(artifactFavoritesContract).list({ headers, query: {} }),
      [200],
    );
    expect(repeated.body).toStrictEqual(initial.body);
    const resolved = await accept(
      api(owner)(artifactFavoritesContract).resolve({
        headers,
        query: { url: first.url },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual({
      artifactId: first.artifactId,
      favorited: true,
    });
    const detail = await accept(
      api(owner)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: first.artifactId },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({ id: first.artifactId, isOwner: true });
    const missing = randomUUID();
    const status = await accept(
      api(owner)(artifactFavoritesContract).status({
        headers,
        query: {
          artifactIds: [first.artifactId, first.fileId, missing].join(","),
        },
      }),
      [200],
    );
    expect(status.body.favorites).toStrictEqual({
      [first.artifactId]: true,
      [first.fileId]: false,
      [missing]: false,
    });
  });

  it("pf-216 (2/2) scopes favorite relations per user and workspace", async () => {
    const owner = bdd.user();

    const first = await upload(owner, "one.md", "text/markdown");
    await accept(
      api(owner)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: first.artifactId },
      }),
      [200],
    );
    for (const actor of [
      bdd.user({ orgId: owner.orgId }),
      { ...owner, orgId: `org_${randomUUID()}` },
    ]) {
      expect((await syncFavorites(actor)).favorites).toMatchObject({
        throughSeq: 0,
        upserts: [],
      });
      expect(
        (
          await accept(
            api(actor)(artifactFavoritesContract).list({ headers, query: {} }),
            [200],
          )
        ).body.favorites,
      ).toStrictEqual([]);
      expect(
        (
          await accept(
            api(actor)(artifactFavoritesContract).status({
              headers,
              query: { artifactIds: first.artifactId },
            }),
            [200],
          )
        ).body.favorites[first.artifactId],
      ).toBeFalsy();
      await accept(
        api(actor)(artifactFavoritesContract).remove({
          headers,
          params: { artifactId: first.artifactId },
        }),
        [200],
      );
    }
    expect(
      (
        await accept(
          api(owner)(artifactFavoritesContract).status({
            headers,
            query: { artifactIds: first.artifactId },
          }),
          [200],
        )
      ).body.favorites[first.artifactId],
    ).toBeTruthy();
  });

  it("pf-219 (1/2) favorites a named-file grant from another active workspace with only authorized metadata", async () => {
    const owner = bdd.user();
    const viewer = bdd.user({ orgId: owner.orgId });
    const outside = { ...viewer, orgId: `org_${randomUUID()}` };
    const stranger = bdd.user();

    const file = await upload(owner, "confidential-acquisition.pdf");
    directory([owner, viewer, stranger]);
    await accept(
      api(outside)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [404],
    );
    await accept(
      api(stranger)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: file.artifactId },
      }),
      [404],
    );
    await accept(
      api(stranger)(artifactFavoritesContract).resolve({
        headers,
        query: { url: file.url },
      }),
      [404],
    );
    await accept(
      api(owner)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: file.artifactId },
        body: { userId: viewer.userId },
      }),
      [200],
    );
    const resolved = await accept(
      api(outside)(artifactFavoritesContract).resolve({
        headers,
        query: { url: file.url },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual({
      artifactId: file.artifactId,
      favorited: false,
    });
    await accept(
      api(outside)(artifactFavoritesContract).create({
        headers,
        body: { url: file.url },
      }),
      [200],
    );
    const detail = await accept(
      api(outside)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({
      id: file.artifactId,
      title: "confidential-acquisition.pdf",
      isOwner: false,
    });
    expect(Object.keys(detail.body).sort()).toStrictEqual([
      "createdAt",
      "file",
      "id",
      "isOwner",
      "kind",
      "sourceUrl",
      "thumbnail",
      "title",
      "updatedAt",
    ]);
    expect(
      "file" in detail.body && Object.keys(detail.body.file).sort(),
    ).toStrictEqual([
      "contentType",
      "filename",
      "id",
      "previewImageUrl",
      "size",
      "url",
    ]);
  });

  it("pf-219 (2/2) redacts a revoked named-file favorite without hiding its removable relation", async () => {
    const owner = bdd.user();
    const viewer = bdd.user({ orgId: owner.orgId });
    const outside = { ...viewer, orgId: `org_${randomUUID()}` };

    const file = await upload(owner, "confidential-acquisition.pdf");
    directory([owner, viewer]);
    const grant = await accept(
      api(owner)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: file.artifactId },
        body: { userId: viewer.userId },
      }),
      [200],
    );
    await accept(
      api(outside)(artifactFavoritesContract).create({
        headers,
        body: { url: file.url },
      }),
      [200],
    );
    const shared = await syncFavorites(outside);
    expect(shared.upserts).toStrictEqual([]);
    expect(shared.favorites?.upserts).toStrictEqual([
      { artifactId: file.artifactId, createdAt: expect.any(String) },
    ]);
    expect((await syncFavorites(viewer)).favorites?.upserts).toStrictEqual([]);
    await accept(
      api(owner)(artifactAccessContract).removeShare({
        headers,
        params: {
          artifactId: file.artifactId,
          userId: grant.body.share.userId,
        },
      }),
      [200],
    );
    await expect(syncFavorites(outside)).resolves.toStrictEqual(shared);
    const unavailable = await accept(
      api(outside)(artifactFavoritesContract).list({ headers, query: {} }),
      [200],
    );
    expect(unavailable.body.favorites).toStrictEqual([
      {
        artifactId: file.artifactId,
        createdAt: expect.any(String),
        artifact: null,
      },
    ]);
    expect(
      (
        await accept(
          api(outside)(artifactFavoritesContract).list({
            headers,
            query: { keyword: "confidential" },
          }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual([]);
    await accept(
      api(outside)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [404],
    );
    expect(
      (
        await accept(
          api(outside)(artifactFavoritesContract).status({
            headers,
            query: { artifactIds: file.artifactId },
          }),
          [200],
        )
      ).body.favorites[file.artifactId],
    ).toBeTruthy();
    await accept(
      api(outside)(artifactFavoritesContract).remove({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    await accept(
      api(outside)(artifactFavoritesContract).remove({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    expect(
      (
        await accept(
          api(outside)(artifactFavoritesContract).list({ headers, query: {} }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual([]);
  });

  it("pf-220 (1/3) resolves and favorites a public file reference and delivers its authorized content", async () => {
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://files.sites.vm7.io");
    const owner = bdd.user();
    const viewer = bdd.user();

    const file = await upload(owner, "public-report.md", "text/markdown");
    directory([owner, viewer]);
    const shared = await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: file.artifactId },
        body: { visibility: "public" },
      }),
      [200],
    );
    const url = shared.body.shareUrl;
    if (!url) {
      throw new Error("Expected public file URL");
    }
    expect(url).toBe(file.url);
    const resolved = await accept(
      api(viewer)(artifactFavoritesContract).resolve({
        headers,
        query: { url },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual({
      artifactId: file.artifactId,
      favorited: false,
    });
    const created = await accept(
      api(viewer)(artifactFavoritesContract).create({ headers, body: { url } }),
      [200],
    );
    expect(created.body).toStrictEqual({
      artifactId: file.artifactId,
      favorited: true,
    });
    const detail = await accept(
      api(viewer)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({
      id: file.artifactId,
      title: "public-report.md",
      isOwner: false,
    });
    if (!("file" in detail.body)) {
      throw new Error("Expected file detail");
    }
    expect(new URL(detail.body.file.url).origin).toBe(
      "https://attachment-storage.example",
    );
    expect(detail.body.sourceUrl).toBe(detail.body.file.url);
    const delivered = await fetch(detail.body.file.url);
    expect(delivered.status).toBe(200);
    await expect(delivered.text()).resolves.toBe("favorite content");
  });

  it("pf-220 (2/3) rejects lookalike, credentialed and non-canonical public file references", async () => {
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://files.sites.vm7.io");
    const owner = bdd.user();
    const viewer = bdd.user();

    const file = await upload(owner, "public-report.md", "text/markdown");
    directory([owner, viewer]);
    const shared = await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: file.artifactId },
        body: { visibility: "public" },
      }),
      [200],
    );
    const url = shared.body.shareUrl;
    if (!url) {
      throw new Error("Expected public file URL");
    }
    expect(url).toBe(file.url);
    const publicUrl = new URL(url);
    const credentialUrl = new URL(url);
    credentialUrl.username = "viewer";
    for (const unsupported of [
      `https://${publicUrl.hostname}.lookalike.example${publicUrl.pathname}`,
      `${publicUrl.protocol}//${publicUrl.hostname}:8443${publicUrl.pathname}`,
      new URL(publicUrl.pathname, env("PUBLIC_ARTIFACT_SHARES_BASE_URL")).href,
      credentialUrl.href,
      new URL(`/artifacts${publicUrl.pathname}`, publicUrl).href,
      `${url}/`,
    ]) {
      await accept(
        api(viewer)(artifactFavoritesContract).resolve({
          headers,
          query: { url: unsupported },
        }),
        [404],
      );
      await accept(
        api(viewer)(artifactFavoritesContract).create({
          headers,
          body: { url: unsupported },
        }),
        [404],
      );
    }
  });

  it("pf-220 (3/3) redacts a public file favorite after the owner makes it private", async () => {
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://files.sites.vm7.io");
    const owner = bdd.user();
    const viewer = bdd.user();

    const file = await upload(owner, "public-report.md", "text/markdown");
    directory([owner, viewer]);
    const shared = await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: file.artifactId },
        body: { visibility: "public" },
      }),
      [200],
    );
    const url = shared.body.shareUrl;
    if (!url) {
      throw new Error("Expected public file URL");
    }
    expect(url).toBe(file.url);
    await accept(
      api(viewer)(artifactFavoritesContract).create({ headers, body: { url } }),
      [200],
    );
    expect(
      (
        await accept(
          api(viewer)(artifactFavoritesContract).resolve({
            headers,
            query: { url },
          }),
          [200],
        )
      ).body,
    ).toStrictEqual({ artifactId: file.artifactId, favorited: true });
    await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: file.artifactId },
        body: { visibility: "private" },
      }),
      [200],
    );
    await accept(
      api(viewer)(artifactFavoritesContract).resolve({
        headers,
        query: { url },
      }),
      [404],
    );
    for (const body of [{ url }, { artifactId: file.artifactId }]) {
      await accept(
        api(viewer)(artifactFavoritesContract).create({ headers, body }),
        [404],
      );
    }
    await accept(
      api(viewer)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [404],
    );
    expect(
      (
        await accept(
          api(viewer)(artifactFavoritesContract).list({ headers, query: {} }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual([
      {
        artifactId: file.artifactId,
        createdAt: expect.any(String),
        artifact: null,
      },
    ]);
    expect(
      (
        await accept(
          api(viewer)(artifactFavoritesContract).status({
            headers,
            query: { artifactIds: file.artifactId },
          }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual({ [file.artifactId]: true });
    await accept(
      api(viewer)(artifactFavoritesContract).remove({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    expect(
      (
        await accept(
          api(viewer)(artifactFavoritesContract).status({
            headers,
            query: { artifactIds: file.artifactId },
          }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual({ [file.artifactId]: false });
  });

  it("pf-221 uses current organization file sharing authority, including membership revocation", async () => {
    const owner = bdd.user();
    const viewer = bdd.user({
      orgId: owner.orgId,
    });

    const file = await upload(owner);
    directory([owner, viewer]);
    await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: file.artifactId },
        body: { visibility: "organization" },
      }),
      [200],
    );
    await accept(
      api(viewer)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: file.artifactId },
      }),
      [200],
    );
    for (const client of ["App", "iOS", "Android"]) {
      const scoped = await accept(
        api(viewer)(artifactFavoritesContract).list({
          headers,
          extraHeaders: { "X-Client-Type": client },
          query: {},
        }),
        [200],
      );
      expect(scoped.body.favorites).toStrictEqual([]);
    }
    // The viewer leaves the owner's workspace.
    directory([owner, viewer], [owner]);
    expect(
      (
        await accept(
          api(viewer)(artifactFavoritesContract).list({ headers, query: {} }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual([
      {
        artifactId: file.artifactId,
        createdAt: expect.any(String),
        artifact: null,
      },
    ]);
  });

  it("pf-223 keeps deleted targets as generic placeholders and does not turn provider failures into unavailable", async () => {
    const owner = bdd.user();

    const file = await upload(owner);
    await accept(
      api(owner)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: file.artifactId },
      }),
      [200],
    );
    directory([owner]);
    const storage = context.mocks.s3.send.getMockImplementation()!;
    context.mocks.s3.send.mockImplementation((operation, ...args) => {
      if (
        (operation instanceof GetObjectCommand &&
          operation.input.Key?.startsWith("artifact-references/")) ||
        (operation instanceof HeadObjectCommand &&
          operation.input.Key?.startsWith("private-artifacts/"))
      ) {
        return Promise.reject(new Error("Storage dependency offline"));
      }
      return storage(operation, ...args);
    });
    await accept(
      api(owner)(artifactFavoritesContract).resolve({
        headers,
        query: { url: file.url },
      }),
      [500],
    );
    await accept(
      api(owner)(artifactFavoritesContract).list({ headers, query: {} }),
      [500],
    );
    await accept(
      api(owner)(artifactFavoritesContract).create({
        headers,
        body: { url: file.url },
      }),
      [500],
    );
    context.mocks.s3.send.mockImplementation(storage);
    await accept(
      api(owner)(artifactCatalogContract).delete({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    const deleted = await syncFavorites(owner);
    expect(deleted.upserts).toStrictEqual([]);
    expect(deleted.favorites?.upserts).toStrictEqual([
      { artifactId: file.artifactId, createdAt: expect.any(String) },
    ]);
    expect(
      (
        await accept(
          api(owner)(artifactFavoritesContract).list({ headers, query: {} }),
          [200],
        )
      ).body.favorites,
    ).toStrictEqual([
      {
        artifactId: file.artifactId,
        createdAt: expect.any(String),
        artifact: null,
      },
    ]);
    await accept(
      api(owner)(artifactFavoritesContract).remove({
        headers,
        params: { artifactId: file.artifactId },
      }),
      [200],
    );
    await accept(
      api(owner)(artifactFavoritesContract).remove({
        headers,
        params: { artifactId: randomUUID() },
      }),
      [200],
    );
  });
});
