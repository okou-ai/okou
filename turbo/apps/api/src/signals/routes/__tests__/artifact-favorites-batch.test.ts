import { createHash, randomUUID } from "node:crypto";
import { GetObjectCommand, HeadObjectCommand } from "@aws-sdk/client-s3";
import { http, HttpResponse } from "msw";
import { array, object, string } from "zod";
import { beforeEach, describe, expect, it } from "vitest";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { imageIoGenerateContract } from "@okouai/api-contracts/contracts/image-io-generate";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webhookBuiltInGenerationFalContract } from "@okouai/api-contracts/contracts/webhooks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import type { RouteEntry } from "../../route-entry";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactContentEditRoutes } from "../artifact-content-edits";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactReferenceRoutes } from "../artifact-references";
import { imageIoGenerateRoutes } from "../image-io-generate";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webhooksBuiltInGenerationRoutes } from "../webhooks-built-in-generations";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createImageRun, tokenRequest } from "./helpers/public-image-run";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes: readonly RouteEntry[] = [
  ...artifactFavoritesRoutes,
  ...artifactReferenceRoutes,
  ...artifactCatalogRoutes,
  ...artifactAccessRoutes,
  ...artifactContentEditRoutes,
  ...uploadsPrepareRoutes,
  ...uploadsCompleteRoutes,
];

function api(actor: ApiTestUser) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return setupApp({ context, routes });
}

function getSignedGetKeys(): string[] {
  return context.mocks.s3.getSignedUrl.mock.calls.flatMap((call) => {
    const command = call[1];
    return command instanceof GetObjectCommand && command.input.Key
      ? [command.input.Key]
      : [];
  });
}

async function uploadPrivate(
  actor: ApiTestUser,
  filename: string,
  contentType = "application/pdf",
  content = "favorite content",
) {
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
  const catalog = await accept(
    api(actor)(artifactCatalogContract).list({
      headers,
      query: { limit: 100 },
    }),
    [200],
  );
  const artifact = catalog.body.artifacts.find((row) => {
    return row.title === filename;
  });
  if (!artifact) {
    throw new Error(`Expected catalog entry for ${filename}`);
  }
  return {
    artifactId: artifact.id,
    fileId: prepared.body.id,
    url: complete.body.url,
  };
}

function mockDirectory(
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
        name: "Test workspace",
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
              organization: { id: user.orgId, name: "Test workspace" },
              publicUserData: { userId: user.userId },
              role: user.orgRole,
            };
          }),
      });
    },
  );
}

