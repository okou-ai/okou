import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { readPersonalArtifacts } from "./helpers/personal-artifacts";
import {
  artifactSyncContract,
  type ArtifactSyncPage,
} from "@okouai/api-contracts/contracts/artifact-sync";
import { createHash, randomUUID } from "node:crypto";
import { MAX_SINGLE_PUT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import {
  hostedTextFile,
  uploadHostedTextFiles,
} from "./helpers/api-bdd-host-files";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { hostRoutes } from "../host";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { createStore } from "ccstate";
import { beforeEach, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { setupResendHttp } from "./helpers/resend-http";
import { mockClerkUsers } from "./helpers/clerk-users";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const store = createStore();
const bdd = createBddApi(context);
const host = createHostBddApi(context);
const SESSION_HEADERS = Object.freeze({
  authorization: "Bearer clerk-session",
});
const SAMPLE_FILE = Buffer.from("%PDF-1.7 unified artifact access test");

const accessClient = setupApp({ context, routes: artifactAccessRoutes })(
  artifactAccessContract,
);
const catalogClient = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);
const referencesClient = setupApp({ context, routes: artifactReferenceRoutes })(
  artifactReferencesContract,
);
const uploadsClient = setupApp({
  context,
  routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
})(uploadsContract);

function signIn(actor: ApiTestUser): Readonly<Record<string, string>> {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  if (actor.orgId) {
    const orgId = actor.orgId;
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: orgId,
      name: "Unified Test Workspace",
      slug: "unified-test-workspace",
    });
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [
        {
          id: `mem_${actor.userId}_${orgId}`,
          role: actor.orgRole ?? "org:member",
          organization: { id: orgId, name: "Unified Test Workspace" },
          publicUserData: { userId: actor.userId },
        },
      ],
    });
  }
  return SESSION_HEADERS;
}

function registerClerkDirectory(
  users: readonly ApiTestUser[],
  unverified?: string,
): void {
  mockClerkUsers(
    context,
    users.map((user) => {
      const emailId = `email_${user.userId}`;
      return {
        id: user.userId,
        username: null,
        banned: false,
        firstName: "Workspace",
        lastName: "Peer",
        primaryEmailAddressId: emailId,
        emailAddresses: [
          {
            id: emailId,
            emailAddress: user.email,
            verification: {
              status: user.userId === unverified ? "unverified" : "verified",
            },
          },
        ],
      };
    }),
  );
}

async function seedMember(orgId?: string): Promise<ApiTestUser> {
  const user = bdd.user(orgId ? { orgId, orgRole: "org:member" } : {});
  if (user.orgId) {
    await store.set(
      seedOrgMembership$,
      {
        orgId: user.orgId,
        userId: user.userId,
        role: user.orgRole === "org:admin" ? "admin" : "member",
        emailAddresses: [user.email],
      },
      context.signal,
    );
  }
  return user;
}

async function enableRename(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected organization membership");
  }
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    { [FeatureSwitchKey.ArtifactRename]: true },
  );
}

const { acceptEmails, deliveries } = setupResendHttp();

async function uploadPrivateFileArtifact(
  owner: ApiTestUser,
  image = false,
  title?: string,
): Promise<{ readonly artifactId: string; readonly fileId: string }> {
  const filename = `report-${randomUUID().slice(0, 8)}.${image ? "png" : "pdf"}`;
  const contentType = image ? "image/png" : "application/pdf";
  const sample = image ? Buffer.from("89504e470d0a1a0a", "hex") : SAMPLE_FILE;
  const headers = signIn(owner);
  const prepared = await accept(
    uploadsClient.prepare({
      headers,
      body: {
        filename,
        contentType,
        size: sample.byteLength,
        purpose: "artifact",
      },
    }),
    [200],
  );
  if ("multipart" in prepared.body) {
    throw new Error("Expected single upload mode");
  }
  const upload = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    headers: {
      "content-type": contentType,
      ...prepared.body.uploadHeaders,
    },
    body: new Uint8Array(sample),
  });
  expect(upload.status).toBe(200);
  await accept(
    uploadsClient.complete({
      headers,
      body: { id: prepared.body.id, title },
    }),
    [200],
  );
  const fileId = prepared.body.id;
  return { artifactId: fileId, fileId };
}

function expectNewCover(
  before: ArtifactSyncPage,
  changed: ArtifactSyncPage,
  artifactId: string,
) {
  const previous = before.upserts.find((row) => {
    return row.artifact.id === artifactId;
  })?.artifact;
  const replacement = changed.upserts[0]?.artifact;
  expect(previous?.thumbnail?.url).toBeTruthy();
  expect(replacement?.thumbnail?.url).toBeTruthy();
  expect(replacement?.thumbnail?.url).not.toBe(previous?.thumbnail?.url);
  expect(replacement?.sourceUrl).toBe(previous?.sourceUrl);
}

