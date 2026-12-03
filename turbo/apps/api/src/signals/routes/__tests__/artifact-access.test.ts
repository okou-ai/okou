import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitchesRoutes } from "../feature-switches";
import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  CopyObjectCommand,
  GetObjectCommand,
  HeadObjectCommand,
  ListObjectsV2Command,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { array, object, string } from "zod";
import { beforeEach, expect, test } from "vitest";
import {
  artifactAccessContract,
  type ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { now } from "../../../lib/time";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactReferenceRoutes } from "../artifact-references";
import { hostRoutes } from "../host";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { hostedTextFile } from "./helpers/api-bdd-host-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { mockClerkUsers } from "./helpers/clerk-users";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = { authorization: "Bearer clerk-session" } as const;

beforeEach(() => {
  context.mocks.resend.send.mockResolvedValue({
    data: { id: randomUUID() },
    error: null,
  });
});

function app(user: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    user.userId,
    user.orgId,
    user.orgRole,
  );
  context.mocks.clerk.authenticateRequest.mockImplementation((request) => {
    return Promise.resolve({
      isAuthenticated:
        request instanceof Request &&
        request.headers.get("Authorization") === headers.authorization,
      toAuth: () => {
        return {
          userId: user.userId,
          orgId: user.orgId,
          orgRole: user.orgRole,
          sessionId: `sess_${user.userId}`,
        };
      },
    });
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: `sess_${user.userId}`,
    userId: user.userId,
    status: "active",
    expireAt: now() + 86_400_000,
  });
  return setupAppWithRoutes({
    context,
    routes: [
      ...artifactAccessRoutes,
      ...featureSwitchesRoutes,
      ...artifactCatalogRoutes,
      ...artifactReferenceRoutes,
      ...hostRoutes,
      ...uploadsPrepareRoutes,
      ...uploadsCompleteRoutes,
    ],
    baseUrl: "https://api.okou.ai",
  });
}

function profile(user: ApiTestUser, firstName = "Taylor", lastName = "Owner") {
  const emailId = `em_${user.userId}`;
  return {
    id: user.userId,
    firstName,
    lastName,
    imageUrl: null,
    banned: false,
    primaryEmailAddressId: emailId,
    emailAddresses: [
      {
        id: emailId,
        emailAddress: user.email,
        verification: { status: "verified" as const },
      },
    ],
  };
}

