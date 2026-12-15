import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import { HttpResponse, http } from "msw";
import { createHash, randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";

import type { TestContext } from "../../../../__tests__/test-context";
import { env, mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";

export function createCatalogPublicationFixture(context: TestContext) {
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });
  const RUN_SNAPSHOT_PREFIX = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/run-snapshots/v1/`;
  const RUN_SNAPSHOT_SUFFIX = ".json.gz";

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
    const endpoint = `https://${randomUUID()}.r2.example.com`;
    mockEnv("S3_ENDPOINT", endpoint);
    mockEnv("S3_FORCE_PATH_STYLE", "true");
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const bucketPathPrefix = `/${encodeURIComponent(bucket)}/`;
    const snapshots = new Map<string, StoredRunSnapshot>();
    const snapshotUploads: ObservedSnapshotUpload[] = [];
    const snapshotReads: string[] = [];
    context.mocks.s3.useRealGetObject.mockReturnValue(true);
    context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
    context.mocks.s3.useRealUploads.mockReturnValue(true);
    function objectUrl(key: string): string {
      const encodedKey = key
        .split("/")
        .map((segment) => {
          return encodeURIComponent(segment);
        })
        .join("/");
      return `${endpoint}/${encodeURIComponent(bucket)}/${encodedKey}`;
    }
    function snapshotKey(hash: string): string {
      return `${RUN_SNAPSHOT_PREFIX}${hash}${RUN_SNAPSHOT_SUFFIX}`;
    }
    function snapshotIdentity(requestUrl: string): {
      readonly key: string;
      readonly hash: string;
    } {
      const pathname = new URL(requestUrl).pathname;
      if (!pathname.startsWith(bucketPathPrefix)) {
        throw new Error(`Unexpected R2 bucket path: ${pathname}`);
      }
      const key = pathname
        .slice(bucketPathPrefix.length)
        .split("/")
        .map((segment) => {
          return decodeURIComponent(segment);
        })
        .join("/");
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
    const snapshotUrlPattern = `${objectUrl(RUN_SNAPSHOT_PREFIX)}:snapshot`;
    server.use(
      http.get(objectUrl(CONNECTOR_CATALOG_ACTIVE_KEY), missingObject),
      http.head(snapshotUrlPattern, ({ request }) => {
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
      }),
      http.put(snapshotUrlPattern, async ({ request }) => {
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
      }),
      http.get(snapshotUrlPattern, ({ request }) => {
        const { key, hash } = snapshotIdentity(request.url);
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
      }),
    );
    function registerObject(key: string, bytes: Buffer): void {
      server.use(
        http.get(objectUrl(key), () => {
          return new HttpResponse(new Uint8Array(bytes), {
            headers: {
              "Content-Length": String(bytes.byteLength),
              "Content-Type": "application/json",
            },
          });
        }),
      );
    }
    return {
      snapshotUploads,
      snapshotReads,
      registerObject,
      registerMissing(key: string): void {
        server.use(http.get(objectUrl(key), missingObject));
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
