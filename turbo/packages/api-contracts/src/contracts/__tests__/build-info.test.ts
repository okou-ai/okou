import { describe, expect, it } from "vitest";

import { buildInfoContract, buildInfoResponseSchema } from "../build-info";

const TEST_SHA = "0123456789abcdef0123456789abcdef01234567";

describe("build info contract", () => {
  it("defines the build info endpoint", () => {
    expect(buildInfoContract.get.method).toBe("GET");
    expect(buildInfoContract.get.path).toBe("/api/build-info");
  });

  it("accepts a valid build info response body", () => {
    expect(
      buildInfoResponseSchema.parse({ commitSha: TEST_SHA, version: "1.2.3" }),
    ).toEqual({
      commitSha: TEST_SHA,
      version: "1.2.3",
    });
    expect(
      buildInfoResponseSchema.parse({ commitSha: null, version: null }),
    ).toEqual({ commitSha: null, version: null });
    expect(buildInfoResponseSchema.parse({ commitSha: TEST_SHA })).toEqual({
      commitSha: TEST_SHA,
    });
  });
});