function directory(
  profiles: ReturnType<typeof profile>[],
  members: ApiTestUser[],
) {
  mockClerkUsers(context, profiles);
  context.mocks.clerk.organizations.getOrganization.mockImplementation(
    (input) => {
      const params = object({ organizationId: string() }).parse(input);
      return Promise.resolve({
        id: params.organizationId,
        name: "Sharing workspace",
      });
    },
  );
  context.mocks.clerk.users.getUserList.mockImplementation((input) => {
    const params = object({ userId: array(string()) }).parse(input);
    return Promise.resolve({
      data: profiles.filter((user) => {
        return params.userId.includes(user.id);
      }),
    });
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
    (input) => {
      const params = object({
        organizationId: string(),
        userId: array(string()).optional(),
        emailAddress: array(string()).optional(),
      }).parse(input);
      return Promise.resolve({
        data: members
          .filter((member) => {
            return (
              member.orgId === params.organizationId &&
              (!params.userId || params.userId.includes(member.userId)) &&
              (!params.emailAddress ||
                params.emailAddress.includes(member.email))
            );
          })
          .map((member) => {
            return {
              publicUserData: { userId: member.userId },
              organization: { id: member.orgId, name: "Sharing workspace" },
            };
          }),
      });
    },
  );
}

function installFileStorageMock(contentType: string) {
  const objects = new Map<string, Buffer>();
  context.mocks.s3.send.mockImplementation((operation) => {
    if (operation instanceof HeadObjectCommand) {
      const key = operation.input.Key ?? "";
      const stored = objects.get(key);
      return Promise.resolve({
        ContentLength: stored?.length ?? 13,
        ContentType: contentType,
        ETag: '"etag"',
      });
    }
    if (operation instanceof ListObjectsV2Command) {
      return Promise.resolve({ Contents: [] });
    }
    if (operation instanceof CopyObjectCommand) {
      const dest = operation.input.Key ?? "";
      objects.set(dest, Buffer.from("copied-content"));
      return Promise.resolve({ CopyObjectResult: { ETag: '"copied"' } });
    }
    if (operation instanceof PutObjectCommand) {
      const key = operation.input.Key ?? "";
      const body = operation.input.Body;
      objects.set(
        key,
        typeof body === "string"
          ? Buffer.from(body)
          : body instanceof Uint8Array
            ? Buffer.from(body)
            : Buffer.from(""),
      );
      return Promise.resolve({ ETag: '"stored"' });
    }
    if (operation instanceof GetObjectCommand) {
      const key = operation.input.Key ?? "";
      const body = objects.get(key);
      if (!body) {
        return Promise.reject(
          Object.assign(new Error("Missing"), { name: "NoSuchKey" }),
        );
      }
      return Promise.resolve({
        Body: Readable.from([body]),
        ETag: `"${createHash("md5").update(body).digest("hex")}"`,
      });
    }
    throw new Error("Unexpected storage operation");
  });
  return objects;
}

async function createFileArtifact(
  owner: ApiTestUser,
  filename: string,
  contentType: string,
) {
  const objects = installFileStorageMock(contentType);
  const prepared = await accept(
    app(owner)(uploadsContract).prepare({
      headers,
      body: { filename, contentType, size: 13, purpose: "artifact" },
    }),
    [200],
  );
  const completed = await accept(
    app(owner)(uploadsContract).complete({
      headers,
      body: { id: prepared.body.id },
    }),
    [200],
  );
  const catalog = await accept(
    app(owner)(artifactCatalogContract).list({
      headers,
      query: {},
    }),
    [200],
  );
  const entry = catalog.body.artifacts[0];
  if (!entry) {
    throw new Error("Expected catalog entry after artifact upload");
  }
  return {
    fileId: prepared.body.id,
    artifactId: entry.id,
    reference: new URL(completed.body.url, "https://app.okou.ai").pathname
      .split("/")
      .at(-1)!,
    objects,
  };
}

async function artifactRunToken(owner: ApiTestUser, prompt: string) {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const runnerGroup = await runs.configureRunnerGroup();
  await runs.grantProEntitlement(owner);
  await runs.ensurePersonalSubscriptionModel(owner);
  await runs.heartbeatRunner(runnerGroup);
  const run = await runs.createThreadRun(owner, { prompt });
  const execution = await runs.executionInput(run.runId);
  const bearerToken = execution.platformEnvironment.OKOU_TOKEN;
  if (!bearerToken) {
    throw new Error("Expected OKOU_TOKEN in run execution platformEnvironment");
  }

  return bearerToken;
}

async function createHostedArtifact(
  owner: ApiTestUser,
  artifactKind: "hosted-site" | "presentation-html",
  visibility: ArtifactVisibilityValue = "private",
) {
  const bearerToken = await artifactRunToken(owner, `publish ${artifactKind}`);
  const host = createHostBddApi(context);
  host.captureHostedSitesS3();
  const siteSlug = `unified-${artifactKind}-${randomUUID().slice(0, 8)}`;
  const expectedTitle =
    artifactKind === "presentation-html" ? "Unified Deck" : "Unified Site";
  const expectedKind =
    artifactKind === "presentation-html" ? "presentation" : "hosted-site";
  const prepared = await host.prepareHostedSite(
    { bearerToken },
    {
      site: siteSlug,
      title: expectedTitle,
      artifactKind,
      spaFallback: false,
      visibility,
      files: [hostedTextFile("/index.html", "<h1>Unified Artifact</h1>")],
    },
  );
  await host.completeHostedSite({ bearerToken }, prepared.deploymentId);
  const catalog = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  const entry = catalog.body.artifacts.find((item) => {
    return item.kind === expectedKind && item.title === expectedTitle;
  });
  if (!entry) {
    throw new Error(`Expected catalog entry for ${artifactKind}`);
  }
  return {
    siteId: prepared.siteId,
    siteSlug,
    publicSlug: prepared.publicSlug,
    deploymentId: prepared.deploymentId,
    artifactId: entry.id,
    kind: entry.kind,
    visibility: entry.visibility,
    bearerToken,
    host,
  };
}

test("unified artifact visibility controls file artifacts and reflects immediately in catalog and reference resolution", async () => {
  const owner = createBddApi(context).user();
  const colleague = { ...createBddApi(context).user(), orgId: owner.orgId };
  const outsider = createBddApi(context).user({ orgId: null });
  directory(
    [profile(owner), profile(colleague, "Alice", "Member")],
    [owner, colleague],
  );

  const { fileId, artifactId, reference } = await createFileArtifact(
    owner,
    "report.pdf",
    "application/pdf",
  );

  // Resolve returns canonical artifactId for the owner.
  const ownerResolve = await accept(
    app(owner)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );
  expect(ownerResolve.body.artifactId).toBe(artifactId);

  // Private by default: colleague and outsider cannot read.
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [404],
  );
  await accept(
    app(outsider)(artifactReferencesContract).publicUrl({
      params: { reference },
    }),
    [404],
  );

  // 1. Update via PATCH /api/artifacts/:artifactId/visibility -> organization
  const patched = await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId },
      body: { visibility: "organization" },
    }),
    [200],
  );
  expect(patched.body.artifactId).toBe(artifactId);
  expect(patched.body.visibility).toBe("organization");
  expect(patched.body.shareUrl).not.toBeNull();

  // Organization colleague can now resolve; anonymous publicUrl remains 404.
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );
  await accept(
    app(outsider)(artifactReferencesContract).publicUrl({
      params: { reference },
    }),
    [404],
  );

  // Catalog reflects updated visibility directly from artifacts.visibility.
  const catalog = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  expect(catalog.body.artifacts[0]?.visibility).toBe("organization");

  // 2. Make public -> anonymous publicUrl resolves; then revert to private.
  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId },
      body: { visibility: "public" },
    }),
    [200],
  );
  await accept(
    app(outsider)(artifactReferencesContract).publicUrl({
      params: { reference },
    }),
    [200],
  );

  // Bounded R1 client entity-ID lookup by fileId still resolves canonical artifactId.
  const byFileId = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: fileId },
    }),
    [200],
  );
  expect(byFileId.body.artifactId).toBe(artifactId);
  expect(byFileId.body.visibility).toBe("public");

  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId },
      body: { visibility: "private" },
    }),
    [200],
  );
  const unifiedRead = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId },
    }),
    [200],
  );
  expect(unifiedRead.body.visibility).toBe("private");
  expect(unifiedRead.body.shareUrl).toBeNull();
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [404],
  );
});

