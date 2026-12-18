import { createHash, randomUUID } from "node:crypto";
import { PutObjectCommand, UploadPartCommand } from "@aws-sdk/client-s3";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import {
  MAX_ATTACHMENT_UPLOAD_BYTES,
  MAX_SINGLE_PUT_UPLOAD_BYTES,
} from "@okouai/core/upload-limits";
import { http, HttpResponse } from "msw";

import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { env, mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi } from "./helpers/api-bdd";
import { createPublicUnfundedProFixture } from "./helpers/public-unfunded-pro-fixture";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const httpUrl = /^https?:\/\//;
const publicTextUrl = /^https:\/\/a\.okou\.io\/[A-Za-z0-9_-]{10}\.txt$/;
const publicPdfUrl = /^https:\/\/a\.okou\.io\/[A-Za-z0-9_-]{10}\.pdf$/;
const publicPdfKey = /^artifacts\/[A-Za-z0-9_-]{10}\.pdf$/;

interface StorageList {
  readonly path: string;
  readonly prefix: string | null;
}

interface StoragePut {
  readonly path: string;
  readonly body: string;
  readonly contentType: string | null;
}

interface MultipartInit {
  readonly path: string;
  readonly contentType: string | null;
  readonly uploadId: string;
}

interface SignedPut {
  readonly input: PutObjectCommand["input"];
  readonly unhoistableHeaders: ReadonlySet<string> | undefined;
}

interface SignedPart {
  readonly input: UploadPartCommand["input"];
}

/** Intercept R2 HTTP requests via MSW and record presigned uploads at the storage boundary. */
function recordStorage() {
  const endpoint = `https://${randomUUID()}.r2.example.com`;
  mockEnv("S3_ENDPOINT", endpoint);
  mockEnv("S3_FORCE_PATH_STYLE", "true");
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealListObjects.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);

  const writtenPaths = new Set<string>();
  const lists: StorageList[] = [];
  const puts: StoragePut[] = [];
  const multipartInits: MultipartInit[] = [];
  const signedPuts: SignedPut[] = [];
  const signedParts: SignedPart[] = [];

  server.use(
    http.get(`${endpoint}/*`, ({ request }) => {
      const url = new URL(request.url);
      if (url.searchParams.get("list-type") !== "2") {
        return new HttpResponse(null, { status: 405 });
      }
      lists.push({
        path: decodeURIComponent(url.pathname),
        prefix: url.searchParams.get("prefix"),
      });
      return HttpResponse.xml(
        '<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><IsTruncated>false</IsTruncated></ListBucketResult>',
      );
    }),
    http.put(`${endpoint}/*`, async ({ request }) => {
      const path = decodeURIComponent(new URL(request.url).pathname);
      if (
        request.headers.get("if-none-match") === "*" &&
        writtenPaths.has(path)
      ) {
        return HttpResponse.xml(
          "<Error><Code>PreconditionFailed</Code></Error>",
          { status: 412 },
        );
      }
      const bytes = await request.arrayBuffer();
      const etag = `"${createHash("sha256").update(new Uint8Array(bytes)).digest("hex")}"`;
      writtenPaths.add(path);
      puts.push({
        path,
        body: new TextDecoder().decode(bytes),
        contentType: request.headers.get("content-type"),
      });
      return new HttpResponse(null, { headers: { etag } });
    }),
    http.post(`${endpoint}/*`, ({ request }) => {
      const url = new URL(request.url);
      if (!url.searchParams.has("uploads")) {
        return new HttpResponse(null, { status: 405 });
      }
      const uploadId = randomUUID();
      multipartInits.push({
        path: decodeURIComponent(url.pathname),
        contentType: request.headers.get("content-type"),
        uploadId,
      });
      return HttpResponse.xml(
        `<InitiateMultipartUploadResult><UploadId>${uploadId}</UploadId></InitiateMultipartUploadResult>`,
      );
    }),
  );

  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client: unknown, command: unknown, signing: unknown) => {
      if (
        !(
          command instanceof PutObjectCommand ||
          command instanceof UploadPartCommand
        ) ||
        !command.input.Bucket ||
        !command.input.Key
      ) {
        throw new Error("Expected a presigned upload command");
      }
      if (command instanceof PutObjectCommand) {
        signedPuts.push({
          input: command.input,
          unhoistableHeaders: (
            signing as
              { readonly unhoistableHeaders?: ReadonlySet<string> } | undefined
          )?.unhoistableHeaders,
        });
      } else {
        signedParts.push({ input: command.input });
      }
      return Promise.resolve(
        `${endpoint}/${command.input.Bucket}/${command.input.Key}`,
      );
    },
  );

  return {
    lists,
    puts,
    multipartInits,
    signedPuts,
    signedParts,
    registration() {
      const write = puts.find((entry) => {
        return entry.body.includes('"legacy-file"');
      });
      if (!write) {
        throw new Error("Expected a legacy-file registration");
      }
      return write;
    },
  };
}

