import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  builtinConnector,
  connectorAccount,
  createComposerConnectorHelpers,
  permissionDetail,
  SCOUT_THREAD_ID,
  chatConnectorOverviewFixture,
} from "./chat-composer-connectors-test-helpers.ts";
import {
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  namedMenuAccounts,
  openChatMenu,
} from "./composer-menu-page-fixture.ts";

const context = testContext();

const { installComposerConnectorFixture } =
  createComposerConnectorHelpers(context);

const target = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "github",
});

const work = connectorAccount({
  id: "f0000000-0000-4000-a000-000000000091",
  target,
  displayName: "Work",
  isDefault: true,
});

const personal = connectorAccount({
  id: "f0000000-0000-4000-a000-000000000092",
  target,
  displayName: "Personal",
  isDefault: false,
});

function installAccounts(personalEnabled: boolean) {
  const accounts = [work, personal];
  installComposerConnectorFixture({
    catalog: [
      builtinConnector({
        slug: "github",
        label: "GitHub",
        hasPermissions: true,
      }),
    ],
    accounts,
    permissionDetails: new Map([
      [
        "github",
        permissionDetail("github", "GitHub", ["repos|read", "repos|write"]),
      ],
    ]),
  });
  return accounts.map((account) => {
    return {
      connectionId: account.id,
      enabled: account.id === work.id || personalEnabled,
    };
  });
}

async function openMenu(label = "GitHub") {
  click(await findFastControl("button", "Connectors"));
  return await waitFor(() => {
    const row = queryAllByRoleFast("button").find((button) => {
      return button.textContent?.includes(label);
    });
    if (!row) {
      throw new Error(`${label} account row not found`);
    }
    return row;
  });
}

test("Edit member account policy in Composer and send the first message", async () => {
  const user = userEvent.setup({ delay: null });
  const policies = installAccounts(false);
  let personalPolicy = {
    connectionId: personal.id,
    allowed: false,
    enabled: false,
    expiresAt: null,
  };
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: work.id,
          allowed: true,
          enabled: true,
          expiresAt: null,
        },
        personalPolicy,
      ]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.updateAccountPolicy,
    ({ params, body, respond }) => {
      expect(params.connectionId).toBe(personal.id);
      expect(body.target).toStrictEqual(target);
      expect(body.policy).toBe("allow-always");
      personalPolicy = { ...personalPolicy, allowed: true, enabled: true };
      return respond(200, personalPolicy);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      const overview = chatConnectorOverviewFixture({
        target,
        label: "GitHub",
        accounts: [work, personal],
        policies,
        hasPermissions: true,
      });
      return respond(200, [
        {
          ...overview,
          accounts: overview.accounts.map((account) => {
            return {
              ...account,
              enabled:
                account.connectionId === personal.id
                  ? personalPolicy.enabled
                  : account.enabled,
            };
          }),
        },
      ]);
    },
  );
  await setupPage({
    context,
    path: "/",
    locale: "en-US",
  });
  const editor = await findComposer();
  await user.click(await openMenu());
  const panel = await screen.findByRole("group", { name: "GitHub" });
  await user.click(
    await findFastControl("button", "Personal access, Deny", panel),
  );
  await user.click(
    within(await screen.findByRole("menu")).getByText("Allow always"),
  );
  await expect(
    findFastControl("button", "Personal access, Allow, Always", panel),
  ).resolves.toBeEnabled();
  await user.keyboard("{Escape}{Escape}");
  await fill(editor, "Use my GitHub account");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(window.location.pathname).toMatch(/^\/chats\//u);
  });
});