test.each([
  ["hosted-site", "public"],
  ["hosted-site", "organization"],
  ["presentation-html", "public"],
  ["presentation-html", "organization"],
] as const)(
  "newly published %s initializes artifacts.visibility to %s and preserves it on re-publish",
  async (artifactKind, initialVisibility) => {
    const owner = createBddApi(context).user();
    directory([profile(owner)], [owner]);

    const created = await createHostedArtifact(
      owner,
      artifactKind,
      initialVisibility,
    );
    expect(created.visibility).toBe(initialVisibility);

    // Re-publish without specifying --visibility must preserve non-private visibility.
    const republished = await created.host.prepareHostedSite(
      { bearerToken: created.bearerToken },
      {
        site: created.siteSlug,
        title: "Republished Hosted Artifact",
        artifactKind,
        spaFallback: false,
        files: [hostedTextFile("/index.html", "<h1>Republished</h1>")],
      },
    );
    await created.host.completeHostedSite(
      { bearerToken: created.bearerToken },
      republished.deploymentId,
    );

    const catalogAfterRepublish = await accept(
      app(owner)(artifactCatalogContract).list({ headers, query: {} }),
      [200],
    );
    expect(
      catalogAfterRepublish.body.artifacts.find((item) => {
        return item.id === created.artifactId;
      })?.visibility,
    ).toBe(initialVisibility);
  },
);

test("unified artifact shares support userId primary path, email fallback, non-member rejection, and DELETE by userId", async () => {
  const owner = createBddApi(context).user();
  const colleague = { ...createBddApi(context).user(), orgId: owner.orgId };
  const secondColleague = {
    ...createBddApi(context).user(),
    orgId: owner.orgId,
  };
  directory(
    [
      profile(owner, "Owner", "User"),
      profile(colleague, "Alice", "Member"),
      profile(secondColleague, "Bob", "Member"),
    ],
    [owner, colleague, secondColleague],
  );

  const { artifactId, reference } = await createFileArtifact(
    owner,
    "deck.pdf",
    "application/pdf",
  );

  // 1. Primary path: add by userId
  const addByUserId = await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { userId: colleague.userId },
    }),
    [200],
  );
  expect(addByUserId.body.share).toStrictEqual({
    userId: colleague.userId,
    email: colleague.email,
    name: "Alice Member",
  });

  // Granted colleague can read the private file artifact.
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );

  // 2. Fallback path: add by email (resolved in current org directory)
  const addByEmail = await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { email: secondColleague.email },
    }),
    [200],
  );
  expect(addByEmail.body.share).toStrictEqual({
    userId: secondColleague.userId,
    email: secondColleague.email,
    name: "Bob Member",
  });

  // 3. Reject non-workspace members (both email and userId) with 400
  await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { email: "outsider@external.example" },
    }),
    [400],
  );
  await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { userId: "user_non_member" },
    }),
    [400],
  );

  // 4. Reject self-share
  await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { userId: owner.userId },
    }),
    [400],
  );

  // 5. Remove via unified DELETE /api/artifacts/:artifactId/shares/:userId
  const removedFirst = await accept(
    app(owner)(artifactAccessContract).removeShare({
      headers,
      params: { artifactId, userId: colleague.userId },
    }),
    [200],
  );
  expect(removedFirst.body).toStrictEqual({ removed: colleague.userId });

  // Revoked colleague loses read access immediately.
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [404],
  );

  const afterRemoveUnified = await accept(
    app(owner)(artifactAccessContract).listShares({
      headers,
      params: { artifactId },
    }),
    [200],
  );
  expect(afterRemoveUnified.body.shares).toStrictEqual([
    {
      userId: secondColleague.userId,
      email: secondColleague.email,
      name: "Bob Member",
    },
  ]);

  // Removing a second time returns 404
  await accept(
    app(owner)(artifactAccessContract).removeShare({
      headers,
      params: { artifactId, userId: colleague.userId },
    }),
    [404],
  );
});

