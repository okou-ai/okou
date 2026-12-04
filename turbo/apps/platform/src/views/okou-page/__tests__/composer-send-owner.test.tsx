import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { chatEventRowSchema } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  continuityEventRow,
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
const context = testContext();
test("Opening a side pane releases the retained composer's old send lock without aborting its request", async () => {
  const main = continuityThread(984, 1, "Main conversation");
  const side = continuityThread(984, 2, "Reference conversation");
  const workspace = installContinuityWorkspace(context, {
    caseId: 984,
    threads: [main, side],
  });
  const pending = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  const firstPrompt = "Keep this send running across navigation";
  const nextPrompt = "Send from the new composer owner";
  context.mocks.api(
    chatEventsContract.send,
    async ({ body, respond, withSignal }) => {
      const first = body.prompt === firstPrompt;
      if (first) {
        received.resolve();
        await withSignal(pending.promise);
      }
      return respond(400, {
        error: {
          code: "BAD_REQUEST",
          message: first
            ? "Original send finished after navigation"
            : "Follow-up send reached the server",
        },
      });
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}`,
  });
  try {
    await fill(await findComposerEditor(), firstPrompt);
    await waitFor(() => {
      return expect(getAction("button", "Send")).toBeEnabled();
    });
    click(getAction("button", "Send"));
    await received.promise;

    fireEvent.click(continuitySidebarLink(side.id), { altKey: true });
    await screen.findByText("Reference conversation", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    expect(location.pathname).toBe(`/chats/${main.id}`);
    expect(new URLSearchParams(location.search).get("sidebar")).toBe(side.id);

    const editor = await findComposerEditor();
    const composer = editor.closest('[data-slot="chat-composer-card"]')!;
    await fill(editor, nextPrompt);
    await waitFor(() => {
      return expect(getAction("button", "Send", composer)).toBeEnabled();
    });
    click(getAction("button", "Send", composer));
    await screen.findByText("Follow-up send reached the server");

    pending.resolve();
    await screen.findByText("Original send finished after navigation");
  } finally {
    if (!pending.settled()) {
      pending.resolve();
    }
  }
});

test("Navigating away does not abort an in-flight error-recovery retry", async () => {
  const main = continuityThread(986, 1, "Failed conversation");
  const side = continuityThread(986, 2, "Next conversation");
  const runId = "98600000-0000-4000-8000-000000000001";
  const workspace = installContinuityWorkspace(context, {
    caseId: 986,
    threads: [main, side],
    chatEventRows: [
      continuityEventRow(986, 1, main.id, "input.prompt", {
        runId,
        payload: {
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "Run the report" }],
          },
        },
      }),
      continuityEventRow(986, 2, main.id, "output.error", {
        runId,
        payload: {
          error: "This model is busy right now",
        },
      }),
      chatEventRowSchema.parse({
        ...continuityEventRow(986, 3, main.id, "run.failed", {
          runId,
          payload: {
            error: "This model is busy right now",
          },
        }),
        failureReason: "provider_overloaded",
      }),
    ],
  });
  const received = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  let retryAborted = false;
  let retryCompleted = false;
  context.mocks.api(
    chatEventsContract.send,
    async ({ respond, withSignal }) => {
      received.resolve();
      try {
        await withSignal(pending.promise);
        retryCompleted = true;
      } catch (error) {
        retryAborted = true;
        throw error;
      }
      return respond(201, {
        threadId: main.id,
      });
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}`,
  });
  try {
    const retryButton = await findAction("button", "Try again");
    await waitFor(() => {
      return expect(retryButton).toBeEnabled();
    });
    click(retryButton);
    await received.promise;

    click(continuitySidebarLink(side.id));
    await waitFor(() => {
      expect(location.pathname).toBe(`/chats/${side.id}`);
      expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
        "Next conversation",
      );
    });

    pending.resolve();
    await waitFor(() => {
      expect(retryCompleted).toBeTruthy();
    });
    expect(retryAborted).toBeFalsy();
  } finally {
    if (!pending.settled()) {
      pending.resolve();
    }
  }
});
