import { chatEventNormalSendBodySchema } from "@okouai/api-contracts/contracts/chat-event-send";
import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  queryButton,
  promptEvent,
  publishRunUpdate,
  RUN_PATH,
  sendText,
  NEW_CHAT_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const { installRunChat } = createChatRunFixtures(context);
const retryLabel = "Retry sending message";
const prompt = "Review the quarterly report";

test("Retrying a disconnected send keeps the original request and only one bubble through confirmation", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  const requests: unknown[] = [];
  const gate = context.mocks.deferred<void>();
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    requests.push(body);
    if (requests.length === 1) {
      return HttpResponse.error();
    }
    await gate.promise;
    return HttpResponse.json(
      { threadId: body.threadId, createdAt: "2026-08-01T10:00:01Z" },
      { status: 201 },
    );
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  const retry = await findButton(retryLabel);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
  const editor = screen.getByRole("textbox", { name: "Message" });
  await fill(editor, "Keep this separate draft");
  click(retry);
  await screen.findByText("Thinking...");
  expect(editor).toHaveTextContent("Keep this separate draft");
  await waitFor(() => {
    return expect(requests).toHaveLength(2);
  });
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(queryButton(retryLabel)).toBeNull();
  const body = chatEventNormalSendBodySchema.parse(requests[0]);
  events.push(promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }));
  gate.resolve();
  publishRunUpdate();
  await findButton("View usage");
  expect(screen.getAllByText(prompt)).toHaveLength(1);
  expect(queryButton(retryLabel)).toBeNull();
});

test("A delayed server event retires a failed message without a resend", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    events.push(
      promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }),
    );
    return HttpResponse.error();
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  await findButton(retryLabel);
  publishRunUpdate();
  await findButton("View usage");
  expect(queryButton(retryLabel)).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});

test("A failed first prompt retries inside the same new chat and remains retryable on another failure", async () => {
  const threads: string[] = [];
  installRunChat({
    onThreadCreate: ({ clientThreadId }) => {
      threads.push(clientThreadId!);
    },
  });
  const requests: unknown[] = [];
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    requests.push(await request.json());
    return HttpResponse.error();
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await sendText(prompt);
  click(await findButton(retryLabel));
  await waitFor(() => {
    return expect(requests).toHaveLength(2);
  });
  await findButton(retryLabel);
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(threads).toStrictEqual([
    chatEventNormalSendBodySchema.parse(requests[0]).threadId,
  ]);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});

test("A lost thread creation response retries the same thread before sending its first prompt", async () => {
  const creations: unknown[] = [];
  const sent = context.mocks.deferred<string | undefined>();
  installRunChat({
    onSendRequest: (body) => {
      return sent.resolve(body.threadId);
    },
  });
  context.mocks.http.post("*/api/chat-threads", async ({ request }) => {
    const body: unknown = await request.json();
    creations.push(body);
    if (creations.length === 1) {
      return HttpResponse.error();
    }
    if (!body || typeof body !== "object" || !("clientThreadId" in body)) {
      throw new Error("Missing thread identity");
    }
    return HttpResponse.json(
      {
        id: body.clientThreadId,
        title: null,
        createdAt: "2026-03-10T00:00:00Z",
        selectedModel: "claude-sonnet-5",
        serviceTier: null,
      },
      { status: 201 },
    );
  });
  await setupPage({ context, path: NEW_CHAT_PATH });
  await sendText(prompt);
  const retry = await findButton(retryLabel);
  expect(screen.queryByText("Thinking...")).toBeNull();
  expect(sent.settled()).toBeFalsy();
  click(retry);
  await waitFor(() => {
    return expect(sent.settled()).toBeTruthy();
  });
  expect(creations).toHaveLength(2);
  expect(creations[1]).toStrictEqual(creations[0]);
  expect(creations[0]).toMatchObject({ clientThreadId: await sent.promise });
});

test("A late HTTP error cannot put an already confirmed prompt back into retry", async () => {
  const events: MockChatEventInput[] = [];
  installRunChat({ chatEvents: events });
  const response = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    const body = chatEventNormalSendBodySchema.parse(await request.json());
    events.push(
      promptEvent({ id: body.clientEventId!, seqId: 1, text: prompt }),
    );
    received.resolve();
    await response.promise;
    return HttpResponse.json(
      { error: { code: "UNAVAILABLE", message: "Late gateway error" } },
      { status: 503 },
    );
  });
  await setupPage({ context, path: RUN_PATH });
  await sendText(prompt);
  await received.promise;
  publishRunUpdate();
  await findButton("View usage");
  response.resolve();
  await screen.findByText("Late gateway error");
  expect(queryButton(retryLabel)).toBeNull();
  expect(screen.getAllByText(prompt)).toHaveLength(1);
});
