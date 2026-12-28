import { createHash, randomUUID } from "node:crypto";
import { channel } from "node:diagnostics_channel";
import { onTestFinished } from "vitest";
import { workerHost } from "../../../__tests__/worker-host";
import { Readable } from "node:stream";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";

import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { env } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactFavoritesRoutes } from "../artifact-favorites";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsMultipartRoutes } from "../uploads-multipart";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webFileUrlRoutes } from "../web-file-url";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const reportBytes = Buffer.from("<p>report</p>");

interface Actor {
  readonly userId: string;
  readonly orgId: string | null;
}

interface StorageOperation {
  readonly name: string;
  readonly bucket: unknown;
  readonly key: unknown;
}

interface StoredObject {
  readonly body: Buffer;
  readonly size?: number;
  readonly contentType?: string;
  readonly metadata?: Record<string, string>;
}

function member(orgId: string | null = `org_${randomUUID()}`): Actor {
  return { userId: `user_${randomUUID()}`, orgId };
}

function as(actor: Actor | null) {
  if (actor) {
    createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  } else {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
  }
  const app = (routes: Parameters<typeof setupApp>[0]["routes"]) => {
    return setupApp({ context, routes });
  };
  return {
    uploads: app([
      ...uploadsPrepareRoutes,
      ...uploadsCompleteRoutes,
      ...uploadsMultipartRoutes,
    ])(uploadsContract),
    files: app(webFileUrlRoutes)(webFilesContract),
    access: app(artifactAccessRoutes)(artifactAccessContract),
    catalog: app(artifactCatalogRoutes)(artifactCatalogContract),
    favorites: app(artifactFavoritesRoutes)(artifactFavoritesContract),
    references: app(artifactReferenceRoutes)(artifactReferencesContract),
  };
}

function notFoundError(): Error {
  return Object.assign(new Error("Not found"), {
    name: "NotFound",
    $metadata: { httpStatusCode: 404 },
  });
}

