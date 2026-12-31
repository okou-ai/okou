import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  GetObjectCommand,
  HeadObjectCommand,
  ListObjectsV2Command,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { uploadHostedTextFiles } from "./helpers/api-bdd-host-files";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const host = createHostBddApi(context);
const SESSION_HEADERS = Object.freeze({
  authorization: "Bearer clerk-session",
});

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function stringField(
  record: Readonly<Record<string, unknown>>,
  key: string,
): string | undefined {
  const value = record[key];
  return typeof value === "string" ? value : undefined;
}

function artifactReferenceFromUrl(href: string): string {
  const segments = new URL(href).pathname.split("/").filter(Boolean);
  if (segments.length !== 2 || segments[0] !== "artifacts" || !segments[1]) {
    throw new Error(`Expected artifact reference URL, received ${href}`);
  }
  return segments[1];
}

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
      name: "Downloads Test Workspace",
      slug: "downloads-test-workspace",
    });
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: [
        {
          id: `mem_${actor.userId}_${orgId}`,
          role: actor.orgRole ?? "org:member",
          organization: { id: orgId, name: "Downloads Test Workspace" },
          publicUserData: { userId: actor.userId },
        },
      ],
    });
  }
  return SESSION_HEADERS;
}

interface SignedEntry {
  readonly bucket: string;
  readonly key: string;
  readonly disposition: string | undefined;
  readonly cacheControl: string | undefined;
}

