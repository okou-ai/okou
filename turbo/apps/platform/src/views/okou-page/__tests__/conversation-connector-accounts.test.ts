import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { setupPage, click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  builtinConnector,
  connectorAccount,
  chatConnectorOverviewFixture,
  createComposerConnectorHelpers,
  SCOUT_THREAD_ID,
  OTHER_THREAD_ID,
} from "./chat-composer-connectors-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
const context = testContext();
const target = { kind: "builtin", connectorSlug: "github" } as const;
const work = "cf790000-0000-4000-a000-000000000001";

async function openChat(
  options: {
    path?: string;
  } = {},
) {
  const accounts = [
    connectorAccount({
      id: work,
      target,
      displayName: "Work",
      isDefault: true,
    }),
  ];
  createComposerConnectorHelpers(context).installComposerConnectorFixture({
    threadId: SCOUT_THREAD_ID,
    threads: [
      { id: SCOUT_THREAD_ID, title: "Repository review" },
      { id: OTHER_THREAD_ID, title: "Release planning" },
    ],
    catalog: [builtinConnector({ slug: "github", label: "GitHub" })],
    accounts,
  });
  const overview = () => {
    return chatConnectorOverviewFixture({
      target,
      label: "GitHub",
      accounts,
    });
  };
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [overview()]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    ({ respond }) => {
      return respond(200, [overview()]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        { connectionId: work, allowed: true, enabled: true, expiresAt: null },
      ]);
    },
  );
  await setupPage({
    context,
    path: options.path ?? "/chats/" + SCOUT_THREAD_ID,
  });
}
const openConnectors = (root: ParentNode = document.body) => {
  return findFastControl("button", "Connectors", root);
};
async function choices(root: ParentNode = document.body) {
  const trigger = await openConnectors(root);
  await userEvent.click(trigger);
  const row = await findFastControl("button", /GitHub/);
  click(row);
  const panel = await screen.findByRole("dialog", { name: "GitHub" });
  return { row, panel, trigger };
}
test("chat-composer-chat-connector-access-011 Managing the saved Work account returns to the original composer and its draft", async () => {
  await openChat();
  const editor = await findComposerEditor();
  const text = "Use my personal GitHub account.";
  await fill(editor, text);
  const { panel, trigger } = await choices();
  click(await findFastControl("button", "Manage accounts", panel));
  const dialog = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  await within(dialog).findByText("Work");
  await findFastControl("button", "Add account", dialog);
  await waitFor(() => {
    return expect(dialog).toContainElement(
      document.activeElement as HTMLElement,
    );
  });
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  expect(location.pathname).toBe("/chats/" + SCOUT_THREAD_ID);
  expect(editor).toHaveTextContent(text);
  const reopened = await choices();
  await expect(
    findFastControl("button", "Work access, Allow, Always", reopened.panel),
  ).resolves.toBeEnabled();
});
test("chat-composer-chat-connector-access-013 Each pane opens and dismisses its own single GitHub account manager", async () => {
  await openChat({
    path: "/chats/" + SCOUT_THREAD_ID + "?sidebar=" + OTHER_THREAD_ID,
  });
  const user = userEvent.setup({ delay: null });
  for (const id of [SCOUT_THREAD_ID, OTHER_THREAD_ID, SCOUT_THREAD_ID]) {
    const pane = await waitFor(() => {
      const el = document.querySelector<HTMLElement>(
        '[data-chat-thread-container-id="' + id + '"]',
      );
      if (!el) {
        throw new Error("Missing chat pane " + id);
      }
      return el;
    });
    const { panel, trigger } = await choices(pane);
    click(await findFastControl("button", "Manage accounts", panel));
    const dialog = await screen.findByRole("dialog", {
      name: "Manage GitHub accounts",
    });
    await within(dialog).findByText("Work");
    expect(
      screen.getAllByRole("dialog", { name: "Manage GitHub accounts" }),
    ).toHaveLength(1);
    await user.keyboard("{Escape}");
    await waitFor(() => {
      return expect(trigger).toHaveFocus();
    });
  }
});
test("chat-composer-chat-connector-access-003 the same composer opens account controls and connector discovery", async () => {
  await openChat();
  const { panel } = await choices();
  await findFastControl("button", "Work access, Allow, Always", panel);
  await userEvent.keyboard("{Escape}");
  click(await findFastControl("button", "Add connectors"));
  const directory = await screen.findByRole("dialog", { name: "Connectors" });
  await expect(
    within(directory).findByRole("radio", { name: "Custom" }),
  ).resolves.toBeEnabled();
  expect(within(directory).getByRole("textbox")).toBeEnabled();
});