/** In-memory R2: presigned PUT URLs name the object the browser writes. */
function installStorage(options: { readonly multipartParts?: number } = {}) {
  const objects = new Map<string, StoredObject>();
  const operations: StorageOperation[] = [];
  const signed: {
    url: string;
    operation: string;
    bucket: string;
    key: string;
    expiresIn: number;
    cacheControl: unknown;
  }[] = [];
  const objectKey = (bucket: unknown, key: unknown) => {
    return `${String(bucket)}/${String(key)}`;
  };

  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, command: unknown, signing: unknown) => {
      const { constructor, input } = command as {
        readonly constructor: { readonly name: string };
        readonly input: {
          readonly Bucket: string;
          readonly Key: string;
          readonly ResponseCacheControl?: unknown;
        };
      };
      const expiresIn =
        (signing as { readonly expiresIn?: number } | undefined)?.expiresIn ??
        0;
      const url = new URL(
        `https://r2.example.com/${input.Bucket}/${input.Key}`,
      );
      url.searchParams.set("op", constructor.name);
      url.searchParams.set("X-Amz-Expires", String(expiresIn));
      url.searchParams.set("n", String(signed.length));
      signed.push({
        url: url.toString(),
        operation: constructor.name,
        bucket: input.Bucket,
        key: input.Key,
        expiresIn,
        cacheControl: input.ResponseCacheControl,
      });
      return Promise.resolve(url.toString());
    },
  );

  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const { constructor, input } = command as {
      readonly constructor: { readonly name: string };
      readonly input: Record<string, unknown>;
    };
    const name = constructor.name;
    operations.push({ name, bucket: input.Bucket, key: input.Key });
    const id = objectKey(input.Bucket, input.Key);
    const stored = objects.get(id);
    switch (name) {
      case "PutObjectCommand": {
        if (input.IfNoneMatch === "*" && stored) {
          return Promise.reject(
            Object.assign(new Error("Object exists"), {
              name: "PreconditionFailed",
            }),
          );
        }
        objects.set(id, {
          body: Buffer.from(input.Body as string | Uint8Array),
          contentType: input.ContentType as string | undefined,
        });
        return Promise.resolve({ ETag: '"put"' });
      }
      case "GetObjectCommand": {
        if (!stored) {
          return Promise.reject(
            Object.assign(new Error("Missing"), { name: "NoSuchKey" }),
          );
        }
        return Promise.resolve({
          Body: Readable.from([stored.body]),
          ContentLength: stored.body.byteLength,
          ContentType: stored.contentType,
          ETag: `"${createHash("sha256").update(stored.body).digest("hex")}"`,
        });
      }
      case "HeadObjectCommand": {
        if (!stored) {
          return Promise.reject(notFoundError());
        }
        return Promise.resolve({
          ContentLength: stored.size ?? stored.body.byteLength,
          ContentType: stored.contentType,
          LastModified: new Date("2026-01-01T00:00:00.000Z"),
          Metadata: stored.metadata ?? {},
          ETag: `"${createHash("sha256").update(stored.body).digest("hex")}"`,
        });
      }
      case "CreateMultipartUploadCommand": {
        return Promise.resolve({ UploadId: "upload-1" });
      }
      case "ListPartsCommand": {
        return Promise.resolve({
          Parts: Array.from(
            { length: options.multipartParts ?? 0 },
            (_, index) => {
              return { PartNumber: index + 1, ETag: `"etag-${index + 1}"` };
            },
          ),
        });
      }
      case "CompleteMultipartUploadCommand": {
        objects.set(id, {
          body: Buffer.alloc(0),
          size: 6 * 1024 * 1024,
          contentType: "text/html",
        });
        return Promise.resolve({});
      }
      case "ListObjectsV2Command": {
        const prefix = `${String(input.Bucket)}/${String(input.Prefix)}`;
        return Promise.resolve({
          Contents: [...objects]
            .filter(([stored]) => {
              return stored.startsWith(prefix);
            })
            .map(([stored, object]) => {
              return {
                Key: stored.slice(String(input.Bucket).length + 1),
                Size: object.body.byteLength,
                LastModified: new Date("2026-01-01T00:00:00.000Z"),
              };
            }),
        });
      }
      default: {
        return Promise.resolve({});
      }
    }
  });

  return {
    operations,
    signed,
    /** The browser PUTs bytes to a presigned upload URL. */
    upload(
      uploadUrl: string,
      body: Buffer,
      contentType: string,
      uploadHeaders: Readonly<Record<string, string>> = {},
    ) {
      const target = signed.find((entry) => {
        return entry.url === uploadUrl;
      });
      if (!target) {
        throw new Error(`Unknown upload URL ${uploadUrl}`);
      }
      const metadata = Object.fromEntries(
        Object.entries(uploadHeaders).map(([name, value]) => {
          return [name.replace(/^x-amz-meta-/, ""), value];
        }),
      );
      objects.set(objectKey(target.bucket, target.key), {
        body,
        contentType,
        metadata,
      });
    },
  };
}

type Storage = ReturnType<typeof installStorage>;
type Api = ReturnType<typeof as>;

async function prepareReport(
  api: Api,
  options: { readonly purpose?: "artifact" } = {},
) {
  const prepared = await accept(
    api.uploads.prepare({
      headers,
      body: {
        filename: "report.html",
        contentType: "text/html",
        size: reportBytes.byteLength,
        ...options,
      },
    }),
    [200],
  );
  if ("multipart" in prepared.body) {
    throw new Error("Expected a single-part upload");
  }
  return prepared.body;
}

async function uploadedReport(
  api: Api,
  storage: Storage,
  options: { readonly purpose?: "artifact" } = {},
) {
  const prepared = await prepareReport(api, options);
  storage.upload(
    prepared.uploadUrl,
    reportBytes,
    "text/html",
    prepared.uploadHeaders,
  );
  return prepared;
}

