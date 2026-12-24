import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import {
  chatThreadByIdContract,
  chatThreadPinContract,
  chatThreadPinOrderContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  chatListThread,
  chatListAuth,
  installChatListStream,
  installActiveChatBoundaries,
  sidebarThreadTitles,
  sidebarThreadLinks,
} from "./chat-list-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext();
async function arrange() {
  const rows = [
    "First pin",
    "Hidden archive",
    "Last pin",
    "Regular thread",
  ].map((name, i) => {
    return chatListThread(
      i + 1,
      name,
      i === 3
        ? {}
        : {
            pinOrder: "a" + i,
            pinnedAt: "2026-06-17T12:00:00Z",
            archived: i === 1,
          },
    );
  });
  installChatListStream(context, { caseId: 81, snapshot: rows });
  installActiveChatBoundaries(context);
  await setupPage({ context, auth: chatListAuth(81), path: "/?compose=1" });
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "First pin",
      "Last pin",
      "Regular thread",
    ]);
  });
  return rows;
}
async function action(id: string, label: string) {
  const link = sidebarThreadLinks().find((node) => {
    return node.dataset.sidebarChatThreadId === id;
  })!;
  const row = link.closest<HTMLElement>("[data-sidebar-chat-thread-row-id]")!;
  const user = userEvent.setup({ delay: null });
  await user.click(await findFastControl("button", "Open chat menu", row));
  const choice = await waitFor(() => {
    const item = queryAllByRoleFast("menuitem").find((node) => {
      return node.textContent?.includes(label);
    });
    expect(item).toBeDefined();
    return item!;
  });
  await user.click(choice);
}
test("sidebar-pin-order-003 Moving the last visible pin up crosses the archived rank without revealing the archived conversation", async () => {
  context.mocks.api(chatThreadPinOrderContract.reorder, ({ respond }) => {
    return respond(204);
  });
  const rows = await arrange();
  await action(rows[2]!.id, "Move up");
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "Last pin",
      "First pin",
      "Regular thread",
    ]);
  });
});
test("Moving a pin between equal ranks waits for the affected neighbor's deletion", async () => {
  const pinnedAt = "2026-06-17T12:00:00Z";
  const top = chatListThread(3, "Top", { pinnedAt, pinOrder: "a0" });
  const middle = chatListThread(2, "Middle", { pinnedAt, pinOrder: "a0" });
  const bottom = chatListThread(1, "Bottom", { pinnedAt, pinOrder: "a1" });
  const deleting = context.mocks.deferred<string>();
  const finish = context.mocks.deferred<void>();
  const writes: string[] = [];
  installChatListStream(context, {
    caseId: 82,
    snapshot: [top, middle, bottom],
  });
  installActiveChatBoundaries(context);
  context.mocks.api(
    chatThreadByIdContract.delete,
    async ({ params, respond }) => {
      deleting.resolve(params.id);
      await finish.promise;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    },
  );
  context.mocks.api(
    chatThreadPinOrderContract.reorder,
    ({ params, respond }) => {
      writes.push(params.id);
      return respond(204);
    },
  );
  await setupPage({ context, auth: chatListAuth(82), path: "/?compose=1" });
  const original = ["Top", "Middle", "Bottom"];
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual(original);
  });
  await action(middle.id, "Delete");
  const dialog = await screen.findByRole("dialog", { name: "Delete chat?" });
  try {
    click(await findFastControl("button", "Delete", dialog));
    await expect(deleting.promise).resolves.toBe(middle.id);
    await action(bottom.id, "Move up");
    await screen.findByText("Deleting…");
    expect(writes).toStrictEqual([]);
    expect(sidebarThreadTitles()).toStrictEqual(original);
  } finally {
    finish.resolve();
  }
  await screen.findByText("Chat thread not found");
  await action(bottom.id, "Move up");
  await waitFor(() => {
    expect(writes).toHaveLength(2);
    expect(writes).toContain(bottom.id);
    expect(writes).toContain(middle.id);
    expect(sidebarThreadTitles()).toStrictEqual(["Top", "Bottom", "Middle"]);
  });
});

test("sidebar-pin-order-006 Pinning a regular conversation places it ahead of the earliest pin while the server confirmation is withheld", async () => {
  const waiting = context.mocks.deferred<void>(),
    sent = context.mocks.deferred<{ id: string; rank: string | undefined }>();
  context.mocks.api(
    chatThreadPinContract.pin,
    async ({ params, query, respond }) => {
      sent.resolve({ id: params.id, rank: query?.pinOrder });
      await waiting.promise;
      return respond(204);
    },
  );
  const rows = await arrange();
  await action(rows[3]!.id, "Pin");
  const received = await sent.promise;
  expect(received.id).toBe(rows[3]!.id);
  expect(typeof received.rank).toBe("string");
  expect(received.rank! < "a0").toBeTruthy();
  await waitFor(() => {
    return expect(sidebarThreadTitles()).toStrictEqual([
      "Regular thread",
      "First pin",
      "Last pin",
    ]);
  });
});
