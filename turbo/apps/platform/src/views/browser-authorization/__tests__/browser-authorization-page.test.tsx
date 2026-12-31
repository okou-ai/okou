import {
  chatActionsContract,
  type ChatActionDecision,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const id = "a4000000-0000-4000-8000-000000000001";
const path = "/actions/" + id;

test("an unavailable browser request cannot grant access", async () => {
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Authorization not found" },
    });
  });
  await setupPage({ context, path });
  await screen.findByText("Unable to load this request.");
  expect(screen.queryByText("Allow")).toBeNull();
});

test.each([true, false])(
  "the browser decision leaves continuation to the server (queued = %s)",
  async (continued) => {
    const view: ChatActionView = {
      actionId: id,
      threadId: "b0000000-0000-4000-a000-000000000951",
      schemaVersion: 1,
      expiresAt: "2099-01-01T00:00:00.000Z",
      status: "pending",
      continued: false,
      request: { actionType: "browser.authorize", arguments: {} },
      dialog: {
        title: "Allow cloud browser access?",
        description: "Use the cloud browser in this chat.",
        details: [],
        reviewRequired: false,
        actions: [{ id: "approve", durations: [] }, { id: "deny" }],
      },
    };
    const writes: ChatActionDecision[] = [];
    let callbacks = 0;
    context.mocks.api(chatActionsContract.get, ({ respond }) => {
      return respond(200, view);
    });
    context.mocks.api(
      chatActionsContract.decide,
      ({ body, params, respond }) => {
        expect(params.actionId).toBe(id);
        writes.push(body);
        return respond(200, {
          ...view,
          status: "approved",
          continued,
          dialog: { ...view.dialog, actions: [] },
        });
      },
    );
    context.mocks.api(chatEventsContract.send, ({ respond }) => {
      callbacks++;
      return respond(500, {
        error: { code: "UNEXPECTED_CALLBACK", message: "No callback expected" },
      });
    });
    const user = userEvent.setup();
    await setupPage({ context, path });
    const card = within(await screen.findByTestId("chat-action-card"));
    const button = await card.findByText("Allow");
    expect(writes).toHaveLength(0);
    await user.click(button);
    await card.findByText(continued ? /Task queued/ : "Approved");
    expect(writes).toStrictEqual([{ choice: "approve" }]);
    expect(callbacks).toBe(0);
    expect(card.queryByText("Allow")).toBeNull();
  },
);
