import { mockReview } from "./chat-action-fixture.ts";
import { bankingWorkspaceContract } from "@okouai/api-contracts/contracts/banking";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";

import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

import { createMessageExperienceHelpers } from "./chat-message-experience-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const THREAD_ID = "b0000000-0000-4000-a000-000000000c91";
const CHANNEL = "user-org:test-user-123:org_default:member";
const TOPIC = "bankingAccessChanged";
const ANSWER = "I need read access to your bank accounts.";

function bankingLink() {
  return mockReview(
    context,
    {
      actionType: "bank.access",
      arguments: { reason: "Review this month's cash flow" },
    },
    undefined,
    { threadId: THREAD_ID },
  );
}
test("Both copies open the same verified banking request without reading bank data in chat", async () => {
  let reads = 0;
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      reads++;
      return respond(200, { connection: null, session: null, grant: null });
    },
  );
  const url = "https://app.okou.ai" + bankingLink();
  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "banking-request",
        role: "assistant",
        content: `${ANSWER}\n\n${url}\n\nSame request again:\n\n${url}`,
        runId: "d0000000-0000-4000-a000-000000000c91",
        seqId: 1,
        createdAt: "2026-11-20T09:00:00.000Z",
      },
    ],
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
  });

  await waitFor(() => {
    const cards = screen.getAllByTestId("chat-action-card");
    expect(cards).toHaveLength(2);
    for (const card of cards) {
      expect(card.querySelector("a")).toHaveAttribute("href", url);
    }
  });
  expect(reads).toBe(0);
});
async function expectBank(summary: string) {
  await waitFor(() => {
    expect(screen.getByTestId("banking-action-card")).toHaveTextContent(
      summary,
    );
  });
}
test("The authenticated bank page follows provider notifications before and after reconnect", async () => {
  let pending = false;
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      return respond(200, {
        connection: null,
        session: pending
          ? {
              id: "c0000000-0000-4000-a000-000000000001",
              mode: "connect",
              status: "pending",
              institutionLoginId: null,
            }
          : null,
        grant: null,
      });
    },
  );
  await setupPage({ context, host: "app.okou.ai", path: bankingLink() });
  await expectBank("Review this month's cash flow");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(CHANNEL, TOPIC),
    ).toBeTruthy();
  });

  pending = true;
  context.mocks.ably.triggerOnChannel(CHANNEL, TOPIC, {});

  await expectBank(
    "Waiting for Mastercard Data Connect. Finish there, then return to Chat.",
  );

  context.mocks.ably.triggerConnectionState("suspended", {
    channelName: CHANNEL,
  });
  pending = false;
  context.mocks.ably.triggerReconnect();
  context.mocks.ably.triggerOnChannel(CHANNEL, TOPIC, {});

  await expectBank("Review this month's cash flow");
});
