import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { holdResponseField } from "./browser-response-fixture.ts";
import { sshCredentialsContract } from "@okouai/api-contracts/contracts/ssh-credentials";
import { screen, within, waitFor, act } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockRemoteInventory,
  remoteId,
  sshHost,
  vncHost,
} from "./connectors-remote-control-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext();
async function enter(params: string, host?: ReturnType<typeof sshHost>) {
  mockRemoteInventory(context, { ssh: host ? [host] : [] });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&" + params,
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });
}
const install = "Install and sign in",
  permissions = "Allow access and stay online",
  chat = "Enable it in chat";
test("remote-control-guided-setup-004 The device guide walks forward and back to the parallel SSH setup", async () => {
  await enter("setup=add");
  click(await findFastControl("link", /Computer use/));
  const d = await screen.findByRole("dialog");
  const w = within(d);
  await w.findByText(install);
  click(await findFastControl("button", "Continue", d));
  await w.findByText(permissions);
  click(await findFastControl("button", "Continue", d));
  await w.findByText(chat);
  act(() => {
    return history.back();
  });
  await w.findByText(permissions);
  click(await findFastControl("button", "Back", d));
  await w.findByText(install);
  click(await findFastControl("button", "Cancel", d));
  await waitFor(() => {
    return expect(d).not.toBeInTheDocument();
  });
  const commands = await findFastControl("button", /Run commands/i);
  click(commands);
  await expect(
    screen.findByLabelText(/^SSH username$/i),
  ).resolves.toBeInTheDocument();
});
test("remote-control-guided-setup-005 A direct installation link shows the Mac requirement and restores the setup choices", async () => {
  await enter("setup=computer-use&computerUseStep=install");
  const d = await screen.findByRole("dialog");
  await within(d).findByText(/requires an Apple silicon Mac/i);
  expect(within(d).getByText(install)).toBeInTheDocument();
  expect(d.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining("computer-use-install-sign-in"),
  );
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    return expect(d).not.toBeInTheDocument();
  });
  const link = await findFastControl("link", /Computer use/);
  expect(link).toHaveAttribute(
    "href",
    expect.stringContaining("computerUseStep=install"),
  );
  await expect(
    findFastControl("button", /Run commands/i),
  ).resolves.toBeInTheDocument();
});
test("remote-control-guided-setup-006 A shared final-step URL opens the chat instructions for This Mac", async () => {
  await enter("setup=computer-use&computerUseStep=chat");
  const w = within(await screen.findByRole("dialog"));
  await w.findByText(chat);
  expect(w.getByText("This Mac")).toBeInTheDocument();
});
test("remote-control-guided-setup-009 A password entered on the SSH login step stays in the form", async () => {
  await enter("setup=ssh&step=login");
  const secret = await screen.findByLabelText(/^Password/i, {
    selector: "input",
  });
  await fill(secret, "local-fixture-801");
  expect(secret).toHaveValue("local-fixture-801");
  expect(
    screen.getByLabelText(/^SSH username$/i, { selector: "input" }),
  ).toBeEnabled();
  expect(location.href).not.toContain("local-fixture-801");
});
test("remote-control-guided-setup-010 A saved SSH link opens the named connection and points to its details", async () => {
  const host = sshHost(7, "Staging build station");
  await enter("setup=ssh&step=saved&savedConnection=" + host.id, host);
  const saved = await screen.findByRole("dialog", { name: "Connection added" });
  expect(within(saved).getByText(host.displayName)).toBeInTheDocument();
  const target = new URL(
    (await findFastControl("link", "View connection")).getAttribute("href")!,
    location.origin,
  );
  expect(target.pathname).toBe("/connectors");
  expect(target.searchParams.get("scope")).toBe("remote-control");
  expect(target.searchParams.get("remoteResource")).toBe("ssh:" + host.id);
});
test("remote-control-guided-setup-012 An inaccessible saved SSH link explains why the connection cannot be shown", async () => {
  await enter("setup=ssh&step=saved&savedConnection=" + crypto.randomUUID());
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    /configuration is unavailable or you no longer have access/i,
  );
  expect(screen.queryByText("Connection added")).toBeNull();
});
test("remote-control-guided-setup-026 VNC setup returns directly to the connection choices", async () => {
  await enter("setup=add");
  const control = await findFastControl("button", /Control.*screen/i);
  expect(screen.queryByText(/^Back$/)).toBeNull();
  click(control);
  await screen.findByRole("heading", { name: /login method/i });
  await findFastControl("button", "Close");
  click(await findFastControl("button", "Back"));
  await expect(
    findFastControl("button", /Control.*screen/i),
  ).resolves.toBeInTheDocument();
});