async function assertHostedArtifactUnifiedAccess(
  artifactKind: "hosted-site" | "presentation-html",
) {
  const owner = createBddApi(context).user();
  const colleague = { ...createBddApi(context).user(), orgId: owner.orgId };
  const secondColleague = {
    ...createBddApi(context).user(),
    orgId: owner.orgId,
  };
  const created = await createHostedArtifact(owner, artifactKind);
  expect(created.kind).toBe(
    artifactKind === "presentation-html" ? "presentation" : "hosted-site",
  );
  directory(
    [
      profile(owner, "Owner", "User"),
      profile(colleague, "Alice", "Member"),
      profile(secondColleague, "Bob", "Member"),
    ],
    [owner, colleague, secondColleague],
  );

  // 1. Unified PATCH by canonical artifactId -> GET (by artifactId and siteId) + catalog observe it
  const patched = await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId: created.artifactId },
      body: { visibility: "organization" },
    }),
    [200],
  );
  expect(patched.body.artifactId).toBe(created.artifactId);
  expect(patched.body.visibility).toBe("organization");

  const bySiteId = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: created.siteId },
    }),
    [200],
  );
  expect(bySiteId.body.visibility).toBe("organization");
  expect(bySiteId.body.artifactId).toBe(created.artifactId);

  const catalog = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  expect(
    catalog.body.artifacts.find((item) => {
      return item.id === created.artifactId;
    })?.visibility,
  ).toBe("organization");

  // 2. Per-user shares stored directly in artifact_shares
  const addedFirst = await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId: created.artifactId },
      body: { userId: colleague.userId },
    }),
    [200],
  );
  expect(addedFirst.body.share).toStrictEqual({
    userId: colleague.userId,
    email: colleague.email,
    name: "Alice Member",
  });
  await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId: created.artifactId },
      body: { email: secondColleague.email },
    }),
    [200],
  );

  const listed = await accept(
    app(owner)(artifactAccessContract).listShares({
      headers,
      params: { artifactId: created.artifactId },
    }),
    [200],
  );
  expect(
    listed.body.shares
      .map((s) => {
        return s.userId;
      })
      .sort(),
  ).toStrictEqual([colleague.userId, secondColleague.userId].sort());

  await accept(
    app(owner)(artifactAccessContract).removeShare({
      headers,
      params: { artifactId: created.artifactId, userId: colleague.userId },
    }),
    [200],
  );
  await accept(
    app(owner)(artifactAccessContract).removeShare({
      headers,
      params: {
        artifactId: created.artifactId,
        userId: secondColleague.userId,
      },
    }),
    [200],
  );

  const finalShares = await accept(
    app(owner)(artifactAccessContract).listShares({
      headers,
      params: { artifactId: created.artifactId },
    }),
    [200],
  );
  return {
    kind: created.kind,
    remainingShares: finalShares.body.shares.length,
  };
}

test("unified artifact visibility and shares work for hosted-site artifacts", async () => {
  const result = await assertHostedArtifactUnifiedAccess("hosted-site");
  expect(result).toStrictEqual({ kind: "hosted-site", remainingShares: 0 });
});

test("unified artifact visibility and shares work for presentation artifacts", async () => {
  const result = await assertHostedArtifactUnifiedAccess("presentation-html");
  expect(result).toStrictEqual({ kind: "presentation", remainingShares: 0 });
});

test("standalone hosted sites create a synchronous artifacts row and expose unified visibility", async () => {
  const owner = createBddApi(context).user();
  directory([profile(owner)], [owner]);

  const host = createHostBddApi(context);
  host.captureHostedSitesS3();
  const prepared = await host.prepareHostedSite(owner, {
    site: `standalone-${randomUUID().slice(0, 8)}`,
    title: "Standalone PAT Site",
    artifactKind: "hosted-site",
    spaFallback: false,
    visibility: "private",
    files: [hostedTextFile("/index.html", "<p>Standalone</p>")],
  });
  await host.completeHostedSite(owner, prepared.deploymentId);

  const patched = await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId: prepared.siteId },
      body: { visibility: "organization" },
    }),
    [200],
  );
  expect(patched.body.visibility).toBe("organization");

  const read = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: patched.body.artifactId },
    }),
    [200],
  );
  expect(read.body.visibility).toBe("organization");
});

