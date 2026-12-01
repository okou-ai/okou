import {
  chatConnectorAccessContract,
  type ChatConnectorAccess,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { remotesContract } from "@okouai/api-contracts/contracts/remotes";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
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
    remoteHost?: string;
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
  function access(): ChatConnectorAccess {
    return {
      target,
      accounts: accounts.map((a) => {
        return {
          connectionId: a.id,
          displayName: a.displayName,
          defaultEnabled: true,
          isDefault: a.isDefault,
          overrideEnabled: null,
          enabled: true,
        };
      }),
      currentConnectionId: work,
      available: true,
    };
  }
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
      access: access(),
    });
  };
  context.mocks.api(chatConnectorAccessContract.overview, ({ respond }) => {
    return respond(200, [overview()]);
  });
  context.mocks.api(
    chatConnectorAccessContract.overviewTarget,
    ({ respond }) => {
      return respond(200, { connector: overview() });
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
  if (options.remoteHost) {
    mockChatLifecycle(context, {
      threadId: SCOUT_THREAD_ID,
      cloudBrowserEnabled: true,
    });
    const host = {
      connectionId: crypto.randomUUID(),
      displayName: options.remoteHost,
      defaultEnabled: true,
    };
    context.mocks.api(remotesContract.overview, ({ respond }) => {
      return respond(200, {
        computerUseHosts: [],
        cloudBrowserAvailable: true,
        cloudBrowserEnabledByDefault: true,
        sshHosts: [host],
        vncHosts: [],
      });
    });
    context.mocks.api(
      chatRemoteAccessContract.listThreadAccess,
      ({ respond }) => {
        return respond(200, {
          ssh: [
            {
              ...host,
              enabled: true,
              source: "default",
              overrideEnabled: null,
            },
          ],
          vnc: [],
        });
      },
    );
  }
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
  click(trigger);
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
test("chat-composer-chat-connector-access-003 the same composer opens its enabled remote host and connector discovery", async () => {
  await openChat({ remoteHost: "Build host" });
  const { panel, trigger } = await choices();
  await findFastControl("button", "Work access, Allow, Always", panel);
  await userEvent.keyboard("{Escape}");
  const menu = await screen.findByRole("dialog", { name: "Connectors" });
  await expect(within(menu).findByText("Your computer")).resolves.toBeVisible();
  await findFastControl("button", "Connect my computer", menu);
  await expect(
    within(menu).findByRole("switch", { name: /cloud browser/i }),
  ).resolves.toBeChecked();
  click(await findFastControl("button", /^Remote access/, menu));
  const remote = await screen.findByRole("dialog", { name: "Remote access" });
  await expect(
    within(remote).findByRole("combobox", { name: "SSH Build host" }),
  ).resolves.toHaveTextContent(/On/);
  click(await findFastControl("button", "Close", remote));
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  click(trigger);
  click(await findFastControl("button", "Add connectors"));
  const directory = await screen.findByRole("dialog", { name: "Connectors" });
  await expect(
    within(directory).findByRole("radio", { name: "Custom" }),
  ).resolves.toBeEnabled();
  expect(within(directory).getByRole("textbox")).toBeEnabled();
});
