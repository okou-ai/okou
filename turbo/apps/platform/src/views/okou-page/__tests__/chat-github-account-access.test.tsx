import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  SCOUT_THREAD_ID,
  builtinConnector,
  connectorAccount,
  createComposerConnectorHelpers,
  permissionDetail,
  chatConnectorOverviewFixture,
} from "./chat-composer-connectors-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  connectorPermissionsContract,
  type ConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";

const context = testContext();

const github = { kind: "builtin", connectorSlug: "github" } as const;

function githubAccounts(size = 3) {
  const accounts = ["Work", "Personal", "Client"]
    .slice(0, size)
    .map((name, i) => {
      return connectorAccount({
        id: "f0000000-0000-4000-a000-00000007820" + i,
        target: github,
        displayName: name,
        isDefault: i === 0,
      });
    });
  createComposerConnectorHelpers(context).installComposerConnectorFixture({
    catalog: [builtinConnector({ slug: "github", label: "GitHub" })],
    accounts,
  });
  return accounts;
}

async function openGitHub(path: string) {
  await setupPage({ context, path });
  click(await findFastControl("button", "Connectors"));
  const trigger = await findFastControl("button", /GitHub/i);
  click(trigger);
  await screen.findByRole("group", { name: "GitHub" });
  return trigger;
}

test("chat-composer-account-selection-004 reopening the account choices shows the renamed Work account", async () => {
  const accounts = githubAccounts(1);
  context.mocks.api(connectorAccountsContract.connections, ({ respond }) => {
    return respond(200, {
      connections: accounts,
      defaultConnection: accounts[0]!,
      nextCursor: null,
    });
  });
  const trigger = await openGitHub("/chats/" + SCOUT_THREAD_ID);
  await within(screen.getByRole("group", { name: "GitHub" })).findByText(
    "Work",
  );
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  accounts[0]!.displayName = "Renamed account";
  click(trigger);
  const ui = within(await screen.findByRole("group", { name: "GitHub" }));
  await ui.findByText("Renamed account");
  expect(ui.queryByText("Work")).toBeNull();
});

async function directory(review: boolean) {
  const target = { kind: "builtin", connectorSlug: "github" } as const,
    definition = builtinConnector({
      slug: "github",
      label: "GitHub",
      hasPermissions: true,
    });
  const accounts = (
    review ? ["Pending account"] : ["Work account", "Personal account"]
  ).map((name, i) => {
    return {
      ...connectorAccount({
        target,
        id: crypto.randomUUID(),
        displayName: name,
        isDefault: i === 0,
      }),
      scopeMismatch: review,
    };
  });
  const disabled = accounts.map((a) => {
    return {
      connectionId: a.id,
      displayName: a.displayName,
      isDefault: a.isDefault,
      defaultEnabled: false,
      overrideEnabled: null,
      enabled: false,
    };
  });
  const available = {
    target,
    accounts: disabled,
    currentConnectionId: null,
    available: false,
  };
  const entry = chatConnectorOverviewFixture({
    target,
    label: "GitHub",
    hasPermissions: true,
    accounts,
    access: available,
  });
  createComposerConnectorHelpers(context).installComposerConnectorFixture({
    catalog: [definition],
    accounts,
    permissionDetails: new Map([
      ["github", permissionDetail("github", "GitHub", ["repos|write"])],
    ]),
  });
  context.mocks.api(chatConnectorAccessContract.overview, ({ respond }) => {
    return respond(200, [entry]);
  });
  context.mocks.api(
    chatConnectorAccessContract.overviewTarget,
    ({ respond }) => {
      return respond(200, { connector: entry });
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(
        200,
        accounts.map(({ id }) => {
          return {
            connectionId: id,
            allowed: false,
            enabled: false,
            expiresAt: null,
          };
        }),
      );
    },
  );
  let rules: ConnectorPermissions["grants"] = [];
  context.mocks.api(connectorPermissionsContract.get, ({ respond }) => {
    return respond(200, { target, grants: rules });
  });
  context.mocks.api(connectorPermissionsContract.apply, ({ body, respond }) => {
    rules = body.grants.map((g) => {
      return { permission: g.permission, action: g.action, expiresAt: null };
    });
    return respond(200, { target, grants: rules });
  });
  context.mocks.api(connectorAccountsContract.scopeDiff, ({ respond }) => {
    return respond(200, {
      addedScopes: ["read:user"],
      removedScopes: [],
      currentScopes: ["read:user"],
      storedScopes: [],
    });
  });
  await setupPage({ context, path: "/chats/" + SCOUT_THREAD_ID });
  const trigger = await findFastControl("button", "Connectors");
  async function open() {
    click(trigger);
    const github = await findFastControl("button", /GitHub/);
    click(github);
  }
  return { trigger, open };
}

function button(name: RegExp) {
  return waitFor(() => {
    const choices = Array.from(
      document.querySelectorAll<HTMLElement>("button,[role=menuitem]"),
    );
    const el = choices.find((e) => {
      return name.test(
        e.getAttribute("aria-label") ?? e.textContent?.trim() ?? "",
      );
    });
    if (!el) {
      throw new Error("Missing action " + name);
    }
    return el;
  });
}

test("chat-composer-chat-connector-access-001 Shared GitHub rules retain a repository denial while both account policies stay denied", async () => {
  const w = await directory(false);
  await w.open();
  async function checkAccounts() {
    for (const account of ["Work account", "Personal account"]) {
      await expect(
        findFastControl("button", `${account} access, Deny`),
      ).resolves.toBeInTheDocument();
    }
  }
  await checkAccounts();
  click(await button(/^(Manage )?Permissions/i));
  const description = await screen.findByText(
    /rules apply to this connector across your chats and accounts/i,
  );
  const dialog = description.closest("[role=dialog]") as HTMLElement;
  await within(dialog).findByText("repos|write");
  await waitFor(() => {
    return expect(dialog).toContainElement(
      document.activeElement as HTMLElement,
    );
  });
  click(await findFastControl("button", /^Deny$/, dialog));
  click(await findFastControl("button", "Apply", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  await w.open();
  await checkAccounts();
  click(await button(/^(Manage )?Permissions/i));
  const next = await screen.findByText(
    /rules apply to this connector across your chats and accounts/i,
  );
  const reopened = next.closest("[role=dialog]") as HTMLElement;
  await expect(
    findFastControl("button", /^Deny$/, reopened),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    return expect(w.trigger).toHaveFocus();
  });
});

test("chat-composer-chat-connector-access-015 Reviewing the saved account's added scope leads directly to GitHub reconnect", async () => {
  const w = await directory(true);
  await w.open();
  click(await button(/Manage accounts/i));
  click(await button(/^Account actions$/i));
  click(await button(/Review permissions/i));
  const review = (await screen.findByText("read:user")).closest(
    '[role="dialog"]',
  );
  click(await button(/^Reconnect$/));
  await waitFor(() => {
    return expect(review).not.toBeInTheDocument();
  });
  const dialog = await screen.findByRole("dialog", { name: /GitHub/i });
  await expect(
    findFastControl("button", /^Reconnect$/, dialog),
  ).resolves.toBeVisible();
});
