import assert from "node:assert/strict";
import { test } from "node:test";
import { GetObjectCommand, S3Client } from "@aws-sdk/client-s3";
import { getSignedUrl } from "@aws-sdk/s3-request-presigner";
import { compileContentBundleUrlSigner } from "../src/lib/content-bundle-url-signing.ts";
import { PRESIGNED_URL_TTL_SECONDS } from "../src/lib/presigned-urls.ts";

const credentials = {
  accessKeyId: "test-storage-key",
  secretAccessKey: "test-storage-secret",
  sessionToken: "test+/= storage token",
};
const keys = ["a", "b", "c"].map((digit) => {
  return `bundles/v1/${digit.repeat(64)}.tar.gz`;
});

for (const [name, config, bucket] of [
  ["virtual-hosted AWS", { region: "us-west-2" }, "test-bundles"],
  [
    "path-style AWS",
    { region: "us-east-1", forcePathStyle: true },
    "test-bundles",
  ],
  [
    "R2",
    { endpoint: "https://test.r2.cloudflarestorage.com", region: "auto" },
    "test-bundles",
  ],
  [
    "custom endpoint with port and path prefix",
    { endpoint: "https://storage.example.test:8443/s3/proxy", region: "auto" },
    "test.bundles",
  ],
]) {
  test(`immutable bundle URLs match the AWS SDK for ${name}`, async (t) => {
    const client = new S3Client({
      ...config,
      credentials,
      requestChecksumCalculation: "WHEN_REQUIRED",
    });
    t.after(() => {
      client.destroy();
    });
    const sign = (key) => {
      return getSignedUrl(
        client,
        new GetObjectCommand({
          Bucket: bucket,
          Key: key,
          ResponseCacheControl: "private, max-age=3600",
        }),
        {
          signingDate: new Date("2026-12-10T00:00:00Z"),
          expiresIn: PRESIGNED_URL_TTL_SECONDS,
        },
      );
    };
    const urls = await Promise.all(keys.map(sign));
    const batchSign = await compileContentBundleUrlSigner(
      urls[0],
      keys[0],
      () => {
        return Promise.resolve(credentials.secretAccessKey);
      },
    );
    assert.ok(batchSign);
    assert.deepEqual(keys.map(batchSign), urls);
  });
}

test("keeps the SDK result when the signing material cannot reproduce its signature", async (t) => {
  const client = new S3Client({
    region: "auto",
    endpoint: "https://test.r2.cloudflarestorage.com",
    credentials,
  });
  t.after(() => {
    client.destroy();
  });
  const sign = (key) => {
    return getSignedUrl(
      client,
      new GetObjectCommand({ Bucket: "test-bundles", Key: key }),
      { signingDate: new Date("2026-12-10T00:00:00Z") },
    );
  };
  assert.equal(
    await compileContentBundleUrlSigner(await sign(keys[0]), keys[0], () => {
      return Promise.resolve("different-test-secret");
    }),
    undefined,
  );
});
