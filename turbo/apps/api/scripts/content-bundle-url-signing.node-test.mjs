import assert from "node:assert/strict";
import { performance } from "node:perf_hooks";
import { test } from "node:test";
import { GetObjectCommand, S3Client } from "@aws-sdk/client-s3";
import { getSignedUrl } from "@aws-sdk/s3-request-presigner";
import {
  createContentBundleUrlSigner,
  matchContentBundleUrlSigner,
} from "../src/lib/content-bundle-url-signing.ts";
import { PRESIGNED_URL_TTL_SECONDS } from "../src/lib/presigned-urls.ts";

const r2 = {
  region: "auto",
  endpoint: "https://test.r2.cloudflarestorage.com",
  credentials: {
    accessKeyId: "test-storage-key",
    secretAccessKey: "test-storage-secret",
  },
  bucket: "test-bundles",
  forcePathStyle: false,
  expiresIn: PRESIGNED_URL_TTL_SECONDS,
};
const keys = ["a", "b", "c"].map((digit) => {
  return `bundles/v1/${digit.repeat(64)}.tar.gz`;
});
const today = new Date("2026-12-10T00:00:00Z");
const tomorrow = new Date("2026-12-11T00:00:00Z");

function sdkSigner(t, config, responseChecksumValidation = "WHEN_SUPPORTED") {
  const { endpoint, region, forcePathStyle, credentials } = config;
  const client = new S3Client({
    endpoint,
    region,
    forcePathStyle,
    credentials,
    useDualstackEndpoint: false,
    useFipsEndpoint: false,
    requestChecksumCalculation: "WHEN_REQUIRED",
    responseChecksumValidation,
  });
  t.after(() => {
    client.destroy();
  });
  return (key, signingDate) => {
    return getSignedUrl(
      client,
      new GetObjectCommand({
        Bucket: config.bucket,
        Key: key,
        ResponseCacheControl: config.responseCacheControl,
      }),
      { signingDate, expiresIn: config.expiresIn },
    );
  };
}

for (const [name, overrides] of [
  ["R2", {}],
  ["path-style R2", { forcePathStyle: true }],
  [
    "virtual-hosted AWS",
    { region: "us-west-2", endpoint: "https://s3.us-west-2.amazonaws.com" },
  ],
  [
    "path-style AWS",
    {
      region: "us-east-1",
      endpoint: "https://s3.us-east-1.amazonaws.com",
      forcePathStyle: true,
    },
  ],
  [
    "a private dotted bucket behind a custom proxy",
    {
      endpoint: "https://storage.example.test:8443/s3/proxy/",
      bucket: "test.bundles",
      responseCacheControl: "private, max-age=31536000, must-revalidate",
    },
  ],
  [
    "a virtual host with a port and trailing prefix slash",
    { endpoint: "https://storage.example.test:8443/s3/proxy/" },
  ],
  ["a local IP endpoint", { endpoint: "http://127.0.0.1:9000/store" }],
  [
    "alternate credentials",
    {
      credentials: {
        accessKeyId: "test+key/!*",
        secretAccessKey: "another-secret",
      },
    },
  ],
]) {
  test(`immutable bundle URLs match the AWS SDK for ${name}`, async (t) => {
    const config = { ...r2, ...overrides };
    const sign = createContentBundleUrlSigner(config);
    assert.ok(sign);
    const sdkSign = sdkSigner(t, config);
    for (const [signingDate, batch] of [
      [today, [keys[0]]],
      [today, keys],
      [tomorrow, keys],
    ]) {
      const expected = await Promise.all(
        batch.map((key) => {
          return sdkSign(key, signingDate);
        }),
      );
      assert.deepEqual(sign(batch, signingDate), expected);
    }
  });
}

for (const [config, policy] of [
  [r2, "WHEN_REQUIRED"],
  [r2, "WHEN_SUPPORTED"],
  [
    { ...r2, region: "aws-global", endpoint: "https://s3.amazonaws.com" },
    "WHEN_SUPPORTED",
  ],
]) {
  test(`SDK signing for ${config.region} and ${policy} permits reuse only for an exact match`, async (t) => {
    const sdkSign = sdkSigner(t, config, policy);
    const expected = await Promise.all(
      keys.map((key) => {
        return sdkSign(key, today);
      }),
    );
    const sign = matchContentBundleUrlSigner(
      config,
      today,
      keys[0],
      expected[0],
    );
    assert.ok(sign);
    assert.deepEqual(keys.map(sign), expected);
    const differentKey = {
      ...config,
      credentials: {
        ...config.credentials,
        secretAccessKey: "different-test-secret",
      },
    };
    assert.equal(
      matchContentBundleUrlSigner(differentKey, today, keys[0], expected[0]),
      undefined,
    );
  });
}

test("session credentials and nonstandard endpoints require the SDK signer", () => {
  assert.equal(
    createContentBundleUrlSigner({
      ...r2,
      credentials: { ...r2.credentials, sessionToken: "test+/= storage token" },
    }),
    undefined,
  );
  assert.equal(
    createContentBundleUrlSigner({
      ...r2,
      endpoint: "https://storage.example.test/proxy?mode=custom",
    }),
    undefined,
  );
});

test("S3 Express buckets and Express or Outposts aliases require the SDK signer", () => {
  for (const bucket of [
    "bundles--usw2-az1--x-s3",
    "bundles--usw2-az1--xa-s3",
    `bundles-o${"a".repeat(42)}--op-s3`,
  ]) {
    const sign = createContentBundleUrlSigner({ ...r2, bucket });
    assert.equal(sign, undefined, bucket);
  }
});

test("the SDK retains validation of malformed region labels", () => {
  for (const region of ["-region", "region-", "a".repeat(64)]) {
    const sign = createContentBundleUrlSigner({ ...r2, region });
    assert.equal(sign, undefined, region);
  }
});

test("median signing time for 250 distinct content bundles is below 5 ms", (t) => {
  const sign = createContentBundleUrlSigner(r2);
  assert.ok(sign);
  const batch = Array.from({ length: 250 }, (_, index) => {
    return `bundles/v1/${index.toString(16).padStart(64, "0")}.tar.gz`;
  });
  const durations = Array.from({ length: 21 }, () => {
    const start = performance.now();
    const urls = sign(batch, today);
    const duration = performance.now() - start;
    assert.equal(new Set(urls).size, batch.length);
    return duration;
  });
  const median = durations.toSorted((a, b) => {
    return a - b;
  })[10];
  t.diagnostic(
    `First batch ${durations[0].toFixed(2)} ms, median ${median.toFixed(2)} ms`,
  );
  assert.ok(median < 5);
});
