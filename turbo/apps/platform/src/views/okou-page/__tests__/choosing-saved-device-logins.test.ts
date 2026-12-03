import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { sshCredentialsContract } from "@okouai/api-contracts/contracts/ssh-credentials";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { credentialMenuItem } from "./connector-page-test-helpers.ts";
import {
  queryFastControl,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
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
test("An empty SSH picker returns to the unsaved connection without submitting or changing the draft", async () => {
  mockRemoteInventory(context);
  const createdConnections: string[] = [];
  context.mocks.api(sshConnectionsContract.create, ({ body, respond }) => {
    createdConnections.push(body.id);
    return respond(400, {
      error: { code: "INVALID_INPUT", message: "Unexpected connection save" },
    });
  });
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
  const picker = await dialog(pickerName);
  await within(picker).findByText("No compatible saved logins yet.");
  expect(queryFastControl("button", "Add credential", picker)).toBeNull();
  await press("Back", picker);
  expect(parent).toHaveValue("unsaved-user");
  expect(field(document.body, "Password")).toHaveValue("unsaved-secret");
  expect(field(document.body, "Device address")).toHaveValue("example.test");
  expect(createdConnections).toStrictEqual([]);
});

test("The VNC picker searches compatible logins by connection or credential name, keeps the draft and resets its search on return", async () => {
  const host = vncHost(77, "Design screen");
  const used = {
    ...metadata,
    id: remoteId("f", 1),
    name: "Existing screen login",
    authMethod: "vnc_password" as const,
    hosts: [{ id: host.id, displayName: host.displayName }],
  };
  const spare = {
    ...used,
    id: remoteId("f", 3),
    name: "Spare login",
    hosts: [],
  };
  const incompatible = {
    ...metadata,
    id: remoteId("f", 2),
    name: "SSH tunnel account",
    authMethod: "apple_dh_username_password" as const,
    username: "operator",
    hosts: [],
  };
  mockRemoteInventory(context, {
    vnc: [host],
    vncCredentials: [used, spare, incompatible],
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
  const search = within(picker).getByRole("textbox", {
    name: "Search credentials",
  });
  await fill(search, "other login");
  await within(picker).findByText("No matching credentials");
  await fill(search, host.displayName);
  expect(within(picker).getByText(used.name)).toBeVisible();
  await press("Back", picker);
  await press(pickerName, editor);
  picker = await dialog(pickerName);
  expect(
    within(picker).getByRole("textbox", { name: "Search credentials" }),
  ).toHaveValue("");
  await fill(
    within(picker).getByRole("textbox", { name: "Search credentials" }),
    spare.name,
  );
  await userEvent
    .setup({ delay: null })
    .click(await within(picker).findByText(spare.name));
  await waitFor(() => {
    expect(picker).not.toBeInTheDocument();
  });
  expect(field(editor, /Connection name/)).toHaveValue("Unsaved screen name");
  expect(within(editor).getByText(spare.name)).toBeVisible();
  await press("Back", editor);
  const details = await dialog("Connection details");
  expect(
    within(details).getByRole("heading", { name: host.displayName }),
  ).toBeVisible();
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
    path: "/connectors?scope=remote-control&remoteView=credentials",
  });
  click(await credentialMenuItem(credential.name, "Delete credential"));
  const confirmation = await dialog("Delete credential");
  await press("Delete credential", confirmation);
  await expect(
    within(confirmation).findByRole("alert"),
  ).resolves.toHaveTextContent("This credential is used by a host.");
  await expect(
    findFastControl("button", "Delete credential", confirmation),
  ).resolves.toBeDisabled();
  await press("Cancel", confirmation);
  const deletion = await credentialMenuItem(
    credential.name,
    "Delete credential",
  );
  expect(deletion).toHaveAttribute("aria-disabled", "true");
});