test("Refresh Composer eligibility when a member policy save finishes after closing the account manager", async () => {
  const user = userEvent.setup({ delay: null });
  const committed = context.mocks.deferred<void>();
  const response = context.mocks.deferred<void>();
  const policies = installAccounts(true);
  let workPolicy = {
    connectionId: work.id,
    allowed: true,
    enabled: true,
    expiresAt: null,
  };
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        workPolicy,
        {
          connectionId: personal.id,
          allowed: true,
          enabled: true,
          expiresAt: null,
        },
      ]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      const overview = chatConnectorOverviewFixture({
        target,
        label: "GitHub",
        accounts: [work, personal],
        policies: policies.map((account) => {
          return account.connectionId === work.id
            ? { ...account, enabled: workPolicy.enabled }
            : account;
        }),
        hasPermissions: true,
      });
      return respond(200, [overview]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.updateAccountPolicy,
    async ({ params, body, respond }) => {
      expect(params.connectionId).toBe(work.id);
      expect(body.policy).toBe("deny");
      committed.resolve();
      await response.promise;
      workPolicy = { ...workPolicy, allowed: false, enabled: false };
      return respond(200, workPolicy);
    },
  );
  await setupPage({
    context,
    path: `/chats/${SCOUT_THREAD_ID}`,
    locale: "en-US",
  });
  await user.click(await openMenu());
  await user.click(await findFastControl("button", "Manage accounts"));
  const manager = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  await user.click(
    await findFastControl("button", "Work access, Allow, Always", manager),
  );
  await user.click(within(await screen.findByRole("menu")).getByText("Deny"));
  await committed.promise;
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Manage GitHub accounts" }),
    ).toBeNull();
  });
  await user.click(await openMenu());
  const accounts = within(await screen.findByRole("group", { name: "GitHub" }));
  await expect(accounts.findAllByText("Allow")).resolves.toHaveLength(2);
  response.resolve();
  await expect(accounts.findByText("Deny")).resolves.toBeInTheDocument();
});

test("Opening connector permissions from the Composer popover closes the popover and opens the permissions dialog", async () => {
  const user = userEvent.setup({ delay: null });
  const policies = installAccounts(true);
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        chatConnectorOverviewFixture({
          target,
          label: "GitHub",
          accounts: [work, personal],
          policies,
          hasPermissions: true,
        }),
      ]);
    },
  );
  await setupPage({
    context,
    path: `/chats/${SCOUT_THREAD_ID}`,
    locale: "en-US",
  });
  await user.click(await openMenu());
  await user.click(await findFastControl("button", "Permissions"));
  await expect(
    screen.findByRole("dialog", { name: "GitHub permissions" }),
  ).resolves.toBeVisible();
  await waitFor(() => {
    expect(screen.queryByRole("dialog", { name: "Connectors" })).toBeNull();
  });
});

test("chat-composer-connector-focus-011 Filtering after inspecting an account closes its panel and restores the launcher on Escape", async () => {
  namedMenuAccounts(context, "Focus app", 21);
  const trigger = await openChatMenu(context);
  const filter = await screen.findByRole("searchbox", {
    name: "Find connectors...",
  });
  await fill(filter, "Focus app 20");
  click(await findFastControl("button", /Focus app 20\b/));
  await expect(
    findFastControl("button", "Focus app 20 account access, Allow, Always"),
  ).resolves.toBeVisible();
  await fill(filter, "Focus app 1");
  const results = screen.getByRole("list", { name: "Connectors" });
  await expect(
    findFastControl("button", /Focus app 1\b/, results),
  ).resolves.toBeVisible();
  expect(queryFastControl("button", /Focus app 20\b/, results)).toBeNull();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  expect(screen.queryByRole("dialog", { name: "Connectors" })).toBeNull();
});

test("chat-composer-connector-focus-009 A closed menu keeps the launcher focused after the pending overview is consumed", async () => {
  const overview = namedMenuAccounts(context, "Focus app", 21);
  const loading = context.mocks.deferred<void>();
  const began = context.mocks.deferred<void>();
  const consumed = context.mocks.deferred<void>();
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    async ({ respond }) => {
      began.resolve();
      await loading.promise;
      return respond(200, overview);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.memberOverviewTarget,
    ({ query, respond }) => {
      if (query.kind === "builtin" && query.connectorSlug === "github") {
        consumed.resolve();
      }
      return respond(200, []);
    },
  );
  const trigger = await openChatMenu(context);
  await began.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  // The target refresh waits for this page's baseline before issuing its GET.
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  loading.resolve();
  await consumed.promise;
  expect(screen.queryByRole("dialog", { name: "Connectors" })).toBeNull();
  expect(trigger).toHaveFocus();
  click(trigger);
  await expect(
    findFastControl("button", /Focus app 20\b/),
  ).resolves.toBeVisible();
});

