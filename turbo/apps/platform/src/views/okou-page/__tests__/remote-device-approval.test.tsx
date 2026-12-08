import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  mockRemoteInventory,
  sshHost,
} from "./connectors-remote-control-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const deviceId = "b0000000-0000-4000-8000-000000000001";
const runId = "c0000000-0000-4000-8000-000000000001";

function enableRemoteDevices() {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.RemoteDevices] });
  });
}

function authorizationLink(actionId: string) {
  const url = new URL(`http://localhost/chats/${context.resourceId}`);
  url.searchParams.set("remoteDeviceApproval", deviceId);
  url.searchParams.set("reason", "Read the build log.");
  url.searchParams.set("actionId", actionId);
  return url.href;
}

test("cancelling one device request leaves its policy alone and a later card approves the exact device", async () => {
  enableRemoteDevices();
  const device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null as string | null,
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [{ ...device, connections: [] }] });
  });
  const approvals: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.approve,
    ({ params, body, respond }) => {
      approvals.push({ threadId: params.threadId, body });
      device.accessAllowed = true;
      device.accessExpiresAt = new Date(now() + 3_600_000).toISOString();
      return respond(200, { ...device });
    },
  );
  const first = authorizationLink("a0000000-0000-4000-8000-000000000002");
  const second = authorizationLink("a0000000-0000-4000-8000-000000000003");
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: `${first}\n\n${second}`,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const cards = await screen.findAllByTestId("remote-device-approval-card");
  const [firstCard, secondCard] = cards;
  expect(cards).toHaveLength(2);
  await within(firstCard!).findByText("Allow access to Build Mac?");
  click(await findFastControl("button", "Cancel", firstCard!));
  expect(firstCard).not.toBeInTheDocument();
  expect(approvals).toStrictEqual([]);
  click(await findFastControl("button", "Allow for 1 hour", secondCard!));
  await within(secondCard!).findByText("Device access granted");
  expect(approvals).toStrictEqual([
    { threadId: context.resourceId, body: { deviceId } },
  ]);
});