function installSignedObjectStorage() {
  const objects = new Map<
    string,
    {
      readonly body: Buffer;
      readonly contentType?: string;
      readonly metadata?: Readonly<Record<string, string>>;
    }
  >();
  const signedByUrl = new Map<string, SignedEntry>();
  const objectKey = (bucket: string, key: string) => {
    return `${bucket}/${key}`;
  };

  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, command: unknown) => {
      const cmdRecord = isRecord(command) ? command : {};
      const input = isRecord(cmdRecord.input) ? cmdRecord.input : {};
      const bucket = stringField(input, "Bucket") ?? "";
      const key = stringField(input, "Key") ?? "";
      const disposition = stringField(input, "ResponseContentDisposition");
      const cacheControl = stringField(input, "ResponseCacheControl");
      const url = new URL(`https://r2.example.test/${bucket}/${key}`);
      url.searchParams.set("n", String(signedByUrl.size));
      if (disposition !== undefined) {
        url.searchParams.set("response-content-disposition", disposition);
      }
      if (cacheControl !== undefined) {
        url.searchParams.set("response-cache-control", cacheControl);
      }
      const href = url.toString();
      signedByUrl.set(href, { bucket, key, disposition, cacheControl });
      return Promise.resolve(href);
    },
  );

  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const cmdRecord = isRecord(command) ? command : {};
    const input = isRecord(cmdRecord.input) ? cmdRecord.input : {};
    const bucket = stringField(input, "Bucket") ?? "";
    const key = stringField(input, "Key") ?? "";
    const stored = objects.get(objectKey(bucket, key));

    if (command instanceof PutObjectCommand) {
      const rawBody = input.Body;
      const body = Buffer.isBuffer(rawBody)
        ? rawBody
        : typeof rawBody === "string"
          ? Buffer.from(rawBody)
          : rawBody instanceof Uint8Array
            ? Buffer.from(rawBody)
            : Buffer.alloc(0);
      objects.set(objectKey(bucket, key), {
        body,
        contentType: stringField(input, "ContentType"),
      });
      return Promise.resolve({ ETag: '"put"' });
    }
    if (command instanceof HeadObjectCommand) {
      if (!stored) {
        return Promise.reject(
          Object.assign(new Error("Not found"), {
            name: "NotFound",
            Code: "NotFound",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        ContentLength: stored.body.byteLength,
        ContentType: stored.contentType,
        LastModified: nowDate(),
        Metadata: stored.metadata ?? {},
        ETag: '"head"',
      });
    }
    if (command instanceof GetObjectCommand) {
      if (!stored) {
        return Promise.reject(
          Object.assign(new Error("NoSuchKey"), {
            name: "NoSuchKey",
            Code: "NoSuchKey",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        Body: Readable.from([stored.body]),
        ContentLength: stored.body.byteLength,
        ContentType: stored.contentType,
        ETag: '"get"',
      });
    }
    if (command instanceof ListObjectsV2Command) {
      return Promise.resolve({ Contents: [], IsTruncated: false });
    }
    return Promise.resolve({});
  });

  server.use(
    http.get("https://r2.example.test/*", ({ request }) => {
      const entry = signedByUrl.get(request.url);
      const stored = entry
        ? objects.get(objectKey(entry.bucket, entry.key))
        : undefined;
      if (!stored) {
        return new HttpResponse(null, { status: 404 });
      }
      const responseHeaders: Record<string, string> = {};
      if (stored.contentType) {
        responseHeaders["content-type"] = stored.contentType;
      }
      if (entry?.disposition) {
        responseHeaders["content-disposition"] = entry.disposition;
      }
      if (entry?.cacheControl) {
        responseHeaders["cache-control"] = entry.cacheControl;
      }
      return new HttpResponse(new Uint8Array(stored.body), {
        status: 200,
        headers: responseHeaders,
      });
    }),
  );

  return {
    upload(
      uploadUrl: string,
      body: Buffer,
      contentType: string,
      uploadHeaders: Readonly<Record<string, string>> = {},
    ) {
      const target = signedByUrl.get(uploadUrl);
      if (!target) {
        throw new Error(`Unknown upload URL ${uploadUrl}`);
      }
      objects.set(objectKey(target.bucket, target.key), {
        body,
        contentType,
        metadata: Object.fromEntries(
          Object.entries(uploadHeaders).map(([name, value]) => {
            return [name.replace(/^x-amz-meta-/u, ""), value];
          }),
        ),
      });
    },
    signed(url: string): SignedEntry {
      const entry = signedByUrl.get(url);
      if (!entry) {
        throw new Error(`Unknown signed URL ${url}`);
      }
      return entry;
    },
  };
}

function siteFile(path: string, content: string) {
  return {
    path,
    size: Buffer.byteLength(content),
    sha256: createHash("sha256").update(content).digest("hex"),
    contentType: "text/html; charset=utf-8",
  };
}

describe("artifact downloads", () => {
  it.each([
    ["report.pdf", "application/pdf"],
    [
      "review.pptx",
      "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ],
  ])(
    "keeps the %s download filename independent of its extensionless display title",
    async (filename, contentType) => {
      const storage = installSignedObjectStorage();
      const owner = bdd.user();
      await publicPlanLifecycle(context, owner, "pro").update("active");
      const headers = signIn(owner);
      const uploads = setupApp({
        context,
        routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
      })(uploadsContract);
      const references = setupApp({
        context,
        routes: artifactReferenceRoutes,
      })(artifactReferencesContract);
      const bytes = Buffer.from("download metadata test");
      const prepared = await accept(
        uploads.prepare({
          headers,
          body: {
            filename,
            contentType,
            size: bytes.length,
            purpose: "artifact",
          },
        }),
        [200],
      );
      if (!("uploadUrl" in prepared.body)) {
        throw new Error("Expected a single upload");
      }
      storage.upload(
        prepared.body.uploadUrl,
        bytes,
        contentType,
        prepared.body.uploadHeaders,
      );
      const title = "Quarterly review";
      const completed = await accept(
        uploads.complete({ headers, body: { id: prepared.body.id, title } }),
        [200],
      );
      const reference = artifactReferenceFromUrl(completed.body.url);
      const resolved = await accept(
        references.resolve({ headers, params: { reference } }),
        [200],
      );
      expect(resolved.body).toMatchObject({
        title,
        filename,
        contentType,
      });
      expect(storage.signed(resolved.body.downloadUrl).disposition).toBe(
        `attachment; filename*=UTF-8''${filename}`,
      );
    },
  );

  it("artifact-downloads-007 lets an outsider list a public site's files for cloning", async () => {
    host.captureHostedSitesS3();
    const owner = bdd.user();
    const outsider = bdd.user({ orgId: null });
    const bodies = {
      "/index.html": "<h1>Home</h1>",
      "/about.html": "<h1>About</h1>",
      "/notes.html": "<p>Release notes</p>",
      "/docs/guide.html": "<h1>Guide</h1>",
      "/docs/faq.html": "<p>Questions</p>",
    };
    const files = Object.entries(bodies).map(([path, body]) => {
      return siteFile(path, body);
    });
    const prepared = await host.prepareHostedSite(owner, {
      site: `site-${randomUUID().slice(0, 8)}`,
      title: "Public handbook",
      visibility: "public",
      artifactKind: "hosted-site",
      spaFallback: false,
      files,
    });
    await uploadHostedTextFiles(prepared, bodies);
    await host.completeHostedSite(owner, prepared.deploymentId);

    const deploymentSlug = `dpl-${prepared.deploymentId}`;
    for (const slug of [prepared.publicSlug, deploymentSlug]) {
      const listed = await host.readHostedSiteFiles(outsider, slug);
      expect(listed.deploymentId).toBe(prepared.deploymentId);
      expect(listed.fileCount).toBe(5);
      expect(listed.size).toBe(
        files.reduce((total, file) => {
          return total + file.size;
        }, 0),
      );
      expect(
        listed.files.map((file) => {
          return file.path;
        }),
      ).toStrictEqual(
        expect.arrayContaining(
          files.map((file) => {
            return file.path;
          }),
        ),
      );
      for (const file of listed.files) {
        const url = new URL(file.downloadUrl);
        expect(url.hostname).toBe(`${deploymentSlug}.okou.app`);
        expect(url.pathname.startsWith("/.okou/download/")).toBeTruthy();
        expect(url.searchParams.get("path")).toBe(file.path);
      }
    }
  });

  it(
    "artifact-downloads-003 separates report.html preview URLs from attachment-bearing download credentials across owner, org, and public visibility",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const storage = installSignedObjectStorage();
      const owner = bdd.user();
      const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
      await publicPlanLifecycle(context, owner, "pro").update("active");
      if (!owner.orgId) {
        throw new Error("Expected owner workspace");
      }
      await createStore().set(
        seedOrgMembership$,
        {
          orgId: owner.orgId,
          userId: peer.userId,
          role: "member",
          name: "Downloads Test Workspace",
        },
        context.signal,
      );

      const uploadsClient = setupApp({
        context,
        routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
      })(uploadsContract);
      const referencesClient = setupApp({
        context,
        routes: artifactReferenceRoutes,
      })(artifactReferencesContract);
      const downloadsClient = setupApp({
        context,
        routes: artifactDownloadRoutes,
      })(artifactDownloadsContract);
      const accessClient = setupApp({
        context,
        routes: artifactAccessRoutes,
      })(artifactAccessContract);

      const htmlBody = Buffer.from(
        "<!doctype html><html><body><h1>Quarterly Report</h1></body></html>",
      );
      const prepared = await accept(
        uploadsClient.prepare({
          headers: signIn(owner),
          body: {
            filename: "report.html",
            contentType: "text/html",
            size: htmlBody.byteLength,
            purpose: "artifact",
          },
        }),
        [200],
      );
      if (!("uploadUrl" in prepared.body)) {
        throw new Error("Expected a signed upload URL for report.html");
      }
      storage.upload(
        prepared.body.uploadUrl,
        htmlBody,
        "text/html",
        prepared.body.uploadHeaders,
      );
      const completed = await accept(
        uploadsClient.complete({
          headers: signIn(owner),
          body: { id: prepared.body.id },
        }),
        [200],
      );
      const reference = artifactReferenceFromUrl(completed.body.url);

      const expectedDisposition = "attachment; filename*=UTF-8''report.html";
      const expectedCacheControl = "private, no-store";

      const ownerInitial = await accept(
        referencesClient.resolve({
          headers: signIn(owner),
          params: { reference },
        }),
        [200],
      );
      const canonical = storage.signed(ownerInitial.body.url);
      expect(canonical.disposition).toBeUndefined();
      expect(storage.signed(ownerInitial.body.downloadUrl)).toStrictEqual({
        bucket: canonical.bucket,
        key: canonical.key,
        disposition: expectedDisposition,
        cacheControl: expectedCacheControl,
      });

      const native = await accept(
        downloadsClient.attachment({
          params: { reference },
          extraHeaders: { cookie: "__session=clerk-session" },
        }),
        [302],
      );
      expect(native.headers.get("cache-control")).toBe(expectedCacheControl);
      expect(native.headers.get("referrer-policy")).toBe("no-referrer");
      expect(storage.signed(native.headers.get("location")!)).toStrictEqual({
        bucket: canonical.bucket,
        key: canonical.key,
        disposition: expectedDisposition,
        cacheControl: expectedCacheControl,
      });
      const resume = await accept(
        downloadsClient.attachment({ params: { reference } }),
        [302],
      );
      expect(new URL(resume.headers.get("location")!).pathname).toBe(
        "/downloads/artifact/" + reference,
      );
      signIn(peer);
      await accept(
        downloadsClient.attachment({
          params: { reference },
          extraHeaders: { cookie: "__session=clerk-session" },
        }),
        [404],
      );

      const ownerArtifact = await accept(
        referencesClient.ownerArtifact({
          headers: signIn(owner),
          params: { reference },
        }),
        [200],
      );
      const artifactId = ownerArtifact.body.artifactId;

      const orgUpdated = await accept(
        accessClient.updateVisibility({
          headers: signIn(owner),
          params: { artifactId },
          body: { visibility: "organization" },
        }),
        [200],
      );
      const orgRef = artifactReferenceFromUrl(
        orgUpdated.body.shareUrl ?? completed.body.url,
      );

      const peerDownload = await accept(
        downloadsClient.download({
          headers: signIn(peer),
          params: { reference: orgRef },
        }),
        [200],
      );
      expect(peerDownload.body.kind).toBe("file");
      if (peerDownload.body.kind !== "file") {
        throw new Error("Expected a file download response");
      }
      expect(storage.signed(peerDownload.body.url)).toStrictEqual({
        bucket: canonical.bucket,
        key: canonical.key,
        disposition: expectedDisposition,
        cacheControl: expectedCacheControl,
      });

      const [ownerOrgResolved, peerOrgResolved] = [
        await accept(
          referencesClient.resolve({
            headers: signIn(owner),
            params: { reference: orgRef },
          }),
          [200],
        ),
        await accept(
          referencesClient.resolve({
            headers: signIn(peer),
            params: { reference: orgRef },
          }),
          [200],
        ),
      ];
      for (const resolved of [ownerOrgResolved.body, peerOrgResolved.body]) {
        const previewSigned = storage.signed(resolved.url);
        expect(previewSigned.bucket).toBe(canonical.bucket);
        expect(previewSigned.key).toBe(canonical.key);
        expect(previewSigned.disposition).toBeUndefined();
        expect(storage.signed(resolved.downloadUrl)).toStrictEqual({
          bucket: canonical.bucket,
          key: canonical.key,
          disposition: expectedDisposition,
          cacheControl: expectedCacheControl,
        });
      }

      const publicUpdated = await accept(
        accessClient.updateVisibility({
          headers: signIn(owner),
          params: { artifactId },
          body: { visibility: "public" },
        }),
        [200],
      );
      const publicRef = artifactReferenceFromUrl(
        publicUpdated.body.shareUrl ?? completed.body.url,
      );

      const publicResolved = await accept(
        referencesClient.publicUrl({
          params: { reference: publicRef },
        }),
        [200],
      );
      const publicPreview = storage.signed(publicResolved.body.url);
      expect(publicPreview.bucket).toBe(canonical.bucket);
      expect(publicPreview.key).toBe(canonical.key);
      expect(publicPreview.disposition).toBeUndefined();
      expect(storage.signed(publicResolved.body.downloadUrl)).toStrictEqual({
        bucket: canonical.bucket,
        key: canonical.key,
        disposition: expectedDisposition,
        cacheControl: expectedCacheControl,
      });

      const downloaded = await fetch(publicResolved.body.downloadUrl);
      expect(downloaded.status).toBe(200);
      expect(downloaded.headers.get("content-disposition")).toBe(
        expectedDisposition,
      );
      expect(downloaded.headers.get("cache-control")).toBe(
        expectedCacheControl,
      );
      await expect(downloaded.text()).resolves.toBe(htmlBody.toString("utf8"));

      await accept(
        accessClient.updateVisibility({
          headers: signIn(owner),
          params: { artifactId },
          body: { visibility: "private" },
        }),
        [200],
      );
      await accept(
        referencesClient.publicUrl({
          params: { reference: publicRef },
        }),
        [404],
      );
    },
  );
});
