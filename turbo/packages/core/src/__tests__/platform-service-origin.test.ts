import { describe, expect, it } from "vitest";

import { derivePlatformServiceOrigin } from "../platform-service-origin";

describe("derivePlatformServiceOrigin", () => {
  it.each([
    ["https://app.okou.ai", "https://api.okou.ai"],
    [
      "https://pr-42-app.omby.ai",
      "https://okou-api-preview-pr-42.vm0.workers.dev",
    ],
    [
      "https://staging-app.omby.ai",
      "https://okou-api-preview-staging.vm0.workers.dev",
    ],
    [
      "https://pr-42-app-okou-app-preview.vm0.workers.dev",
      "https://okou-api-preview-pr-42.vm0.workers.dev",
    ],
    ["http://localhost:3002", "http://localhost:3002"],
  ])("maps %s to %s", (origin, expected) => {
    expect(derivePlatformServiceOrigin(origin, "api")).toBe(expected);
  });

  it.each([
    ["https://pr-42-app.omby.ai", "https://pr-42-api.omby.ai"],
    ["https://staging-app.omby.ai", "https://staging-api.omby.ai"],
    [
      "https://pr-42-app-okou-app-preview.vm0.workers.dev",
      "https://pr-42-api.omby.ai",
    ],
    ["https://app.okou.ai", "https://api.okou.ai"],
    ["http://localhost:3002", "http://localhost:3002"],
  ])(
    "keeps the paired API for %s with the preview gateway enabled",
    (origin, expected) => {
      expect(
        derivePlatformServiceOrigin(origin, "api", { usePreviewGateway: true }),
      ).toBe(expected);
    },
  );
});
