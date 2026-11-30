import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { sshCredentialsContract } from "@okouai/api-contracts/contracts/ssh-credentials";
import { vncCredentialsContract } from "@okouai/api-contracts/contracts/vnc-credentials";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  mockRemoteInventory,
  remoteId,
  REMOTE_TIMESTAMP,
  vncHost,
} from "./connectors-remote-control-test-helpers.ts";

const context = testContext();
const pickerName = "Choose saved login details";
const dialog = (name: string) => {
  return screen.findByRole("dialog", { name });
};
const field = (container: HTMLElement, name: string | RegExp) => {
  return within(container).getByLabelText(name, { selector: "input" });
};
const metadata = {
  revision: 1,
  createdAt: REMOTE_TIMESTAMP,
  updatedAt: REMOTE_TIMESTAMP,
} as const;
async function press(
  name: string | RegExp,
  container: HTMLElement = document.body,
) {
  click(await findFastControl("button", name, container));
}
async function menu(name: string, action: string, container: HTMLElement) {
  const user = userEvent.setup({ delay: null });
  await user.click(
    await findFastControl("button", "More options for " + name, container),
  );
  await user.click(
    await findFastControl("menuitem", action, await screen.findByRole("menu")),
  );
}

test("An empty SSH picker creates, renames and deletes a saved login while retaining the unsaved connection", async () => {
  const inventory = mockRemoteInventory(context);
  const createdConnections: string[] = [];
  context.mocks.api(sshConnectionsContract.create, ({ body, respond }) => {
    createdConnections.push(body.id);
    return respond(400, {
      error: { code: "INVALID_INPUT", message: "Unexpected connection save" },
    });
  });
  context.mocks.api(sshCredentialsContract.create, ({ body, respond }) => {
    expect(body).toMatchObject({
      name: "Laptop login",
      username: "operator",
      authentication: { method: "password", password: "example-only" },
    });
    const record = {
      ...metadata,
      id: body.id,
      name: body.name,
      username: body.username,
      authMethod: "password" as const,
      hosts: [],
    };
    inventory.sshCredentials.push(record);
    return respond(201, record);
  });
  context.mocks.api(
    sshCredentialsContract.update,
    ({ body, params, respond }) => {
      const record = inventory.sshCredentials[0]!;
      expect(params.credentialId).toBe(record.id);
      expect(body).toStrictEqual({
        name: "Renamed laptop",
        expectedRevision: 1,
      });
      const renamed = { ...record, name: body.name!, revision: 2 };
      inventory.sshCredentials = [renamed];
      return respond(200, renamed);
    },
  );
  context.mocks.api(
    sshCredentialsContract.delete,
    ({ body, params, respond }) => {
      expect(params.credentialId).toBe(inventory.sshCredentials[0]!.id);
      expect(body.expectedRevision).toBe(2);
      inventory.sshCredentials = [];
      return respond(204);
    },
  );
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&setup=ssh&step=login",
  });
  const parent = await screen.findByLabelText("SSH username", {
    selector: "input",
  });
  await fill(parent, "unsaved-user");
  await fill(field(document.body, "Password"), "unsaved-secret");
  await fill(field(document.body, "Device address"), "example.test");
  await press(pickerName);
  let picker = await dialog(pickerName);
  await within(picker).findByText("No compatible saved logins yet.");
  await press("Add credential", picker);
  const create = await dialog("Add credential");
  await fill(field(create, "Credential name"), "Laptop login");
  await fill(field(create, "SSH username"), "operator");
  await fill(field(create, "Password"), "example-only");
  await press("Add credential", create);
  picker = await dialog(pickerName);
  await within(picker).findByText("Laptop login");
  await menu("Laptop login", "Rename", picker);
  const rename = await dialog("Rename");
  await fill(field(rename, "Credential name"), "Renamed laptop");
  await press("Save", rename);
  picker = await dialog(pickerName);
  await within(picker).findByText("Renamed laptop");
  await menu("Renamed laptop", "Delete credential", picker);
  await press("Cancel", await dialog("Delete credential"));
  picker = await dialog(pickerName);
  expect(inventory.sshCredentials).toHaveLength(1);
  await menu("Renamed laptop", "Delete credential", picker);
  await press("Delete credential", await dialog("Delete credential"));
  picker = await dialog(pickerName);
  await within(picker).findByText("No compatible saved logins yet.");
  await press("Close", picker);
  expect(parent).toHaveValue("unsaved-user");
  expect(field(document.body, "Password")).toHaveValue("unsaved-secret");
  expect(field(document.body, "Device address")).toHaveValue("example.test");
  expect(createdConnections).toStrictEqual([]);
});

