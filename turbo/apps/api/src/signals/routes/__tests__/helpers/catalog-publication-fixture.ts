import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
  S3Client,
} from "@aws-sdk/client-s3";
import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import { HttpResponse, http } from "msw";
import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import { afterEach, beforeAll } from "vitest";

import { settleIncludingAbort } from "../../../utils";
import type { TestContext } from "../../../../__tests__/test-context";
import { env, mockEnv } from "../../../../lib/env";
import { singleton } from "../../../../lib/singleton";
import { server } from "../../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";

type CatalogR2RequestHandler = (
  request: Request,
) => Response | Promise<Response>;

const catalogR2State = singleton(() => {
  return {
    activeHosts: new Map<string, CatalogR2RequestHandler>(),
    warmed: false,
  };
});

const catalogR2HttpHandler = http.all(
  /^https:\/\/[^/]+\.catalog\.r2\.example\.com\//,
  ({ request }) => {
    const host = new URL(request.url).host;
    const handler = catalogR2State().activeHosts.get(host);
    if (!handler) {
      throw new Error(
        `Unhandled catalog R2 HTTP request: ${request.method} ${request.url}`,
      );
    }
    return handler(request);
  },
);

async function warmRealS3HttpTransport(context: TestContext): Promise<void> {
  const state = catalogR2State();
  if (state.warmed) {
    return;
  }
  const host = `warmup-${randomUUID()}.catalog.r2.example.com`;
  const stored = new Map<string, Buffer>();
  state.activeHosts.set(host, async (request) => {
    const pathname = new URL(request.url).pathname;
    if (request.method === "PUT") {
      const body = Buffer.from(await request.arrayBuffer());
      stored.set(pathname, body);
      return new HttpResponse(null, {
        headers: { ETag: '"warmup"' },
      });
    }
    const body = stored.get(pathname);
    if (!body) {
      return new HttpResponse(null, { status: 404 });
    }
    if (request.method === "HEAD") {
      return new HttpResponse(null, {
        headers: {
          "Content-Length": String(body.byteLength),
          ETag: '"warmup"',
        },
      });
    }
    return new HttpResponse(new Uint8Array(body), {
      headers: {
        "Content-Length": String(body.byteLength),
        "Content-Type": "application/octet-stream",
        ETag: '"warmup"',
      },
    });
  });
  server.use(catalogR2HttpHandler);
  context.mocks.s3.useRealGetObject.mockReturnValue(true);
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const client = new S3Client({
    region: "auto",
    endpoint: `https://${host}`,
    forcePathStyle: true,
    credentials: { accessKeyId: "warmup", secretAccessKey: "warmup" },
  });
  const warmed = await settleIncludingAbort(async () => {
    await client.send(
      new PutObjectCommand({
        Bucket: "warmup-bucket",
        Key: "warmup.txt",
        Body: Buffer.from("ok"),
      }),
    );
    await client.send(
      new HeadObjectCommand({
        Bucket: "warmup-bucket",
        Key: "warmup.txt",
      }),
    );
    const response = await client.send(
      new GetObjectCommand({
        Bucket: "warmup-bucket",
        Key: "warmup.txt",
      }),
    );
    await response.Body?.transformToByteArray();
  });
  client.destroy();
  state.activeHosts.delete(host);
  context.mocks.s3.useRealGetObject.mockReset().mockReturnValue(false);
  context.mocks.s3.useRealHeadAndDelete.mockReset().mockReturnValue(false);
  context.mocks.s3.useRealUploads.mockReset().mockReturnValue(false);
  context.mocks.s3.clientConfig.mockClear();
  context.mocks.s3.requestConfig.mockClear();
  if (!warmed.ok) {
    throw warmed.error;
  }
  state.warmed = true;
}

