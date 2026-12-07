import { describe, expect, it } from "vitest";

import {
  applySandboxOperationAttribution,
  runSandboxOperationAttribution,
} from "../sandbox-operation-attribution";

describe("sandbox operation attribution", () => {
  it("emits framework and subscription_provider_type for Antigravity runs", () => {
    const attribution = runSandboxOperationAttribution("run-agy-1", {
      framework: "claude-code",
      launchSnapshot: { framework: "antigravity" },
      modelProvider: "antigravity",
    });

    const dimensions = applySandboxOperationAttribution(
      { source: "sandbox" },
      attribution,
    );

    expect(dimensions).toStrictEqual({
      source: "sandbox",
      framework: "antigravity",
      subscription_provider_type: "antigravity",
    });
  });

  it("falls back to agent_runs.framework when launchSnapshot is null", () => {
    const attribution = runSandboxOperationAttribution("run-codex-1", {
      framework: "codex",
      launchSnapshot: null,
      modelProvider: "codex-oauth-token",
    });

    const dimensions = applySandboxOperationAttribution(
      { source: "sandbox" },
      attribution,
    );

    expect(dimensions).toStrictEqual({
      source: "sandbox",
      framework: "codex",
      subscription_provider_type: "codex-oauth-token",
    });
  });

  it("omits subscription_provider_type for built-in and non-subscription runs", () => {
    const attribution = runSandboxOperationAttribution("run-builtin-1", {
      framework: "pi",
      launchSnapshot: { framework: "pi" },
      modelProvider: "built-in",
    });

    const dimensions = applySandboxOperationAttribution(
      { source: "sandbox" },
      attribution,
    );

    expect(dimensions).toStrictEqual({
      source: "sandbox",
      framework: "pi",
    });
  });

  it("omits framework when both launchSnapshot and framework are absent", () => {
    const attribution = runSandboxOperationAttribution("run-legacy-1", {
      framework: null,
      launchSnapshot: null,
      modelProvider: null,
    });

    const dimensions = applySandboxOperationAttribution(
      { source: "sandbox" },
      attribution,
    );

    expect(dimensions).toStrictEqual({
      source: "sandbox",
    });
  });

  it("attaches runner_auth_type and runner source for runless operations", () => {
    const dimensions = applySandboxOperationAttribution(
      { source: "sandbox", outcome: "removed" },
      { runnerAuthType: "official-runner" },
    );

    expect(dimensions).toStrictEqual({
      source: "runner",
      outcome: "removed",
      runner_auth_type: "official-runner",
    });
  });
});
