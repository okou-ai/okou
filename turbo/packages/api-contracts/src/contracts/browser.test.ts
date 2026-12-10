import { describe, expect, it } from "vitest";

import { browserSessionChangedPayloadSchema } from "./realtime";
import { browserContract, browserWindowContextSchema } from "./browser";
import { runnerBrowserContract } from "./runner-browser";

const threadId = "22222222-2222-4222-8222-222222222222";

function browserResponse() {
  return {
    browser: {
      threadId,
      name: "browser",
      status: "active",
      window: {
        instanceId: "33333333-3333-4333-8333-333333333333",
        primaryWindowId: 1,
      },
      viewerUrl: `https://app.okou.ai/browsers/${threadId}`,
      liveUrl: "https://live.browser.example",
      screenshotUrl: null,
      timeoutMinutes: 240,
      idleExpiresAt: "2026-07-30T01:10:00.000Z",
      suspendedAt: null,
      suspensionReason: null,
      createdAt: "2026-07-30T01:00:00.000Z",
      updatedAt: "2026-07-30T01:00:00.000Z",
    },
    cdpUrl: "wss://cdp.browser.example",
    extension: {
      id: "44444444-4444-4444-8444-444444444444",
      runtimeId: "a".repeat(32),
      version: "1.0.0",
    },
  };
}

describe("managed browser contracts", () => {
  it("parses a thread-keyed browser response", () => {
    const { browser } = browserResponse();
    const parsed = browserContract.current.responses[200].parse({ browser });

    expect(parsed.browser).toMatchObject({
      threadId,
    });
  });

  it("preserves an assigned shared window, including native window zero", () => {
    const window = {
      instanceId: "33333333-3333-4333-8333-333333333333",
      primaryWindowId: 0,
    };
    const response = browserResponse();
    expect(
      runnerBrowserContract.use.responses[200].parse({
        ...response,
        browser: { ...response.browser, window },
      }).browser.window,
    ).toStrictEqual(window);
    expect(
      browserWindowContextSchema.safeParse({ ...window, primaryWindowId: -1 })
        .success,
    ).toBe(false);
  });

  it("parses a thread-keyed realtime payload", () => {
    expect(
      browserSessionChangedPayloadSchema.parse({ threadId }),
    ).toStrictEqual({
      threadId,
    });
  });
});