test("Opening the connector directory keeps search focused as accounts arrive and resets the search on reentry", async () => {
  const rows = namedMenuAccounts(context, "Archive", 21);
  const inventory = context.mocks.deferred<void>();
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    async ({ respond }) => {
      await inventory.promise;
      return respond(200, rows);
    },
  );
  const trigger = await openChatMenu(context);
  const filter = await screen.findByRole("searchbox", {
    name: "Find connectors...",
  });
  await waitFor(() => {
    return expect(filter).toHaveFocus();
  });
  inventory.resolve();
  await expect(
    findFastControl("button", /Archive 20/),
  ).resolves.toBeInTheDocument();
  expect(filter).toHaveFocus();
  await fill(filter, "Archive 20");
  await expect(findFastControl("button", /Archive 20/)).resolves.toBeVisible();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(trigger).toHaveFocus();
  });
  click(trigger);
  const menu = await screen.findByRole("dialog", { name: "Connectors" });
  const freshFilter = await within(menu).findByRole("searchbox", {
    name: "Find connectors...",
  });
  expect(freshFilter).toHaveValue("");
  await waitFor(() => {
    return expect(menu).toContainElement(document.activeElement as HTMLElement);
  });
});

async function openComputersSidebar(mobile = false) {
  context.mocks.browser.matchMedia((query) => {
    return !mobile && query.startsWith("(min-width:");
  });
  installAccounts(true);
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [FeatureSwitchKey.Computers],
    });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: crypto.randomUUID(),
          displayName: "Home",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services: [{ service: "exec", action: "ask", expiresAt: null }],
        },
        {
          id: "b2000000-0000-4000-8000-000000000002",
          displayName: "Lab",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
        {
          id: "b2000000-0000-4000-8000-000000000001",
          displayName: "Office Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: "b2000000-0000-4000-8000-000000000001",
              kind: "desktop",
              displayName: "Office Mac",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  await setupPage({
    context,
    path: `/chats/${SCOUT_THREAD_ID}`,
    host: "app.okou.ai",
  });
  const editor = await findComposer();
  await fill(editor, "Keep this draft");
  const name = "Remote devices";
  if (mobile) {
    click(await findFastControl("button", "More actions"));
    const menu = await screen.findByRole("menu");
    click(await within(menu).findByText(name));
  } else {
    click(await findFastControl("button", name));
  }
  const panel = await screen.findByRole("complementary", {
    name,
  });
  return { editor, panel };
}

test("Find a computer in a chat and inspect the scope of device access without losing the draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const sidebar = within(panel);
  await expect(
    findFastControl("button", /Office Mac/, panel),
  ).resolves.toBeInTheDocument();
  await fill(sidebar.getByRole("searchbox"), "Office");
  expect(queryFastControl("button", /Home/, panel)).toBeNull();
  await fill(sidebar.getByRole("searchbox"), "Lab");
  click(await findFastControl("button", "Lab", panel));
  await expect(findFastControl("link", "Lab", panel)).resolves.toHaveAttribute(
    "href",
    expect.stringContaining(
      "remoteDevice=b2000000-0000-4000-8000-000000000002",
    ),
  );
  expect(
    sidebar.getByText(
      "Revocation blocks new access across chats. Existing WebRTC connections may stay open.",
    ),
  ).toBeInTheDocument();
  click(await findFastControl("button", "Close remote devices", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Manage device permissions from a collapsed sidebar row without losing the search or draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const search = within(panel).getByRole("searchbox");
  await fill(search, "Home");
  const row = await findFastControl("button", "Home", panel);
  const permissions = await findFastControl(
    "button",
    "Home permissions",
    panel,
  );
  await userEvent.click(permissions);
  await findFastControl("menuitem", "Allow for 1 hour");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(permissions).toHaveFocus();
  });
  expect(row).toHaveAttribute("aria-expanded", "false");
  expect(search).toHaveValue("Home");
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Computers in the chat sidebar keeps the draft and separates owned and shared devices", async () => {
  const { editor, panel } = await openComputersSidebar(true);
  const sidebar = within(panel);
  await sidebar.findByText("My devices");
  await sidebar.findByText("Devices shared with me");
  expect(sidebar.queryByText("Okou Computers")).toBeNull();
  expect(sidebar.queryByText(/active in workspace/)).toBeNull();
  await sidebar.findByText("Office Mac");
  expect(editor).toHaveTextContent("Keep this draft");
});