test("creates an empty device and moves an existing connection from the directory", async () => {
  enableRemoteDevices();
  const connectionId = "d0000000-0000-4000-8000-000000000001";
  const emptyDevice = {
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  const connection = {
    kind: "ssh" as const,
    id: connectionId,
    displayName: "Build login",
    lastSeenAt: null,
    sshDependencyIds: [],
  };
  const source = {
    ...emptyDevice,
    id: deviceId,
    displayName: "Build Mac",
    connections: [connection],
  };
  let devices = [source];
  const createdIds: string[] = [];
  const directoryRefresh = context.mocks.deferred<void>();
  context.mocks.api(remoteDevicesContract.list, async ({ respond }) => {
    if (createdIds.length) {
      await directoryRefresh.promise;
    }
    return respond(200, { devices });
  });
  context.mocks.api(remoteDevicesContract.create, ({ body, respond }) => {
    createdIds.push(body.id);
    const device = { ...emptyDevice, ...body };
    devices = [...devices, device];
    return respond(201, device);
  });
  const moves: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.moveConnection,
    ({ params, respond }) => {
      moves.push({
        connectionId: params.connectionId,
        deviceId: params.deviceId,
        kind: params.kind,
      });
      devices = devices.map((device) => {
        return {
          ...device,
          connections: device.id === params.deviceId ? [connection] : [],
        };
      });
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const user = userEvent.setup({ delay: null });
  click(await findFastControl("button", "Add device"));
  const createDialog = await screen.findByRole("dialog", {
    name: "Add device",
  });
  expect(within(createDialog).queryByText("SSH")).toBeNull();
  await user.type(
    within(createDialog).getByRole("textbox", { name: "Device name" }),
    "Personal Mac",
  );
  const create = await findFastControl("button", "Add device", createDialog);
  click(create);
  await waitFor(() => {
    expect(createdIds).toHaveLength(1);
  });
  expect(create).toHaveAttribute("aria-busy", "true");
  directoryRefresh.resolve();
  const personal = await screen.findByRole("dialog", { name: "Personal Mac" });
  expect(personal).toBe(createDialog);
  await user.click(await findFastControl("button", "Add connection", personal));
  const addMenu = await screen.findByRole("menu");
  await expect(
    findFastControl("menuitem", /^SSH/, addMenu),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("menuitem", /^VNC/, addMenu),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("menuitem", /^Computer use/, addMenu),
  ).resolves.toBeInTheDocument();
  await user.keyboard("{Escape}");
  expect(queryFastControl("button", "Back", personal)).toBeNull();
  click(await findFastControl("button", "Close", personal));

  const search = await screen.findByRole("textbox", { name: "Search devices" });
  await fill(search, "build login");
  expect(queryFastControl("link", "Personal Mac")).toBeNull();
  click(await findFastControl("link", "Build Mac"));
  const sourceDialog = await screen.findByRole("dialog", { name: "Build Mac" });
  expect(
    within(sourceDialog).queryByRole("textbox", { name: "Find connections" }),
  ).toBeNull();
  expect(within(sourceDialog).getByText("Build login")).toBeVisible();
  await user.click(
    await findFastControl(
      "button",
      "More options for Build login",
      sourceDialog,
    ),
  );
  await user.click(await findFastControl("menuitem", "Move to device…"));
  const moveDialog = await screen.findByRole("dialog", {
    name: "Move Build login to another device",
  });
  expect(
    within(moveDialog).getByRole("combobox", { name: "Destination device" }),
  ).toHaveTextContent("Personal Mac · Off");
  expect(moves).toStrictEqual([]);
  await user.click(
    await findFastControl("button", "Move connection", moveDialog),
  );
  const destination = await screen.findByRole("dialog", {
    name: "Personal Mac",
  });
  await within(destination).findByText("Build login");
  expect(moves).toStrictEqual([
    { connectionId, deviceId: createdIds[0], kind: "ssh" },
  ]);
  click(await findFastControl("button", "Close", destination));
  expect(search).toHaveValue("build login");
  click(await findFastControl("radio", "Connected"));
  click(await findFastControl("radio", "Remote access"));
  await findFastControl("button", "Add device");
  expect(
    screen.queryByRole("heading", { name: "Connections" }),
  ).not.toBeInTheDocument();
});

test("a Mac that signs in during setup can be explicitly attached to the selected device", async () => {
  enableRemoteDevices();
  const target = {
    id: deviceId,
    displayName: "Personal Mac",
    accessAllowed: true,
    accessExpiresAt: null,
  };
  const source = {
    ...target,
    id: crypto.randomUUID(),
    displayName: "MacBook",
    accessAllowed: false,
  };
  const desktop = {
    id: crypto.randomUUID(),
    kind: "desktop" as const,
    displayName: "Desktop app",
    lastSeenAt: null,
    sshDependencyIds: [],
  };
  let paired = false;
  let attached:
    { deviceId: string; kind: string; connectionId: string } | undefined;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        { ...target, connections: attached ? [desktop] : [] },
        ...(paired
          ? [{ ...source, connections: attached ? [] : [desktop] }]
          : []),
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.moveConnection,
    ({ params, respond }) => {
      attached = {
        deviceId: params.deviceId,
        kind: params.kind,
        connectionId: params.connectionId,
      };
      return respond(204);
    },
  );
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&remoteDevice=" + deviceId,
  });
  const user = userEvent.setup({ delay: null });
  const dialog = await screen.findByRole("dialog", {
    name: target.displayName,
  });
  await user.click(await findFastControl("button", "Add connection", dialog));
  await user.click(
    await findFastControl(
      "menuitem",
      /^Computer use/,
      await screen.findByRole("menu"),
    ),
  );
  click(await findFastControl("button", "Install and sign in", dialog));
  await within(dialog).findByText(/requires an Apple silicon Mac/i);
  await user.keyboard("{Escape}");
  await within(dialog).findByText(/Sign in to Okou Desktop/);
  paired = true;
  context.mocks.ably.trigger("computerUseHostsChanged", {});
  await user.click(
    await within(dialog).findByRole("combobox", {
      name: "Choose a paired connection",
    }),
  );
  await user.click(
    await screen.findByRole("option", { name: "Desktop app · MacBook" }),
  );
  expect(attached).toBeUndefined();
  expect(
    within(dialog).getByText(/Access for Personal Mac, Always/i),
  ).toBeInTheDocument();
  click(await findFastControl("button", "Add connection", dialog));
  await within(dialog).findByRole("heading", { name: target.displayName });
  click(await findFastControl("link", /Desktop app/, dialog));
  await expect(
    screen.findByRole("dialog", { name: desktop.displayName }),
  ).resolves.toBe(dialog);
  expect(queryFastControl("button", "Back", dialog)).toBeNull();
  click(await findFastControl("button", "Close", dialog));
  await within(dialog).findByRole("heading", { name: target.displayName });
  expect(attached).toStrictEqual({
    deviceId,
    kind: "desktop",
    connectionId: desktop.id,
  });
});

