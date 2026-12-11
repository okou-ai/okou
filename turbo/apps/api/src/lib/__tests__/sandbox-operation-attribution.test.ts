import { describe, expect, it } from "vitest";

import { sandboxOperationSourceDimensions } from "../sandbox-operation-attribution";

describe("sandbox operation attribution", () => {
  it("emits framework and subscription_provider_type for Antigravity runs", () => {
    const dimensions = sandboxOperationSourceDimensions({
      launchFramework: "antigravity",
      modelProvider: "antigravity",
    });

    expect(dimensions).toStrictEqual({
      source: "sandbox",
      framework: "antigravity",
      subscription_provider_type: "antigravity",
    });
  });

  it("omits subscription_provider_type for built-in and non-subscription runs", () => {
    const dimensions = sandboxOperationSourceDimensions({
      launchFramework: "pi",
      modelProvider: "built-in",
    });

    expect(dimensions).toStrictEqual({
      source: "sandbox",
      framework: "pi",
    });
  });

  it("omits framework when launchSnapshot is absent", () => {
    const dimensions = sandboxOperationSourceDimensions({
      launchFramework: null,
      modelProvider: null,
    });

    expect(dimensions).toStrictEqual({
      source: "sandbox",
    });
  });

  it("attaches runner_auth_type and runner source for runless operations", () => {
    const dimensions = sandboxOperationSourceDimensions({
      runnerAuthType: "official-runner",
    });

    expect(dimensions).toStrictEqual({
      source: "runner",
      runner_auth_type: "official-runner",
    });
  });
});
