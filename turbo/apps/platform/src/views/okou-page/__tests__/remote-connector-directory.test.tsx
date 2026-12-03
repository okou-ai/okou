import { remoteMenuItem } from "./connector-page-test-helpers.ts";
import {
  chatThreadByIdContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import guideStyles from "./remote-access-guide-fixture.css?inline";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import userEvent from "@testing-library/user-event";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { screen, waitFor, within } from "@testing-library/react";
import { test, expect, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockRemoteInventory,
  sshHost,
  vncHost,
  REMOTE_TIMESTAMP,
} from "./connectors-remote-control-test-helpers.ts";
import {
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

import { fillComposer, mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const guideLabel = "How to use remote access";

const path = "/connectors?scope=remote-control&type=ssh";

test("connectors-ssh-001 notifications update inventory while moving between directories", async () => {
  const host = sshHost(1, "Original SSH host");
  const screenHost = vncHost(1, "Original VNC host");
  const gateway = {
    id: crypto.randomUUID(),
    name: "Original private network",
    scope: "personal" as const,
    generation: 1,
    revision: 1,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    sshHosts: [],
    vncHosts: [],
  };
  const db = mockRemoteInventory(context, {
    ssh: [host],
    vnc: [screenHost],
    cloudflare: [gateway],
  });
  await setupPage({ context, path });
  await screen.findByText(host.displayName);
  await screen.findByText(screenHost.displayName);
  expect(queryFastControl("button", guideLabel)).toBeNull();
  click(await findFastControl("link", /^Private networks/i));
  await screen.findByText(gateway.name);
  let previousNetworkName = gateway.name;
  for (const [hostName, screenName, networkName] of [
    ["Updated SSH host", "Updated VNC host", "Network after SSH change"],
    ["Latest SSH host", "Latest VNC host", "Latest private network"],
  ]) {
    db.ssh = [{ ...host, displayName: hostName }];
    db.vnc = [{ ...screenHost, displayName: screenName }];
    click(await findFastControl("link", /^Connections/i));
    await screen.findByRole("list", { name: "Remote connections" });
    context.mocks.ably.trigger("ssh:changed", { orgId: "org_default" });
    await expect(screen.findByText(hostName)).resolves.toBeInTheDocument();
    await expect(screen.findByText(screenName)).resolves.toBeInTheDocument();
    db.cloudflare = [{ ...gateway, name: networkName }];
    click(await findFastControl("link", /^Private networks/i));
    await screen.findByText(previousNetworkName);
    context.mocks.ably.trigger("ssh:changed", { orgId: "org_default" });
    await expect(screen.findByText(networkName)).resolves.toBeInTheDocument();
    previousNetworkName = networkName;
  }
});

test("connectors-ssh-005 an in-use SSH gateway explains how to change the dependent VNC route", async () => {
  const gateway = sshHost(1, "VNC gateway");
  mockRemoteInventory(context, {
    ssh: [gateway],
    vnc: [
      vncHost(1, "Desktop", {
        transport: { type: "ssh", connectionId: gateway.id },
      }),
    ],
  });
  context.mocks.api(sshConnectionsContract.delete, ({ respond }) => {
    return respond(409, {
      error: {
        code: "SSH_CONNECTION_IN_USE",
        message: "Private dependency detail",
      },
    });
  });
  await setupPage({ context, path });
  click(
    await findFastControl(
      "link",
      "VNC gateway",
      await screen.findByRole("listitem", { name: "VNC gateway" }),
    ),
  );
  click(await remoteMenuItem("VNC gateway", "Delete connection"));
  const dialog = await screen.findByRole("dialog", {
    name: "Delete connection",
  });
  click(await findFastControl("button", /Delete/i, dialog));
  await within(dialog).findByText(
    /This SSH host is used by a VNC route.*switch them explicitly to Direct/,
  );
  expect(
    screen.queryByText(/Private dependency detail/),
  ).not.toBeInTheDocument();
  expect(dialog).toBeInTheDocument();
});

test("A host detail can read diagnostics while its saved entry remains available on return", async () => {
  const rejected = context.mocks.deferred<void>();
  mockRemoteInventory(context, {
    ssh: [sshHost(1, "Records gateway"), sshHost(2, "Archive gateway")],
  });
  context.mocks.api(sshConnectionsContract.observations, ({ respond }) => {
    rejected.resolve();
    return respond(500, {
      error: {
        code: "INTERNAL_SERVER_ERROR",
        message: "Private upstream diagnostic service",
      },
    });
  });
  await setupPage({ context, path });
  const archived = await screen.findByRole("listitem", {
    name: "Archive gateway",
  });
  expect(
    screen.getByRole("listitem", { name: "Records gateway" }),
  ).toBeVisible();
  expect(within(archived).queryByRole("status")).toBeNull();
  click(await findFastControl("link", "Archive gateway", archived));
  await rejected.promise;
  await findFastControl("button", "Edit connection");
  expect(screen.queryByText("Private upstream diagnostic service")).toBeNull();
  window.history.back();
  await expect(
    screen.findByRole("listitem", { name: "Archive gateway" }),
  ).resolves.toBeVisible();
  expect(screen.queryByText("Private upstream diagnostic service")).toBeNull();
});

test("connectors-remote-control-001 the connection inventory links to type-specific credentials", async () => {
  const sshKey = crypto.randomUUID();
  const desktopKey = crypto.randomUUID();
  const deployment = sshHost(1, "Deployment", { credentialId: sshKey });
  const analytics = sshHost(2, "Analytics", { credentialId: sshKey });
  const desktop = vncHost(1, "Design desktop", { credentialId: desktopKey });
  const metadata = {
    revision: 1,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
  };
  mockRemoteInventory(context, {
    ssh: [deployment, analytics],
    vnc: [desktop],
    sshCredentials: [
      {
        ...metadata,
        id: sshKey,
        name: "Deployment login",
        authMethod: "password",
        username: "deploy",
        hosts: [deployment, analytics].map(({ id, displayName }) => {
          return {
            id,
            displayName,
          };
        }),
      },
    ],
    vncCredentials: [
      {
        ...metadata,
        id: desktopKey,
        name: "Desktop login",
        authMethod: "vnc_password",
        hosts: [{ id: desktop.id, displayName: desktop.displayName }],
      },
    ],
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const scope = await findFastControl("link", /^Connections\s*3$/i);
  expect(scope).toHaveAttribute("aria-current", "page");
  const list = await screen.findByRole("list", { name: "Remote connections" });
  for (const label of ["Deployment", "Analytics", "Design desktop"]) {
    await within(list).findByText(label);
  }
  expect(queryFastControl("link", "Manage credentials")).toBeNull();
  click(await findFastControl("link", "Deployment", list));
  const details = await screen.findByRole("dialog", {
    name: "Connection details",
  });
  click(await findFastControl("button", "Edit connection", details));
  click(await findFastControl("button", "Choose saved login details"));
  const picker = await screen.findByRole("dialog", {
    name: "Choose saved login details",
  });
  await within(picker).findByText("Deployment login", { exact: false });
  expect(
    within(picker).queryByText("Desktop login", { exact: false }),
  ).toBeNull();
  expect(queryFastControl("button", "Add credential", picker)).toBeNull();
  expect(
    within(picker).getByRole("textbox", { name: "Search credentials" }),
  ).toBeEnabled();
});

test("one Remote access tab keeps each resource's search, protocol and actions in its own section", async () => {
  const switches = { [FeatureSwitchKey.RemoteDevices]: true };
  context.mocks.api(featureSwitchesContract.get, ({ respond }) => {
    return respond(200, { switches, effectiveSwitches: switches });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [] });
  });
  const common = {
    revision: 1,
    createdAt: REMOTE_TIMESTAMP,
    updatedAt: REMOTE_TIMESTAMP,
    hosts: [],
  };
  const inventory = mockRemoteInventory(context, {
    sshCredentials: [
      {
        ...common,
        id: crypto.randomUUID(),
        name: "Build login",
        authMethod: "password",
        username: "deploy",
      },
    ],
    vncCredentials: [
      {
        ...common,
        id: crypto.randomUUID(),
        name: "Lab screen",
        authMethod: "vnc_password",
      },
    ],
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const user = userEvent.setup({ delay: null });
  const tabs = await screen.findByRole("radiogroup", {
    name: "Connector scope",
  });
  expect(within(tabs).getAllByRole("radio")).toHaveLength(4);
  const remote = within(tabs).getByRole("radio", { name: "Remote access" });
  await findFastControl("button", "Add device");
  const navigation = await screen.findByRole("navigation", {
    name: "Remote access",
  });
  await user.click(await findFastControl("link", /^Credentials/, navigation));
  const search = await screen.findByRole("textbox", {
    name: "Search credentials",
  });
  await findFastControl("link", "Lab screen");
  await fill(search, "deploy");
  await expect(findFastControl("link", "Build login")).resolves.toBeVisible();
  expect(queryFastControl("link", "Lab screen")).toBeNull();
  await user.click(await findFastControl("button", "Clear search"));
  expect(screen.queryByRole("combobox", { name: "Type" })).toBeNull();
  await expect(findFastControl("link", "Build login")).resolves.toBeVisible();
  await user.click(await findFastControl("link", "Lab screen"));
  const detail = await screen.findByRole("dialog", { name: "Lab screen" });
  expect(within(detail).getByText("Not used by any connections")).toBeVisible();
  await user.keyboard("{Escape}");
  await user.click(
    await findFastControl("link", /^Private networks/, navigation),
  );
  await expect(findFastControl("button", "Add network")).resolves.toBeEnabled();
  expect(screen.queryByRole("combobox", { name: "Type" })).toBeNull();
  expect(remote).toHaveAttribute("aria-checked", "true");
  inventory.vncCredentials = inventory.vncCredentials.map((credential) => {
    return { ...credential, name: "Renamed screen login" };
  });
  const subscription = context.mocks.ably.deferSubscribeOnChannel(
    "user:test-user-123",
    "ssh:changed",
  );
  await user.click(await findFastControl("link", /^Credentials/, navigation));
  await subscription.started;
  await expect(findFastControl("link", "Build login")).resolves.toBeVisible();
  await expect(
    findFastControl("link", "Renamed screen login"),
  ).resolves.toBeVisible();
  subscription.attach();
});

function mockDeviceGuide() {
  const switches = { [FeatureSwitchKey.RemoteDevices]: true };
  context.mocks.api(featureSwitchesContract.get, ({ respond }) => {
    return respond(200, { switches, effectiveSwitches: switches });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: crypto.randomUUID(),
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: crypto.randomUUID(),
              kind: "ssh",
              displayName: "Build shell",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  mockRemoteInventory(context);
}

test("the device guide stays in the search row across directories and keeps one dialog while reading", async () => {
  mockDeviceGuide();
  const user = userEvent.setup({ delay: null });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const sheet = document.createElement("style");
  sheet.textContent = guideStyles;
  document.head.append(sheet);
  context.signal.addEventListener(
    "abort",
    () => {
      return sheet.remove();
    },
    { once: true },
  );
  const trigger = await findFastControl("button", guideLabel);
  expect(trigger).toHaveAccessibleName(guideLabel);
  const height = getComputedStyle(trigger).height;
  const scrollArea = screen.getByTestId("connectors-scroll-viewport");
  expect(height).toBeTruthy();
  expect(scrollArea).not.toContainElement(trigger);
  const toolbar = trigger.parentElement;
  expect(toolbar).toContainElement(
    screen.getByTestId("connectors-scope-connected"),
  );
  await user.click(screen.getByTestId("connectors-scope-connected"));
  const search = await screen.findByRole("textbox", {
    name: "Find connected connectors",
  });
  expect(toolbar).toContainElement(search);
  expect(getComputedStyle(search).height).toBe(height);
  await user.click(screen.getByTestId("connectors-scope-remote-access"));
  await user.click(await findFastControl("button", guideLabel));
  const dialog = await screen.findByRole("dialog", {
    name: "Remote access guide",
  });
  const guide = within(dialog);
  const checkLayout = () => {
    const frame = getComputedStyle(dialog);
    expect(frame.height).toBe("600px");
    expect(frame.maxWidth).toBe("560px");
    expect(frame.maxHeight).toBe("100%");
    expect(getComputedStyle(guide.getByRole("tabpanel")).overflow).toBe("auto");
  };
  checkLayout();
  const setupPrompt =
    "Help me connect my work computer over SSH. It’s on a private network.";
  const setupExample = guide.getByRole("group", { name: "Ask for setup help" });
  expect(within(setupExample).getByText(setupPrompt)).toBeVisible();
  const example = "Check free disk space on Build Mac.";
  await guide.findByText(example);
  await user.click(
    await findFastControl("button", "See all connection types", dialog),
  );
  await expect(
    findFastControl("tab", "Reference", dialog),
  ).resolves.toHaveAttribute("aria-selected", "true");
  await user.click(guide.getByText("Device access"));
  expect(guide.getByText(/approve a one-hour request in chat/)).toBeVisible();
  checkLayout();
  await user.click(await findFastControl("tab", "Quick start", dialog));
  expect(guide.getByText(example)).toBeVisible();
  await user.click(await findFastControl("button", "Done", dialog));
  for (const section of [/^Private networks/i, /^Credentials/i]) {
    await user.click(await findFastControl("link", section));
    await user.click(await findFastControl("button", guideLabel));
    const reopened = await screen.findByRole("dialog", {
      name: "Remote access guide",
    });
    await expect(
      findFastControl("tab", "Quick start", reopened),
    ).resolves.toHaveAttribute("aria-selected", "true");
    await user.keyboard("{Escape}");
  }
});

test("each guide example opens a separate editable chat draft without sending a message", async () => {
  mockDeviceGuide();
  const created = vi.fn<(body: { clientThreadId?: string }) => void>();
  const send = vi.fn<() => void>();
  const save =
    vi.fn<(id: string, draft: UserMessageInputDocument | null) => void>();
  const firstSave = context.mocks.deferred<void>();
  mockChatLifecycle(context, {
    onThreadCreate: created,
    onRunCreate: send,
    onSendRequest: send,
    onQueuedEventAppend: send,
  });
  context.mocks.api(
    chatThreadByIdContract.patch,
    async ({ params, body, respond }) => {
      save(params.id, body.draftUserMessage);
      await firstSave.promise;
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const user = userEvent.setup({ delay: null });
  async function openExample(label: string, prompt: string) {
    await user.click(await findFastControl("button", guideLabel));
    const example = await screen.findByRole("group", { name: label });
    await within(example).findByText(prompt);
    await user.click(
      await findFastControl("button", "Open in new chat", example),
    );
  }

  async function editNewDraft(prompt: string) {
    const editor = await findComposer();
    await waitFor(() => {
      expect(editor).toHaveTextContent(prompt);
    });
    const url = new URL(window.location.href);
    const id = url.pathname.slice("/chats/".length);
    expect(url.pathname).toMatch(/^\/chats\/[^/]+$/u);
    expect(url.search).toBe("");
    expect(created).toHaveBeenCalledWith(
      expect.objectContaining({ clientThreadId: id }),
    );
    expect(save).toHaveBeenCalledWith(id, {
      version: 1,
      parts: [{ type: "text", text: prompt }],
    });
    await fillComposer(editor, "My edited request");
    expect(send).not.toHaveBeenCalled();
    return id;
  }

  const setupPrompt =
    "Help me connect my work computer over SSH. It’s on a private network.";
  const taskPrompt = "Check free disk space on Build Mac.";
  await openExample("Ask for setup help", setupPrompt);
  await waitFor(() => {
    expect(save).toHaveBeenCalledTimes(1);
  });
  const taskExample = await screen.findByRole("group", { name: "Try asking" });
  const taskButton = await findFastControl(
    "button",
    "Open in new chat",
    taskExample,
  );
  expect(taskButton).toBeDisabled();
  await user.click(taskButton);
  expect(created).toHaveBeenCalledTimes(1);
  firstSave.resolve();
  const setupId = await editNewDraft(setupPrompt);

  window.history.back();
  await openExample("Try asking", taskPrompt);
  const taskId = await editNewDraft(taskPrompt);
  expect(taskId).not.toBe(setupId);
  expect(created).toHaveBeenCalledTimes(2);
});

test("a failed initial guide draft save leaves the example editable in the new chat", async () => {
  mockDeviceGuide();
  const send = vi.fn<() => void>();
  mockChatLifecycle(context, {
    onRunCreate: send,
    onSendRequest: send,
    onQueuedEventAppend: send,
  });
  const prompt = "Check free disk space on Build Mac.";
  context.mocks.api(chatThreadByIdContract.patch, ({ body, respond }) => {
    if (
      body.draftUserMessage?.parts.some((part) => {
        return part.type === "text" && part.text === prompt;
      })
    ) {
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Draft rejected" },
      });
    }
    return respond(204);
  });
  const user = userEvent.setup({ delay: null });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await user.click(await findFastControl("button", guideLabel));
  const example = await screen.findByRole("group", { name: "Try asking" });
  await within(example).findByText(prompt);
  await user.click(
    await findFastControl("button", "Open in new chat", example),
  );

  await screen.findByText("Your draft is open, but it couldn’t be saved.");
  const editor = await findComposer();
  await waitFor(() => {
    return expect(editor).toHaveTextContent(prompt);
  });
  expect(window.location.pathname).toMatch(/^\/chats\/[^/]+$/u);
  await fillComposer(editor, "Check the backup drive instead.");
  expect(send).not.toHaveBeenCalled();
});

test("switching credential protocols keeps one dialog, keyboard focus and each draft until dismissal", async () => {
  mockRemoteInventory(context);
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&remoteView=credentials",
  });
  const user = userEvent.setup({ delay: null });
  click(await findFastControl("button", "Add credential"));
  const dialog = await screen.findByRole("dialog", { name: "Add credential" });
  const sshName = await within(dialog).findByRole("textbox", {
    name: "Credential name",
  });
  await fill(sshName, "Build login");
  const vnc = await findFastControl("radio", "VNC", dialog);
  await user.click(vnc);
  const password = await within(dialog).findByLabelText("VNC password");
  await fill(password, "fixture");
  const ssh = await findFastControl("radio", "SSH", dialog);
  await user.click(ssh);
  await expect(
    within(dialog).findByRole("textbox", { name: "Credential name" }),
  ).resolves.toHaveValue("Build login");
  expect(ssh).toHaveFocus();
  await user.keyboard("{ArrowRight}");
  await within(dialog).findByRole("radio", { name: "VNC", checked: true });
  expect(password).toHaveValue("fixture");
  expect(vnc).toHaveFocus();
  await expect(
    screen.findByRole("dialog", { name: "Add credential" }),
  ).resolves.toBe(dialog);
  await user.keyboard("{Escape}");
  click(await findFastControl("button", "Add credential"));
  const fresh = await screen.findByRole("dialog", { name: "Add credential" });
  await expect(
    within(fresh).findByRole("textbox", { name: "Credential name" }),
  ).resolves.toHaveValue("");
  click(await findFastControl("radio", "VNC", fresh));
  await expect(
    within(fresh).findByLabelText("VNC password"),
  ).resolves.toHaveValue("");
});
