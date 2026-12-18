import { chatThreadInstantContract } from "@okouai/api-contracts/contracts/chat-threads";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadInstantRoutes } from "../chat-threads-instant";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { OPENROUTER_URL, openRouterTextResponse } from "./helpers/openrouter";

const context = testContext();
const fixture = createChatEventsFixture(context);
const client = setupAppWithRoutes({ context, routes: chatThreadInstantRoutes })(
  chatThreadInstantContract,
);

test(
  "limits the stream to visible text from the owner's conversation and hands off the opening to the next run",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const requests: unknown[] = [];
    const opening = "The next step is";
    server.use(
      http.post(OPENROUTER_URL, async ({ request }) => {
        const payload: unknown = await request.json();
        if (!payload || typeof payload !== "object" || !("stream" in payload)) {
          return openRouterTextResponse("Launch plan");
        }
        requests.push(payload);
        const data = [
          { reasoning: "private" },
          { content: opening },
          { content: "🌿".repeat(320) },
        ]
          .map((delta) => {
            return "data: " + JSON.stringify({ choices: [{ delta }] }) + "\n\n";
          })
          .join("");
        return new HttpResponse(
          ": OPENROUTER PROCESSING\n\n" + data + "data: [DONE]\n\n",
          { headers: { "Content-Type": "text/event-stream" } },
        );
      }),
    );
    const { actor } = await fixture.entitledNativeChatActor();
    const first = await fixture.sendChatRun(actor, {
      prompt: "Prepare the launch plan",
    });
    const execution = await fixture.runExecution(first.runId);
    await fixture.completeChatRunOk(first.runId, execution.sandboxHeaders);
    await flushWaitUntilForTest();
    const prompt = "What happens next?";
    const outsider = fixture.bdd.user({ orgId: actor.orgId });
    const params = { id: first.threadId };
    await accept(
      client.preview({
        headers: fixture.sessionHeaders(outsider),
        params,
        body: { text: prompt },
      }),
      [404],
    );
    const result = await accept(
      client.preview({
        headers: fixture.sessionHeaders(actor),
        params,
        body: { text: prompt },
      }),
      [200],
    );
    expect(requests).toMatchObject([
      {
        model: "deepseek/deepseek-v4.1-flash-1214",
        stream: true,
        reasoning: { enabled: false },
        messages: expect.arrayContaining([
          { role: "user", content: "Prepare the launch plan" },
          { role: "user", content: prompt },
        ]),
      },
    ]);
    const stream: unknown = result.body;
    if (!(stream instanceof Blob)) {
      throw new Error("Expected NDJSON bytes");
    }
    await expect(stream.text()).resolves.toBe(
      JSON.stringify(opening) +
        "\n" +
        JSON.stringify("🌿".repeat(300 - opening.length)) +
        "\n",
    );
    const next = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      prompt,
      instantPreview: opening,
    });
    const run = await fixture.runExecution(next.runId);
    expect(run.execution.prompt).toContain(opening);
    expect(run.execution.prompt).toContain(prompt);
    await fixture.completeChatRunOk(next.runId, run.sandboxHeaders);
  },
);
