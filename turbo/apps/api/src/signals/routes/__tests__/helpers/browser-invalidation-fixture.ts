import { HttpResponse } from "msw";
import type { infer as zInfer } from "zod";
import type { runnerBrowserInvalidateSchema } from "@okouai/api-contracts/contracts/runner-control";
import type { BrowserSession } from "@okouai/api-contracts/contracts/browser";

import type { TestContext } from "../../../../__tests__/test-context";
import { createBrowserFixtures } from "./browser-fixture";
import { publishedChannelMessages } from "./realtime-publications";

type Batch = zInfer<typeof runnerBrowserInvalidateSchema>;

export function recordBrowserInvalidations(
  reply?: (batch: Batch) => Response | Promise<Response>,
) {
  const batches: Batch[] = [];
  function browserInvalidationReply(batch: Batch) {
    batches.push(batch);
    return reply ? reply(batch) : HttpResponse.json({ unresolvedRunIds: [] });
  }
  return { batches, browserInvalidationReply };
}

export function createBrowserInvalidationFixture(context: TestContext) {
  const fixtures = createBrowserFixtures(context, "auto");
  const topic = "browser-authority-invalidated";

  function activeWindow(browser: BrowserSession) {
    if (browser.status !== "active") {
      throw new Error("Expected an active Browser instance");
    }
    return browser.window;
  }

  function activeInstance(browser: BrowserSession) {
    return activeWindow(browser).instanceId;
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

  return {
    fixtures,
    topic,
    activeInstance,
    activeWindow,
    invalidation,
    invalidations,
  };
}
