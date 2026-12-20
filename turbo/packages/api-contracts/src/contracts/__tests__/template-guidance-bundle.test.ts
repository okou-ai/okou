import { expect, it } from "vitest";
import { templateGuidanceBundleSchema } from "../template-guidance-bundle";

it("bounds the compressed size of a template guidance package", () => {
  const sha256 = "a".repeat(64);
  expect(
    templateGuidanceBundleSchema.safeParse({
      sha256,
      archiveBytes: 103 * 1024 * 1024,
    }).success,
  ).toBe(true);
  for (const archiveBytes of [0, -1, 1.5, 103 * 1024 * 1024 + 1]) {
    expect(
      templateGuidanceBundleSchema.safeParse({
        sha256,
        archiveBytes,
      }).success,
    ).toBe(false);
  }
});
