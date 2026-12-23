import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { connectorSkillBundleReceiptKey } from "@okouai/connectors/connector-catalog/artifacts/skill-bundles";
import { HttpResponse, http } from "msw";
import { createHash, randomUUID } from "node:crypto";

import type { TestContext } from "../../../../__tests__/test-context";
import { env, mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { API_TEST_CONNECTOR_CATALOG } from "../../../../test-fixtures/connector-catalog";

export function createCatalogPublicationFixture(context: TestContext) {
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });

  /** Route connector catalog S3 GET requests through the real SDK to MSW. */
  function useCatalogR2Http() {
    // Each release sequence has its own catalog source.
    const endpoint = `https://${randomUUID()}.r2.example.com`;
    mockEnv("S3_ENDPOINT", endpoint);
    mockEnv("S3_FORCE_PATH_STYLE", "true");
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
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
    function missingObject() {
      return HttpResponse.xml(
        "<Error><Code>NoSuchKey</Code><Message>The specified key does not exist.</Message></Error>",
        { status: 404 },
      );
    }
    server.use(
      http.get(objectUrl(CONNECTOR_CATALOG_ACTIVE_KEY), missingObject),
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
    };
  }

  return { headers, useCatalogR2Http };
}