function signIn(actor: {
  readonly userId: string;
  readonly orgId: string | null;
}) {
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  return api();
}

function api() {
  return setupApp({ context, routes: uploadsPrepareRoutes })(uploadsContract);
}

function member() {
  return { userId: `user_${randomUUID()}`, orgId: `org_${randomUUID()}` };
}

function orgless() {
  return { userId: `user_${randomUUID()}`, orgId: null };
}

const helloTxt = {
  filename: "hello.txt",
  contentType: "text/plain",
  size: 13,
} as const;

describe("POST /api/uploads/prepare", () => {
  it("uploads-prepare-007 rejects a file larger than 5 GB", async () => {
    const storage = recordStorage();
    const client = signIn(member());
    const single = await accept(
      client.prepare({
        headers,
        body: {
          filename: "big.bin",
          contentType: "application/octet-stream",
          size: MAX_ATTACHMENT_UPLOAD_BYTES + 1,
        },
      }),
      [400],
    );
    const multipart = await accept(
      client.prepare({
        headers,
        body: {
          filename: "big.bin",
          contentType: "application/octet-stream",
          size: MAX_ATTACHMENT_UPLOAD_BYTES + 1,
          multipart: true,
        },
      }),
      [400],
    );

    expect(single.body.error.message).toContain("File too large");
    expect(multipart.body.error.message).toContain("File too large");
    expect(storage.signedPuts).toStrictEqual([]);
    expect(storage.signedParts).toStrictEqual([]);
    expect(storage.lists).toStrictEqual([]);
    expect(storage.puts).toStrictEqual([]);
    expect(storage.multipartInits).toStrictEqual([]);
  });

  it("enforces the R2 single-PUT limit while allowing multipart uploads up to 5 GiB", async () => {
    const storage = recordStorage();
    const client = signIn(member());
    const exactSingleLimit = MAX_SINGLE_PUT_UPLOAD_BYTES;
    const overSingleLimit = exactSingleLimit + 1;

    const acceptedSingle = await accept(
      client.prepare({
        headers,
        body: {
          filename: "exact-single.bin",
          contentType: "application/octet-stream",
          size: exactSingleLimit,
        },
      }),
      [200],
    );
    if (!("uploadUrl" in acceptedSingle.body)) {
      throw new Error("Expected a single-part upload");
    }
    expect(acceptedSingle.body.size).toBe(exactSingleLimit);
    expect(storage.signedPuts).toHaveLength(1);
    expect(storage.signedPuts[0]?.input.ContentLength).toBe(exactSingleLimit);

    const putsBeforeReject = storage.puts.length;
    const rejectedPublic = await accept(
      client.prepare({
        headers,
        body: {
          filename: "over-single.bin",
          contentType: "application/octet-stream",
          size: overSingleLimit,
        },
      }),
      [400],
    );
    const rejectedPrivate = await accept(
      client.preparePrivate({
        headers,
        body: {
          filename: "over-single-private.bin",
          contentType: "application/octet-stream",
          size: overSingleLimit,
        },
      }),
      [400],
    );
    expect(rejectedPublic.body.error.message).toContain("5115 MiB");
    expect(rejectedPublic.body.error.message).toContain("multipart");
    expect(rejectedPrivate.body.error.message).toContain("5115 MiB");
    expect(storage.signedPuts).toHaveLength(1);
    expect(storage.signedParts).toStrictEqual([]);
    expect(storage.lists).toStrictEqual([]);
    expect(storage.puts).toHaveLength(putsBeforeReject);
    expect(storage.multipartInits).toStrictEqual([]);

    const acceptedMultipart = await accept(
      client.prepare({
        headers,
        body: {
          filename: "over-single-multipart.bin",
          contentType: "application/octet-stream",
          size: overSingleLimit,
          multipart: true,
        },
      }),
      [200],
    );
    if (!("multipart" in acceptedMultipart.body)) {
      throw new Error("Expected a multipart upload");
    }
    expect(storage.multipartInits).toHaveLength(1);
    const multipartInit = storage.multipartInits[0]!;
    expect(multipartInit.path).toMatch(
      new RegExp(`^/${env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME")}/`),
    );
    expect(multipartInit.contentType).toBe("application/octet-stream");
    expect(acceptedMultipart.body.size).toBe(overSingleLimit);
    expect(acceptedMultipart.body.multipart.uploadId).toBe(
      multipartInit.uploadId,
    );
    expect(acceptedMultipart.body.multipart.partSize).toBe(10 * 1024 * 1024);
    expect(acceptedMultipart.body.multipart.parts).toHaveLength(512);
    expect(storage.signedParts).toHaveLength(512);
    expect(storage.signedParts[0]?.input.UploadId).toBe(multipartInit.uploadId);
  });

  it("uploads-prepare-003 rejects an unauthenticated caller", async () => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const response = await accept(
      api().prepare({ headers: {}, body: helloTxt }),
      [401],
    );

    expect(response.body.error.code).toBe("UNAUTHORIZED");
  });

  it("uploads-prepare-006 returns public artifact metadata for an organization-less browser upload", async () => {
    recordStorage();
    const client = signIn(orgless());

    const response = await accept(
      client.prepare({
        headers,
        extraHeaders: { origin: "https://app.okou.ai" },
        body: helloTxt,
      }),
      [200],
    );

    if (!("uploadUrl" in response.body)) {
      throw new Error("Expected a single-part upload");
    }
    expect(response.body.url).toMatch(publicTextUrl);
    expect(response.body.uploadHeaders).toMatchObject({
      "x-amz-meta-public-brand": "okou",
    });
  });

  it("uploads-prepare-008 falls back to a generic content type for an unrecognized MIME value", async () => {
    recordStorage();
    const response = await accept(
      signIn(member()).prepare({
        headers,
        body: {
          filename: "capture.custom",
          contentType: "Application/X-Custom; Version=1",
          size: 10,
        },
      }),
      [200],
    );

    expect(response.body).toMatchObject({
      filename: "capture.custom",
      contentType: "application/octet-stream",
      size: 10,
    });
  });

  it('uploads-prepare-009 prepares Text/Markdown; Charset="UTF-8" with compatible upload metadata', async () => {
    const storage = recordStorage();
    const response = await accept(
      signIn(orgless()).prepare({
        headers,
        body: {
          filename: "artifact.bin",
          contentType: 'Text/Markdown; Charset="UTF-8"',
          size: 32,
        },
      }),
      [200],
    );

    expect(response.body.contentType).toBe("text/markdown; charset=utf-8");
    const registration = storage.registration();
    expect(registration.path).toMatch(
      new RegExp(`^/${env("R2_HOSTED_SITES_BUCKET_NAME")}/`),
    );
    expect(registration.body).toContain(
      '"contentType":"text/markdown; charset=utf-8"',
    );
    expect(storage.signedPuts).toHaveLength(1);
    expect(storage.signedPuts[0]?.input.ContentType).toBe(
      "text/markdown; charset=utf-8",
    );
  });

  it("uploads-prepare-015 returns the presigned upload URL and final CDN URL", async () => {
    recordStorage();
    const actor = orgless();
    const response = await accept(
      signIn(actor).prepare({ headers, body: helloTxt }),
      [200],
    );

    if (!("uploadUrl" in response.body)) {
      throw new Error("Expected a single-part upload");
    }
    expect(response.body).toMatchObject(helloTxt);
    expect(response.body.uploadUrl).toMatch(httpUrl);
    expect(response.body.url).toMatch(publicTextUrl);
    expect(response.body.id).toMatch(uuid);
    expect(response.body.uploadHeaders).toStrictEqual({
      "x-amz-meta-artifact-id": response.body.id,
      "x-amz-meta-filename": "hello.txt",
      "x-amz-meta-public-brand": "okou",
      "x-amz-meta-user-id": encodeURIComponent(actor.userId),
    });
  });

  it("uploads-prepare-016 signs a flat 10-character key with filename metadata", async () => {
    const storage = recordStorage();
    const actor = orgless();
    const filename = "财务 报告.PDF";
    const response = await accept(
      signIn(actor).prepare({
        headers,
        body: { filename, contentType: "application/pdf", size: 2048 },
      }),
      [200],
    );

    if (!("uploadUrl" in response.body)) {
      throw new Error("Expected a single-part upload");
    }
    expect(response.body.url).toMatch(publicPdfUrl);
    const metadata = {
      "artifact-id": response.body.id,
      filename: encodeURIComponent(filename),
      "public-brand": "okou",
      "user-id": encodeURIComponent(actor.userId),
    };
    expect(response.body.uploadHeaders).toStrictEqual({
      "x-amz-meta-artifact-id": metadata["artifact-id"],
      "x-amz-meta-filename": metadata.filename,
      "x-amz-meta-public-brand": metadata["public-brand"],
      "x-amz-meta-user-id": metadata["user-id"],
    });
    expect(storage.signedPuts).toHaveLength(1);
    const upload = storage.signedPuts[0]!;
    expect(String(upload.input.Key)).toMatch(publicPdfKey);
    expect(upload.input.Metadata).toStrictEqual(metadata);
    expect([...(upload.unhoistableHeaders ?? [])].sort()).toStrictEqual([
      "x-amz-meta-artifact-id",
      "x-amz-meta-filename",
      "x-amz-meta-public-brand",
      "x-amz-meta-user-id",
    ]);
  });

  it("uploads-prepare-018 rejects a suspended unfunded Pro organization", async () => {
    const actor = bdd.user();
    const workspace = createPublicUnfundedProFixture(context, actor);
    await workspace.initialize();
    await workspace.suspend();

    await workspace.run(async () => {
      const storage = recordStorage();
      const response = await accept(
        signIn(actor).prepare({ headers, body: helloTxt }),
        [402],
      );
      expect(response.body.error.code).toBe("INSUFFICIENT_CREDITS");
      expect(storage.lists).toStrictEqual([]);
      expect(storage.puts).toStrictEqual([]);
      expect(storage.multipartInits).toStrictEqual([]);
      expect(storage.signedPuts).toStrictEqual([]);
    });
  });

  it("uploads-prepare-019 (1/2) allows uploads while the Stripe subscription is trialing and past_due", async () => {
    const actor = bdd.user();
    await bdd.completeOnboarding(actor);
    const plan = publicPlanLifecycle(context, actor, "pro");
    recordStorage();

    await plan.update("trialing");
    const trialing = await accept(
      signIn(actor).prepare({ headers, body: helloTxt }),
      [200],
    );

    await plan.update("past_due");
    const pastDue = await accept(
      signIn(actor).prepare({ headers, body: helloTxt }),
      [200],
    );

    expect([trialing.status, pastDue.status]).toStrictEqual([200, 200]);
  });

  it("uploads-prepare-019 (2/2) rejects uploads once the Stripe subscription is canceled", async () => {
    const actor = bdd.user();
    await bdd.completeOnboarding(actor);
    const plan = publicPlanLifecycle(context, actor, "pro");
    const storage = recordStorage();

    await plan.update("canceled");
    const canceled = await accept(
      signIn(actor).prepare({ headers, body: helloTxt }),
      [402],
    );
    expect(canceled.body.error.code).toBe("INSUFFICIENT_CREDITS");
    expect(storage.lists).toStrictEqual([]);
    expect(storage.puts).toStrictEqual([]);
    expect(storage.multipartInits).toStrictEqual([]);
    expect(storage.signedPuts).toStrictEqual([]);
  });

  it("uploads-prepare-022 accepts representative MIME types from the allowlist", async () => {
    recordStorage();
    const client = signIn(member());
    const files = [
      ["image.avif", "image/avif"],
      ["page.html", "text/html"],
      ["song.mp3", "audio/mpeg"],
      ["bundle.zip", "application/zip"],
      ["bundle.7z", "application/x-7z-compressed"],
      ["bundle.tar", "application/x-tar"],
      ["bundle.gz", "application/gzip"],
      ["design.psd", "image/vnd.adobe.photoshop"],
      ["vector.ai", "application/postscript"],
      ["photo.heic", "image/heic"],
      ["scan.tiff", "image/tiff"],
      [
        "report.docx",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      ],
      [
        "sheet.xlsx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      ],
      [
        "deck.pptx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      ],
      ["letter.pages", "application/vnd.apple.pages"],
      ["budget.numbers", "application/vnd.apple.numbers"],
      ["talk.key", "application/vnd.apple.keynote"],
      ["macro.xlsm", "application/vnd.ms-excel.sheet.macroenabled.12"],
      [
        "template.potx",
        "application/vnd.openxmlformats-officedocument.presentationml.template",
      ],
      ["paper.pdf", "application/pdf"],
      ["feed.xml", "application/xml"],
      ["config.yaml", "application/yaml"],
      ["table.tsv", "text/tab-separated-values"],
      ["events.parquet", "application/vnd.apache.parquet"],
      ["store.sqlite", "application/vnd.sqlite3"],
      ["novel.epub", "application/epub+zip"],
    ] as const;
    expect(files).toHaveLength(26);

    for (const [filename, contentType] of files) {
      const response = await accept(
        client.prepare({
          headers,
          body: { filename, contentType, size: 4096 },
        }),
        [200],
      );
      expect(response.body).toMatchObject({ filename, contentType });
    }
  });
});