async function publishPrivateSiteArtifact(
  owner: ApiTestUser,
): Promise<{ readonly artifactId: string; readonly siteId: string }> {
  const slug = `site-${randomUUID().slice(0, 8)}`;
  const title = `Unified Site ${slug}`;
  const html = "<h1>Unified Access Site</h1>";
  const prepared = await host.prepareHostedSite(owner, {
    site: slug,
    title,
    visibility: "private",
    artifactKind: "hosted-site",
    spaFallback: false,
    files: [
      {
        path: "/index.html",
        size: Buffer.byteLength(html),
        sha256: createHash("sha256").update(html).digest("hex"),
        contentType: "text/html; charset=utf-8",
      },
    ],
  });
  await uploadHostedTextFiles(prepared, { "/index.html": html });
  await host.completeHostedSite(owner, prepared.deploymentId);
  return { artifactId: prepared.siteId, siteId: prepared.siteId };
}

beforeEach(() => {
  installArtifactStorageHttp(context);
});

describe("Unified artifact access API", () => {
  it("publishes an owner rename through directory sync without renaming the PDF or changing its link", async () => {
    const owner = await seedMember();
    const member = await seedMember(owner.orgId ?? undefined);
    const outsider = await seedMember();
    const { fileId } = await uploadPrivateFileArtifact(
      owner,
      false,
      "Budget review",
    );
    const sync = setupApp({ context, routes: artifactCatalogRoutes })(
      artifactSyncContract,
    );
    const baseline = await accept(
      sync.read({ headers: signIn(owner), query: {} }),
      [200],
    );
    const original = baseline.body.upserts[0]?.artifact;
    if (!original) {
      throw new Error("Expected the uploaded file in the directory");
    }
    const artifactId = original.id;
    const params = { artifactId };
    const rename = (user: ApiTestUser, title: string) => {
      return accessClient.rename({
        headers: signIn(user),
        params,
        body: { title },
      });
    };
    await accept(rename(owner, "Disabled"), [404]);
    for (const actor of [member, outsider, owner]) {
      await enableRename(actor);
    }
    await accept(rename(member, "Not mine"), [404]);
    await accept(rename(outsider, "Other workspace"), [404]);
    await accept(rename(owner, "   "), [400]);
    const headers = signIn(owner);
    expect(original).toMatchObject({
      title: "Budget review",
      kind: "file",
      category: "document",
    });
    const renamed = await accept(rename(owner, "  Approved budget  "), [200]);
    expect(renamed.body.title).toBe("Approved budget");
    const delta = await accept(
      sync.read({ headers, query: { since: baseline.body.throughSeq } }),
      [200],
    );
    expect(delta.body.upserts).toMatchObject([
      {
        artifact: {
          id: artifactId,
          title: "Approved budget",
          sourceUrl: original.sourceUrl,
          category: "document",
        },
      },
    ]);
    await accept(
      uploadsClient.complete({
        headers,
        body: { id: fileId, title: "Late retry" },
      }),
      [200],
    );
    const current = await accept(catalogClient.get({ headers, params }), [200]);
    expect(current.body).toMatchObject({
      title: "Approved budget",
      file: {
        id: fileId,
        filename: expect.stringMatching(/^report-.*[.]pdf$/u),
        contentType: "application/pdf",
      },
    });
  });
  it.each(["file", "image", "site"])(
    "rechecks the editor role when publishing staged %s bytes",
    async (kind) => {
      const owner = await seedMember();
      await publicPlanLifecycle(context, owner, "pro").update("active");
      const editor = await seedMember(owner.orgId ?? undefined);
      registerClerkDirectory([owner, editor]);
      const { artifactId } =
        kind !== "site"
          ? await uploadPrivateFileArtifact(owner, kind === "image")
          : await publishPrivateSiteArtifact(owner);
      const visibility = await accept(
        accessClient.getVisibility({
          headers: signIn(owner),
          params: { artifactId },
        }),
        [200],
      );
      const params = { artifactId: visibility.body.artifactId };
      await accept(
        accessClient.addShare({
          headers: signIn(owner),
          params,
          body: { userId: editor.userId, role: "editor" },
        }),
        [200],
      );
      await enableRename(owner);
      await enableRename(editor);
      const title = "Approved publication";
      await accept(
        accessClient.rename({
          headers: signIn(editor),
          params,
          body: { title },
        }),
        [404],
      );
      await accept(
        accessClient.rename({
          headers: signIn(owner),
          params,
          body: { title },
        }),
        [200],
      );
      const changeRole = async (role: "viewer" | "editor") => {
        await accept(
          accessClient.updateShareRole({
            headers: signIn(owner),
            params: { ...params, userId: editor.userId },
            body: { role },
          }),
          [200],
        );
      };
      const opened = await accept(
        accessClient.getEditableContent({
          headers: signIn(editor),
          params,
          query: {},
        }),
        [200],
      );
      expect(opened.body.kind).toBe(kind === "image" ? "file" : kind);
      await accept(
        accessClient.getVisibility({ headers: signIn(editor), params }),
        [404],
      );
      if (opened.body.kind === "file") {
        const bytes =
          kind === "image"
            ? "replacement image bytes"
            : "%PDF-1.7 revised report";
        const staged = await accept(
          accessClient.prepareContentEdit({
            headers: signIn(editor),
            params,
            body: {
              baseRevision: opened.body.revision,
              content: {
                kind: "file",
                size: Buffer.byteLength(bytes),
                sha256: createHash("sha256").update(bytes).digest("hex"),
              },
            },
          }),
          [200],
        );
        const commit = () => {
          return accessClient.commitContentEdit({
            headers: signIn(editor),
            params: { ...params, editId: staged.body.editId },
            body: undefined,
          });
        };
        await accept(commit(), [400]);
        const [upload] = staged.body.uploads;
        if (!upload) {
          throw new Error("Missing replacement upload");
        }
        const put = await fetch(upload.url, {
          method: "PUT",
          headers: upload.headers,
          body: bytes,
        });
        expect(put.status).toBe(200);
        await changeRole("viewer");
        await accept(commit(), [404]);
        await changeRole("editor");
        const sync = setupApp({ context, routes: artifactCatalogRoutes })(
          artifactSyncContract,
        );
        const before = await accept(
          sync.read({ headers: signIn(owner), query: {} }),
          [200],
        );
        const saved = await accept(commit(), [200]);
        const changed = await accept(
          sync.read({
            headers: signIn(owner),
            query: { since: before.body.throughSeq },
          }),
          [200],
        );
        expect(
          changed.body.upserts.map((row) => {
            return row.artifact.id;
          }),
        ).toStrictEqual([params.artifactId]);
        expect(changed.body.upserts[0]?.artifact.title).toBe(title);
        if (kind === "image") {
          expectNewCover(before.body, changed.body, params.artifactId);
        }
        const accessible = await accept(
          sync.read({ headers: signIn(editor), query: {} }),
          [200],
        );
        expect(accessible.body.upserts).toStrictEqual([]);
        expect(saved.body.revision).not.toBe(opened.body.revision);
        expect((await accept(commit(), [200])).body).toStrictEqual(saved.body);
        const current = await accept(
          accessClient.getEditableContent({
            headers: signIn(owner),
            params,
            query: { source: "download" },
          }),
          [200],
        );
        if (current.body.kind !== "file" || !current.body.downloadUrl) {
          throw new Error("Expected a file download");
        }
        const download = await fetch(current.body.downloadUrl);
        expect(download.status).toBe(200);
        await expect(download.text()).resolves.toBe(bytes);
      } else {
        const favorites = setupApp({
          context,
          routes: artifactFavoritesRoutes,
        })(artifactFavoritesContract);
        await accept(
          favorites.create({ headers: signIn(owner), body: params }),
          [200],
        );
        const html = "<h1>Edited site</h1>";
        const staged = await host.prepareHostedSite(editor, {
          site: opened.body.publicSlug,
          baseDeploymentId: opened.body.revision,
          title: "Shared edit",
          artifactKind: "hosted-site",
          spaFallback: false,
          files: [hostedTextFile("/index.html", html)],
        });
        await uploadHostedTextFiles(staged, { "/index.html": html });
        await changeRole("viewer");
        await host.requestCompleteHostedSite(
          editor,
          staged.deploymentId,
          [404],
        );
        await changeRole("editor");
        const published = await host.completeHostedSite(
          editor,
          staged.deploymentId,
        );
        expect(published.siteId).toBe(artifactId);
        const current = await host.readHostedSiteFiles(
          owner,
          opened.body.publicSlug,
        );
        expect(current.deploymentId).toBe(staged.deploymentId);
        expect(current.files).toMatchObject([
          hostedTextFile("/index.html", html),
        ]);
        await accept(
          favorites.create({ headers: signIn(editor), body: params }),
          [200],
        );
        const saved = await accept(
          favorites.list({ headers: signIn(owner), query: {} }),
          [200],
        );
        expect(saved.body.favorites).toMatchObject([
          { ...params, artifact: { title, sourceUrl: published.artifactUrl } },
        ]);
      }
      await accept(
        accessClient.removeShare({
          headers: signIn(owner),
          params: { ...params, userId: editor.userId },
        }),
        [200],
      );
      await accept(
        accessClient.getEditableContent({
          headers: signIn(editor),
          params,
          query: {},
        }),
        [404],
      );
    },
  );
  it.each(["file", "hosted-site"])(
    "preserves the current audience and saved workspace role after a stale %s edit",
    async (kind) => {
      const owner = await seedMember();
      const { artifactId } =
        kind === "file"
          ? await uploadPrivateFileArtifact(owner)
          : await publishPrivateSiteArtifact(owner);
      const target = { headers: signIn(owner), params: { artifactId } };
      const workspace = await accept(
        accessClient.updateVisibility({
          ...target,
          body: {
            visibility: "organization",
            expectedVisibility: "private",
            audienceRole: "editor",
          },
        }),
        [200],
      );
      expect(workspace.body.audienceRole).toBe("editor");

      const published = await accept(
        accessClient.updateVisibility({
          ...target,
          body: {
            visibility: "public",
            expectedVisibility: "organization",
            audienceRole: "editor",
          },
        }),
        [200],
      );
      expect(published.body.audienceRole).toBe("viewer");
      await accept(
        accessClient.updateVisibility({
          ...target,
          body: {
            visibility: "organization",
            expectedVisibility: "organization",
            audienceRole: "viewer",
          },
        }),
        [409],
      );
      const current = await accept(accessClient.getVisibility(target), [200]);
      expect(current.body).toMatchObject({
        visibility: "public",
        audienceRole: "viewer",
        shareUrl: published.body.shareUrl,
      });

      const restored = await accept(
        accessClient.updateVisibility({
          ...target,
          body: { visibility: "organization", expectedVisibility: "public" },
        }),
        [200],
      );
      expect(restored.body.audienceRole).toBe("editor");
    },
  );

  it("pf-158 unified artifact visibility updates file artifacts across private, organization, and public", async () => {
    const owner = await seedMember();
    const { artifactId } = await uploadPrivateFileArtifact(owner);
    const headers = signIn(owner);

    const initial = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(initial.body).toMatchObject({
      kind: "file",
      visibility: "private",
      shareUrl: null,
      shortUrl: null,
    });
    const catalogArtifactId = initial.body.artifactId;

    const orgUpdated = await accept(
      accessClient.updateVisibility({
        headers,
        params: { artifactId: catalogArtifactId },
        body: { visibility: "organization" },
      }),
      [200],
    );
    expect(orgUpdated.body.visibility).toBe("organization");
    expect(orgUpdated.body.shareUrl).toBeTruthy();

    const publicUpdated = await accept(
      accessClient.updateVisibility({
        headers,
        params: { artifactId: catalogArtifactId },
        body: { visibility: "public" },
      }),
      [200],
    );
    expect(publicUpdated.body.visibility).toBe("public");
    expect(publicUpdated.body.shareUrl).toBeTruthy();

    const readPublic = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(readPublic.body.visibility).toBe("public");
    expect(readPublic.body.shareUrl).toBeTruthy();

    const backToPrivate = await accept(
      accessClient.updateVisibility({
        headers,
        params: { artifactId },
        body: { visibility: "private" },
      }),
      [200],
    );
    expect(backToPrivate.body).toMatchObject({
      visibility: "private",
      shareUrl: null,
      shortUrl: null,
    });

    const readFinal = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(readFinal.body.visibility).toBe("private");
  });

  it("pf-160 unified artifact shares support member and external email grants, and DELETE by userId", async () => {
    acceptEmails();
    const owner = await seedMember();
    const orgId = owner.orgId ?? "";
    const [peerA, peerB, outsider] = await Promise.all([
      seedMember(orgId),
      seedMember(orgId),
      seedMember(),
    ]);
    registerClerkDirectory([owner, peerA, peerB, outsider]);
    const { artifactId } = await uploadPrivateFileArtifact(owner);
    const headers = signIn(owner);

    const addedByUserId = await accept(
      accessClient.addShare({
        headers,
        params: { artifactId },
        body: { userId: peerA.userId },
      }),
      [200],
    );
    expect(addedByUserId.body.share).toMatchObject({
      userId: peerA.userId,
      email: peerA.email,
    });

    const addedByEmail = await accept(
      accessClient.addShare({
        headers,
        params: { artifactId },
        body: { email: peerB.email },
      }),
      [200],
    );
    expect(addedByEmail.body.share).toMatchObject({
      userId: peerB.userId,
      email: peerB.email,
    });

    await accept(
      accessClient.addShare({
        headers,
        params: { artifactId },
        body: { userId: outsider.userId },
      }),
      [200],
    );
    const externalShare = await accept(
      accessClient.addShare({
        headers,
        params: { artifactId },
        body: { email: outsider.email },
      }),
      [200],
    );
    expect(externalShare.body.share.userId).toBe(outsider.userId);

    const listedBefore = await accept(
      accessClient.listShares({ headers, params: { artifactId } }),
      [200],
    );
    expect(
      listedBefore.body.shares
        .map((entry) => {
          return entry.userId;
        })
        .sort(),
    ).toStrictEqual([peerA.userId, peerB.userId, outsider.userId].sort());

    const removed = await accept(
      accessClient.removeShare({
        headers,
        params: { artifactId, userId: peerA.userId },
      }),
      [200],
    );
    expect(removed.body).toStrictEqual({ removed: peerA.userId });

    const listedAfter = await accept(
      accessClient.listShares({ headers, params: { artifactId } }),
      [200],
    );
    expect(
      listedAfter.body.shares.map((entry) => {
        return entry.userId;
      }),
    ).toStrictEqual([peerB.userId, outsider.userId]);
  });

  it("claims a private file invitation only after verified-email sign-in and preserves the edited role", async () => {
    acceptEmails();
    const owner = await seedMember();
    const recipient = bdd.user({ orgId: null });
    const unrelated = await seedMember();
    registerClerkDirectory([owner, unrelated]);
    const { artifactId, fileId } = await uploadPrivateFileArtifact(owner);
    const reference = `${fileId.replace(/-/gu, "")}.pdf`;
    const params = { artifactId };
    const pending = await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params,
        body: { email: recipient.email.toUpperCase(), role: "viewer" },
      }),
      [202],
    );
    const invitationId = pending.body.invitation.invitationId;
    const repeated = await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params,
        body: { email: recipient.email },
      }),
      [202],
    );
    expect(repeated.body.invitation.invitationId).toBe(invitationId);
    await accept(
      accessClient.updateInvitationRole({
        headers: signIn(owner),
        params: { ...params, invitationId },
        body: { role: "editor" },
      }),
      [200],
    );
    const listed = await accept(
      accessClient.listShares({ headers: signIn(owner), params }),
      [200],
    );
    expect(listed.body.invitations).toStrictEqual([
      { invitationId, email: recipient.email, role: "editor" },
    ]);
    await accept(
      referencesClient.resolve({
        headers: signIn(unrelated),
        params: { reference },
        query: {},
      }),
      [404],
    );
    await accept(referencesClient.publicUrl({ params: { reference } }), [404]);
    await accept(
      accessClient.removeInvitation({
        headers: signIn(unrelated),
        params: { ...params, invitationId },
      }),
      [404],
    );

    registerClerkDirectory([owner, recipient, unrelated], recipient.userId);
    await accept(
      referencesClient.resolve({
        headers: signIn(recipient),
        params: { reference },
        query: {},
      }),
      [404],
    );
    registerClerkDirectory([owner, recipient, unrelated]);
    const invitedResolved = await accept(
      referencesClient.resolve({
        headers: signIn(recipient),
        params: { reference },
        query: {},
      }),
      [200],
    );
    expect(invitedResolved.body.sizeBytes).toBe(SAMPLE_FILE.byteLength);
    const claimed = await accept(
      accessClient.listShares({ headers: signIn(owner), params }),
      [200],
    );
    expect(claimed.body.invitations).toStrictEqual([]);
    expect(claimed.body.shares).toMatchObject([
      { userId: recipient.userId, email: recipient.email, role: "editor" },
    ]);
    const visibility = await accept(
      accessClient.getVisibility({ headers: signIn(owner), params }),
      [200],
    );
    expect(visibility.body.visibility).toBe("private");
    await accept(
      accessClient.getEditableContent({
        headers: signIn(recipient),
        params: { artifactId: visibility.body.artifactId },
        query: {},
      }),
      [200],
    );
    await accept(
      accessClient.removeShare({
        headers: signIn(owner),
        params: { ...params, userId: recipient.userId },
      }),
      [200],
    );
    await accept(
      referencesClient.resolve({
        headers: signIn(recipient),
        params: { reference },
        query: {},
      }),
      [404],
    );
    expect(deliveries()).toContainEqual(
      expect.objectContaining({ to: recipient.email }),
    );
  });

  it("preserves a pending editor invitation when the recipient registers before opening the link", async () => {
    acceptEmails();
    const owner = await seedMember();
    const recipient = await seedMember();
    registerClerkDirectory([owner]);
    const { artifactId, fileId } = await uploadPrivateFileArtifact(owner);
    await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params: { artifactId },
        body: { email: recipient.email, role: "editor" },
      }),
      [202],
    );
    registerClerkDirectory([owner, recipient]);
    const granted = await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params: { artifactId },
        body: { email: recipient.email },
      }),
      [200],
    );
    expect(granted.body.share.role).toBe("editor");
    const listed = await accept(
      accessClient.listShares({
        headers: signIn(owner),
        params: { artifactId },
      }),
      [200],
    );
    expect(listed.body.invitations).toStrictEqual([]);
    await accept(
      accessClient.removeShare({
        headers: signIn(owner),
        params: { artifactId, userId: recipient.userId },
      }),
      [200],
    );
    await accept(
      referencesClient.resolve({
        headers: signIn(recipient),
        params: { reference: `${fileId.replace(/-/gu, "")}.pdf` },
        query: {},
      }),
      [404],
    );
  });

  it("does not give an external viewer the workspace's inherited editor role", async () => {
    acceptEmails();
    const owner = await seedMember();
    const colleague = await seedMember(owner.orgId ?? undefined);
    const external = await seedMember();
    registerClerkDirectory([owner, colleague, external]);
    const { artifactId } = await uploadPrivateFileArtifact(owner);
    const visible = await accept(
      accessClient.updateVisibility({
        headers: signIn(owner),
        params: { artifactId },
        body: { visibility: "organization", audienceRole: "editor" },
      }),
      [200],
    );
    for (const recipient of [colleague, external]) {
      await accept(
        accessClient.addShare({
          headers: signIn(owner),
          params: { artifactId },
          body: { email: recipient.email, role: "viewer" },
        }),
        [200],
      );
    }
    const listed = await accept(
      accessClient.listShares({
        headers: signIn(owner),
        params: { artifactId },
      }),
      [200],
    );
    expect(listed.body.shares).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          userId: colleague.userId,
          hasWorkspaceEditorAccess: true,
        }),
        expect.objectContaining({
          userId: external.userId,
          hasWorkspaceEditorAccess: false,
        }),
      ]),
    );
    const params = { artifactId: visible.body.artifactId };
    await accept(
      accessClient.getEditableContent({
        headers: signIn(colleague),
        params,
        query: {},
      }),
      [200],
    );
    await accept(
      accessClient.getEditableContent({
        headers: signIn(external),
        params,
        query: {},
      }),
      [404],
    );
  });

  it("revokes pending invitations before registration without granting access later", async () => {
    acceptEmails();
    const owner = await seedMember();
    const recipient = await seedMember();
    registerClerkDirectory([owner]);
    const { artifactId, fileId } = await uploadPrivateFileArtifact(owner);
    const pending = await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params: { artifactId },
        body: { email: recipient.email },
      }),
      [202],
    );
    await accept(
      accessClient.removeInvitation({
        headers: signIn(owner),
        params: {
          artifactId,
          invitationId: pending.body.invitation.invitationId,
        },
      }),
      [200],
    );
    registerClerkDirectory([owner, recipient]);
    await accept(
      referencesClient.resolve({
        headers: signIn(recipient),
        params: { reference: `${fileId.replace(/-/gu, "")}.pdf` },
        query: {},
      }),
      [404],
    );
    const list = await accept(
      accessClient.listShares({
        headers: signIn(owner),
        params: { artifactId },
      }),
      [200],
    );
    expect(list.body).toMatchObject({ shares: [], invitations: [] });
  });

  it("allows an external recipient to claim and view a private hosted site, then honors revocation", async () => {
    acceptEmails();
    const owner = await seedMember();
    const recipient = bdd.user({ orgId: null });
    registerClerkDirectory([owner]);
    const { artifactId } = await publishPrivateSiteArtifact(owner);
    const visibility = await accept(
      accessClient.getVisibility({
        headers: signIn(owner),
        params: { artifactId },
      }),
      [200],
    );
    const hostname = new URL(visibility.body.ownerUrl).hostname;
    const publicSlug = hostname.slice(0, hostname.indexOf("."));
    const site = setupApp({ context, routes: hostRoutes })(hostContract);
    await accept(
      accessClient.addShare({
        headers: signIn(owner),
        params: { artifactId },
        body: { email: recipient.email },
      }),
      [202],
    );
    registerClerkDirectory([owner, recipient]);
    await accept(
      site.sitePreview({
        headers: signIn(recipient),
        params: { publicSlug },
        query: { hostname },
      }),
      [200],
    );
    const claimed = await accept(
      accessClient.listShares({
        headers: signIn(owner),
        params: { artifactId },
      }),
      [200],
    );
    expect(claimed.body.shares).toMatchObject([
      { userId: recipient.userId, role: "viewer" },
    ]);
    expect(claimed.body.invitations).toStrictEqual([]);
    await accept(
      accessClient.removeShare({
        headers: signIn(owner),
        params: { artifactId, userId: recipient.userId },
      }),
      [200],
    );
    await accept(
      site.sitePreview({
        headers: signIn(recipient),
        params: { publicSlug },
        query: { hostname },
      }),
      [404],
    );
  });

  it("pf-162 unified artifact visibility and shares manage hosted-site artifacts end-to-end", async () => {
    acceptEmails();
    const owner = await seedMember();
    const orgId = owner.orgId ?? "";
    const peer = await seedMember(orgId);
    registerClerkDirectory([owner, peer]);
    const { artifactId } = await publishPrivateSiteArtifact(owner);
    const headers = signIn(owner);

    const initial = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(initial.body).toMatchObject({
      kind: "hosted-site",
      visibility: "private",
      shareUrl: null,
    });
    expect(initial.body.artifactId).toBeTruthy();

    await accept(
      accessClient.updateVisibility({
        headers,
        params: { artifactId },
        body: { visibility: "organization" },
      }),
      [200],
    );

    const readOrg = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(readOrg.body.visibility).toBe("organization");

    await accept(
      accessClient.addShare({
        headers,
        params: { artifactId },
        body: { userId: peer.userId },
      }),
      [200],
    );
    const sharesAfterAdd = await accept(
      accessClient.listShares({ headers, params: { artifactId } }),
      [200],
    );
    expect(
      sharesAfterAdd.body.shares.map((share) => {
        return share.email;
      }),
    ).toContain(peer.email);

    await accept(
      accessClient.removeShare({
        headers,
        params: { artifactId, userId: peer.userId },
      }),
      [200],
    );
    const sharesAfterRemove = await accept(
      accessClient.listShares({ headers, params: { artifactId } }),
      [200],
    );
    expect(sharesAfterRemove.body.shares).toStrictEqual([]);

    await accept(
      accessClient.updateVisibility({
        headers,
        params: { artifactId },
        body: { visibility: "public" },
      }),
      [200],
    );

    const readPublic = await accept(
      accessClient.getVisibility({ headers, params: { artifactId } }),
      [200],
    );
    expect(readPublic.body.visibility).toBe("public");
    expect(readPublic.body.shareUrl).toBeTruthy();
  });

  it("pf-165 addShare returns 404 for unowned or missing artifacts before membership lookup or quota", async () => {
    acceptEmails();
    const ownerA = await seedMember();
    const orgId = ownerA.orgId ?? "";
    const [ownerB, peer] = await Promise.all([
      seedMember(orgId),
      seedMember(orgId),
    ]);
    registerClerkDirectory([ownerA, ownerB, peer]);
    const artifactA = await uploadPrivateFileArtifact(ownerA);
    const artifactB = await uploadPrivateFileArtifact(ownerB);

    const headersB = signIn(ownerB);
    const missingStatus = await accept(
      accessClient.addShare({
        headers: headersB,
        params: { artifactId: randomUUID() },
        body: { userId: peer.userId },
      }),
      [404],
    );
    const foreignStatus = await accept(
      accessClient.addShare({
        headers: headersB,
        params: { artifactId: artifactA.artifactId },
        body: { userId: peer.userId },
      }),
      [404],
    );

    const ownShare = await accept(
      accessClient.addShare({
        headers: headersB,
        params: { artifactId: artifactB.artifactId },
        body: { userId: peer.userId },
      }),
      [200],
    );

    expect(missingStatus.status).toBe(404);
    expect(foreignStatus.status).toBe(404);
    expect(ownShare.body.share.userId).toBe(peer.userId);
  });

  it("pf-171 unified artifact visibility controls file artifacts and reflects immediately in catalog and reference resolution", async () => {
    const owner = await seedMember();
    const orgId = owner.orgId ?? "";
    const peer = await seedMember(orgId);
    const { artifactId, fileId } = await uploadPrivateFileArtifact(owner);
    const reference = `${fileId.replace(/-/gu, "")}.pdf`;

    const ownerHeaders = signIn(owner);
    const initialCatalog = await readPersonalArtifacts(context, ownerHeaders);
    expect(initialCatalog.artifacts[0]?.visibility).toBe("private");
    await accept(
      referencesClient.resolve({
        headers: ownerHeaders,
        params: { reference },
        query: {},
      }),
      [200],
    );

    const peerHeaders = signIn(peer);
    await accept(
      referencesClient.resolve({
        headers: peerHeaders,
        params: { reference },
        query: {},
      }),
      [404],
    );
    await accept(referencesClient.publicUrl({ params: { reference } }), [404]);

    await accept(
      accessClient.updateVisibility({
        headers: signIn(owner),
        params: { artifactId },
        body: { visibility: "organization" },
      }),
      [200],
    );
    const orgCatalog = await readPersonalArtifacts(context, signIn(owner));
    expect(orgCatalog.artifacts[0]?.visibility).toBe("organization");
    const orgResolved = await accept(
      referencesClient.resolve({
        headers: signIn(peer),
        params: { reference },
        query: {},
      }),
      [200],
    );
    expect(orgResolved.body.sizeBytes).toBe(SAMPLE_FILE.byteLength);
    await accept(referencesClient.publicUrl({ params: { reference } }), [404]);

    await accept(
      accessClient.updateVisibility({
        headers: signIn(owner),
        params: { artifactId },
        body: { visibility: "public" },
      }),
      [200],
    );
    const publicCatalog = await readPersonalArtifacts(context, signIn(owner));
    expect(publicCatalog.artifacts[0]?.visibility).toBe("public");
    await accept(referencesClient.publicUrl({ params: { reference } }), [200]);

    await accept(
      accessClient.updateVisibility({
        headers: signIn(owner),
        params: { artifactId },
        body: { visibility: "private" },
      }),
      [200],
    );
    await accept(
      accessClient.updateVisibility({
        headers: signIn(owner),
        params: { artifactId },
        body: {
          visibility: "public",
          expectedVisibility: "public",
          audienceRole: "editor",
        },
      }),
      [409],
    );
    const privateCatalog = await readPersonalArtifacts(context, signIn(owner));
    expect(privateCatalog.artifacts[0]?.visibility).toBe("private");
    await accept(
      referencesClient.resolve({
        headers: signIn(peer),
        params: { reference },
        query: {},
      }),
      [404],
    );
    await accept(referencesClient.publicUrl({ params: { reference } }), [404]);
  });

  it("pf-176 unshared user files are owner-only, and library delete soft-deletes artifacts without breaking owner file access", async () => {
    const owner = await seedMember();
    const orgId = owner.orgId ?? "";
    const peer = await seedMember(orgId);
    const { fileId } = await uploadPrivateFileArtifact(owner);
    const reference = `${fileId.replace(/-/gu, "")}.pdf`;

    const beforeCatalog = await readPersonalArtifacts(context, signIn(owner));
    const entry = beforeCatalog.artifacts[0];
    if (!entry) {
      throw new Error("Expected uploaded file in owner library catalog");
    }

    await accept(
      referencesClient.resolve({
        headers: signIn(peer),
        params: { reference },
        query: {},
      }),
      [404],
    );

    const deleted = await accept(
      catalogClient.delete({
        headers: signIn(owner),
        params: { artifactId: entry.id },
      }),
      [200],
    );
    expect(deleted.body).toStrictEqual({ deleted: true });

    const afterCatalog = await readPersonalArtifacts(context, signIn(owner));
    expect(afterCatalog.artifacts).toStrictEqual([]);
    await accept(
      catalogClient.get({
        headers: signIn(owner),
        params: { artifactId: entry.id },
      }),
      [404],
    );

    const ownerStillReads = await accept(
      referencesClient.resolve({
        headers: signIn(owner),
        params: { reference },
        query: {},
      }),
      [200],
    );
    expect(ownerStillReads.body.target).toStrictEqual({
      kind: "file",
      id: fileId,
    });
    expect(ownerStillReads.body.artifactId).toBeUndefined();
    await accept(
      referencesClient.resolve({
        headers: signIn(peer),
        params: { reference },
        query: {},
      }),
      [404],
    );
  });

  it("enforces the R2 single-PUT size boundary when preparing file artifact content edits", async () => {
    const artifactStorage = installArtifactStorageHttp(context);
    const owner = await seedMember();
    const { artifactId } = await uploadPrivateFileArtifact(owner);
    const ownerHeaders = signIn(owner);
    const visibility = await accept(
      accessClient.getVisibility({
        headers: ownerHeaders,
        params: { artifactId },
      }),
      [200],
    );
    const params = { artifactId: visibility.body.artifactId };
    const opened = await accept(
      accessClient.getEditableContent({
        headers: ownerHeaders,
        params,
        query: {},
      }),
      [200],
    );
    if (opened.body.kind !== "file") {
      throw new Error("Expected editable file artifact");
    }

    const sha256 = "a".repeat(64);
    const exactLimit = MAX_SINGLE_PUT_UPLOAD_BYTES;
    const accepted = await accept(
      accessClient.prepareContentEdit({
        headers: ownerHeaders,
        params,
        body: {
          baseRevision: opened.body.revision,
          content: {
            kind: "file",
            size: exactLimit,
            sha256,
          },
        },
      }),
      [200],
    );
    const [upload] = accepted.body.uploads;
    if (!upload) {
      throw new Error("Expected a replacement upload grant");
    }
    const grant = artifactStorage.signedPuts.find((entry) => {
      return entry.url === upload.url;
    });
    expect(grant?.contentLength).toBe(exactLimit);

    const signedCountBeforeReject = artifactStorage.signedPuts.length;
    const rejected = await accept(
      accessClient.prepareContentEdit({
        headers: ownerHeaders,
        params,
        body: {
          baseRevision: opened.body.revision,
          content: {
            kind: "file",
            size: exactLimit + 1,
            sha256,
          },
        },
      }),
      [400],
    );
    expect(rejected.body.error.message).toContain("5115 MiB");
    expect(artifactStorage.signedPuts).toHaveLength(signedCountBeforeReject);
  });
});
