import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { randomUUID } from "node:crypto";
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
  "streams only visible status text with the owner’s recent context",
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
          ": OPENROUTER PROCESSING\n\n" +
            data +
            'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\n' +
            "data: [DONE]\n\n",
          { headers: { "Content-Type": "text/event-stream" } },
        );
      }),
    );
    const orgId = createUniqueStaffOrgIdFixture();
    const { actor } = await fixture.entitledNativeChatActor({ orgId });
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId },
      {
        [FeatureSwitchKey.InstantMode]: true,
      },
    );
    const first = await fixture.sendChatRun(actor, {
      prompt: "Prepare the launch plan",
    });
    const execution = await fixture.runExecution(first.runId);
    await fixture.completeChatRunOk(first.runId, execution.sandboxHeaders);
    await flushWaitUntilForTest();
    const prompt = "What happens next?";
    const outsider = fixture.bdd.user({ orgId });
    await updateFeatureSwitchesForUser(
      context,
      { ...outsider, orgId },
      {
        [FeatureSwitchKey.InstantMode]: true,
      },
    );
    const params = { id: first.threadId };
    await accept(
      client.preview({
        headers: fixture.sessionHeaders(outsider),
        params,
        body: { text: prompt, firstMessage: false, inputId: randomUUID() },
      }),
      [404],
    );
    const result = await accept(
      client.preview({
        headers: fixture.sessionHeaders(actor),
        params,
        body: { text: prompt, firstMessage: false, inputId: randomUUID() },
      }),
      [200],
    );
    expect(requests).toMatchObject([
      {
        model: "deepseek/deepseek-v4.1-flash-1214",
        stream: true,
        reasoning: { enabled: false },
        messages: [
          { role: "system", content: expect.any(String) },
          {
            role: "user",
            content: expect.stringMatching(
              /Prepare the launch plan.*What happens next\?/,
            ),
          },
        ],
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
      instantPreview: "Untrusted text from a legacy client",
    });
    const run = await fixture.runExecution(next.runId);
    expect(run.execution.prompt).toContain(prompt);
    expect(run.execution.prompt).not.toContain(
      "Untrusted text from a legacy client",
    );
    await fixture.completeChatRunOk(next.runId, run.sandboxHeaders);
  },
);

test("a first send requires opt-in and can preview before thread creation without reading another chat", async () => {
  const orgId = createUniqueStaffOrgIdFixture();
  const { actor } = await fixture.entitledNativeChatActor({ orgId });
  const requests: unknown[] = [];
  const preview =
    "A monthly price can hide a usage limit. Comparing both plans at the same usage makes the difference easier to see.";
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      requests.push(await request.json());
      return new HttpResponse(
        `data: ${JSON.stringify({ choices: [{ delta: { content: preview } }] })}\n\ndata: [DONE]\n\n`,
        { headers: { "Content-Type": "text/event-stream" } },
      );
    }),
  );
  const headers = fixture.sessionHeaders(actor);
  const params = { id: randomUUID() };
  const inputId = randomUUID();
  const text = "Compare these two plans";
  const body = { text, inputId, firstMessage: true };
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId },
    {
      [FeatureSwitchKey.InstantMode]: false,
    },
  );
  await accept(client.preview({ headers, params, body }), [403]);
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId },
    {
      [FeatureSwitchKey.InstantMode]: true,
    },
  );
  await accept(
    client.preview({
      headers,
      params,
      body: { text, inputId, streamEvents: true },
    }),
    [409],
  );
  const response = await accept(
    client.preview({ headers, params, body }),
    [200],
  );
  const stream: unknown = response.body;
  if (!(stream instanceof Blob)) {
    throw new Error("Expected NDJSON bytes");
  }
  await expect(stream.text()).resolves.toBe(JSON.stringify(preview) + "\n");
  expect(requests).toMatchObject([
    {
      stop: ["<skip>"],
      messages: [
        { role: "system", content: expect.stringContaining("90 characters") },
        {
          role: "user",
          content: expect.stringContaining(
            JSON.stringify({ history: [], request: text }),
          ),
        },
      ],
    },
  ]);
});

test("a feature override cannot grant non-staff access to the preview provider", async () => {
  const orgId = `org_${randomUUID()}`;
  const { actor } = await fixture.entitledNativeChatActor({ orgId });
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId },
    {
      [FeatureSwitchKey.InstantMode]: true,
    },
  );
  const denied = await accept(
    client.preview({
      headers: fixture.sessionHeaders(actor),
      params: { id: randomUUID() },
      body: {
        text: "What is next?",
        firstMessage: true,
        inputId: randomUUID(),
      },
    }),
    [403],
  );
  expect(denied.body.error.code).toBe("FORBIDDEN");
});