test("unshared user files are owner-only, and library delete soft-deletes artifacts without breaking owner file access", async () => {
  const owner = createBddApi(context).user();
  const colleague = { ...createBddApi(context).user(), orgId: owner.orgId };
  directory(
    [profile(owner, "Owner", "User"), profile(colleague, "Alice", "Member")],
    [owner, colleague],
  );

  // Principle 3: Composer user upload writes files only (no artifacts row) and is accessible only to (owner, orgId).
  installFileStorageMock("text/plain");
  const userUpload = await accept(
    app(owner)(uploadsContract).prepare({
      headers,
      body: { filename: "notes.txt", contentType: "text/plain", size: 13 },
    }),
    [200],
  );
  const completedUserUpload = await accept(
    app(owner)(uploadsContract).complete({
      headers,
      body: { id: userUpload.body.id },
    }),
    [200],
  );
  const userFileRef = new URL(
    completedUserUpload.body.url,
    "https://app.okou.ai",
  ).pathname
    .split("/")
    .at(-1)!;
  await accept(
    app(owner)(artifactReferencesContract).resolve({
      headers,
      params: { reference: userFileRef },
    }),
    [200],
  );
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference: userFileRef },
    }),
    [404],
  );

  // Principle 4: Library delete soft-deletes artifacts.deleted_at ONLY; owner still reads the file in chat while shared non-owners lose access.
  const { artifactId, reference } = await createFileArtifact(
    owner,
    "deliverable.pdf",
    "application/pdf",
  );
  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId },
      body: { visibility: "organization" },
    }),
    [200],
  );
  await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId },
      body: { userId: colleague.userId },
    }),
    [200],
  );
  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );

  await accept(
    app(owner)(artifactCatalogContract).delete({
      headers,
      params: { artifactId },
    }),
    [200],
  );

  const catalogAfterDelete = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  expect(
    catalogAfterDelete.body.artifacts.some((item) => {
      return item.id === artifactId;
    }),
  ).toBeFalsy();

  // Owner can still resolve the underlying file from chat history; colleague is blocked.
  const ownerAfterDelete = await accept(
    app(owner)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );
  expect(ownerAfterDelete.body.filename).toBe("deliverable.pdf");
  expect(ownerAfterDelete.body.artifactId).toBeUndefined();

  await accept(
    app(colleague)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [404],
  );
});

test("historical private_hosted_deployments stay read-only and never mutate live site visibility", async () => {
  const owner: ApiTestUser = {
    userId: "user_legacy_private_hosted_seed",
    orgId: "org_legacy_private_hosted_seed",
    orgRole: "org:admin",
    email: "legacy-seed-owner@example.test",
  };
  directory([profile(owner)], [owner]);

  const legacyDeploymentId = "00000000-0000-4000-8000-000000009003";
  const liveArtifactId = "00000000-0000-4000-8000-000000009004";

  const legacyRead = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: legacyDeploymentId },
    }),
    [200],
  );
  expect(legacyRead.body.artifactId).toBe(legacyDeploymentId);
  expect(legacyRead.body.visibility).toBe("private");

  // Attempting to broaden visibility on a legacy deployment returns 400 and leaves live site untouched.
  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId: legacyDeploymentId },
      body: { visibility: "public" },
    }),
    [400],
  );
  // Setting private on a legacy deployment succeeds as a no-op without mutating the live public site.
  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId: legacyDeploymentId },
      body: { visibility: "private" },
    }),
    [200],
  );

  const liveVisibility = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: liveArtifactId },
    }),
    [200],
  );
  expect(liveVisibility.body.visibility).toBe("public");
});

test("addShare returns 404 for unowned or missing artifacts before membership lookup or quota", async () => {
  const owner = createBddApi(context).user();
  const otherOwner = { ...createBddApi(context).user(), orgId: owner.orgId };
  const colleague = { ...createBddApi(context).user(), orgId: owner.orgId };
  directory(
    [
      profile(owner, "Owner", "User"),
      profile(otherOwner, "Other", "Owner"),
      profile(colleague, "Alice", "Member"),
    ],
    [owner, otherOwner, colleague],
  );

  const { artifactId: foreignArtifactId } = await createFileArtifact(
    otherOwner,
    "foreign.pdf",
    "application/pdf",
  );
  const { artifactId: ownArtifactId } = await createFileArtifact(
    owner,
    "owned.pdf",
    "application/pdf",
  );
  const missingArtifactId = randomUUID();

  context.mocks.clerk.organizations.getOrganizationMembershipList.mockRejectedValue(
    new Error("Clerk directory should not be queried for unowned artifacts"),
  );

  for (const targetId of [foreignArtifactId, missingArtifactId]) {
    await accept(
      app(owner)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: targetId },
        body: { email: "outsider@external.example" },
      }),
      [404],
    );
    await accept(
      app(owner)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: targetId },
        body: { userId: colleague.userId },
      }),
      [404],
    );
    await accept(
      app(owner)(artifactAccessContract).addShare({
        headers,
        params: { artifactId: targetId },
        body: { userId: owner.userId },
      }),
      [404],
    );
  }

  directory(
    [
      profile(owner, "Owner", "User"),
      profile(otherOwner, "Other", "Owner"),
      profile(colleague, "Alice", "Member"),
    ],
    [owner, otherOwner, colleague],
  );
  const granted = await accept(
    app(owner)(artifactAccessContract).addShare({
      headers,
      params: { artifactId: ownArtifactId },
      body: { userId: colleague.userId },
    }),
    [200],
  );
  expect(granted.body.share.userId).toBe(colleague.userId);
});

test("hosted-site visibility read propagates unexpected Clerk lookup errors instead of fabricating orgId", async () => {
  const owner = createBddApi(context).user();
  directory([profile(owner)], [owner]);
  const created = await createHostedArtifact(owner, "hosted-site");

  context.mocks.clerk.organizations.getOrganization.mockRejectedValueOnce(
    new Error("Clerk upstream unavailable"),
  );

  const failed = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: created.artifactId },
    }),
    [500],
  );
  expect(failed.status).toBe(500);
});

