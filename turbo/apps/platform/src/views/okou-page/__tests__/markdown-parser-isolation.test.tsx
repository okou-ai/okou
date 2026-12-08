import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { screen, waitFor, within } from "@testing-library/react";
import { test, expect } from "vitest";
import { setupPage, click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { RUN_THREAD_ID, promptEvent } from "./chat-run-test-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext(),
  user = Object.freeze({ id: "markdown-reader", fullName: "Coastal Reader" }),
  org = Object.freeze({ id: "org_markdown", name: "Harbor" });
async function fromInstructions(run: string) {
  const events = [
    promptEvent({
      id: crypto.randomUUID(),
      seqId: 1,
      text: "Read the harbor report",
      runId: run,
    }),
  ];
  mockChatLifecycle(context, {
    threadTitle: "Harbor report chat",
    threadId: RUN_THREAD_ID,
    chatEvents: events,
    activeRunIds: [run],
  });
  await setupPage({
    context,
    path: "/?settings=my-okou",
    auth: {
      user,
      organization: { activeOrg: org, memberships: [{ id: org.id }] },
    },
    featureSwitches: {
      [FeatureSwitchKey.OkouDebug]: true,
    },
  });
  const settings = await screen.findByRole("dialog");
  const instructions = await findFastControl("tab", "Instructions", settings);
  click(instructions);
  await waitFor(() => {
    expect(new URL(location.href).searchParams.get("focus")).toBe(
      "instructions",
    );
    expect(instructions).toHaveAttribute("aria-selected", "true");
  });
  click(await findFastControl("button", "Close", settings));
  click(await findFastControl("link", /Harbor report chat/));
  await screen.findByText("Read the harbor report");
  expect(location.pathname).toBe("/chats/" + RUN_THREAD_ID);
}
test("markdown-parser-isolation-002 an unfinished reply keeps bold and literal plus signs after visiting Instructions", async () => {
  const run = crypto.randomUUID();
  await fromInstructions(run);
  const channel = sessionOutputChannelName(user.id, org.id, run),
    eventId = crypto.randomUUID();
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(channel, run),
    ).toBeTruthy();
  });
  function chunk(chunkIndex: number, delta: string) {
    context.mocks.ably.triggerOnChannel(channel, run, {
      threadId: RUN_THREAD_ID,
      runId: run,
      eventId,
      runEventId: "harbor-progress",
      createdAt: "2026-08-01T09:00:00Z",
      chunkIndex,
      delta,
    });
  }
  chunk(0, "**Status** ++Reply");
  await screen.findByText(/\+\+Reply$/);
  chunk(1, "+");
  const literal = await screen.findByText(/\+\+Reply\+$/),
    bubble = literal.closest('[data-role="assistant"]');
  if (!(bubble instanceof HTMLElement)) {
    throw new Error("No rendered assistant reply");
  }
  expect(
    within(bubble).getByText("Status").closest("strong"),
  ).toBeInTheDocument();
  expect(bubble.querySelector("u")).toBeNull();
});