export function createCatalogPublicationFixture(context: TestContext) {
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });
  const RUN_SNAPSHOT_PREFIX = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/run-snapshots/v1/`;
  const RUN_SNAPSHOT_SUFFIX = ".json.gz";
  const fixtureHosts = new Set<string>();

  beforeAll(async () => {
    // Warm the real S3 SDK and MSW HTTP bridge once per worker outside timed
    // cases without touching any database.
    await warmRealS3HttpTransport(context);
  });

  afterEach(() => {
    const activeHosts = catalogR2State().activeHosts;
    for (const host of fixtureHosts) {
      activeHosts.delete(host);
    }
    fixtureHosts.clear();
  });

  interface StoredRunSnapshot {
    readonly bytes: Buffer;
    readonly contentType: string | null;
    readonly etag: string;
  }

  interface ObservedSnapshotUpload {
    readonly hash: string;
    readonly contentType: string | null;
    readonly ifNoneMatch: string | null;
  }

  /** Route connector catalog S3 HEAD, PUT, and GET requests through the real SDK to MSW. */
  function useCatalogR2Http() {
    // Each release sequence has its own catalog source and warmup lifetime.
    const host = `${randomUUID()}.catalog.r2.example.com`;
    const endpoint = `https://${host}`;
    mockEnv("S3_ENDPOINT", endpoint);
    mockEnv("S3_FORCE_PATH_STYLE", "true");
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const bucketPathPrefix = `/${encodeURIComponent(bucket)}/`;
    const objects = new Map<string, Buffer | null>();
    const snapshots = new Map<string, StoredRunSnapshot>();
    const snapshotUploads: ObservedSnapshotUpload[] = [];
    const snapshotReads: string[] = [];
    context.mocks.s3.useRealGetObject.mockReturnValue(true);
    context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
    context.mocks.s3.useRealUploads.mockReturnValue(true);

    function keyFromRequestUrl(requestUrl: string): string {
      const pathname = new URL(requestUrl).pathname;
      if (!pathname.startsWith(bucketPathPrefix)) {
        throw new Error(`Unexpected R2 bucket path: ${pathname}`);
      }
      return pathname
        .slice(bucketPathPrefix.length)
        .split("/")
        .map((segment) => {
          return decodeURIComponent(segment);
        })
        .join("/");
    }

    function snapshotKey(hash: string): string {
      return `${RUN_SNAPSHOT_PREFIX}${hash}${RUN_SNAPSHOT_SUFFIX}`;
    }

    function snapshotIdentity(requestUrl: string): {
      readonly key: string;
      readonly hash: string;
    } {
      const key = keyFromRequestUrl(requestUrl);
      if (
        !key.startsWith(RUN_SNAPSHOT_PREFIX) ||
        !key.endsWith(RUN_SNAPSHOT_SUFFIX)
      ) {
        throw new Error(`Unexpected R2 snapshot key: ${key}`);
      }
      return {
        key,
        hash: key.slice(
          RUN_SNAPSHOT_PREFIX.length,
          -RUN_SNAPSHOT_SUFFIX.length,
        ),
      };
    }

    function missingObject() {
      return HttpResponse.xml(
        "<Error><Code>NoSuchKey</Code><Message>The specified key does not exist.</Message></Error>",
        { status: 404 },
      );
    }

    objects.set(CONNECTOR_CATALOG_ACTIVE_KEY, null);
    fixtureHosts.add(host);
    catalogR2State().activeHosts.set(host, async (request) => {
      if (request.method === "HEAD") {
        const { key } = snapshotIdentity(request.url);
        const snapshot = snapshots.get(key);
        if (snapshot === undefined) {
          return new HttpResponse(null, { status: 404 });
        }
        return new HttpResponse(null, {
          headers: {
            "Content-Length": String(snapshot.bytes.byteLength),
            ...(snapshot.contentType === null
              ? {}
              : { "Content-Type": snapshot.contentType }),
            ETag: snapshot.etag,
          },
        });
      }
      if (request.method === "PUT") {
        const { key, hash } = snapshotIdentity(request.url);
        const ifNoneMatch = request.headers.get("if-none-match");
        if (ifNoneMatch === "*" && snapshots.has(key)) {
          return HttpResponse.xml(
            "<Error><Code>PreconditionFailed</Code><Message>At least one of the pre-conditions you specified did not hold</Message></Error>",
            { status: 412 },
          );
        }
        const bytes = Buffer.from(await request.arrayBuffer());
        const contentType = request.headers.get("content-type");
        const etag = `"${createHash("md5").update(bytes).digest("hex")}"`;
        snapshots.set(key, { bytes, contentType, etag });
        snapshotUploads.push({ hash, contentType, ifNoneMatch });
        return new HttpResponse(null, {
          headers: { ETag: etag },
        });
      }
      if (request.method === "GET") {
        const key = keyFromRequestUrl(request.url);
        if (objects.has(key)) {
          const registered = objects.get(key);
          if (!registered) {
            return missingObject();
          }
          return new HttpResponse(new Uint8Array(registered), {
            headers: {
              "Content-Length": String(registered.byteLength),
              "Content-Type": "application/json",
            },
          });
        }
        if (
          key.startsWith(RUN_SNAPSHOT_PREFIX) &&
          key.endsWith(RUN_SNAPSHOT_SUFFIX)
        ) {
          const hash = key.slice(
            RUN_SNAPSHOT_PREFIX.length,
            -RUN_SNAPSHOT_SUFFIX.length,
          );
          const snapshot = snapshots.get(key);
          if (snapshot === undefined) {
            return missingObject();
          }
          snapshotReads.push(hash);
          return new HttpResponse(new Uint8Array(snapshot.bytes), {
            headers: {
              "Content-Length": String(snapshot.bytes.byteLength),
              ...(snapshot.contentType === null
                ? {}
                : { "Content-Type": snapshot.contentType }),
              ETag: snapshot.etag,
            },
          });
        }
        throw new Error(
          `Unhandled catalog R2 HTTP request: ${request.method} ${request.url}`,
        );
      }
      throw new Error(
        `Unexpected catalog R2 HTTP method: ${request.method} ${request.url}`,
      );
    });
    server.use(catalogR2HttpHandler);

    function registerObject(key: string, bytes: Buffer): void {
      objects.set(key, bytes);
    }

    return {
      snapshotUploads,
      snapshotReads,
      registerObject,
      registerMissing(key: string): void {
        objects.set(key, null);
      },
      registerRelease(artifact: typeof API_TEST_CONNECTOR_CATALOG): string {
        const { catalogVersion } = artifact;
        const bytes = Buffer.from(JSON.stringify(artifact));
        const catalogDigest = `sha256:${createHash("sha256").update(bytes).digest("hex")}`;
        const catalogKey = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/releases/${catalogVersion}/catalog.json`;
        registerObject(
          CONNECTOR_CATALOG_ACTIVE_KEY,
          Buffer.from(
            JSON.stringify({ catalogVersion, catalogKey, catalogDigest }),
          ),
        );
        registerObject(catalogKey, bytes);
        const skills = artifact.connectors.flatMap(({ slug, skill }) => {
          if (skill.kind !== "bundled") {
            return [];
          }
          return [
            {
              slug,
              sourceVersionId: skill.versionId,
              bundle: {
                sha256: createHash("sha256")
                  .update(`bundle-${slug}-${catalogVersion}`)
                  .digest("hex"),
                archiveBytes: skill.archiveSize,
              },
            },
          ];
        });
        registerObject(
          connectorSkillBundleReceiptKey(catalogDigest),
          Buffer.from(JSON.stringify({ version: 1, catalogDigest, skills })),
        );
        return catalogDigest;
      },
      readUploadedSnapshot(hash: string): unknown {
        const snapshot = snapshots.get(snapshotKey(hash));
        if (snapshot === undefined) {
          throw new Error(
            "Catalog sync did not upload its runtime snapshot over R2 HTTP",
          );
        }
        return JSON.parse(gunzipSync(snapshot.bytes).toString("utf8"));
      },
    };
  }

  return { headers, useCatalogR2Http };
}
