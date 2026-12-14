import { describe, expect, it } from "vitest";
import { marketingHandoffManifestSchema } from "../marketing-handoffs";
import vectors from "./fixtures/marketing-handoff-v1.json";

describe("Legacy manifest compatibility", () => {
  it.each(vectors)("reads published manifest $hash", ({ manifest }) => {
    expect(marketingHandoffManifestSchema.parse(manifest)).toStrictEqual(
      manifest,
    );
  });
});
