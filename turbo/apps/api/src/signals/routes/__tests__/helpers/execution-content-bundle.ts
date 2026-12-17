import { createHash } from "node:crypto";
import { expect } from "vitest";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { readContentBundle } from "@okouai/core/content-bundle";
import { mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { seededSkillBundleArchive } from "../../../../test-fixtures/seeded-skill-bundle-archive";

/** Isolate virtual-hosted R2 from the developer's S3 settings and AWS profiles. */
export function mockR2BundleSigning(home = import.meta.dirname) {
  mockEnv("S3_ENDPOINT", undefined);
  mockEnv("S3_REGION", undefined);
  mockEnv("S3_FORCE_PATH_STYLE", undefined);
  mockOptionalEnv("HOME", home);
  mockOptionalEnv("AWS_PROFILE", undefined);
  mockOptionalEnv("AWS_CONFIG_FILE", undefined);
  mockOptionalEnv("AWS_SHARED_CREDENTIALS_FILE", undefined);
  mockOptionalEnv("AWS_RESPONSE_CHECKSUM_VALIDATION", undefined);
  mockOptionalEnv("AWS_USE_FIPS_ENDPOINT", undefined);
  mockOptionalEnv("AWS_USE_DUALSTACK_ENDPOINT", undefined);
}

/** Inspect new or baseline external S3 fixture bytes using the execution reference. */
export function readExecutionContentBundle(
  objects: ReadonlyMap<string, Buffer>,
  reference: ContentBundle & { readonly downloadUrl: string },
): ReadonlyMap<string, Buffer> {
  const key = `bundles/v1/${reference.sha256}.tar.gz`;
  const url = new URL(reference.downloadUrl);
  expect(url.protocol).toBe("https:");
  // A cached URL can come from a different valid external signer fixture.
  // Its object can be the key alone or include a bucket/path prefix.
  const objectPath =
    url.searchParams.get("object") ?? decodeURIComponent(url.pathname);
  expect(`/${objectPath}`.endsWith(`/${key}`)).toBeTruthy();
  const archive = objects.get(key) ?? seededSkillBundleArchive(key);
  if (!archive) {
    throw new Error("Execution content bundle was not published to S3");
  }
  expect(archive).toHaveLength(reference.archiveBytes);
  expect(createHash("sha256").update(archive).digest("hex")).toBe(
    reference.sha256,
  );
  return new Map(
    readContentBundle(archive, {
      sha256: reference.sha256,
      archiveBytes: reference.archiveBytes,
    }).map((file) => {
      return [file.path, file.content];
    }),
  );
}
