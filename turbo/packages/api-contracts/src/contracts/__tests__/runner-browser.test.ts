import { expect, it } from "vitest";

import { runnerBrowserInvalidateSchema } from "../runner-browser";

const runId = "92eb1ddc-43f7-496b-b5cc-bbd3340b121b";
const instanceId = "593a6a18-f97b-425b-98c1-1397ed37cab2";

it("accepts an exact Browser instance or an explicit Run-wide invalidation", () => {
  for (const target of [instanceId, null]) {
    const notification = { runId, instanceId: target };
    expect(runnerBrowserInvalidateSchema.parse(notification)).toStrictEqual(
      notification,
    );
  }
});

it("rejects a missing scope, malformed IDs, and extra keys", () => {
  const malformed = [
    { runId },
    { runId, instanceId: undefined },
    { runId, instanceId: "invalid" },
    { runId: "invalid", instanceId },
    { runId, instanceId, extra: true },
  ];
  for (const notification of malformed) {
    expect(runnerBrowserInvalidateSchema.safeParse(notification).success).toBe(
      false,
    );
  }
});
