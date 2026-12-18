import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { randomUUID } from "node:crypto";
import { chatThreadInstantContract } from "@okouai/api-contracts/contracts/chat-threads";
import { object, uuid } from "zod";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadInstantRoutes } from "../chat-threads-instant";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { OPENROUTER_URL, openRouterTextResponse } from "./helpers/openrouter";

const context = testContext();
const fixture = createChatEventsFixture(context);
const client = setupAppWithRoutes({ context, routes: chatThreadInstantRoutes })(
  chatThreadInstantContract,
);

test.each(["complete", "truncated", "pending"] as const)(
  "only accepts an owned, complete Instant stream once (%s)",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (mode) => {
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
          ...(requests.length === 1 || mode === "truncated"
            ? [{ content: "🌿".repeat(320) }]
            : [{ content: " to launch." }]),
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
    const { actor } = await fixture.entitledNativeChatActor({
      orgId: createUniqueStaffOrgIdFixture(),
    });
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
    const requestedId = randomUUID();
    const candidate = await accept(
      client.preview({
        headers: fixture.sessionHeaders(actor),
        params,
        body: { text: prompt, streamEvents: true, inputId: requestedId },
      }),
      [200],
    );
    const bytes: unknown = candidate.body;
    if (!(bytes instanceof Blob)) {
      throw new Error("Expected stream");
    }
    const [frame] = (await bytes.text()).split("\n");
    const { inputId, eventId } = object({
      inputId: uuid(),
      eventId: uuid(),
    }).parse(JSON.parse(frame ?? ""));
    expect(inputId).toBe(requestedId);
    const next = await fixture.sendChatRun(actor, {
      clientEventId: inputId,
      threadId: first.threadId,
      prompt,
      instantPreview: mode === "pending" ? "" : opening,
    });
    const run = await fixture.runExecution(next.runId);
    if (mode === "pending") {
      expect(run.execution.prompt).not.toContain("Unverified Instant opening");
      expect(run.execution.appendSystemPrompt).toContain("No text was ready");
    } else {
      expect(run.execution.prompt).toContain(opening);
    }
    expect(run.execution.prompt).toContain(prompt);
    expect(run.execution.appendSystemPrompt).toContain("okou wait");
    expect(run.execution.appendSystemPrompt).toContain("okou finish");
    const headers = {
      authorization: "Bearer " + okouTokenFromExecution(run.execution),
    };
    if (mode === "truncated") {
      await accept(
        client.resolve({ headers, body: { action: "finish" } }),
        [409],
      );
      await fixture.completeChatRunOk(next.runId, run.sandboxHeaders);
      return;
    }
    const text = opening + " to launch.";
    for (const action of ["wait", "finish"] as const) {
      const resolved = await accept(
        client.resolve({ headers, body: { action } }),
        [200],
      );
      expect(resolved.body).toStrictEqual({ eventId, text });
    }
    await accept(
      client.resolve({ headers, body: { action: "finish" } }),
      [409],
    );
    await fixture.completeChatRunOk(next.runId, run.sandboxHeaders);
    const history = await fixture.waitForThreadMessages(
      actor,
      first.threadId,
      (items) => {
        return items.some((e) => {
          return e.runId === next.runId && e.eventType === "run.completed";
        });
      },
    );
    expect(
      history.events.filter((e) => {
        return e.runId === next.runId && e.eventType === "output.message";
      }),
    ).toMatchObject([{ id: eventId, content: text }]);
  },
);

test(
  "non-staff cannot generate, inject or accept Instant replies in their own Web chat",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const orgId = `org_${randomUUID()}`;
    const { actor } = await fixture.entitledNativeChatActor({ orgId });
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId },
      {
        [FeatureSwitchKey.InstantMode]: true,
      },
    );
    const first = await fixture.sendChatRun(actor, {
      prompt: "Prepare an outline",
    });
    const execution = await fixture.runExecution(first.runId);
    await fixture.completeChatRunOk(first.runId, execution.sandboxHeaders);
    await flushWaitUntilForTest();
    const params = { id: first.threadId };
    const prompt = "What is next?";
    const clientEventId = randomUUID();
    await accept(
      client.preview({
        headers: fixture.sessionHeaders(actor),
        params,
        body: { text: prompt, streamEvents: true, inputId: clientEventId },
      }),
      [403],
    );
    const next = await fixture.sendChatRun(actor, {
      threadId: first.threadId,
      clientEventId,
      prompt,
      instantPreview: "Injected opening",
    });
    const run = await fixture.runExecution(next.runId);
    expect(run.execution.prompt).toContain(prompt);
    expect(run.execution.prompt).not.toContain("Injected opening");
    expect(run.execution.appendSystemPrompt).not.toContain("okou wait");
    const headers = {
      authorization: "Bearer " + okouTokenFromExecution(run.execution),
    };
    for (const action of ["wait", "finish"] as const) {
      await accept(client.resolve({ headers, body: { action } }), [403]);
    }
    await fixture.completeChatRunOk(next.runId, run.sandboxHeaders);
  },
);
