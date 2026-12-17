import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { welcomeChatThreadsContract } from "@okouai/api-contracts/contracts/welcome-chat-threads";
import { randomUUID } from "node:crypto";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockEnv } from "../../../../lib/env";
import { artifactCatalogRoutes } from "../../artifact-catalog";
import { chatThreadRoutes } from "../../chat-threads";
import { sharedThreadRoutes } from "../../shared-threads";
import { welcomeChatThreadRoutes } from "../../welcome-chat-threads";
import type { ApiTestUser } from "./api-bdd";
import { projectChatEventRows } from "./chat-event-test-reader";
import { createRouteMocks } from "./route-test";
import { installSharedThreadStorage } from "./shared-thread-storage";

export function createThreadSharingFixture(context: TestContext) {
  const headers = Object.freeze({ authorization: "Bearer clerk-session" });
  const app = setupApp({
    context,
    routes: [
      ...sharedThreadRoutes,
      ...artifactCatalogRoutes,
      ...welcomeChatThreadRoutes,
      ...chatThreadRoutes,
    ],
  });

  const shares = app(sharedThreadsContract);
  const welcomeThreads = app(welcomeChatThreadsContract);
  const threadEvents = app(chatThreadEventsContract);

  function signIn(user: ApiTestUser | null) {
    if (!user) {
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      return {};
    }
    createRouteMocks(context).clerk.session(
      user.userId,
      user.orgId,
      user.orgRole ?? "org:admin",
    );
    return headers;
  }

  /** A member's Thread with one durable text-only message; returns its ID and text. */
  async function threadWithMessage(member: ApiTestUser): Promise<{
    readonly threadId: string;
    readonly eventId: string;
    readonly content: string;
  }> {
    const created = await accept(
      welcomeThreads.create({
        headers: signIn(member),
        body: { clientThreadId: randomUUID() },
      }),
      [201],
    );
    const threadId = created.body.id;
    const listed = await accept(
      threadEvents.rows({
        headers: signIn(member),
        params: { threadId },
        query: { sinceSeqId: 0, limit: 50 },
      }),
      [200],
    );
    const events = projectChatEventRows(listed.body.rows);
    const message = events.find((event) => {
      return event.eventType === "output.message";
    });
    if (
      !message ||
      message.eventType !== "output.message" ||
      !message.content
    ) {
      throw new Error("Expected a text message in the Thread");
    }
    return { threadId, eventId: message.id, content: message.content };
  }

  function setupVisibilityStorage() {
    mockEnv("R2_HOSTED_SITES_BUCKET_NAME", "test-hosted-sites");
    installSharedThreadStorage(context);
  }

  return { app, shares, signIn, threadWithMessage, setupVisibilityStorage };
}