test("renames a device inline in device details and retains the draft after a failed save", async () => {
  enableRemoteDevices();
  let device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const rejectFirstSave = createDeferredPromise<void>(context.signal);
  let attempts = 0;
  context.mocks.api(
    remoteDevicesContract.rename,
    async ({ params, body, respond }) => {
      expect(params.deviceId).toBe(deviceId);
      expect(body.displayName).toBe("Studio Mac");
      if (++attempts === 1) {
        await rejectFirstSave.promise;
        return respond(400, {
          error: {
            code: "BAD_REQUEST",
            message: "Device name could not be saved",
          },
        });
      }
      device = { ...device, displayName: body.displayName };
      return respond(200, device);
    },
  );
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&remoteDevice=${deviceId}`,
  });
  const user = userEvent.setup({ delay: null });
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  const input = within(dialog).getByRole("textbox", { name: "Device name" });
  expect(input).toHaveValue("Build Mac");
  expect(queryFastControl("button", "Save", dialog)).toBeNull();
  await fill(input, "  ");
  expect(queryFastControl("button", "Save", dialog)).toBeNull();

  await fill(input, "  Studio Mac  ");
  const submit = await findFastControl("button", "Save", dialog);
  expect(
    fireEvent.keyDown(input, { key: "Enter", isComposing: true }),
  ).toBeFalsy();
  expect(fireEvent.keyDown(input, { key: "Enter", keyCode: 229 })).toBeFalsy();
  await user.keyboard("{Enter}");
  await waitFor(() => {
    expect(submit).toHaveAttribute("aria-busy", "true");
  });
  rejectFirstSave.resolve();
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Could not save the device change.",
  );
  expect(input).toHaveValue("  Studio Mac  ");
  await user.click(submit);
  const renamed = await screen.findByRole("dialog", { name: "Studio Mac" });
  click(await findFastControl("button", "Close", renamed));
  await findFastControl("link", "Studio Mac");
});

test("deletes a device from the detail footer only after confirming", async () => {
  enableRemoteDevices();
  let devices = [
    {
      id: deviceId,
      displayName: "Build Mac",
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [
        {
          id: "d0000000-0000-4000-8000-000000000001",
          kind: "ssh" as const,
          displayName: "Build login",
          lastSeenAt: null,
          sshDependencyIds: [],
        },
      ],
    },
  ];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices });
  });
  const deleted: string[] = [];
  context.mocks.api(remoteDevicesContract.delete, ({ params, respond }) => {
    deleted.push(params.deviceId);
    devices = [];
    return respond(204);
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&remoteDevice=${deviceId}`,
  });

  const detail = await screen.findByRole("dialog", { name: "Build Mac" });
  await expect(
    within(detail).findByRole("combobox", { name: /Build Mac access, Deny/ }),
  ).resolves.toBeVisible();
  const deleteTrigger = await findFastControl(
    "button",
    "Delete device",
    detail,
  );
  const user = userEvent.setup({ delay: null });
  await user.click(deleteTrigger);
  const confirmation = await screen.findByRole("dialog", {
    name: "Delete Build Mac?",
  });
  expect(
    within(confirmation).getByText(
      "This permanently deletes the device and all its connections.",
    ),
  ).toBeVisible();
  await user.click(await findFastControl("button", "Cancel", confirmation));
  await waitFor(() => {
    return expect(confirmation).not.toBeInTheDocument();
  });
  expect(deleted).toStrictEqual([]);

  await user.click(deleteTrigger);
  const reopened = await screen.findByRole("dialog", {
    name: "Delete Build Mac?",
  });
  await user.click(await findFastControl("button", "Delete device", reopened));
  await waitFor(() => {
    return expect(deleted).toStrictEqual([deviceId]);
  });
  await screen.findByText("No remote devices yet.");
  expect(window.location.search).toBe("?scope=remote-control");
});

