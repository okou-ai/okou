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

test("Instant mode only hands off the opening for the submitted text", async () => {
  const thread = continuityThread(879, 1, "Geometry");
  const workspace = installContinuityWorkspace(context, {
    caseId: 879,
    chatEventRows: [],
    threads: [thread],
  });
  const release = context.mocks.deferred<void>();
  const inputId = crypto.randomUUID();
  const eventId = crypto.randomUUID();
  const texts: string[] = [];
  context.mocks.api(chatThreadInstantContract.preview, ({ body, respond }) => {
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
          if (body.text === "Squares") {
            await release.promise;
            controller.enqueue(
              new TextEncoder().encode(JSON.stringify(" after send") + "\n"),
            );
          }
          controller.close();
        },
      }),
    );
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
    featureSwitches: { [FeatureSwitchKey.InstantMode]: true },
  });
  const editor = await findComposerEditor();
  await fill(editor, "Triangles");
  await expect(
    screen.findByText("Preview of Triangles"),
  ).resolves.toBeInTheDocument();
  await fill(editor, "Squares");
  await expect(
    screen.findByText("Preview of Squares"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Preview of Triangles")).not.toBeInTheDocument();
  expect(texts).toStrictEqual(["Triangles", "Squares"]);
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
  release.resolve();
  await expect(
    screen.findByText("Preview of Squares after send"),
  ).resolves.toBeInTheDocument();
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
  expect(screen.queryByText("Preview of Squares after send")).toBeNull();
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
