import type { BrowserSession } from "@okouai/api-contracts/contracts/browser";

import type { TestContext } from "../../../../__tests__/test-context";
import { createBrowserFixtures } from "./browser-fixture";
import { publishedChannelMessages } from "./realtime-publications";

export function createBrowserInvalidationFixture(context: TestContext) {
  const fixtures = createBrowserFixtures(context, "auto");
  const topic = "browser-authority-invalidated";

  function activeInstance(browser: BrowserSession) {
    if (browser.status !== "active") {
      throw new Error("Expected an active Browser instance");
    }
    return browser.window.instanceId;
  }

  function invalidation(
    runnerGroup: string,
    runId: string,
    instanceId: string | null,
  ) {
    return {
      channel: `runner-group:${runnerGroup}`,
      payload: { runId, instanceId },
    };
  }

  function invalidations() {
    return publishedChannelMessages(context.mocks, topic);
  }

  return { fixtures, topic, activeInstance, invalidation, invalidations };
}