test("device access changes after choosing a duration and can be denied in device details", async () => {
  enableRemoteDevices();
  let device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null as string | null,
    connections: [],
  };
  const policies: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  context.mocks.api(
    remoteDevicesContract.setAccess,
    ({ params, body, respond }) => {
      policies.push({ deviceId: params.deviceId, body });
      const expiresAt =
        body.mode === "for"
          ? new Date(now() + body.hours * 3_600_000).toISOString()
          : null;
      device = {
        ...device,
        accessAllowed: body.mode !== "denied",
        accessExpiresAt: expiresAt,
      };
      return respond(200, device);
    },
  );

  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("link", "Build Mac"));
  const detail = await screen.findByRole("dialog", { name: "Build Mac" });
  const allow = await within(detail).findByRole("combobox", {
    name: /Build Mac access, Deny/,
  });
  const user = userEvent.setup({ delay: null });
  await user.click(allow);
  await screen.findByRole("listbox");
  expect(policies).toStrictEqual([]);
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(allow).toHaveFocus();
  });
  await user.click(allow);
  await user.click(await screen.findByRole("option", { name: "Allow for 1h" }));
  const granted = await within(detail).findByRole("combobox", {
    name: /Build Mac access, Allow/,
  });
  await user.click(granted);
  await user.click(await screen.findByRole("option", { name: "Deny" }));
  await within(detail).findByRole("combobox", {
    name: /Build Mac access, Deny/,
  });
  click(await findFastControl("button", "Close", detail));
  await expect(
    screen.findByLabelText("Access for Build Mac, Off"),
  ).resolves.toBeVisible();
  expect(policies).toStrictEqual([
    { deviceId, body: { mode: "for", hours: 1 } },
    { deviceId, body: { mode: "denied" } },
  ]);
});

test("the visible directory refreshes when a Desktop installation pairs", async () => {
  enableRemoteDevices();
  let paired = false;
  const device = {
    id: deviceId,
    displayName: "Studio Mac",
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [
      {
        id: "d0000000-0000-4000-8000-000000000002",
        kind: "desktop" as const,
        displayName: "Studio Mac",
        lastSeenAt: new Date(now()).toISOString(),
        sshDependencyIds: [],
      },
    ],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: paired ? [device] : [] });
  });

  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByText("No remote devices yet.");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("computerUseHostsChanged"),
    ).toBeTruthy();
  });
  paired = true;
  context.mocks.ably.trigger("computerUseHostsChanged");
  await findFastControl("link", "Studio Mac");
});

test("the exact approval link opens an owner confirmation without a transcript card", async () => {
  enableRemoteDevices();
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
      ],
    });
  });
  const url = new URL(
    authorizationLink("a0000000-0000-4000-8000-000000000004"),
  );
  await setupPage({ context, path: `${url.pathname}${url.search}` });
  const dialog = await screen.findByRole("dialog", {
    name: "Allow access to Build Mac?",
  });
  expect(within(dialog).getByText("Read the build log.")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Allow for 1 hour", dialog),
  ).resolves.toBeEnabled();
  click(await findFastControl("button", "Cancel", dialog));
  expect(dialog).not.toBeInTheDocument();
  expect(window.location.search).toBe("");
});