async function prepareMultipartReport(api: Api) {
  const prepared = await accept(
    api.uploads.prepare({
      headers,
      body: {
        filename: "report.html",
        contentType: "text/html",
        size: 6 * 1024 * 1024,
        multipart: true,
      },
    }),
    [200],
  );
  if (!("multipart" in prepared.body)) {
    throw new Error("Expected a multipart upload");
  }
  return prepared.body;
}

const privateHtmlUrl = /\/artifacts\/[A-Za-z0-9_-]{10}\.html$/;
const privatePngUrl = /\/artifacts\/[A-Za-z0-9_-]{10}\.png$/;

describe("private artifact uploads", () => {
  it("private-artifact-uploads-002 keeps one downloadable catalog artifact after concurrent completion and replay", async () => {
    const storage = installStorage();
    const api = as(member());
    const prepared = await uploadedReport(api, storage, {
      purpose: "artifact",
    });

    const [first, second] = await Promise.all([
      accept(
        api.uploads.complete({ headers, body: { id: prepared.id } }),
        [200],
      ),
      accept(
        api.uploads.complete({ headers, body: { id: prepared.id } }),
        [200],
      ),
    ]);
    const listed = await accept(
      api.catalog.list({ headers, query: {} }),
      [200],
    );
    await accept(
      api.uploads.complete({ headers, body: { id: prepared.id } }),
      [200],
    );
    const relisted = await accept(
      api.catalog.list({ headers, query: {} }),
      [200],
    );

    for (const completion of [first, second]) {
      expect(completion.body).toMatchObject({
        id: prepared.id,
        url: prepared.url,
        size: 13,
      });
    }
    expect(listed.body.artifacts).toHaveLength(1);
    const [artifact] = listed.body.artifacts;
    expect(artifact).toMatchObject({ kind: "file" });
    expect(relisted.body.artifacts).toStrictEqual([
      expect.objectContaining({
        id: artifact!.id,
        createdAt: artifact!.createdAt,
      }),
    ]);

    const detail = await accept(
      api.catalog.get({ headers, params: { artifactId: artifact!.id } }),
      [200],
    );
    expect(detail.body).toMatchObject({
      kind: "file",
      file: { id: prepared.id, url: prepared.url, size: 13 },
    });
    const fileUrl = await accept(
      api.files.fileUrl({ headers, query: { file_id: prepared.id } }),
      [200],
    );
    expect(fileUrl.body.downloadUrl).toMatch(/^https:\/\//);
  });

  it("private-artifact-uploads-003 publishes only verified private bytes after a missing storage response and replay", async () => {
    const storage = installStorage();
    const api = as(member());
    const prepared = await prepareReport(api, { purpose: "artifact" });

    const missing = await accept(
      api.uploads.complete({ headers, body: { id: prepared.id } }),
      [404],
    );
    const before = await accept(
      api.catalog.list({ headers, query: {} }),
      [200],
    );
    storage.upload(prepared.uploadUrl, reportBytes, "text/html");
    await accept(
      api.uploads.complete({ headers, body: { id: prepared.id } }),
      [200],
    );
    const after = await accept(api.catalog.list({ headers, query: {} }), [200]);

    expect(missing.status).toBe(404);
    expect(before.body.artifacts).toStrictEqual([]);
    expect(after.body.artifacts).toStrictEqual([
      expect.objectContaining({ kind: "file", title: "report.html" }),
    ]);
  });

  it("private-artifact-uploads-005 keeps a guarded upload private through completion", async () => {
    const storage = installStorage();
    const api = as(member());

    const prepared = await accept(
      api.uploads.preparePrivate({
        headers,
        body: {
          filename: "report.html",
          contentType: "text/html",
          size: reportBytes.byteLength,
        },
      }),
      [200],
    );
    if ("multipart" in prepared.body) {
      throw new Error("Expected a single-part upload");
    }
    storage.upload(prepared.body.uploadUrl, reportBytes, "text/html");
    const completed = await accept(
      api.uploads.complete({ headers, body: { id: prepared.body.id } }),
      [200],
    );
    const fileUrl = await accept(
      api.files.fileUrl({ headers, query: { file_id: prepared.body.id } }),
      [200],
    );

    expect(prepared.body.url).toMatch(privateHtmlUrl);
    expect(completed.body.url).toBe(prepared.body.url);
    expect(fileUrl.body.publicUrl).toBeNull();
  });

  it("private-artifact-uploads-008 makes attachments and outputs private by default", async () => {
    installStorage();
    const api = as(member());
    const extraHeaders = { origin: env("APP_URL") };

    const attachment = await accept(
      api.uploads.prepare({
        headers,
        extraHeaders,
        body: { filename: "photo.png", contentType: "image/png", size: 10 },
      }),
      [200],
    );
    const output = await accept(
      api.uploads.prepare({
        headers,
        extraHeaders,
        body: {
          filename: "report.html",
          contentType: "text/html",
          size: 13,
          purpose: "artifact",
        },
      }),
      [200],
    );

    expect(attachment.body.url).toMatch(privatePngUrl);
    expect(output.body.url).toMatch(privateHtmlUrl);
    for (const url of [attachment.body.url, output.body.url]) {
      expect(new URL(url).origin).toBe(new URL(env("APP_URL")).origin);
    }
  });

  it("private-artifact-uploads-010 enforces owner and organization for complete and multipart operations", async () => {
    const storage = installStorage();
    const owner = member();
    const ownerApi = as(owner);
    const prepared = await uploadedReport(ownerApi, storage);
    const completed = await accept(
      ownerApi.uploads.complete({ headers, body: { id: prepared.id } }),
      [200],
    );
    const ownerFile = await accept(
      ownerApi.files.fileUrl({ headers, query: { file_id: prepared.id } }),
      [200],
    );
    expect(completed.body.url).toBe(prepared.url);
    expect(ownerFile.body.publicUrl).toBeNull();

    const multipartBody = {
      id: prepared.id,
      filename: "report.html",
      uploadId: "upload-1",
    };
    for (const other of [
      member(owner.orgId),
      { userId: owner.userId, orgId: `org_${randomUUID()}` },
    ]) {
      const api = as(other);
      const fileUrl = await accept(
        api.files.fileUrl({ headers, query: { file_id: prepared.id } }),
        [404],
      );
      expect(fileUrl.body.error.code).toBe("NOT_FOUND");
      await accept(
        api.uploads.complete({ headers, body: { id: prepared.id } }),
        [404],
      );
      await accept(
        api.uploads.completeMultipart({
          headers,
          body: { ...multipartBody, partCount: 1 },
        }),
        [404],
      );
      await accept(
        api.uploads.abortMultipart({ headers, body: multipartBody }),
        [404],
      );
    }

    const orgless = as({ userId: owner.userId, orgId: null });
    await accept(
      orgless.files.fileUrl({ headers, query: { file_id: prepared.id } }),
      [404],
    );
    const anonymous = as(null);
    await accept(
      anonymous.files.fileUrl({ headers: {}, query: { file_id: prepared.id } }),
      [401],
    );
  });

  it("private-artifact-uploads-015 completes multipart uploads in their recorded bucket", async () => {
    const storage = installStorage({ multipartParts: 2 });
    const api = as(member());
    const prepared = await prepareMultipartReport(api);

    const completed = await accept(
      api.uploads.completeMultipart({
        headers,
        body: {
          id: prepared.id,
          filename: "report.html",
          uploadId: prepared.multipart.uploadId,
          partCount: 2,
        },
      }),
      [200],
    );

    expect(prepared.multipart.uploadId).toBe("upload-1");
    expect(
      prepared.multipart.parts.map((part) => {
        return part.partNumber;
      }),
    ).toStrictEqual([1, 2]);
    expect(completed.body.url).toBe(prepared.url);
    const objectOperations = storage.operations.filter((operation) => {
      return !String(operation.key).startsWith("artifact-references/");
    });
    expect(objectOperations.length).toBeGreaterThan(0);
    for (const operation of objectOperations) {
      expect(operation).toMatchObject({
        bucket: env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME"),
        key: `private-artifacts/${prepared.id}/report.html`,
      });
    }
    expect(
      objectOperations.filter((operation) => {
        return operation.name === "CompleteMultipartUploadCommand";
      }),
    ).toHaveLength(1);
  });

  it("private-artifact-uploads-016 aborts multipart uploads in their recorded bucket", async () => {
    const storage = installStorage({ multipartParts: 2 });
    const api = as(member());
    const prepared = await prepareMultipartReport(api);

    const aborted = await accept(
      api.uploads.abortMultipart({
        headers,
        body: {
          id: prepared.id,
          filename: "report.html",
          uploadId: prepared.multipart.uploadId,
        },
      }),
      [200],
    );

    expect(prepared.multipart.uploadId).toBe("upload-1");
    expect(
      prepared.multipart.parts.map((part) => {
        return part.partNumber;
      }),
    ).toStrictEqual([1, 2]);
    expect(aborted.body).toStrictEqual({ id: prepared.id });
    const objectOperations = storage.operations.filter((operation) => {
      return !String(operation.key).startsWith("artifact-references/");
    });
    for (const operation of objectOperations) {
      expect(operation).toMatchObject({
        bucket: env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME"),
        key: `private-artifacts/${prepared.id}/report.html`,
      });
    }
    expect(
      objectOperations.filter((operation) => {
        return operation.name === "AbortMultipartUploadCommand";
      }),
    ).toHaveLength(1);
  });

  it("private-artifact-uploads-006 keeps an organization-less upload publicly readable", async () => {
    const storage = installStorage();
    const api = as(member(null));
    const prepared = await uploadedReport(api, storage);

    await accept(
      api.uploads.complete({ headers, body: { id: prepared.id } }),
      [200],
    );
    const fileUrl = await accept(
      api.files.fileUrl({ headers, query: { file_id: prepared.id } }),
      [200],
    );

    expect(fileUrl.body.publicUrl).toBe(prepared.url);
  });

  it("private-artifact-uploads-009 returns stable owner references and refreshes signed private download URLs", async () => {
    const storage = installStorage();
    const api = as(member());
    const twoDaysMs = 172_800 * 1000;
    const issuedAt = Date.UTC(2026, 0, 2, 3, 4, 5, 678);
    const issuedSecond = Math.floor(issuedAt / 1000) * 1000;
    mockNow(issuedAt);
    const prepared = await accept(
      api.uploads.prepare({
        headers,
        extraHeaders: { origin: env("APP_URL") },
        body: {
          filename: "report.html",
          contentType: "text/html",
          size: reportBytes.byteLength,
        },
      }),
      [200],
    );
    if ("multipart" in prepared.body) {
      throw new Error("Expected a single-part upload");
    }
    const { id, uploadUrl, url } = prepared.body;
    expect(
      storage.signed.find((entry) => {
        return entry.url === uploadUrl;
      }),
    ).toMatchObject({
      bucket: env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME"),
      key: `private-artifacts/${id}/report.html`,
      expiresIn: 172_800,
    });
    storage.upload(uploadUrl, reportBytes, "text/html");

    const completed = await accept(
      api.uploads.complete({ headers, body: { id } }),
      [200],
    );
    expect(completed.body).toStrictEqual({
      id,
      url,
      filename: "report.html",
      contentType: "text/html",
      size: 13,
    });

    const first = await accept(
      api.files.fileUrl({ headers, query: { file_id: id } }),
      [200],
    );
    expect(first.headers.get("cache-control")).toBe("private, no-store");
    expect(first.body).toMatchObject({
      publicUrl: null,
      previewImageUrl: null,
      expiresAt: new Date(issuedSecond + twoDaysMs).toISOString(),
    });
    expect(first.body.url).toMatch(/^https:\/\//);
    expect(
      storage.signed.find((entry) => {
        return entry.url === first.body.url;
      }),
    ).toMatchObject({
      bucket: env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME"),
      key: `private-artifacts/${id}/report.html`,
      cacheControl: "private, max-age=31536000, must-revalidate",
    });

    const reference = new URL(url).pathname.split("/").at(-1) ?? "";
    const resolved = await accept(
      api.references.read({ headers, params: { reference } }),
      [200],
    );
    expect(resolved.body.url).toBe(first.body.url);

    const resolvedReference = await accept(
      api.references.resolve({ headers, params: { reference }, query: {} }),
      [200],
    );
    expect(resolvedReference.body).toMatchObject({
      url: first.body.url,
      filename: "report.html",
      contentType: "text/html",
      sizeBytes: reportBytes.byteLength,
    });

    const repeat = await accept(
      api.files.fileUrl({ headers, query: { file_id: id } }),
      [200],
    );
    expect(repeat.body.url).toBe(first.body.url);
    expect(repeat.body.expiresAt).toBe(first.body.expiresAt);
    expect(repeat.body.downloadUrl).not.toBe(first.body.downloadUrl);

    const nearExpiry = issuedSecond + twoDaysMs - 30 * 60 * 1000 + 250;
    mockNow(nearExpiry);
    const refreshed = await accept(
      api.files.fileUrl({ headers, query: { file_id: id } }),
      [200],
    );
    expect(refreshed.body.url).not.toBe(first.body.url);
    expect(refreshed.body.expiresAt).toBe(
      new Date(Math.floor(nearExpiry / 1000) * 1000 + twoDaysMs).toISOString(),
    );
  });
});

function posterWorker() {
  const eventName = "okou.video.poster.v1";
  const events: unknown[] = [];
  const capture = (message: unknown) => {
    events.push(message);
  };
  const uploads = channel(eventName);
  uploads.subscribe(capture);
  onTestFinished(() => {
    uploads.unsubscribe(capture);
  });
  const frames: string[] = [];
  const host = workerHost({
    media: {
      input(body) {
        return {
          transform({ width }) {
            return {
              output({ mode, time, format }) {
                return {
                  async response() {
                    const video = await new Response(body).text();
                    frames.push(video);
                    if (video === "unsupported") {
                      throw new Error("Unsupported codec");
                    }
                    expect({ width, mode, time, format }).toStrictEqual({
                      width: 640,
                      mode: "frame",
                      time: "1s",
                      format: "jpg",
                    });
                    return new Response(new Uint8Array([255, 216, 255, 217]), {
                      headers: { "content-type": "image/jpeg" },
                    });
                  },
                };
              },
            };
          },
        };
      },
    },
  });
  return {
    events,
    frames,
    deliver(scriptName = "api-test") {
      // Replay only messages emitted by the upload and edit endpoints.
      const diagnosticsChannelEvents = events.map((message) => {
        return { timestamp: now(), message, channel: eventName };
      });
      return host.tail([{ scriptName, diagnosticsChannelEvents }]);
    },
  };
}

async function uploadVideo(
  api: Api,
  storage: Storage,
  video: string,
  purpose?: "artifact",
) {
  const bytes = Buffer.from(video);
  const prepared = await accept(
    api.uploads.prepare({
      headers,
      body: {
        filename: "film.mp4",
        contentType: "video/mp4",
        size: bytes.length,
        purpose,
      },
    }),
    [200],
  );
  if ("multipart" in prepared.body) {
    throw new Error("Expected a single-part upload");
  }
  const { uploadUrl, uploadHeaders, id, url } = prepared.body;
  storage.upload(uploadUrl, bytes, "video/mp4", uploadHeaders);
  await accept(api.uploads.complete({ headers, body: { id } }), [200]);
  return { id, url };
}

test("private-artifact-uploads-017 makes a private poster available for an ordinary video without publishing a Library item", async () => {
  const storage = installStorage();
  const actor = member();
  const api = as(actor);
  const tail = posterWorker();
  const { id, url } = await uploadVideo(api, storage, "train");
  expect(tail.events).toStrictEqual([id]);
  await tail.deliver("other-api");
  expect(tail.frames).toStrictEqual([]);
  const before = await accept(
    api.files.fileUrl({ headers, query: { file_id: id } }),
    [200],
  );
  expect(before.body.previewImageUrl).toBeNull();
  await tail.deliver();
  const after = await accept(
    api.files.fileUrl({ headers, query: { file_id: id } }),
    [200],
  );
  const poster = after.body.previewImageUrl;
  if (!poster) {
    throw new Error("Expected a video poster");
  }
  const reference = new URL(url).pathname.split("/").at(-1) ?? "";
  const video = await accept(
    api.references.resolve({ headers, params: { reference }, query: {} }),
    [200],
  );
  expect(video.body).toMatchObject({
    contentType: "video/mp4",
    previewImageUrl: poster,
  });
  const params = {
    reference: new URL(poster).pathname.split("/").at(-1) ?? "",
  };
  const cover = await accept(
    api.references.resolve({ headers, params, query: {} }),
    [200],
  );
  expect(cover.body).toMatchObject({ contentType: "image/jpeg", sizeBytes: 4 });
  expect(tail.frames).toStrictEqual(["train"]);
  const catalog = await accept(api.catalog.list({ headers, query: {} }), [200]);
  expect(catalog.body.artifacts).toStrictEqual([]);
  const other = as(member(actor.orgId));
  await accept(other.references.resolve({ headers, params, query: {} }), [404]);
});

test("private-artifact-uploads-018 keeps a single Agent video poster after completion and tail replay", async () => {
  const storage = installStorage();
  const api = as(member());
  const tail = posterWorker();
  const { id } = await uploadVideo(api, storage, "orbit", "artifact");
  await tail.deliver();
  await accept(api.uploads.complete({ headers, body: { id } }), [200]);
  const catalog = await accept(api.catalog.list({ headers, query: {} }), [200]);
  const file = await accept(
    api.files.fileUrl({ headers, query: { file_id: id } }),
    [200],
  );
  expect(file.body.previewImageUrl).toMatch(/\.jpg$/);
  expect(catalog.body.artifacts).toStrictEqual([
    expect.objectContaining({ thumbnail: { url: file.body.previewImageUrl } }),
  ]);
  await tail.deliver();
  expect(tail.frames).toStrictEqual(["orbit"]);
});

test("private-artifact-uploads-019 preserves the original video on extraction failure and skips non-videos", async () => {
  const storage = installStorage();
  const api = as(member());
  const tail = posterWorker();
  const { id } = await uploadVideo(api, storage, "unsupported");
  const report = await uploadedReport(api, storage);
  await accept(
    api.uploads.complete({ headers, body: { id: report.id } }),
    [200],
  );
  expect(tail.events).toStrictEqual([id]);
  await tail.deliver();
  const file = await accept(
    api.files.fileUrl({ headers, query: { file_id: id } }),
    [200],
  );
  expect(file.body.previewImageUrl).toBeNull();
  expect(file.body.url).toContain("film.mp4");
  expect(tail.frames).toStrictEqual(["unsupported"]);
});

test("private-artifact-uploads-020 grants only the derivative of a shared video to a viewer", async () => {
  const storage = installStorage();
  const owner = member();
  const api = as(owner);
  const tail = posterWorker();
  const { url } = await uploadVideo(api, storage, "shared", "artifact");
  await tail.deliver();
  const catalog = await accept(api.catalog.list({ headers, query: {} }), [200]);
  const params = { artifactId: catalog.body.artifacts[0]!.id };
  const reference = new URL(url).pathname.split("/").at(-1) ?? "";
  const viewer = member();
  await accept(
    api.access.updateVisibility({
      headers,
      params,
      body: { visibility: "public" },
    }),
    [200],
  );
  const shared = await accept(
    as(viewer).references.resolve({
      headers,
      params: { reference },
      query: {},
    }),
    [200],
  );
  expect(shared.body.previewImageUrl).toMatch(
    /^https:\/\/r2\.example\.com\/.*\/poster\.jpg\?/,
  );
  await accept(as(viewer).favorites.create({ headers, body: params }), [200]);
  const favorite = await accept(
    as(viewer).favorites.list({ headers, query: {} }),
    [200],
  );
  expect(favorite.body.favorites[0]?.artifact?.thumbnail?.url).toBe(
    shared.body.previewImageUrl,
  );
  await accept(
    as(owner).access.updateVisibility({
      headers,
      params,
      body: { visibility: "private" },
    }),
    [200],
  );
  const revoked = await accept(
    as(viewer).favorites.list({ headers, query: {} }),
    [200],
  );
  expect(revoked.body.favorites[0]?.artifact).toBeNull();
  await accept(
    as(viewer).references.resolve({
      headers,
      params: { reference },
      query: {},
    }),
    [404],
  );
});

test("private-artifact-uploads-021 follows a replacement on a shared link while the original download keeps its own poster", async () => {
  const storage = installStorage();
  const owner = member();
  const api = as(owner);
  const tail = posterWorker();
  const { id, url } = await uploadVideo(api, storage, "train", "artifact");
  await tail.deliver();
  const catalog = await accept(api.catalog.list({ headers, query: {} }), [200]);
  const params = { artifactId: catalog.body.artifacts[0]!.id };
  const original = catalog.body.artifacts[0]!.thumbnail?.url;
  expect(original).toMatch(/\.jpg$/);
  await accept(
    api.access.updateVisibility({
      headers,
      params,
      body: { visibility: "public" },
    }),
    [200],
  );
  const opened = await accept(
    api.access.getEditableContent({ headers, params, query: {} }),
    [200],
  );
  const bytes = Buffer.from("rocket");
  const edit = await accept(
    api.access.prepareContentEdit({
      headers,
      params,
      body: {
        baseRevision: opened.body.revision,
        content: {
          kind: "file",
          size: bytes.length,
          sha256: createHash("sha256").update(bytes).digest("hex"),
        },
      },
    }),
    [200],
  );
  const upload = edit.body.uploads[0]!;
  storage.upload(upload.url, bytes, "video/mp4", upload.headers);
  const committed = await accept(
    api.access.commitContentEdit({
      headers,
      params: { ...params, editId: edit.body.editId },
      body: undefined,
    }),
    [200],
  );

  const reference = new URL(url).pathname.split("/").at(-1) ?? "";
  const resolve = (actor: Actor) => {
    return accept(
      as(actor).references.resolve({
        headers,
        params: { reference },
        query: {},
      }),
      [200],
    );
  };
  const pending = await resolve(owner);
  expect(pending.body.sizeBytes).toBe(bytes.length);
  expect(pending.body.previewImageUrl).toBeUndefined();
  await tail.deliver();
  expect(tail.frames).toStrictEqual(["train", "rocket"]);
  const live = await resolve(owner);
  const current = live.body.previewImageUrl;
  if (!current) {
    throw new Error("Missing replacement poster");
  }
  expect(current).not.toBe(original);
  const download = await accept(
    api.files.fileUrl({ headers, query: { file_id: id } }),
    [200],
  );
  expect(download.body.previewImageUrl).toBe(original);
  const replacement = await accept(
    api.files.fileUrl({ headers, query: { file_id: committed.body.revision } }),
    [200],
  );
  expect(replacement.body.previewImageUrl).toBe(current);
  const cover = await accept(
    api.references.resolve({
      headers,
      params: { reference: new URL(current).pathname.split("/").at(-1) ?? "" },
      query: {},
    }),
    [200],
  );
  const shared = await resolve(member());
  expect(shared.body.previewImageUrl).toBe(cover.body.url);
  expect(shared.body.target).toStrictEqual({ kind: "file", id });
});
