import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { act, screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findButton, queryButton } from "./chat-run-test-fixtures.ts";
import { mockSavedConnectorAccounts } from "./connector-page-test-helpers.ts";

const context = testContext();
const managerName = "Manage GitHub accounts";
const accountName = "Account name";

async function openAccountList() {
  click(await findButton(managerName));
  return screen.findByRole("dialog", { name: managerName });
}

async function accountActions(label: string) {
  const row = await screen.findByRole("group", { name: label });
  const button = queryButton("Account actions", row);
  if (!button) {
    throw new Error("Missing account actions for " + label);
  }
  return button;
}

function accounts() {
  return ["Work 1", "Work 2"].map((displayName, index) => {
    return connectorAccountFixture(
      { kind: "builtin", connectorSlug: "github" },
      { displayName, isDefault: index === 0 },
    );
  });
}

async function chooseRenameWithKeys(actions: HTMLElement) {
  const dialog = screen.getByRole("dialog", { name: managerName });
  for (
    let i = 0;
    i < dialog.querySelectorAll("button,input").length + 2 &&
    document.activeElement !== actions;
    i++
  ) {
    await userEvent.tab();
  }
  expect(actions).toHaveFocus();
  await userEvent.keyboard("{Enter}");
  const rename = await screen.findByText("Rename", {
    selector: '[role="menuitem"]',
  });
  await userEvent.keyboard("{Home}{ArrowDown}");
  expect(rename).toHaveFocus();
  await userEvent.keyboard("{Enter}");
}

async function beginEdit(label: string, input: "pointer" | "keyboard") {
  const actions = await accountActions(label);
  if (input === "keyboard") {
    await chooseRenameWithKeys(actions);
  } else {
    await userEvent.click(actions);
    await userEvent.click(
      await screen.findByText("Rename", { selector: '[role="menuitem"]' }),
    );
  }
  return screen.findByRole("textbox", { name: accountName });
}

test.each([
  ["001", "keyboard"],
  ["002", "pointer"],
] as const)(
  "connectors-account-rename-focus-%s tab navigation after %s rename",
  async (_id, input) => {
    const saved = accounts();
    mockSavedConnectorAccounts(context, () => {
      return saved;
    });
    await setupPage({ context, path: "/connectors" });
    const manager = await openAccountList();
    const field = await beginEdit("Work 1", input);
    await fill(field, "Work 1x");
    expect(field).toHaveValue("Work 1x");
    await userEvent.tab();
    expect(queryButton("Cancel", manager)).toHaveFocus();
    await userEvent.tab({ shift: true });
    expect(field).toHaveFocus();
    await userEvent.tab({ shift: true });
    expect(manager).toContainElement(document.activeElement as HTMLElement);
    expect(field).not.toHaveFocus();
    await userEvent.tab();
    expect(field).toHaveFocus();
  },
);

test("connectors-account-rename-focus-009 the refreshed Research row takes focus when it arrives", async () => {
  const saved = accounts();
  const patch = context.mocks.deferred<void>();
  const requestedList = context.mocks.deferred<void>();
  const refresh = context.mocks.deferred<void>();
  let changed = false;
  mockSavedConnectorAccounts(context, async () => {
    if (changed) {
      if (!requestedList.settled()) {
        requestedList.resolve();
      }
      await refresh.promise;
    }
    return saved;
  });
  context.mocks.api(
    connectorAccountsContract.rename,
    async ({ params, body, respond }) => {
      await patch.promise;
      const row = saved.find((item) => {
        return item.id === params.connectionId;
      })!;
      row.displayName = body.displayName;
      changed = true;
      return respond(200, row);
    },
  );
  await setupPage({ context, path: "/connectors" });
  const manager = await openAccountList();
  const field = await beginEdit("Work 1", "pointer");
  await fill(field, "Research");
  await userEvent.keyboard("{Enter}");
  patch.resolve();
  await requestedList.promise;
  expect(field).toHaveFocus();
  expect(queryButton("Save", manager)).toBeDisabled();
  expect(
    within(manager).queryByRole("group", { name: "Research" }),
  ).not.toBeInTheDocument();
  refresh.resolve();
  const actions = await accountActions("Research");
  await waitFor(() => {
    return expect(actions).toHaveFocus();
  });
  await userEvent.keyboard("{Enter}");
  await expect(screen.findByRole("menu")).resolves.toBeInTheDocument();
});