test("the chat device panel counts effective grants, filters devices and restores focus on return", async () => {
  enableRemoteDevices();
  let devices = Array.from({ length: 24 }, (_, index) => {
    return {
      id: "b0000000-0000-4000-8000-" + String(index + 1).padStart(12, "0"),
      displayName:
        index === 23 ? "Find this test machine" : `Build Mac ${index + 1}`,
      accessAllowed: index < 3,
      accessExpiresAt:
        index === 1
          ? new Date(now() - 60_000).toISOString()
          : index === 2
            ? new Date(now() + 3_600_000).toISOString()
            : null,
      connections: [],
    };
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices });
  });
  const saveStarted = context.mocks.deferred<void>();
  const finishSave = context.mocks.deferred<void>();
  context.mocks.api(
    remoteDevicesContract.setAccess,
    async ({ params, body, respond }) => {
      const device = devices.find(({ id }) => {
        return id === params.deviceId;
      });
      if (!device) {
        throw new Error("Unexpected device");
      }
      expect(body).toStrictEqual({ mode: "always" });
      saveStarted.resolve();
      await finishSave.promise;
      const updated = { ...device, accessAllowed: true, accessExpiresAt: null };
      devices = devices.map((value) => {
        return value.id === updated.id ? updated : value;
      });
      return respond(200, updated);
    },
  );
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Connectors"));
  const entry = await findFastControl("button", /Remote devices.*2 authorized/);
  expect(screen.queryByText("Build Mac 1")).toBeNull();
  click(entry);
  const back = await findFastControl("button", "Back");
  expect(back).toHaveFocus();
  const search = screen.getByRole("searchbox", { name: "Search devices" });
  await fill(search, "test machine");
  expect(screen.queryByText("Build Mac 1")).toBeNull();
  const manage = await findFastControl("link", "Manage devices");
  expect(manage).toHaveAttribute("href", "/connectors?scope=remote-control");
  await fill(search, "missing");
  expect(screen.getByText("No matching devices")).toBeInTheDocument();
  await fill(search, "test machine");
  const row = screen.getByText("Find this test machine").closest("li");
  if (!row) {
    throw new Error("Device row was not rendered");
  }
  click(await findFastControl("button", "Deny", row));
  click(within(await screen.findByRole("menu")).getByText("Allow always"));
  await saveStarted.promise;
  await fill(search, "missing");
  await fill(search, "test machine");
  const pending = await findFastControl(
    "button",
    /Find this test machine access, Deny/,
  );
  expect(pending).toHaveAttribute("aria-busy", "true");
  finishSave.resolve();
  await findFastControl("button", /Find this test machine access, Allow/);
  click(back);
  await expect(
    findFastControl("button", /Remote devices.*3 authorized/),
  ).resolves.toHaveFocus();
});

test("a temporary grant expires while the chat device panel is open", async () => {
  enableRemoteDevices();
  const start = Date.parse("2026-11-27T02:00:00Z");
  const expiresAt = start + 100;
  mockNow(start, context.signal);
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: new Date(expiresAt).toISOString(),
          connections: [],
        },
      ],
    });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Connectors"));
  click(await findFastControl("button", /Remote devices.*1 authorized/));
  await findFastControl("button", /Build Mac access, Allow/);

  mockNow(expiresAt, context.signal);

  await expect(
    findFastControl("button", /Build Mac access, Deny/),
  ).resolves.toBeVisible();
  click(await findFastControl("button", "Back"));
  await expect(
    findFastControl("button", /Remote devices.*0 authorized/),
  ).resolves.toBeVisible();
});

