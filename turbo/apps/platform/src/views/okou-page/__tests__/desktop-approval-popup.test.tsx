import {
  chatActionsContract,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const ACTION_ID = "f0000000-0000-4000-a000-000000000901";
const THREAD_ID = "f0000000-0000-4000-a000-000000000902";

function pendingView(): ChatActionView {
  return {
    actionId: ACTION_ID,
    schemaVersion: 1,
    threadId: THREAD_ID,
    request: {
      actionType: "connector.permission",
      arguments: { items: [{ connectorSlug: "gmail", permission: "search" }] },
    },
    status: "pending",
    continued: false,
    expiresAt: "2031-02-01T12:00:00.000Z",
    dialog: {
      title: "Review access",
      description: "Read messages",
      reviewRequired: false,
      details: ["gmail · search"],
      actions: [{ id: "approve", durations: ["1h", "24h"] }, { id: "deny" }],
    },
  };
}

function findButton(container: HTMLElement, label: string): HTMLElement {
  const match = queryAllByRoleFast("button", container).find((button) => {
    return (
      button.textContent?.trim() === label ||
      button.getAttribute("aria-label") === label
    );
  });
  if (!match) {
    throw new Error(`Button "${label}" not found`);
  }
  return match;
}

test("renders compact desktop popup shell and bridges dismiss, openThread and settled", async () => {
  const dismiss = vi.fn<() => void>();
  const settled = vi.fn<(actionId: string) => void>();
  const openThread = vi.fn<(threadId: string) => void>();
  vi.stubGlobal("okouDesktopApproval", { dismiss, settled, openThread });

  const view = pendingView();
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    return respond(200, {
      ...view,
      status: "approved",
      continued: true,
      dialog: { ...view.dialog, actions: [] },
    });
  });

  await setupPage({
    context,
    path: "/actions/" + ACTION_ID,
    host: "app.okou.ai",
  });

  const shell = await screen.findByTestId("desktop-approval-popup");
  click(findButton(shell, "Back to chat"));
  expect(openThread).toHaveBeenCalledWith(THREAD_ID);

  click(findButton(shell, "Close"));
  expect(dismiss).toHaveBeenCalledTimes(1);

  click(findButton(shell, "Allow for 1 hour"));
  await waitFor(() => {
    expect(settled).toHaveBeenCalledWith(ACTION_ID);
  });
});
