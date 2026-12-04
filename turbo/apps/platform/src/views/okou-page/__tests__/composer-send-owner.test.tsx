import { getAction } from "./connector-integrations-test-helpers.ts";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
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
