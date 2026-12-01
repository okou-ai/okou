import { randomUUID } from "node:crypto";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { chatThreadPdfFilenameContract } from "@okouai/api-contracts/contracts/chat-thread-pdf-filename";
import { http } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadPdfFilenameRoutes } from "../chat-thread-pdf-filename";
import { chatThreadActivitySummaryRoutes } from "../chat-threads-activity-summary";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  mockGoogleText,
  vertexTextRequest,
  vertexTextResponse,
  VERTEX_TEXT_URL,
} from "./helpers/google-text";
import { publicChatActor } from "./helpers/public-chat-actor";
import { completePublicClaudeRun } from "./helpers/public-native-run";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const chat = createChatFilesBddApi(context);
const callbacks = createWebhookCallbackApi(context);
const pdf = setupApp({ context, routes: chatThreadPdfFilenameRoutes })(
  chatThreadPdfFilenameContract,
);
const progress = setupApp({ context, routes: chatThreadActivitySummaryRoutes })(
  chatThreadActivitySummaryContract,
);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function textProvider(replies: readonly string[]) {
  mockGoogleText();
  const requests: ReturnType<typeof vertexTextRequest>[] = [];
  server.use(
    http.post(VERTEX_TEXT_URL, async ({ request }) => {
      const index = requests.length;
      requests.push(vertexTextRequest(await request.json(), request.url));
      const response = replies[index];
      if (response === undefined) {
        throw new Error("Unexpected generation request");
      }
      return vertexTextResponse(response);
    }),
  );
  return requests;
}

async function ownedInput(prompt: string) {
  const owner = await publicChatActor(context);
  const provisionalId = randomUUID();
  const run = await owner.sendChatRun(owner.actor, {
    prompt,
    clientEventId: provisionalId,
  });
  const execution = await owner.executionInput(run.runId);
  const { events } = await chat.listThreadEvents(owner.actor, run.threadId);
  const input = events.find((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.revokesEventId === provisionalId
    );
  });
  if (!input) {
    throw new Error("Expected the admitted chat input");
  }
  return {
    owner,
    run,
    input,
    provisionalId,
    runner: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

test(
  "chat-thread-pdf-filename-001 names selected canonical messages without sending unselected text",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, run, input, runner } = await ownedInput(
      "Compare the solar payback periods.",
    );
    const answer = "Roof panels recover the purchase cost in eight years.";
    await owner.run(() => {
      return completePublicClaudeRun(context, run, runner, answer);
    });
    const privateText = "Private draft on an unrelated staffing change.";
    await owner.sendChatRun(owner.actor, {
      threadId: run.threadId,
      prompt: privateText,
    });
    const { events } = await chat.listThreadEvents(owner.actor, run.threadId);
    const output = events.find((event) => {
      return event.eventType === "output.message" && event.runId === run.runId;
    });
    expect(
      events.some((event) => {
        return event.eventType === "input.prompt" && event.runId !== run.runId;
      }),
    ).toBeTruthy();
    if (!output) {
      throw new Error("Expected the completed answer in thread history");
    }

    const requests = textProvider([
      '"Solar/Payback.pdf"',
      "Solar costs",
      "Solar comparison",
    ]);
    const headers = session(owner.actor);
    const params = { threadId: run.threadId };
    const eventIds = [input.id, output.id];
    const first = await accept(
      pdf.generate({ headers, params, body: { eventIds } }),
      [200],
    );
    expect(first.body).toBe("Solar Payback");
    expect(first.headers.get("cache-control")).toBe("private, no-store");
    const second = await accept(
      pdf.generate({ headers, params, body: { eventIds } }),
      [200],
    );
    expect(second.body).toBe("Solar costs");
    await accept(
      pdf.generate({
        headers,
        params,
        body: { eventIds: [...eventIds, input.id] },
      }),
      [200],
    );
    expect(requests).toHaveLength(3);
    expect(requests[0]?.model).toBe("gemini-3.1-flash-lite");
    for (const request of requests) {
      const submitted = request.messages.find(({ role }) => {
        return role === "user";
      })?.content;
      expect(submitted).toContain("Compare the solar payback periods.");
      expect(submitted).toContain(answer);
      expect(submitted).not.toContain(privateText);
    }
  },
);

test(
  "chat-thread-pdf-filename-004 rejects unknown, private, and revoked selections before generation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, run, input, provisionalId } = await ownedInput(
      "Choose the quarterly roadmap.",
    );
    const requests = textProvider([]);
    const body = { eventIds: [input.id] };
    const params = { threadId: run.threadId };
    await accept(pdf.generate({ headers: {}, params, body }), [401]);
    const bdd = createBddApi(context);
    const peer = bdd.user({ orgId: owner.actor.orgId, orgRole: "org:member" });
    const otherOrg = bdd.user({ userId: owner.actor.userId });
    await accept(pdf.generate({ headers: session(peer), params, body }), [404]);
    await accept(
      pdf.generate({ headers: session(otherOrg), params, body }),
      [404],
    );
    const headers = session(owner.actor);
    await accept(
      pdf.generate({ headers, params: { threadId: randomUUID() }, body }),
      [404],
    );
    for (const id of [randomUUID(), provisionalId]) {
      await accept(
        pdf.generate({ headers, params, body: { eventIds: [input.id, id] } }),
        [400],
      );
    }
    const callerPrompt = { ...body, prompt: "Override the saved conversation" };
    await accept(pdf.generate({ headers, params, body: callerPrompt }), [400]);
    expect(requests).toStrictEqual([]);
  },
);

async function summarizePostedActivity(content: Record<string, unknown>) {
  const { owner, run, runner } = await ownedInput(
    "Review the current release activity.",
  );
  await callbacks.requestAgentEvents(
    {
      runId: run.runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: { content: [content] },
        },
      ],
    },
    runner,
    [200],
  );
  await flushWaitUntilForTest();
  const requests = textProvider(["Reviewing the release activity"]);
  const summary = await accept(
    progress.summarize({
      headers: session(owner.actor),
      params: { id: run.threadId },
      body: { runId: run.runId },
    }),
    [200],
  );
  expect(summary.body).toMatchObject({
    runId: run.runId,
    status: "available",
    messages: [{ text: "Reviewing the release activity" }],
  });
  expect(requests).toHaveLength(1);
  return requests[0]?.messages.find(({ role }) => {
    return role === "user";
  })?.content;
}

test(
  "run-activity-002 preserves an emoji and its following text in requested progress",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const evidence = await summarizePostedActivity({
      type: "text",
      text: "😀tail",
    });
    expect(evidence).toContain("😀tail");
  },
);

test(
  "run-activity-006 preserves ordinary tool text when progress excludes invalid Unicode",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const evidence = await summarizePostedActivity({
      type: "tool_use",
      id: "reading-release-info",
      name: "Bash",
      input: { command: "cat\u0000binary\uD800" },
    });
    expect(evidence).toContain("catbinary");
    expect(evidence).not.toContain(String.raw`\u0000`);
    expect(evidence).not.toContain(String.raw`\ud800`);
  },
);
