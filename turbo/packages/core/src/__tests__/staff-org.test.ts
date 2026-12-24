import { describe, it, expect } from "vitest";
import {
  EXTERNAL_BETA_BATCH_1_ORG_ID_HASHES,
  STAFF_ORG_ID_HASHES,
} from "../identity-hash";
import { isStaffOrg } from "../staff-org";

describe("isStaffOrg", () => {
  it("returns true for the known staff org id", () => {
    expect(isStaffOrg("org_3ANttyrbWYJk6JKRSTRLEsbsDLe")).toBe(true);
  });

  it("returns false for an arbitrary non-staff org id", () => {
    expect(isStaffOrg("org_random_xyz")).toBe(false);
  });

  it("keeps external beta organizations out of the staff allowlist", () => {
    for (const hash of EXTERNAL_BETA_BATCH_1_ORG_ID_HASHES) {
      expect(STAFF_ORG_ID_HASHES).not.toContain(hash);
    }
  });

  it("returns false for undefined", () => {
    expect(isStaffOrg(undefined)).toBe(false);
  });

  it("returns false for null", () => {
    expect(isStaffOrg(null)).toBe(false);
  });

  it("returns false for an empty string", () => {
    expect(isStaffOrg("")).toBe(false);
  });
});
