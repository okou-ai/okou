import { describe, expect, it } from "vitest";

import {
  derivePlatformServiceOrigin,
  okouApiPreviewJobRef,
} from "../platform-service-origin";

describe("derivePlatformServiceOrigin", () => {
  it.each([
    ["pr-59648-api.omby.ai", "pr-59648"],
    ["staging-api.omby.ai", "staging"],
    ["okou-api-preview-pr-59648.vm0.workers.dev", "pr-59648"],
    ["okou-api-preview-staging.vm0.workers.dev", "staging"],
  ])("identifies the same App for preview API %s", (host, ref) => {
    expect(okouApiPreviewJobRef(host)).toBe(ref);
    expect(derivePlatformServiceOrigin(`https://${host}`, "app")).toBe(
      `https://${ref}-app.omby.ai`,
    );
    expect(derivePlatformServiceOrigin(`https://${host}`, "api")).toBe(
      `https://${host}`,
    );
  });

  it.each([
    "pr-0-api.omby.ai",
    "pr-046-api.omby.ai",
    "staging-api.omby.ai.",
    "pr-59648-api.omby.ai.other.test",
    "other-api.omby.ai",
    "api.okou.ai",
    "okou-api-preview-pr-59648.other.workers.dev",
    `pr-${"1".repeat(44)}-api.omby.ai`,
  ])("rejects untrusted API host %s", (host) => {
    expect(okouApiPreviewJobRef(host)).toBeNull();
  });

  it.each([
    ["https://app.okou.ai", "https://api.okou.ai"],
    ["https://pr-59648-app.omby.ai", "https://pr-59648-api.omby.ai"],
    ["https://pr-42-app.omby.ai", "https://pr-42-api.omby.ai"],
    ["https://staging-app.omby.ai", "https://staging-api.omby.ai"],
    [
      "https://pr-42-app-okou-app-preview.vm0.workers.dev",
      "https://pr-42-api.omby.ai",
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

  it.each([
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
    ["https://app.okou.ai", "https://api.okou.ai"],
    ["http://localhost:3002", "http://localhost:3002"],
  ])(
    "retains the matching Worker for an older Desktop at %s",
    (origin, expected) => {
      expect(
        derivePlatformServiceOrigin(origin, "api", {
          usePreviewGateway: false,
        }),
      ).toBe(expected);
    },
  );
});