test.each([
  ["005", "keyboard"],
  ["006", "pointer"],
] as const)(
  "connectors-account-rename-focus-%s A concurrent name survives cancelling the %s edit",
  async (_id, interaction) => {
    const saved = accounts();
    mockSavedConnectorAccounts(context, () => {
      return saved;
    });
    context.mocks.api(
      connectorAccountsContract.rename,
      ({ body, params, respond }) => {
        const row = saved.find((item) => {
          return item.id === params.connectionId;
        })!;
        row.displayName = body.displayName;
        return respond(200, row);
      },
    );
    await setupPage({ context, path: "/connectors" });
    const dialog = await openAccountList();
    const name = await beginEdit("Work 1", interaction);
    await fill(name, "Release planning");
    saved[0]!.displayName = "Updated in another window";
    const cancel = await findFastControl("button", "Cancel", dialog);
    await userEvent.tab();
    expect(cancel).toHaveFocus();
    if (interaction === "keyboard") {
      await userEvent.keyboard("{Enter}");
    } else {
      await userEvent.click(cancel);
    }
    const opener = await accountActions("Work 1");
    await waitFor(() => {
      return expect(opener).toHaveFocus();
    });
    await userEvent.keyboard("{Enter}");
    await screen.findByRole("menu");
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      return expect(screen.queryByRole("menu")).not.toBeInTheDocument();
    });
    expect(opener).toHaveFocus();
    expect(dialog).toBeVisible();
    await userEvent.click(await findFastControl("button", "Close", dialog));
    await screen.findByPlaceholderText("Find connectors");
    await act(() => {
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: "github",
      });
    });
    await openAccountList();
    const nextEdit = await beginEdit("Updated in another window", "pointer");
    expect(nextEdit).toHaveValue("Updated in another window");
    await fill(nextEdit, "Release planning");
    await userEvent.keyboard("{Enter}");
    await expect(accountActions("Release planning")).resolves.toHaveFocus();
  },
);

async function leavePendingRename() {
  const rows = accounts();
  const saved = context.mocks.deferred<void>();
  const response = context.mocks.deferred<void>();
  const finished = context.mocks.deferred<void>();
  mockSavedConnectorAccounts(context, () => {
    return rows;
  });
  context.mocks.api(
    connectorAccountsContract.rename,
    async ({ params, body, respond }) => {
      const account = rows.find((row) => {
        return row.id === params.connectionId;
      })!;
      account.displayName = body.displayName;
      if (account.id === rows[0]!.id) {
        saved.resolve();
        await response.promise;
        finished.resolve();
      }
      return respond(200, account);
    },
  );
  await setupPage({ context, path: "/connectors" });
  const manager = await openAccountList();
  const field = await beginEdit("Work 1", "pointer");
  await fill(field, "Research archive");
  await userEvent.keyboard("{Enter}");
  await saved.promise;
  await userEvent.click(await findFastControl("button", "Close", manager));
  await waitFor(() => {
    return expect(manager).not.toBeInTheDocument();
  });
  await act(() => {
    context.mocks.ably.trigger("connector:changed", {
      connectorSlug: "github",
    });
  });
  return async () => {
    response.resolve();
    await finished.promise;
  };
}

test("connectors-account-rename-focus-011 revised closed manager keeps outside focus while its saved name is persisted", async () => {
  const finish = await leavePendingRename();
  const search = await screen.findByPlaceholderText("Find connectors");
  await userEvent.click(search);
  await finish();
  expect(search).toHaveFocus();
  expect(screen.queryByRole("dialog", { name: managerName })).toBeNull();
  const manager = await openAccountList();
  await within(manager).findByRole("group", { name: "Research archive" });
  expect(
    within(manager).queryByRole("textbox", { name: accountName }),
  ).toBeNull();
});

test("connectors-account-rename-focus-013 revised reopened manager saves its own draft after the first account changes", async () => {
  const finish = await leavePendingRename();
  const manager = await openAccountList();
  await within(manager).findByRole("group", { name: "Research archive" });
  const editor = await beginEdit("Work 2", "pointer");
  await fill(editor, "Work 2 new");
  await finish();
  expect(editor).toHaveFocus();
  expect(editor).toHaveValue("Work 2 new");
  await userEvent.keyboard(" draft{Enter}");
  const updated = await accountActions("Work 2 new draft");
  await waitFor(() => {
    return expect(updated).toHaveFocus();
  });
  expect(
    within(manager).getByRole("group", { name: "Research archive" }),
  ).toBeInTheDocument();
});
