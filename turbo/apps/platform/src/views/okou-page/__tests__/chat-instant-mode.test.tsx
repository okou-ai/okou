import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import {
  assistantEvent,
  cancelledEvent,
  promptEvent,
  publishRunUpdate,
} from "./chat-run-test-fixtures.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatEventsContract,
  chatThreadsContract,
  chatThreadInstantContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

function statusStream(text: string) {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(JSON.stringify(text) + "\n"));
      controller.close();
    },
  });
}

test("the first send shows a plain text status before thread creation is confirmed", async () => {
  const workspace = installContinuityWorkspace(context, {
    caseId: 883,
    threads: [],
    chatEventRows: [],
  });
  const confirm = context.mocks.deferred<void>();
  const creating = context.mocks.deferred<string>();
  const previews: unknown[] = [];
  const sends: unknown[] = [];
  const status = "Checking **dates** and [availability](https://example.com)";
  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    const id = body.clientThreadId!;
    creating.resolve(id);
    await confirm.promise;
    return respond(201, {
      id,
      title: null,
      createdAt: "2026-12-18T00:00:00.000Z",
      selectedModel: "claude-sonnet-5",
      serviceTier: null,
    });
  });
  context.mocks.api(
    chatThreadInstantContract.preview,
    ({ params, body, respond }) => {
      previews.push({ id: params.id, ...body });
      return respond(200, statusStream(status));
    },
  );
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-18T00:00:00.000Z",
    });
  });
  await setupPage({
    context,
    path: "/",
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
  });
  const editor = await findComposerEditor();
  await fill(editor, "Draft dates");
  await fill(editor, "Check my calendar");
  const send = await findFastControl("button", "Send");
  expect(previews).toStrictEqual([]);
  click(send);
  const id = await creating.promise;
  try {
    await screen.findByText(status);
    expect(previews).toMatchObject([
      { id, text: "Check my calendar", firstMessage: true },
    ]);
    expect(sends).toStrictEqual([]);
  } finally {
    confirm.resolve();
  }
  await waitFor(() => {
    expect(sends).toMatchObject([
      { threadId: id, prompt: "Check my calendar" },
    ]);
  });
  expect(sends[0]).not.toHaveProperty("instantPreview");
});

test.each(["reply", "cancel", "rejection"] as const)(
  "the server replaces streamed status on %s and late fragments stay hidden",
  async (outcome) => {
    const thread = continuityThread(879, 1, "Geometry");
    const workspace = installContinuityWorkspace(context, {
      caseId: 879,
      chatEventRows: [],
      threads: [thread],
    });
    const release = context.mocks.deferred<void>();
    const texts: string[] = [];
    let inputId = "";
    context.mocks.api(
      chatThreadInstantContract.preview,
      ({ body, respond }) => {
        texts.push(body.text);
        return respond(
          200,
          new ReadableStream<Uint8Array>({
            async start(controller) {
              const encoder = new TextEncoder();
              controller.enqueue(encoder.encode('"Counting"\n" **sides**"\n'));
              await release.promise;
              controller.enqueue(encoder.encode('" Late status"\n'));
              controller.close();
            },
          }),
        );
      },
    );
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      inputId = body.clientEventId!;
      return respond(201, {
        threadId: thread.id,
        createdAt: "2026-12-18T00:00:00.000Z",
      });
    });
    await setupPage({
      context,
      path: "/chats/" + thread.id,
      ...workspace.pageOptions,
      featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
    });
    const editor = await findComposerEditor();
    await fill(editor, "Triangles");
    await fill(editor, "Squares");
    const send = await findFastControl("button", "Send");
    expect(texts).toStrictEqual([]);
    click(send);
    await screen.findByText("Counting **sides**");
    expect(texts).toStrictEqual(["Squares"]);
    await waitFor(() => {
      expect(inputId).not.toBe("");
    });
    const runId = crypto.randomUUID();
    const next = { id: crypto.randomUUID(), runId, seqId: 2 };
    const prompt = promptEvent({ id: inputId, seqId: 1, text: "Squares" });
    const events =
      outcome === "rejection"
        ? [
            prompt,
            {
              ...prompt,
              id: next.id,
              seqId: 2,
              revokesEventId: inputId,
              error: "Not accepted",
            },
          ]
        : [
            { ...prompt, runId },
            outcome === "reply"
              ? assistantEvent({ ...next, text: "Four **equal** sides." })
              : cancelledEvent(next),
          ];
    workspace.setChatEventRows(
      mockChatEventRows(normalizeMockChatEvents(events, thread.id)),
    );
    publishRunUpdate(thread.id);
    await waitFor(() => {
      expect(screen.queryByText("Counting **sides**")).toBeNull();
    });
    release.resolve();
    if (outcome === "reply") {
      await screen.findByText("equal");
    } else if (outcome === "cancel") {
      await screen.findByText("Run paused — resume anytime.");
    }
    expect(screen.queryByText(/Counting|Late status/)).toBeNull();
  },
);

test("Retrying a failed prompt restores its temporary status without regenerating it", async () => {
  const thread = continuityThread(882, 1, "Retry");
  const workspace = installContinuityWorkspace(context, {
    caseId: 882,
    chatEventRows: [],
    threads: [thread],
  });
  const fail = context.mocks.deferred<void>();
  const previews: string[] = [];
  context.mocks.api(chatThreadInstantContract.preview, ({ body, respond }) => {
    previews.push(body.text);
    return respond(200, statusStream("Counting sides"));
  });
  const requests: unknown[] = [];
  context.mocks.http.post("*/api/chat/events", async ({ request }) => {
    requests.push(await request.json());
    if (requests.length === 1) {
      await fail.promise;
      return HttpResponse.error();
    }
    return HttpResponse.json(
      { threadId: thread.id, createdAt: "2026-12-18T00:00:00.000Z" },
      { status: 201 },
    );
  });
  await setupPage({
    context,
    path: "/chats/" + thread.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
  });
  const prompt = "How many sides does a square have?";
  await fill(await findComposerEditor(), prompt);
  click(await findFastControl("button", "Send"));
  await screen.findByText("Counting sides");
  fail.resolve();
  const retry = await findFastControl("button", "Retry sending message");
  await waitFor(() => {
    expect(screen.queryByText("Counting sides")).toBeNull();
  });
  click(retry);
  await screen.findByText("Counting sides");
  await waitFor(() => {
    expect(requests).toHaveLength(2);
  });
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(previews).toStrictEqual([prompt]);
});

test("Sending a message skips preview requests when Instant mode is disabled", async () => {
  const thread = continuityThread(880, 1, "Private chat");
  const workspace = installContinuityWorkspace(context, {
    caseId: 880,
    threads: [thread],
  });
  const texts: string[] = [];
  context.mocks.api(chatThreadInstantContract.preview, ({ body, respond }) => {
    texts.push(body.text);
    return respond(503, {
      error: { code: "PROVIDER_UNAVAILABLE", message: "Unavailable" },
    });
  });
  const sends: unknown[] = [];
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    return respond(201, {
      threadId: thread.id,
      createdAt: "2026-12-18T00:00:00.000Z",
    });
  });
  await setupPage({
    context,
    path: "/chats/" + thread.id,
    ...workspace.pageOptions,
    featureSwitches: { [FeatureSwitchKey.InstantMode]: false },
  });
  await fill(await findComposerEditor(), "Private draft");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(sends).toMatchObject([{ prompt: "Private draft" }]);
  });
  expect(sends[0]).not.toHaveProperty("instantPreview");
  expect(texts).toStrictEqual([]);
});