test("approval card reflects live device access on load and reloads on remoteDevicesChanged", async () => {
  enableRemoteDevices();
  const start = Date.parse("2026-12-08T10:00:00Z");
  mockNow(start, context.signal);
  let device = {
    id: deviceId,
    displayName: "Ethan's Mac Mini",
    accessAllowed: true,
    accessExpiresAt: new Date(start + 3_600_000).toISOString() as string | null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const link = authorizationLink("a0000000-0000-4000-8000-000000000009");
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: link,
        runId,
        seqId: 1,
        createdAt: "2026-12-08T09:59:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await within(card).findByText("Device access granted");
  expect(queryFastControl("button", "Allow for 1 hour", card)).toBeNull();
  expect(queryFastControl("button", "Cancel", card)).toBeNull();

  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });

  // Revoking access elsewhere pushes remoteDevicesChanged and restores Allow.
  device = { ...device, accessAllowed: false, accessExpiresAt: null };
  context.mocks.ably.trigger("remoteDevicesChanged");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByText("Device access granted")).toBeNull();

  // Re-granting elsewhere hides Allow again.
  device = {
    ...device,
    accessAllowed: true,
    accessExpiresAt: new Date(start + 3_600_000).toISOString(),
  };
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Device access granted");
  expect(queryFastControl("button", "Allow for 1 hour", card)).toBeNull();
});

test("approval card allows re-approving when an earlier temporary grant has expired on load", async () => {
  enableRemoteDevices();
  const start = Date.parse("2026-12-08T10:00:00Z");
  mockNow(start, context.signal);
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Ethan's Mac Mini",
          accessAllowed: true,
          accessExpiresAt: new Date(start - 1000).toISOString(),
          connections: [],
        },
      ],
    });
  });
  const link = authorizationLink("a0000000-0000-4000-8000-000000000010");
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: link,
        runId,
        seqId: 1,
        createdAt: "2026-12-08T08:59:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByText("Device access granted")).toBeNull();
});

test("moving an SSH connection from its direct edit footer closes the editor before subsequent VNC setup", async () => {
  enableRemoteDevices();
  const host = sshHost(9, "Build SSH");
  mockRemoteInventory(context, { ssh: [host] });
  const targetId = "b0000000-0000-4000-8000-000000000009";
  let devices = [
    {
      id: deviceId,
      displayName: "Source Mac",
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [
        {
          kind: "ssh" as const,
          id: host.id,
          displayName: host.displayName,
          lastSeenAt: null,
          sshDependencyIds: [],
        },
      ],
    },
    {
      id: targetId,
      displayName: "Destination Linux",
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [],
    },
  ];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices });
  });
  context.mocks.api(
    remoteDevicesContract.moveConnection,
    ({ params, respond }) => {
      const moved = devices
        .flatMap((item) => {
          return item.connections;
        })
        .find((item) => {
          return item.kind === params.kind && item.id === params.connectionId;
        });
      devices = devices.map((item) => {
        const remaining = item.connections.filter((connection) => {
          return !(
            connection.kind === params.kind &&
            connection.id === params.connectionId
          );
        });
        return item.id === params.deviceId && moved
          ? { ...item, connections: [...remaining, moved] }
          : { ...item, connections: remaining };
      });
      return respond(204);
    },
  );

  await setupPage({
    context,
    path: `/connectors?scope=remote-control&remoteDevice=${deviceId}&remoteResource=ssh:${host.id}`,
  });
  const editor = await screen.findByRole("dialog", { name: host.displayName });
  const moveButton = await findFastControl("button", "Move to device", editor);
  const user = userEvent.setup({ delay: null });
  await user.click(moveButton);
  const moveDialog = await screen.findByRole("dialog", {
    name: `Move ${host.displayName} to another device`,
  });
  click(await findFastControl("button", "Move connection", moveDialog));

  const destination = await screen.findByRole("dialog", {
    name: "Destination Linux",
  });
  await expect(
    findFastControl("link", /Build SSH/, destination),
  ).resolves.toBeInTheDocument();

  await user.click(
    await findFastControl("button", "Add connection", destination),
  );
  await user.click(
    await findFastControl("menuitem", /^VNC/, await screen.findByRole("menu")),
  );
  await expect(
    screen.findByRole("heading", { name: "Choose a VNC login method" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByRole("heading", { name: "Edit host" }),
  ).not.toBeInTheDocument();
});
