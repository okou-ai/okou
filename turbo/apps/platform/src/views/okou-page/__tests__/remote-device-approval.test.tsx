import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { formatLocalDateTime } from "../../../i18n/format.ts";
import { mockNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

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

test("device cards omit connection counts and device details allow adding SSH or VNC without moving connections", async () => {
  enableRemoteDevices();
  const sshConnectionId = "d0000000-0000-4000-8000-000000000001";
  const desktopConnectionId = "d0000000-0000-4000-8000-000000000002";
  const emptyDevice = {
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  const sshConnection = {
    kind: "ssh" as const,
    id: sshConnectionId,
    displayName: "Build login",
    lastSeenAt: null,
    sshDependencyIds: [],
  };
  const desktopConnection = {
    kind: "desktop" as const,
    id: desktopConnectionId,
    displayName: "Build Mac desktop",
    lastSeenAt: null,
    sshDependencyIds: [],
  };
  const source = {
    ...emptyDevice,
    id: deviceId,
    displayName: "Build Mac",
    connections: [desktopConnection, sshConnection],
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
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const buildCard = (await findFastControl("link", "Build Mac")).closest(
    "article",
  );
  expect(buildCard).not.toBeNull();
  expect(
    within(buildCard!).getByText("Computer use · SSH"),
  ).toBeInTheDocument();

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
  const computerUseButton = await findFastControl(
    "button",
    "Computer use",
    personal,
  );
  await expect(
    findFastControl("button", "SSH", personal),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", "VNC", personal),
  ).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Back", personal)).toBeNull();
  click(computerUseButton);
  const guideDialog = await screen.findByRole("dialog", {
    name: /Install and sign in/i,
  });
  click(await findFastControl("button", "Cancel", guideDialog));
  await waitFor(() => {
    expect(guideDialog).not.toBeInTheDocument();
  });
  expect(personal).toBeVisible();
  click(await findFastControl("button", "Close", personal));

  const search = await screen.findByRole("textbox", { name: "Search devices" });
  await fill(search, "build login");
  expect(queryFastControl("link", "Personal Mac")).toBeNull();
  click(await findFastControl("link", "Build Mac"));
  const sourceDialog = await screen.findByRole("dialog", { name: "Build Mac" });
  expect(queryFastControl("button", "Computer use", sourceDialog)).toBeNull();
  await expect(
    findFastControl("button", "SSH", sourceDialog),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", "VNC", sourceDialog),
  ).resolves.toBeInTheDocument();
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
  const actions = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", actions).map((item) => {
      return item.getAttribute("aria-label") ?? item.textContent?.trim();
    }),
  ).toStrictEqual(["Edit connection", "Delete connection"]);
  await user.keyboard("{Escape}");
  click(await findFastControl("button", "Close", sourceDialog));
  expect(search).toHaveValue("build login");
  click(await findFastControl("radio", "Connected"));
  click(await findFastControl("radio", "Remote access"));
  await findFastControl("button", "Add device");
  expect(
    screen.queryByRole("heading", { name: "Connections" }),
  ).not.toBeInTheDocument();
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

test("device access changes after choosing a duration and displays until yyyy-MM-dd HH:mm", async () => {
  enableRemoteDevices();
  const start = Date.parse("2026-12-08T14:45:00Z");
  mockNow(start, context.signal);
  const expectedUntil = formatLocalDateTime(
    new Date(start + 3_600_000).toISOString(),
  );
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
    name: new RegExp(`Build Mac access, Allow, until ${expectedUntil}`),
  });
  expect(granted).toHaveTextContent(`until ${expectedUntil}`);
  await expect(
    screen.findByLabelText(`Access for Build Mac, until ${expectedUntil}`),
  ).resolves.toBeInTheDocument();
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

test("opening an approved computer in Chat handles a lost grant and reconnects only on request", async () => {
  const connectionId = "d0000000-0000-4000-8000-000000000001";
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.BrowserRemoteDesktop,
      ],
    });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              displayName: "Desktop",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  const attempts: string[] = [];
  context.mocks.api(nodeTunnelContract.openDesktop, ({ respond, body }) => {
    attempts.push(body.connectionId);
    if (attempts.length === 3) {
      return respond(503, {
        error: { code: "DESKTOP_WAKE_FAILED", message: "Wake failed" },
      });
    }
    return attempts.length === 1
      ? respond(403, {
          error: {
            code: "REMOTE_DEVICE_ACCESS_REQUIRED",
            message: "Approval required",
          },
        })
      : respond(409, { error: { code: "HOST_OFFLINE", message: "Offline" } });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Connectors"));
  click(await findFastControl("button", /Remote devices.*1 authorized/));
  click(await findFastControl("button", "View desktop"));
  const panel = await screen.findByRole("region", { name: "Remote desktop" });
  await expect(
    within(panel).findByText(/Allow access in Remote Devices/),
  ).resolves.toBeInTheDocument();
  const popout = await findFastControl("link", "Open in a new tab", panel);
  expect(popout).toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&desktop=${connectionId}`,
  );
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Device unavailable/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Could not connect to the desktop/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Disconnect", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(attempts).toStrictEqual([connectionId, connectionId, connectionId]);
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