test.each([
  [
    "remote-control-guided-setup-067 Returning to device management after a pending SSH login read",
    true,
  ],
  [
    "Withholding the saved SSH login after returning to device management",
    false,
  ],
] as const)("%s", async (_name, deliver) => {
  const credentialId = remoteId("d", 67);
  const host = sshHost(67, "Field recorder", { credentialId });
  mockRemoteInventory(context, { ssh: [host] });
  const login = "Recorder operator";
  const boundary = holdResponseField(
    context,
    (url, value) => {
      return (
        url.pathname.endsWith("/api/ssh/credentials") &&
        Array.isArray(value) &&
        value.some((item) => {
          return item?.name === login;
        })
      );
    },
    "credentials",
  );
  context.mocks.api(sshCredentialsContract.list, ({ respond }) => {
    return respond(200, {
      credentials: [
        {
          id: credentialId,
          name: login,
          username: "recorder",
          authMethod: "password",
          revision: 1,
          createdAt: host.createdAt,
          updatedAt: host.updatedAt,
          hosts: [],
        },
      ],
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&setup=ssh&step=login",
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });
  await boundary.received.promise;
  await screen.findByLabelText(/^SSH username$/i);
  click(await findFastControl("button", "Back"));
  click(await screen.findByTestId("connectors-scope-private-network"));
  await screen.findByText("No networks added yet");
  expect(screen.queryByRole("dialog")).toBeNull();
  if (deliver) {
    await act(async () => {
      boundary.release.resolve();
      await boundary.consumed.promise;
    });
  }
  click(await screen.findByTestId("connectors-scope-remote-control"));
  await screen.findByText(host.displayName);
  expect(screen.queryByLabelText(/^SSH username$/i)).toBeNull();
  expect(screen.queryByRole("dialog")).toBeNull();
});

test("Opening the device section refreshes the list and returning to Remote access loads the latest count", async () => {
  const original = vncHost(91, "Night desk");
  const inventory = mockRemoteInventory(context, { vnc: [original] });
  await setupPage({
    context,
    path: "/connectors?scope=private-network",
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });
  const control = await screen.findByTestId("connectors-scope-remote-control");
  await waitFor(() => {
    expect(control).toHaveTextContent(/Connections\s*1/);
  });
  inventory.vnc.push(vncHost(92, "Day desk"));
  click(control);
  await screen.findByText("Day desk");
  expect(screen.getByText("Night desk")).toBeVisible();
  expect(control).toHaveAttribute("aria-current", "page");
  await waitFor(() => {
    expect(control).toHaveTextContent(/Connections\s*2/);
  });
  click(await findFastControl("link", "Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  click(await findFastControl("link", "Connectors"));
  click(await screen.findByTestId("connectors-scope-remote-access"));
  const returned = await screen.findByTestId("connectors-scope-remote-control");
  await waitFor(() => {
    expect(returned).toHaveTextContent(/Connections\s*2/);
  });

  await screen.findByText("Night desk");
  expect(screen.getByText("Day desk")).toBeVisible();
});

test("remote-control-guided-setup-117 An inventory notification keeps the last SSH count until its summary arrives", async () => {
  const inventory = mockRemoteInventory(context, {
    ssh: [sshHost(17, "Warehouse scanner")],
  });
  await setupPage({
    context,
    path: "/connectors?scope=private-network",
    featureSwitches: { [FeatureSwitchKey.RemoteDevices]: false },
  });
  const remote = await screen.findByTestId("connectors-scope-remote-control");
  await waitFor(() => {
    expect(remote).toHaveTextContent(/Connections\s*1$/);
  });
  expect(remote).not.toHaveAttribute("aria-current");
  const release = context.mocks.deferred<void>();
  const refreshing = context.mocks.deferred<void>();
  inventory.ssh.push(sshHost(23, "Shipping terminal"));
  context.mocks.api(
    sshConnectionsContract.summary,
    async ({ respond, withSignal }) => {
      refreshing.resolve();
      await withSignal(release.promise);
      return respond(200, { configuredCount: inventory.ssh.length });
    },
  );
  click(remote);
  await screen.findByRole("listitem", { name: "Shipping terminal" });
  context.mocks.ably.trigger("ssh:changed", { orgId: "org_default" });
  await refreshing.promise;
  expect(remote).toHaveAttribute("aria-current", "page");
  expect(remote).toHaveTextContent(/Connections\s*1$/);
  release.resolve();
  await waitFor(() => {
    expect(remote).toHaveTextContent(/Connections\s*2$/);
  });
  expect(
    screen.getByRole("listitem", { name: "Warehouse scanner" }),
  ).toBeVisible();
});
