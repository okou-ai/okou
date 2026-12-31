import { describe, expect, it } from "vitest";

import { runResultSchema } from "../runs";

describe("Run completion results", () => {
  it("reads storage output versions", () => {
    const result = {
      storageOutputs: [
        {
          name: "memory",
          version: "version",
          missingRootPolicy: "preserveParentVersion",
        },
      ],
    };
    expect(runResultSchema.parse(result)).toStrictEqual(result);
  });
});
