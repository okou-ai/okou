import { mockGatedConnectorSync } from "./connector-directory-fixture.ts";
import { inspectAccounts } from "../../../mocks/handlers/connector-sync-fixtures.ts";
import { mockNow } from "../../../lib/time.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import {
  getAction,
  findAction,
} from "./connector-integrations-test-helpers.ts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  act,
  fireEvent,
  waitFor,
  screen,
  within,
} from "@testing-library/react";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import {
  getConnectorCard,
  mockSavedConnectorAccounts,
  mockConnectors,
} from "./connector-page-test-helpers.ts";
import { findButton, queryButton } from "./chat-run-test-fixtures.ts";

const context = testContext();
const target = { kind: "builtin", connectorSlug: "github" } as const;
const manage = "Manage GitHub accounts";
test("connectors-accounts-004 GitHub membership precedes the individual reconnect action", async () => {
  const saved = connectorAccountFixture(target, {
    displayName: "Prepared work account",
    configuredFieldKeys: ["access-token"],
    connectionStatus: "reconnect-required",
    reconnectReason: "authorization_expired_or_revoked",
  });
  mockSavedConnectorAccounts(context, () => {
    return [saved];
  });
  const list = context.mocks.deferred<void>();
  context.mocks.api(
    connectorAccountsContract.inspect,
    async ({ body, respond }) => {
      await list.promise;
      return respond(200, {
        results: inspectAccounts([saved], body.selections),
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  const card = await findButton(manage);
  expect(getConnectorCard("GitHub")).toHaveTextContent("Manage accounts");
  expect(getConnectorCard("GitHub")).not.toHaveTextContent("Connected");
  click(card);
  const dialog = await screen.findByRole("dialog", { name: manage });
  await within(dialog).findByRole("status", { name: "Loading accounts…" });
  list.resolve();
  const row = await within(dialog).findByRole("group", {
    name: "Prepared work account",
  });
  expect(queryButton("Reconnect", row)).toBeEnabled();
});

test("connectors-accounts-021 a new account query replaces the empty result with Primary", async () => {
  mockConnectors(
    context,
    ["Primary", "Archive", "Staging", "CI", "One", "Two", "Three"].map(
      (externalUsername) => {
        return { connectorSlug: "github", externalUsername };
      },
    ),
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton(manage));
  const dialog = await screen.findByRole("dialog", { name: manage });
  const search = await within(dialog).findByLabelText("Find accounts");
  await fill(search, "no-such-account");
  await within(dialog).findByText("No accounts found");
  expect(
    within(dialog).queryByRole("group", { name: "Primary" }),
  ).not.toBeInTheDocument();
  await fill(search, "Primary");
  await within(dialog).findByRole("group", { name: "Primary" });
  expect(
    within(dialog).queryByText("No accounts found"),
  ).not.toBeInTheDocument();
});

test.each(["sync", "gated API"])(
  "searching after loading another account page resets the list and its cursor with %s",
  async (mode) => {
    const local = mode === "sync";
    const primary = connectorAccountFixture(target, { displayName: "Work" });
    const second = connectorAccountFixture(target, {
      displayName: "Archive",
      createdAt: "2025-01-01T00:00:00Z",
      isDefault: false,
    });
    const searches: string[] = [];
    const others = local
      ? Array.from({ length: 49 }, (_, i) => {
          return connectorAccountFixture(target, {
            displayName: "User " + i,
            isDefault: false,
          });
        })
      : [];
    mockSavedConnectorAccounts(context, () => {
      return [primary, ...others, second];
    });
    context.mocks.api(
      connectorAccountsContract.connections,
      ({ query, respond }) => {
        if (query.search) {
          searches.push(query.search);
        }
        return respond(200, {
          connections: query.search
            ? []
            : query.cursor === "more"
              ? [second]
              : [primary],
          defaultConnection: primary,
          nextCursor: query.cursor || query.search ? null : "more",
        });
      },
    );
    if (!local) {
      mockGatedConnectorSync(context);
    }
    await setupPage({ context, path: "/connectors" });
    click(await findButton(manage));
    const dialog = await screen.findByRole("dialog", { name: manage });
    const accounts = within(dialog);
    click(await findFastControl("button", "Load more", dialog));
    await accounts.findByRole("group", { name: "Archive" });
    expect(accounts.getByRole("group", { name: "Work" })).toBeInTheDocument();
    expect(queryButton("Load more", dialog)).toBeNull();
    const search = accounts.getByLabelText("Find accounts");
    for (const value of ["M", "Miss", "Missing"]) {
      fireEvent.change(search, { target: { value } });
      expect(search).toHaveValue(value);
    }
    await accounts.findByText("No accounts found");
    expect(searches).toStrictEqual(local ? [] : ["Missing"]);
    expect(accounts.queryByRole("group", { name: "Archive" })).toBeNull();
    await fill(search, "");
    await expect(
      findFastControl("button", "Load more", dialog),
    ).resolves.toBeEnabled();
    expect(accounts.getByRole("group", { name: "Work" })).toBeInTheDocument();
    expect(accounts.queryByRole("group", { name: "Archive" })).toBeNull();
  },
);

test("connectors-accounts-026 reopening GitHub account management reflects an external rename", async () => {
  const saved = connectorAccountFixture(target, { displayName: "Work" });
  mockSavedConnectorAccounts(context, () => {
    return [saved];
  });
  await setupPage({ context, path: "/connectors" });
  const open = await findButton(manage);
  click(open);
  await screen.findByRole("group", { name: "Work" });
  click(await findButton("Close"));
  await screen.findByPlaceholderText("Find connectors");
  saved.displayName = "Updated elsewhere";
  await act(() => {
    context.mocks.ably.trigger("connector:changed", {
      connectorSlug: "github",
    });
  });
  click(await findButton(manage));
  const refreshed = await screen.findByRole("dialog", { name: manage });
  await within(refreshed).findByRole("group", { name: "Updated elsewhere" });
  expect(within(refreshed).queryByText("Work")).not.toBeInTheDocument();
});

function githubAccounts(members: Record<string, boolean>) {
  const accounts = Object.entries(members).map(
    ([displayName, enabled], index) => {
      return {
        record: connectorAccountFixture(target, {
          displayName,
          isDefault: index === 0,
        }),
        enabled,
      };
    },
  );
  const policies = () => {
    return accounts.map(({ record, enabled }) => {
      return {
        connectionId: record.id,
        allowed: enabled,
        enabled,
        expiresAt: null,
      };
    });
  };
  mockSavedConnectorAccounts(
    context,
    () => {
      return accounts.map((a) => {
        return a.record;
      });
    },
    policies,
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, policies());
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.updateAccountPolicy,
    ({ params, body, respond }) => {
      const row = accounts.find((a) => {
        return a.record.id === params.connectionId;
      });
      if (!row) {
        throw new Error("Unknown GitHub connection");
      }
      row.enabled = body.policy !== "deny";
      return respond(200, {
        connectionId: row.record.id,
        allowed: row.enabled,
        enabled: row.enabled,
        expiresAt: null,
      });
    },
  );
  const deletion = { ready: Promise.resolve(), failure: false, affected: 0 };
  context.mocks.api(
    connectorAccountsContract.deletionImpact,
    ({ params, respond }) => {
      return respond(200, {
        connectionId: params.connectionId,
        explicitSelectionCount: deletion.affected,
        hasSibling: accounts.length > 1,
      });
    },
  );
  context.mocks.api(
    connectorAccountsContract.delete,
    async ({ params, respond }) => {
      await deletion.ready;
      if (deletion.failure) {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Disconnect failed" },
        });
      }
      const index = accounts.findIndex((a) => {
        return a.record.id === params.connectionId;
      });
      if (index === -1) {
        throw new Error("Unknown account deletion");
      }
      accounts.splice(index, 1);
      return respond(200, {
        deletedConnectionId: params.connectionId,
        resolvedSelectionCount: deletion.affected,
        promotedDefaultConnectionId: accounts[0]?.record.id ?? null,
      });
    },
  );
  return deletion;
}
async function manageAccounts() {
  await setupPage({ context, path: "/connectors?scope=connected" });
  click(await findButton(manage));
  return screen.findByRole("dialog", { name: manage });
}
async function disconnectDialog(label: string) {
  const row = await screen.findByRole("group", { name: label });
  click(getAction("button", "Account actions", row));
  click(
    await screen.findByText("Disconnect", { selector: '[role="menuitem"]' }),
  );
  return screen.findByRole("dialog", { name: "Disconnect " + label + "?" });
}
test("connectors-accounts-003 allowing Personal persists after Work is removed", async () => {
  const deletion = githubAccounts({ Work: true, Personal: false });
  deletion.affected = 1;
  const manager = await manageAccounts();
  await findFastControl("button", "Work access, Allow, Always", manager);
  click(await findFastControl("button", "Personal access, Deny", manager));
  click(within(await screen.findByRole("menu")).getByText("Allow always"));
  await findFastControl("button", "Personal access, Allow, Always", manager);
  const confirmation = await disconnectDialog("Work");
  expect(
    within(confirmation).getByText(
      "Disconnecting this account from Okou won’t delete it. 1 chat will switch to the default account if one is available.",
    ),
  ).toBeInTheDocument();
  click(getAction("button", "Disconnect account", confirmation));
  await waitFor(() => {
    return expect(
      within(manager).queryByRole("group", { name: "Work", hidden: true }),
    ).toBeNull();
  });
  await expect(
    findFastControl("button", "Personal access, Allow, Always", manager),
  ).resolves.toBeEnabled();
});
test("connectors-accounts-018 retrying the last account deletion preserves the impact explanation until success", async () => {
  const deletion = githubAccounts({ octocat: true });
  deletion.affected = 2;
  deletion.failure = true;
  const pending = context.mocks.deferred<void>();
  deletion.ready = pending.promise;
  const manager = await manageAccounts();
  const confirm = await disconnectDialog("octocat");
  expect(
    within(confirm).getByText(
      "Disconnecting this account from Okou won’t delete it. 2 chats will switch to the default account if one is available.",
    ),
  ).toBeInTheDocument();
  click(getAction("button", "Disconnect account", confirm));
  await expect(
    findAction("button", "Disconnecting...", confirm),
  ).resolves.toBeDisabled();
  pending.resolve();
  await expect(
    screen.findByText("Disconnect failed"),
  ).resolves.toBeInTheDocument();
  const retry = getAction("button", "Disconnect account", confirm);
  expect(retry).toBeEnabled();
  deletion.failure = false;
  click(retry);
  await expect(
    within(manager).findByText("No accounts found"),
  ).resolves.toBeInTheDocument();
  expect(getAction("button", "Add account", manager)).toBeEnabled();
  expect(
    screen.queryByRole("dialog", { name: "Disconnect octocat?" }),
  ).toBeNull();
});
test("connectors-accounts-019 late deletion of Work leaves Personal's confirmation actionable", async () => {
  const deletion = githubAccounts({ Work: true, Personal: true });
  const pending = context.mocks.deferred<void>();
  deletion.ready = pending.promise;
  const manager = await manageAccounts();
  const work = await disconnectDialog("Work");
  click(getAction("button", "Disconnect account", work));
  await expect(
    findAction("button", "Disconnecting...", work),
  ).resolves.toBeDisabled();
  click(getAction("button", "Cancel", work));
  const personal = await disconnectDialog("Personal");
  pending.resolve();
  await waitFor(() => {
    return expect(within(manager).queryByText("Work")).toBeNull();
  });
  expect(within(manager).getByText("Personal")).toBeInTheDocument();
  expect(getAction("button", "Disconnect account", personal)).toBeEnabled();
  expect(
    screen.getByRole("dialog", { name: "Disconnect Personal?" }),
  ).toBeInTheDocument();
});
test("connectors-accounts-020 reviewing Personal reconnects that account while Work remains default", async () => {
  const work = connectorAccountFixture(target, {
    displayName: "Work",
    isDefault: true,
  });
  const personal = connectorAccountFixture(target, {
    displayName: "Personal",
    isDefault: false,
    scopeMismatch: true,
  });
  mockSavedConnectorAccounts(context, () => {
    return [work, personal];
  });
  context.mocks.api(
    connectorAccountsContract.scopeDiff,
    ({ params, respond }) => {
      const added =
        params.connectionId === personal.id ? "read:user" : "read:org";
      return respond(200, {
        addedScopes: [added],
        currentScopes: ["repo", added],
        storedScopes: ["repo"],
        removedScopes: [],
      });
    },
  );
  const destination = "https://provider.example.org/oauth/personal";
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  const opened = context.mocks.browser.open(popup);
  const started: string[] = [];
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, params, respond }) => {
      started.push(params.connectorSlug);
      expect(body.authMethod).toBe(personal.authMethod);
      expect(body.account).toStrictEqual({
        intent: "reconnect",
        connectionId: personal.id,
      });
      return respond(200, {
        authorizationUrl: destination,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  const manager = await manageAccounts();
  const row = await within(manager).findByRole("group", { name: "Personal" });
  click(getAction("button", "Account actions", row));
  click(
    await screen.findByText("Review permissions", {
      selector: '[role="menuitem"]',
    }),
  );
  const scope = await screen.findByText("read:user");
  const review = scope.closest('[role="dialog"]');
  if (!review) {
    throw new Error("Missing scope review");
  }
  expect(review).toHaveTextContent("Personal");
  expect(opened.calls).toHaveLength(0);
  expect(started).toStrictEqual([]);
  click(getAction("button", "Reconnect", review));
  expect(opened.calls).toHaveLength(1);
  await waitFor(() => {
    return expect(popup.location.href).toBe(destination);
  });
  expect(started).toStrictEqual(["github"]);
});

test("Manage member-wide access and renew an expired account for one hour", async () => {
  const [connector] = mockConnectors(context, [
    { connectorSlug: "github", externalUsername: "work" },
  ]);
  if (!connector) {
    throw new Error("Expected GitHub connector");
  }
  const work = connectorAccountFixture(target, {
    id: connector.id,
    displayName: "Work",
    isDefault: true,
    externalUsername: "work",
  });
  const personal = connectorAccountFixture(target, {
    id: crypto.randomUUID(),
    displayName: "Personal",
    isDefault: false,
    externalUsername: "personal",
  });
  mockNow(new Date("2026-11-24T07:00:00Z"), context.signal);
  let personalPolicy = {
    connectionId: personal.id,
    allowed: true,
    enabled: false,
    expiresAt: "2026-11-24T07:00:00Z",
  };
  mockSavedConnectorAccounts(
    context,
    () => {
      return [work, personal];
    },
    () => {
      return [personalPolicy];
    },
  );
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
      expect(body.target).toStrictEqual(personal.target);
      expect(body.policy).toBe("allow-1h");
      personalPolicy = {
        ...personalPolicy,
        enabled: true,
        expiresAt: "2026-11-24T08:00:00Z",
      };
      return respond(200, personalPolicy);
    },
  );
  await setupPage({
    context,
    path: "/connectors",
    locale: "en-US",
  });
  click(
    await waitFor(() => {
      return getAction("button", "Manage GitHub accounts");
    }),
  );
  const manager = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  expect(
    within(manager).getByText(
      "Choose which GitHub accounts Okou can use across your chats.",
    ),
  ).toBeInTheDocument();
  click(
    await findFastControl("button", "Personal access, Deny, Expired", manager),
  );
  const menu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", menu).map((item) => {
      return item.textContent;
    }),
  ).toStrictEqual([
    "Allow for 1 hour",
    "Allow for 24 hours",
    "Allow for 7 days",
    "Allow always",
    "Deny",
  ]);
  click(within(menu).getByText("Allow for 1 hour"));
  await expect(
    findFastControl(
      "button",
      "Personal access, Allow, Expires in 1 hour",
      manager,
    ),
  ).resolves.toBeEnabled();
  expect(within(manager).getByText("1h", { exact: true })).toBeInTheDocument();
  await expect(
    findFastControl("button", "Work access, Allow, Always", manager),
  ).resolves.toBeEnabled();
});