test("run-scoped private artifact upload completes cleanly and exposes unified visibility without duplicate catalog entries", async () => {
  const owner = createBddApi(context).user();

  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const runnerGroup = await runs.configureRunnerGroup();
  await runs.grantProEntitlement(owner);
  await runs.ensurePersonalSubscriptionModel(owner);
  await runs.heartbeatRunner(runnerGroup);
  const run = await runs.createThreadRun(owner, {
    prompt: "upload run-scoped private deliverable",
  });
  const execution = await runs.executionInput(run.runId);
  const bearerToken = execution.platformEnvironment.OKOU_TOKEN;
  if (!bearerToken) {
    throw new Error("Expected OKOU_TOKEN in run execution platformEnvironment");
  }
  const runHeaders = { authorization: `Bearer ${bearerToken}` } as const;

  directory([profile(owner)], [owner]);
  installFileStorageMock("application/pdf");
  const prepared = await accept(
    app(owner)(uploadsContract).prepare({
      headers: runHeaders,
      body: {
        filename: "run-report.pdf",
        contentType: "application/pdf",
        size: 13,
        purpose: "artifact",
      },
    }),
    [200],
  );
  await accept(
    app(owner)(uploadsContract).complete({
      headers: runHeaders,
      body: { id: prepared.body.id },
    }),
    [200],
  );

  const catalog = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  const matching = catalog.body.artifacts.filter((item) => {
    return item.title === "run-report.pdf";
  });
  expect(matching).toHaveLength(1);
  const artifactId = matching[0]!.id;

  const visibility = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId },
    }),
    [200],
  );
  expect(visibility.body.artifactId).toBe(artifactId);
  expect(visibility.body.visibility).toBe("private");

  // Bounded R1 client entity-ID resolution by canonical fileId returns the same artifactId.
  const byFileId = await accept(
    app(owner)(artifactAccessContract).getVisibility({
      headers,
      params: { artifactId: prepared.body.id },
    }),
    [200],
  );
  expect(byFileId.body.artifactId).toBe(artifactId);
  expect(byFileId.body.visibility).toBe("private");

  await accept(
    app(owner)(artifactAccessContract).updateVisibility({
      headers,
      params: { artifactId },
      body: { visibility: "public" },
    }),
    [200],
  );
  const updatedCatalog = await accept(
    app(owner)(artifactCatalogContract).list({ headers, query: {} }),
    [200],
  );
  const updatedItem = updatedCatalog.body.artifacts.find((item) => {
    return item.id === artifactId;
  });
  expect(updatedItem?.visibility).toBe("public");
});

async function editorSwitch(owner: ApiTestUser, enabled: boolean) {
  await accept(
    app(owner)(featureSwitchesContract).update({
      headers,
      body: { switches: { [FeatureSwitchKey.ArtifactSharingRoles]: enabled } },
    }),
    [200],
  );
}

