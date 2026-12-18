import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import {
  assistantEvent,
  promptEvent,
  publishRunUpdate,
} from "./chat-run-test-fixtures.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  chatEventsContract,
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

test.each(["complete", "streaming"])(
  "Instant mode only hands off the matching draft (%s)",
  async (phase) => {
    const thread = continuityThread(879, 1, "Geometry");
    const workspace = installContinuityWorkspace(context, {
      caseId: 879,
      chatEventRows: [],
      threads: [thread],
    });
    const release = context.mocks.deferred<void>();
    let inputId = "";
    const eventId = crypto.randomUUID();
    const texts: string[] = [];
    context.mocks.api(
      chatThreadInstantContract.preview,
      ({ body, respond }) => {
        inputId = body.inputId!;
        texts.push(body.text);
        return respond(
          200,
          new ReadableStream<Uint8Array>({
            async start(controller) {
              controller.enqueue(
                new TextEncoder().encode(
                  JSON.stringify({
                    inputId,
                    eventId,
                  }) + "\n",
                ),
              );
              controller.enqueue(
                new TextEncoder().encode(
                  JSON.stringify("Preview of " + body.text) + "\n",
                ),
              );
              if (phase === "streaming" && body.text === "Squares") {
                await release.promise;
                controller.enqueue(
                  new TextEncoder().encode(
                    JSON.stringify(" after send") + "\n",
                  ),
                );
              }
              controller.close();
            },
          }),
        );
      },
    );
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
      featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
    });
    const editor = await findComposerEditor();
    await fill(editor, "Triangles");
    await waitFor(() => {
      expect(texts).toStrictEqual(["Triangles"]);
    });
    expect(screen.queryByText("Preview of Triangles")).toBeNull();
    await fill(editor, "Squares");
    await waitFor(() => {
      expect(texts).toStrictEqual(["Triangles", "Squares"]);
    });
    expect(screen.queryByText(/Preview of/)).toBeNull();
    expect(screen.queryByText("Working…")).toBeNull();
    click(await findFastControl("button", "Send"));
    await waitFor(() => {
      expect(sends).toMatchObject([
        {
          prompt: "Squares",
          instantPreview: "Preview of Squares",
          clientEventId: inputId,
        },
      ]);
    });
    const preview = await screen.findByText("Preview of Squares");
    const working = screen.getByText("Working…");
    expect(working).toBeVisible();
    expect(working).toAppearBefore(preview);
    release.resolve();
    await screen.findByText(
      phase === "streaming"
        ? "Preview of Squares after send"
        : "Preview of Squares",
    );
    expect(texts).toStrictEqual(["Triangles", "Squares"]);
    const runId = crypto.randomUUID();
    workspace.setChatEventRows(
      mockChatEventRows(
        normalizeMockChatEvents(
          [
            promptEvent({ id: inputId, runId, seqId: 1, text: "Squares" }),
            assistantEvent({
              id: crypto.randomUUID(),
              runId,
              seqId: 2,
              text: "Four equal sides.",
            }),
          ],
          thread.id,
        ),
      ),
    );
    publishRunUpdate(thread.id);
    await screen.findByText("Four equal sides.");
    expect(screen.queryByText("Working…")).toBeNull();
    expect(screen.getByText(/^Working for /u)).toBeVisible();
    expect(screen.queryByText(/Preview of Squares/)).toBeNull();
  },
);

test("Sending an edit while its preview is pending never reveals the old answer", async () => {
  const thread = continuityThread(881, 1, "Colors");
  const workspace = installContinuityWorkspace(context, {
    caseId: 881,
    chatEventRows: [],
    threads: [thread],
  });
  const release = context.mocks.deferred<void>();
  const ids = new Map<string, string>();
  context.mocks.api(
    chatThreadInstantContract.preview,
    async ({ body, respond }) => {
      ids.set(body.text, body.inputId!);
      if (body.text === "Green") {
        await release.promise;
      }
      return respond(
        200,
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(
              new TextEncoder().encode(
                JSON.stringify({
                  inputId: body.inputId,
                  eventId: crypto.randomUUID(),
                }) +
                  "\n" +
                  JSON.stringify("Preview of " + body.text) +
                  "\n",
              ),
            );
            controller.close();
          },
        }),
      );
    },
  );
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
    featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
  });
  const editor = await findComposerEditor();
  await fill(editor, "Blue");
  await waitFor(() => {
    expect(ids.has("Blue")).toBeTruthy();
  });
  expect(screen.queryByText("Preview of Blue")).toBeNull();
  await fill(editor, "Green");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(ids.has("Green")).toBeTruthy();
    expect(sends).toMatchObject([
      { prompt: "Green", clientEventId: ids.get("Green"), instantPreview: "" },
    ]);
  });
  expect(ids.get("Green")).not.toBe(ids.get("Blue"));
  expect(screen.queryByText(/Preview of/)).toBeNull();
  release.resolve();
  await screen.findByText("Preview of Green");
  expect(screen.queryByText("Preview of Blue")).toBeNull();
});

test("Retrying a failed prompt restores its Instant reply without regenerating it", async () => {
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
    const header = JSON.stringify({
      inputId: body.inputId,
      eventId: crypto.randomUUID(),
    });
    return respond(
      200,
      new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(
            new TextEncoder().encode(
              header + "\n" + JSON.stringify("Four sides.") + "\n",
            ),
          );
          controller.close();
        },
      }),
    );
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
  await waitFor(() => {
    expect(previews).toStrictEqual([prompt]);
  });
  click(await findFastControl("button", "Send"));
  await screen.findByText("Four sides.");
  fail.resolve();
  const retry = await findFastControl("button", "Retry sending message");
  await waitFor(() => {
    expect(screen.queryByText("Four sides.")).toBeNull();
  });
  click(retry);
  await screen.findByText("Four sides.");
  await waitFor(() => {
    expect(requests).toHaveLength(2);
  });
  expect(requests[1]).toStrictEqual(requests[0]);
  expect(previews).toStrictEqual([prompt]);
});

test("Unsent text stays out of preview requests when Instant mode is disabled", async () => {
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