describe("artifact favorites page batching", () => {
  beforeEach(() => {
    installSharedThreadStorage(context);
  });

  it.each([
    { count: 1, contentType: "application/pdf", ext: "pdf" },
    { count: 20, contentType: "application/pdf", ext: "pdf" },
    { count: 50, contentType: "image/png", ext: "png" },
  ] as const)(
    "reuses cached preview URLs and refreshes all $count $ext favorites after TTL expiry",
    async ({ count, contentType, ext }) => {
      mockNow(new Date("2026-12-16T00:00:00Z"));
      const owner = bdd.user();
      mockDirectory([owner]);

      for (let idx = 0; idx < count; idx += 1) {
        const created = await uploadPrivate(
          owner,
          `batch-${ext}-${idx}.${ext}`,
          contentType,
          `content-${idx}`,
        );
        await accept(
          api(owner)(artifactFavoritesContract).create({
            headers,
            body: { artifactId: created.artifactId },
          }),
          [200],
        );
      }

      // Favorite creation already warmed the preview URL cache, so valid-cache list performs zero new signings.
      context.mocks.s3.getSignedUrl.mockClear();
      const cached = await accept(
        api(owner)(artifactFavoritesContract).list({
          headers,
          query: { limit: 50 },
        }),
        [200],
      );
      expect(cached.body.favorites).toHaveLength(count);
      expect(getSignedGetKeys()).toHaveLength(0);
      for (const item of cached.body.favorites) {
        expect(item.artifact).not.toBeNull();
        if (ext === "png") {
          expect(item.artifact?.thumbnail?.url).toBeTruthy();
        }
      }

      // Advancing past 7-day presigned URL TTL re-signs every favorite and caches the refreshed URLs.
      mockNow(new Date("2026-12-27T00:00:00Z"));
      context.mocks.s3.getSignedUrl.mockClear();
      const refreshed = await accept(
        api(owner)(artifactFavoritesContract).list({
          headers,
          query: { limit: 50 },
        }),
        [200],
      );
      expect(refreshed.body.favorites).toHaveLength(count);
      expect(getSignedGetKeys()).toHaveLength(count);
      for (const item of refreshed.body.favorites) {
        expect(item.artifact).not.toBeNull();
      }

      context.mocks.s3.getSignedUrl.mockClear();
      const reCached = await accept(
        api(owner)(artifactFavoritesContract).list({
          headers,
          query: { limit: 50 },
        }),
        [200],
      );
      expect(reCached.body.favorites).toHaveLength(count);
      expect(getSignedGetKeys()).toHaveLength(0);
    },
    30_000,
  );

  it("batches generated kind=image favorites across list and detail without signing missing objects", async () => {
    mockEnv("FAL_KEY", "image-fixture-fal-key");
    mockEnv("OPENAI_API_KEY", "image-fixture-openai-key");
    mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.test");
    context.mocks.ably.createTokenRequest.mockResolvedValue(tokenRequest);
    context.mocks.ably.publish.mockResolvedValue(undefined);

    const imageOrigin = "https://image-cdn.test";
    const falCallbacks = new Map<string, URL>();
    server.use(
      http.post("https://queue.fal.run/*", ({ request }) => {
        const url = new URL(request.url);
        const rawCallback = url.searchParams.get("fal_webhook");
        if (!rawCallback) {
          throw new Error("Expected fal_webhook callback URL");
        }
        const callbackUrl = new URL(rawCallback);
        const generationId = callbackUrl.pathname.split("/").at(-1);
        if (!generationId) {
          throw new Error("Expected generationId in callback path");
        }
        falCallbacks.set(generationId, callbackUrl);
        return HttpResponse.json({
          request_id: `req-${generationId}`,
          response_url: `https://queue.fal.run/requests/${generationId}`,
          status_url: `https://queue.fal.run/requests/${generationId}/status`,
        });
      }),
      http.get(`${imageOrigin}/:image`, () => {
        return new HttpResponse(new Uint8Array(Buffer.from("png-bytes")), {
          headers: { "content-type": "image/png" },
        });
      }),
    );

    const ownerRun = await createImageRun(
      context,
      "alibaba/qwen-image-3/text-to-image",
      1000,
      {
        providerCleanupBody: { status: "ERROR", payload: { detail: [] } },
      },
    );
    const runHeaders = { authorization: `Bearer ${ownerRun.token}` };
    const generate = setupApp({ context, routes: imageIoGenerateRoutes })(
      imageIoGenerateContract,
    );
    const callbacks = setupApp({
      context,
      routes: webhooksBuiltInGenerationRoutes,
    })(webhookBuiltInGenerationFalContract);

    const submitted = await ownerRun.run(() => {
      return accept(
        generate.post({
          headers: runHeaders,
          body: { prompt: "Sunrise launch banner", size: "1024x1024" },
        }),
        [202],
      );
    });
    const callbackUrl = falCallbacks.get(submitted.body.generationId);
    const callbackToken = callbackUrl?.searchParams.get("token");
    if (!callbackUrl || !callbackToken) {
      throw new Error("Expected callback URL for generated image");
    }
    const visualKey = callbackUrl.searchParams.get("visualKey");
    await ownerRun.run(() => {
      return accept(
        callbacks.post({
          params: { generationId: submitted.body.generationId },
          query: {
            token: callbackToken,
            ...(visualKey ? { visualKey } : {}),
          },
          body: JSON.stringify({
            status: "OK",
            payload: {
              images: [
                { url: `${imageOrigin}/launch.png`, width: 1024, height: 1024 },
              ],
              revised_prompt: "Sunrise launch banner",
            },
          }),
          extraHeaders: { "content-type": "application/json" },
        }),
        [200],
      );
    });
    await flushWaitUntilForTest();
    await ownerRun.cancelRun();
    const generatedAtMs = now();

    const catalog = await accept(
      api(ownerRun.actor)(artifactCatalogContract).list({
        headers,
        query: { kind: "image", limit: 20 },
      }),
      [200],
    );
    const generatedImage = catalog.body.artifacts.find((entry) => {
      return entry.kind === "image";
    });
    expect(generatedImage).toBeDefined();
    const imageArtifactId = generatedImage!.id;

    await accept(
      api(ownerRun.actor)(artifactFavoritesContract).create({
        headers,
        body: { artifactId: imageArtifactId },
      }),
      [200],
    );

    // Warm cache: list returns kind=image with thumbnail and 0 new signings.
    context.mocks.s3.getSignedUrl.mockClear();
    const warmList = await accept(
      api(ownerRun.actor)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const warmRow = warmList.body.favorites.find((item) => {
      return item.artifactId === imageArtifactId;
    });
    expect(warmRow).toBeDefined();
    expect(warmRow?.artifact).not.toBeNull();
    expect(warmRow?.artifact?.kind).toBe("image");
    expect(warmRow?.artifact?.thumbnail?.url).toBeTruthy();
    expect(getSignedGetKeys()).toHaveLength(0);

    // After TTL expiry: list re-signs once and detail hits the refreshed cache (0 extra signings).
    mockNow(new Date(generatedAtMs + 11 * 24 * 60 * 60 * 1000));
    context.mocks.s3.getSignedUrl.mockClear();
    const refreshedList = await accept(
      api(ownerRun.actor)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const refreshedKeys = getSignedGetKeys();
    expect(refreshedKeys).toHaveLength(1);
    const refreshedRow = refreshedList.body.favorites.find((item) => {
      return item.artifactId === imageArtifactId;
    });
    expect(refreshedRow).toBeDefined();
    expect(refreshedRow?.artifact?.kind).toBe("image");

    context.mocks.s3.getSignedUrl.mockClear();
    const detail = await accept(
      api(ownerRun.actor)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: imageArtifactId },
      }),
      [200],
    );
    expect(detail.body).toMatchObject({
      id: imageArtifactId,
      kind: "image",
      isOwner: true,
    });
    expect(getSignedGetKeys()).toHaveLength(0);

    // Missing S3 object after next TTL expiry: neither list nor detail signs or caches it.
    const imageStorageKey = refreshedKeys[0]!;
    const baseS3 = context.mocks.s3.send.getMockImplementation()!;
    context.mocks.s3.send.mockImplementation((command, ...rest) => {
      if (
        command instanceof HeadObjectCommand &&
        command.input.Key === imageStorageKey
      ) {
        const err = new Error("NotFound");
        err.name = "NotFound";
        return Promise.reject(err);
      }
      return baseS3(command, ...rest);
    });
    mockNow(new Date(generatedAtMs + 23 * 24 * 60 * 60 * 1000));
    context.mocks.s3.getSignedUrl.mockClear();
    const missingList = await accept(
      api(ownerRun.actor)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const missingRow = missingList.body.favorites.find((item) => {
      return item.artifactId === imageArtifactId;
    });
    expect(missingRow).toBeDefined();
    expect(missingRow?.artifact).toBeNull();
    expect(getSignedGetKeys()).toHaveLength(0);

    await accept(
      api(ownerRun.actor)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: imageArtifactId },
      }),
      [404],
    );
    expect(getSignedGetKeys()).toHaveLength(0);
    context.mocks.s3.send.mockImplementation(baseS3);
  }, 30_000);

  it("checks existence before signing on both list and detail after TTL expiry, serves v2 currentFileId, and avoids caching missing objects", async () => {
    mockNow(new Date("2026-12-16T01:00:00Z"));
    const owner = bdd.user();
    mockDirectory([owner]);

    // 1. Editable artifact revised via production content-edit routes (updates currentFileId).
    const versionedDoc = await uploadPrivate(
      owner,
      "release-notes.md",
      "text/markdown",
      "# v1 notes",
    );
    const opened = await accept(
      api(owner)(artifactAccessContract).getEditableContent({
        headers,
        params: { artifactId: versionedDoc.artifactId },
        query: {},
      }),
      [200],
    );
    const updatedBytes = "# v2 updated release notes content";
    const staged = await accept(
      api(owner)(artifactAccessContract).prepareContentEdit({
        headers,
        params: { artifactId: versionedDoc.artifactId },
        body: {
          baseRevision: opened.body.revision,
          content: {
            kind: "file",
            size: Buffer.byteLength(updatedBytes),
            sha256: createHash("sha256").update(updatedBytes).digest("hex"),
          },
        },
      }),
      [200],
    );
    const [replacementUpload] = staged.body.uploads;
    if (!replacementUpload) {
      throw new Error("Expected replacement upload");
    }
    const v2StorageKey = decodeURIComponent(
      new URL(replacementUpload.url).pathname.replace(/^\/+/, ""),
    );
    const uploadedV2 = await fetch(replacementUpload.url, {
      method: "PUT",
      headers: {
        ...replacementUpload.headers,
        "Content-Type": "text/markdown",
      },
      body: updatedBytes,
    });
    expect(uploadedV2.status).toBe(200);
    await accept(
      api(owner)(artifactAccessContract).commitContentEdit({
        headers,
        params: {
          artifactId: versionedDoc.artifactId,
          editId: staged.body.editId,
        },
        body: undefined,
      }),
      [200],
    );

    const deletedDoc = await uploadPrivate(
      owner,
      "deleted-doc.pdf",
      "application/pdf",
    );
    const missingObj = await uploadPrivate(
      owner,
      "gone-in-s3.pdf",
      "application/pdf",
    );

    for (const [idx, artifactId] of [
      versionedDoc.artifactId,
      deletedDoc.artifactId,
      missingObj.artifactId,
    ].entries()) {
      mockNow(new Date(`2026-12-16T01:0${idx}:00Z`));
      await accept(
        api(owner)(artifactFavoritesContract).create({
          headers,
          body: { artifactId },
        }),
        [200],
      );
    }

    await accept(
      api(owner)(artifactCatalogContract).delete({
        headers,
        params: { artifactId: deletedDoc.artifactId },
      }),
      [200],
    );

    const baseS3 = context.mocks.s3.send.getMockImplementation()!;
    context.mocks.s3.send.mockImplementation((command, ...rest) => {
      if (
        command instanceof HeadObjectCommand &&
        command.input.Key?.includes(missingObj.fileId)
      ) {
        const err = new Error("NotFound");
        err.name = "NotFound";
        return Promise.reject(err);
      }
      return baseS3(command, ...rest);
    });

    // Advance past 7-day presigned URL TTL so any code that signs before existence check fails immediately.
    mockNow(new Date("2026-12-27T01:00:00Z"));
    context.mocks.s3.getSignedUrl.mockClear();
    const listed = await accept(
      api(owner)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const listSignedKeys = getSignedGetKeys();
    // Normal v2 file WAS refreshed using the v2 storage key (not the superseded v1 file key).
    expect(listSignedKeys).toHaveLength(1);
    expect(v2StorageKey).toContain(listSignedKeys[0]!);
    expect(listSignedKeys[0]).not.toContain(versionedDoc.fileId);
    expect(
      listSignedKeys.some((key) => {
        return (
          key.includes(deletedDoc.fileId) || key.includes(missingObj.fileId)
        );
      }),
    ).toBeFalsy();

    const byId = new Map(
      listed.body.favorites.map((item) => {
        return [item.artifactId, item] as const;
      }),
    );
    const versionedRow = byId.get(versionedDoc.artifactId);
    expect(versionedRow).toBeDefined();
    expect(versionedRow?.artifact).not.toBeNull();
    expect(versionedRow?.artifact?.title).toBe("release-notes.md");

    const deletedRow = byId.get(deletedDoc.artifactId);
    expect(deletedRow).toBeDefined();
    expect(deletedRow?.artifact).toBeNull();

    const missingRow = byId.get(missingObj.artifactId);
    expect(missingRow).toBeDefined();
    expect(missingRow?.artifact).toBeNull();

    // First and second GET detail for missing object must return 404 with zero signing/cache writes.
    context.mocks.s3.getSignedUrl.mockClear();
    await accept(
      api(owner)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: missingObj.artifactId },
      }),
      [404],
    );
    expect(getSignedGetKeys()).toHaveLength(0);
    await accept(
      api(owner)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: missingObj.artifactId },
      }),
      [404],
    );
    expect(getSignedGetKeys()).toHaveLength(0);

    // Detail for v2 doc hits the cache populated by list (0 new signings) and reports v2 size.
    const versionedDetail = await accept(
      api(owner)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: versionedDoc.artifactId },
      }),
      [200],
    );
    expect(getSignedGetKeys()).toHaveLength(0);
    expect(versionedDetail.body).toMatchObject({
      id: versionedDoc.artifactId,
      isOwner: true,
      file: {
        id: versionedDoc.fileId,
        filename: "release-notes.md",
        size: Buffer.byteLength(updatedBytes),
      },
    });

    // Restoring S3 existence proves neither list nor detail wrote a cache entry while missing:
    // the first GET after restoration must sign once.
    context.mocks.s3.send.mockImplementation(baseS3);
    context.mocks.s3.getSignedUrl.mockClear();
    await accept(
      api(owner)(artifactFavoritesContract).get({
        headers,
        params: { artifactId: missingObj.artifactId },
      }),
      [200],
    );
    expect(getSignedGetKeys()).toHaveLength(1);
    expect(getSignedGetKeys()[0]).toContain(missingObj.fileId);

    // A viewer in another workspace should receive the edited bytes, even
    // alongside a different public file whose access has since been revoked.
    const viewer = bdd.user();
    mockDirectory([owner, viewer]);
    for (const { artifactId } of [versionedDoc, missingObj]) {
      await accept(
        api(owner)(artifactAccessContract).updateVisibility({
          headers,
          params: { artifactId },
          body: { visibility: "public" },
        }),
        [200],
      );
      await accept(
        api(viewer)(artifactFavoritesContract).create({
          headers,
          body: { artifactId },
        }),
        [200],
      );
    }
    await accept(
      api(owner)(artifactAccessContract).updateVisibility({
        headers,
        params: { artifactId: missingObj.artifactId },
        body: { visibility: "private" },
      }),
      [200],
    );
    const shared = await accept(
      api(viewer)(artifactFavoritesContract).list({ headers, query: {} }),
      [200],
    );
    const visible = shared.body.favorites.find((row) => {
      return row.artifactId === versionedDoc.artifactId;
    });
    const revoked = shared.body.favorites.find((row) => {
      return row.artifactId === missingObj.artifactId;
    });
    expect(revoked?.artifact).toBeNull();
    const url = visible?.artifact?.sourceUrl;
    if (!url) {
      throw new Error("Missing shared revision");
    }
    const content = await fetch(url);
    await expect(content.text()).resolves.toBe(updatedBytes);
  });

  it("preserves non-owner redaction, share revocation, cross-org isolation, and empty-page cursors", async () => {
    mockNow(new Date("2026-12-16T02:00:00Z"));
    const owner = bdd.user();
    const viewer = bdd.user({ orgId: owner.orgId });
    mockDirectory([owner, viewer]);

    const ownDoc = await uploadPrivate(
      owner,
      "release-notes.md",
      "text/markdown",
      "# notes",
    );
    const otherDoc = await uploadPrivate(
      owner,
      "budget.pdf",
      "application/pdf",
    );
    const sharedByOther = await uploadPrivate(
      viewer,
      "other-secret.pdf",
      "application/pdf",
    );
    const shareGrant = await accept(
      api(viewer)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: sharedByOther.artifactId },
        body: { userId: owner.userId },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    for (const [idx, artifactId] of [
      ownDoc.artifactId,
      otherDoc.artifactId,
      sharedByOther.artifactId,
    ].entries()) {
      mockNow(new Date(`2026-12-16T02:0${idx}:00Z`));
      await accept(
        api(owner)(artifactFavoritesContract).create({
          headers,
          body: { artifactId },
        }),
        [200],
      );
    }

    const listed = await accept(
      api(owner)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const byId = new Map(
      listed.body.favorites.map((item) => {
        return [item.artifactId, item] as const;
      }),
    );
    const sharedRow = byId.get(sharedByOther.artifactId);
    expect(sharedRow).toBeDefined();
    expect(sharedRow?.artifact).not.toBeNull();
    expect(sharedRow?.artifact?.title).toBe("other-secret.pdf");
    expect(sharedRow?.artifact).not.toHaveProperty("sourceChatThreadId");
    expect(sharedRow?.artifact).not.toHaveProperty("aliasUrl");

    await accept(
      api(viewer)(artifactAccessContract).removeShare({
        headers,
        params: {
          artifactId: sharedByOther.artifactId,
          userId: shareGrant.body.share.userId,
        },
      }),
      [200],
    );
    const afterRevoke = await accept(
      api(owner)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    const afterById = new Map(
      afterRevoke.body.favorites.map((item) => {
        return [item.artifactId, item] as const;
      }),
    );
    const revokedRow = afterById.get(sharedByOther.artifactId);
    expect(revokedRow).toBeDefined();
    expect(revokedRow?.artifact).toBeNull();
    const ownRow = afterById.get(ownDoc.artifactId);
    expect(ownRow).toBeDefined();
    expect(ownRow?.artifact).not.toBeNull();

    const page1 = await accept(
      api(owner)(artifactFavoritesContract).list({
        headers,
        query: { limit: 2, keyword: "release" },
      }),
      [200],
    );
    expect(page1.body.favorites).toStrictEqual([]);
    expect(page1.body.nextCursor).toBeTruthy();
    const page2 = await accept(
      api(owner)(artifactFavoritesContract).list({
        headers,
        query: {
          limit: 20,
          keyword: "release",
          cursor: page1.body.nextCursor!,
        },
      }),
      [200],
    );
    expect(
      page2.body.favorites.map((item) => {
        return item.artifactId;
      }),
    ).toStrictEqual([ownDoc.artifactId]);

    const otherOrgOwner = { ...owner, orgId: `org_${randomUUID()}` };
    const crossOrg = await accept(
      api(otherOrgOwner)(artifactFavoritesContract).list({
        headers,
        query: { limit: 20 },
      }),
      [200],
    );
    expect(crossOrg.body.favorites).toStrictEqual([]);
  });
});