test("editor roles follow the recipient, disappear on revocation and cannot grant management", async () => {
  const bdd = createBddApi(context);
  const owner = bdd.user();
  const editor = { ...bdd.user(), orgId: owner.orgId };
  const other = { ...bdd.user(), orgId: owner.orgId };
  const external = bdd.user();
  const editorRun = {
    authorization: `Bearer ${await artifactRunToken(editor, "edit the shared file")}`,
  };
  const externalRun = {
    authorization: `Bearer ${await artifactRunToken(external, "update the public original")}`,
  };
  directory(
    [profile(owner), profile(editor), profile(other)],
    [owner, editor, other],
  );
  const { artifactId, fileId, reference } = await createFileArtifact(
    owner,
    "brief.md",
    "text/markdown",
  );
  const params = { artifactId };
  const api = (u: ApiTestUser) => {
    return app(u)(artifactAccessContract);
  };
  const visible = async (u: ApiTestUser) => {
    return (
      await accept(
        app(u)(artifactCatalogContract).list({ headers, query: {} }),
        [200],
      )
    ).body.artifacts;
  };
  const access = (u: ApiTestUser, role: "editor" | "viewer") => {
    return api(owner).addShare({
      headers,
      params,
      body: { userId: u.userId, role },
    });
  };
  const changeRole = (u: ApiTestUser, role: "editor" | "viewer") => {
    return api(owner).updateShareRole({
      headers,
      params: { ...params, userId: u.userId },
      body: { role },
    });
  };
  const scope = (
    visibility: ArtifactVisibilityValue,
    audienceRole?: "editor" | "viewer",
  ) => {
    return api(owner).updateVisibility({
      headers,
      params,
      body: { visibility, audienceRole },
    });
  };
  await accept(access(editor, "editor"), [404]);
  await accept(
    api(editor).getEditableContent({ extraHeaders: headers, params }),
    [404],
  );
  await editorSwitch(owner, true);
  expect((await accept(access(editor, "editor"), [200])).body.share.role).toBe(
    "editor",
  );
  await expect(visible(editor)).resolves.toStrictEqual([
    expect.objectContaining({ id: artifactId, accessRole: "editor" }),
  ]);
  await expect(visible(other)).resolves.toStrictEqual([]);
  const resolved = await accept(
    app(editor)(artifactReferencesContract).resolve({
      headers: editorRun,
      params: { reference },
      query: { kind: "editable-file" },
    }),
    [200],
  );
  expect(resolved.body.editorArtifactId).toBe(artifactId);
  const info = await accept(
    api(editor).getEditableContent({
      headers: editorRun,
      params,
      query: { source: "download" },
    }),
    [200],
  );
  expect(info.body).toMatchObject({
    kind: "file",
    revision: fileId,
    downloadUrl: expect.stringContaining(fileId),
  });
  await accept(api(editor).getVisibility({ headers, params }), [404]);
  await accept(
    app(editor)(artifactCatalogContract).delete({ headers, params }),
    [404],
  );
  const fileEdit = {
    baseRevision: fileId,
    content: {
      kind: "file" as const,
      size: 13,
      sha256: createHash("sha256").update("updated bytes").digest("hex"),
    },
  };
  const stage = async () => {
    return (
      await accept(
        api(editor).prepareContentEdit({
          headers: editorRun,
          params,
          body: fileEdit,
        }),
        [200],
      )
    ).body;
  };
  const first = await stage();
  const rival = await stage();
  expect(first.uploads[0]?.headers).toMatchObject({
    "if-none-match": "*",
    "content-type": "text/markdown",
  });
  await accept(changeRole(editor, "viewer"), [200]);
  await expect(visible(editor)).resolves.toStrictEqual([]);
  const commit = (editId: string) => {
    return api(editor).commitContentEdit({
      headers: editorRun,
      params: { ...params, editId },
      body: undefined,
    });
  };
  await accept(commit(first.editId), [404]);
  await accept(
    app(editor)(artifactReferencesContract).resolve({
      headers: editorRun,
      params: { reference },
      query: { kind: "editable-file" },
    }),
    [404],
  );
  await accept(changeRole(editor, "editor"), [200]);
  const saved = await accept(commit(first.editId), [200]);
  expect(saved.body.revision).not.toBe(fileId);
  expect((await accept(commit(first.editId), [200])).body).toStrictEqual(
    saved.body,
  );
  await accept(commit(rival.editId), [409]);
  const updated = await accept(
    app(owner)(artifactReferencesContract).resolve({
      headers,
      params: { reference },
    }),
    [200],
  );
  expect(updated.body.url).toContain(saved.body.revision);
  const reopened = await accept(
    api(editor).getEditableContent({
      headers: editorRun,
      params,
      query: { source: "download" },
    }),
    [200],
  );
  expect(reopened.body).toMatchObject({
    artifactId,
    viewUrl: info.body.viewUrl,
    revision: saved.body.revision,
    downloadUrl: expect.stringContaining(saved.body.revision),
  });
  await accept(scope("organization", "editor"), [200]);
  await expect(visible(other)).resolves.toStrictEqual([
    expect.objectContaining({ id: artifactId }),
  ]);
  expect(
    (await accept(scope("public", "editor"), [200])).body.audienceRole,
  ).toBe("viewer");
  await expect(visible(editor)).resolves.toStrictEqual([]);
  await accept(
    api(editor).getEditableContent({ extraHeaders: headers, params }),
    [404],
  );
  await accept(changeRole(editor, "editor"), [404]);
  await accept(scope("public", "editor"), [200]);
  await expect(visible(external)).resolves.toStrictEqual([]);
  await accept(api(external).getEditableContent({ params }), [401]);
  const publicInfo = await accept(
    app(external)(artifactReferencesContract).publicUrl({
      params: { reference },
    }),
    [200],
  );
  expect(publicInfo.body.editorArtifactId).toBe(artifactId);
  await accept(
    api(external).prepareContentEdit({
      params,
      body: { ...fileEdit, baseRevision: saved.body.revision },
    }),
    [401],
  );
  const publicEdit = await accept(
    api(external).prepareContentEdit({
      headers: externalRun,
      params,
      body: { ...fileEdit, baseRevision: saved.body.revision },
    }),
    [200],
  );
  await accept(
    api(external).commitContentEdit({
      headers: externalRun,
      params: { ...params, editId: publicEdit.body.editId },
      body: undefined,
    }),
    [200],
  );
  await expect(visible(external)).resolves.toStrictEqual([
    expect.objectContaining({ id: artifactId, accessRole: "editor" }),
  ]);
  await accept(scope("private"), [200]);
  await expect(visible(external)).resolves.toStrictEqual([]);
  await expect(visible(editor)).resolves.toStrictEqual([
    expect.objectContaining({ id: artifactId }),
  ]);
  await editorSwitch(owner, false);
  await expect(visible(editor)).resolves.toStrictEqual([]);
  await accept(
    api(editor).getEditableContent({ params, extraHeaders: headers }),
    [404],
  );
});