test("The VNC picker only selects compatible logins, protects used ones and returns a saved credential to an open connection", async () => {
  const host = vncHost(77, "Design screen");
  const used = {
    ...metadata,
    id: remoteId("f", 1),
    name: "Existing screen login",
    authMethod: "vnc_password" as const,
    hosts: [{ id: host.id, displayName: host.displayName }],
  };
  const incompatible = {
    ...metadata,
    id: remoteId("f", 2),
    name: "SSH tunnel account",
    authMethod: "apple_dh_username_password" as const,
    username: "operator",
    hosts: [],
  };
  const inventory = mockRemoteInventory(context, {
    vnc: [host],
    vncCredentials: [used, incompatible],
  });
  context.mocks.api(vncCredentialsContract.create, ({ body, respond }) => {
    expect(body.authentication).toStrictEqual({
      method: "vnc_password",
      password: "sample",
    });
    const added = {
      ...metadata,
      id: body.id,
      name: body.name,
      authMethod: "vnc_password" as const,
      hosts: [],
    };
    inventory.vncCredentials.push(added);
    return respond(201, added);
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&remoteResource=vnc:" + host.id,
  });
  await press("Edit connection", await dialog("Connection details"));
  const editor = await dialog("Edit connection");
  await fill(field(editor, /Connection name/), "Unsaved screen name");
  await press(pickerName, editor);
  let picker = await dialog(pickerName);
  expect(within(picker).queryByText(incompatible.name)).toBeNull();
  const user = userEvent.setup({ delay: null });
  await user.click(
    await findFastControl("button", "More options for " + used.name, picker),
  );
  const prevent = await findFastControl(
    "menuitem",
    "Delete credential",
    await screen.findByRole("menu"),
  );
  expect(prevent).toHaveAttribute("aria-disabled", "true");
  expect(prevent).toHaveAccessibleDescription(
    /Choose another credential for these connections/,
  );
  await user.keyboard("{Escape}");
  await press("Add credential", picker);
  const create = await dialog("Add credential");
  await fill(field(create, "Credential name"), "Spare login");
  await fill(field(create, "VNC password"), "sample");
  await press("Add credential", create);
  picker = await dialog(pickerName);
  await user.click(await within(picker).findByText("Spare login"));
  await waitFor(() => {
    expect(picker).not.toBeInTheDocument();
  });
  expect(field(editor, /Connection name/)).toHaveValue("Unsaved screen name");
  expect(within(editor).getByText("Spare login")).toBeVisible();
});

test("A credential bound elsewhere during deletion is retained and its refreshed menu prevents another delete", async () => {
  const credential = {
    ...metadata,
    id: remoteId("d", 73),
    name: "Workspace login",
    username: "operator",
    authMethod: "password" as const,
    hosts: [],
  };
  const inventory = mockRemoteInventory(context, {
    sshCredentials: [credential],
  });
  context.mocks.api(sshCredentialsContract.delete, ({ respond }) => {
    inventory.sshCredentials = [
      {
        ...credential,
        hosts: [{ id: remoteId("a", 74), displayName: "New workstation" }],
      },
    ];
    return respond(409, {
      error: { code: "SSH_CREDENTIAL_IN_USE", message: "Credential in use" },
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&setup=ssh&step=login",
  });
  await press(pickerName);
  let picker = await dialog(pickerName);
  await menu(credential.name, "Delete credential", picker);
  const confirmation = await dialog("Delete credential");
  await press("Delete credential", confirmation);
  await expect(
    within(confirmation).findByRole("alert"),
  ).resolves.toHaveTextContent("This credential is used by a host.");
  await expect(
    findFastControl("button", "Delete credential", confirmation),
  ).resolves.toBeDisabled();
  await press("Cancel", confirmation);
  picker = await dialog(pickerName);
  await within(picker).findByText("New workstation");
  await userEvent
    .setup({ delay: null })
    .click(
      await findFastControl(
        "button",
        "More options for " + credential.name,
        picker,
      ),
    );
  await expect(
    findFastControl(
      "menuitem",
      "Delete credential",
      await screen.findByRole("menu"),
    ),
  ).resolves.toHaveAttribute("aria-disabled", "true");
});