test.each(["hosted-site", "presentation-html"] as const)(
  "an invited editor publishes a new version on the same %s site",
  async (kind) => {
    const bdd = createBddApi(context);
    const owner = bdd.user();
    const editor = { ...bdd.user(), orgId: owner.orgId };
    const editorRun = {
      bearerToken: await artifactRunToken(editor, "update the shared site"),
    };
    const source = await createHostedArtifact(owner, kind);
    directory([profile(owner), profile(editor)], [owner, editor]);
    await editorSwitch(owner, true);
    const params = { artifactId: source.artifactId };
    await accept(
      app(owner)(artifactAccessContract).addShare({
        headers,
        params,
        body: { userId: editor.userId, role: "editor" },
      }),
      [200],
    );
    const api = () => {
      return app(editor)(artifactAccessContract);
    };
    const initial = await accept(
      api().getEditableContent({ extraHeaders: headers, params }),
      [200],
    );
    expect(initial.body).toMatchObject({
      kind: "site",
      revision: source.deploymentId,
    });
    const bundle = {
      site: source.publicSlug,
      title: "Shared edit",
      artifactKind: kind,
      spaFallback: false,
      files: [hostedTextFile("/index.html", "Updated site")],
    };
    const host = source.host;
    const clone = await host.readHostedSiteFiles(editorRun, source.publicSlug);
    expect(clone).toMatchObject({
      siteId: source.siteId,
      deploymentId: source.deploymentId,
    });
    const prepare = () => {
      return host.prepareHostedSite(editorRun, {
        ...bundle,
        baseDeploymentId: source.deploymentId,
      });
    };
    const stage = await prepare();
    const rival = await host.prepareHostedSite(editorRun, bundle);
    expect(stage).toMatchObject({
      siteId: source.siteId,
      publicSlug: source.publicSlug,
      baseDeploymentId: source.deploymentId,
      title: initial.body.title,
      uploads: [{ path: "/index.html", headers: { "if-none-match": "*" } }],
    });
    expect(rival.siteId).toBe(source.siteId);
    const grant = (role: "viewer" | "editor") => {
      return app(owner)(artifactAccessContract).updateShareRole({
        headers,
        params: { ...params, userId: editor.userId },
        body: { role },
      });
    };
    await host.requestCompleteHostedSite(owner, stage.deploymentId, [404]);
    await accept(grant("viewer"), [200]);
    await host.requestPrepareHostedSite(
      editor,
      { ...bundle, baseDeploymentId: source.deploymentId },
      [409],
    );
    await host.requestCompleteHostedSite(editor, stage.deploymentId, [404]);
    await accept(grant("editor"), [200]);
    await host.requestPrepareHostedSite(
      editor,
      { ...bundle, visibility: "public" },
      [400],
    );
    const published = await host.completeHostedSite(
      editorRun,
      stage.deploymentId,
    );
    expect(published).toMatchObject({
      isActive: true,
      siteId: source.siteId,
      publicSlug: source.publicSlug,
      deploymentId: stage.deploymentId,
    });
    expect(
      (await host.completeHostedSite(editorRun, stage.deploymentId))
        .deploymentId,
    ).toBe(stage.deploymentId);
    await host.requestCompleteHostedSite(editor, rival.deploymentId, [409]);
    const final = await accept(
      api().getEditableContent({ extraHeaders: headers, params }),
      [200],
    );
    expect(final.body).toMatchObject({
      kind: "site",
      publicSlug: source.publicSlug,
      revision: stage.deploymentId,
      viewUrl: initial.body.viewUrl,
    });
    await accept(
      api().updateVisibility({
        headers,
        params,
        body: { visibility: "public" },
      }),
      [404],
    );
    await editorSwitch(owner, false);
    await host.requestPrepareHostedSite(
      editor,
      { ...bundle, baseDeploymentId: stage.deploymentId },
      [409],
    );
    await editorSwitch(owner, true);
    // A link editor in another workspace targets the clone, never a same-name copy.
    const share = (visibility: "public", audienceRole: "editor") => {
      return app(owner)(artifactAccessContract).updateVisibility({
        headers,
        params,
        body: { visibility, audienceRole },
      });
    };
    await accept(share("public", "editor"), [200]);
    await accept(share("public", "editor"), [200]);
    const external = bdd.user();
    const externalStage = await host.prepareHostedSite(external, {
      ...bundle,
      baseDeploymentId: stage.deploymentId,
    });
    const next = await host.completeHostedSite(
      external,
      externalStage.deploymentId,
    );
    expect(next).toMatchObject({
      isActive: true,
      siteId: source.siteId,
      publicSlug: source.publicSlug,
    });
    // Once the shared site is in the editor's library the bare --site slug also updates the original.
    const fromLibrary = await host.prepareHostedSite(external, bundle);
    expect(fromLibrary).toMatchObject({
      siteId: source.siteId,
      baseDeploymentId: externalStage.deploymentId,
    });
    await expect(
      host.completeHostedSite(editorRun, stage.deploymentId),
    ).resolves.toMatchObject({
      deploymentId: stage.deploymentId,
      isActive: false,
    });
  },
);
