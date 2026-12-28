// @vitest-environment-options {"url":"https://app.okou.ai"}
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import {
  computerUseHostsContract,
  computerUseHostSchema,
  type ComputerUseHost,
} from "@okouai/api-contracts/contracts/computer-use";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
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
import {
  createRemoteDeviceApprovalHelpers,
  deviceId,
  runId,
} from "./remote-device-approval-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const { authorizationLink, mockResourceHost } =
  createRemoteDeviceApprovalHelpers(context);

test("an updated device name does not discard a newer inline edit", async () => {
  const device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  await setupPage({
    context,
    path: `/connectors?scope=remote-control&remoteDevice=${deviceId}`,
  });
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  await fill(
    within(dialog).getByRole("textbox", { name: "Device name" }),
    "New draft",
  );
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });
  device.displayName = "Earlier save";
  context.mocks.ably.trigger("remoteDevicesChanged");
  const refreshed = await screen.findByRole("dialog", { name: "Earlier save" });
  expect(
    within(refreshed).getByRole("textbox", { name: "Device name" }),
  ).toHaveValue("New draft");
  await expect(
    findFastControl("button", "Save", refreshed),
  ).resolves.toBeEnabled();
});

test("renames a device inline in device details and retains the draft after a failed save", async () => {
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
  await screen.findByText("Studio Mac");
});

test("deletes a device from the detail footer only after confirming", async () => {
  let devices = [
    {
      id: deviceId,
      displayName: "Build Mac",
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [
        {
          id: deviceId,
          kind: "desktop" as const,
          displayName: "Build Mac",
          lastSeenAt: null,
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
    within(confirmation).getByText("This permanently deletes this connection."),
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
  await screen.findByRole("heading", { name: "Connect your first device" });
  expect(window.location.search).toBe("?scope=remote-control");
});

test("device access changes after choosing a duration and displays until yyyy-MM-dd HH:mm", async () => {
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

  await setupPage({
    context,
    path: `/connectors?scope=remote-control&remoteDevice=${deviceId}`,
  });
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
  await user.click(
    await screen.findByRole("option", { name: "Allow for 1 hour" }),
  );
  const granted = await within(detail).findByRole("combobox", {
    name: new RegExp(`Build Mac access, Allow, until ${expectedUntil}`),
  });
  expect(granted).toHaveTextContent(`until ${expectedUntil}`);
  await user.click(granted);
  await user.click(await screen.findByRole("option", { name: "Deny" }));
  await within(detail).findByRole("combobox", {
    name: /Build Mac access, Deny/,
  });
  click(await findFastControl("button", "Close", detail));
  await expect(screen.findByText("Build Mac")).resolves.toBeVisible();
  expect(policies).toStrictEqual([
    { deviceId, body: { mode: "for", hours: 1 } },
    { deviceId, body: { mode: "denied" } },
  ]);
});

test("a device row lets the owner grant and revoke access from the same menu", async () => {
  const user = userEvent.setup();
  let device = {
    id: deviceId,
    displayName: "Studio Mac",
    accessAllowed: false,
    accessExpiresAt: null as string | null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  context.mocks.api(remoteDevicesContract.setAccess, ({ body, respond }) => {
    device = {
      ...device,
      accessAllowed: body.mode !== "denied",
      accessExpiresAt:
        body.mode === "for"
          ? new Date(now() + body.hours * 3_600_000).toISOString()
          : null,
    };
    return respond(200, device);
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByText("Studio Mac");
  await user.click(screen.getByLabelText("More options for Studio Mac"));
  await expect(screen.findByText("Rename")).resolves.toBeInTheDocument();
  expect(screen.getByText("Delete device")).toBeInTheDocument();
  await user.click(screen.getByText("Allow for 1 hour"));
  await waitFor(() => {
    expect(device.accessExpiresAt).not.toBeNull();
  });
  await user.click(screen.getByLabelText("More options for Studio Mac"));
  await user.click(await screen.findByText("Off"));
  await waitFor(() => {
    expect(device.accessAllowed).toBeFalsy();
  });
});

test("Remote access shows the paired computer's online status independently of its grant", async () => {
  const id = "d0000000-0000-4000-8000-000000000002";
  const displayName = "Build Mac";
  const lastSeenAt = new Date(now()).toISOString();
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id,
              displayName,
              kind: "desktop",
              lastSeenAt,
            },
          ],
        },
      ],
    });
  });
  const host = computerUseHostSchema.parse({
    id,
    displayName,
    status: "online",
    lastSeenAt,
    createdAt: lastSeenAt,
    appVersion: "1.9.1",
    osVersion: "macOS 15",
    supportedCapabilities: [],
    permissions: { accessibility: true, screenRecording: true },
  });
  let current: ComputerUseHost = host;
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    return params.hostId === current.id
      ? respond(200, current)
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Computer-use host not found" },
        });
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByText("Online");
  current = { ...host, status: "offline" };
  context.mocks.ably.trigger("computerUseHostsChanged");
  await expect(screen.findByText("Offline")).resolves.toBeVisible();
});

test("one computer's unavailable presence leaves other computers' presence visible", async () => {
  const lastSeenAt = new Date(now()).toISOString();
  const computers = [
    { id: "d0000000-0000-4000-8000-000000000011", displayName: "Build Mac" },
    { id: "d0000000-0000-4000-8000-000000000012", displayName: "Studio Mac" },
  ];
  const [reachable] = computers;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: computers.map((computer) => {
        return {
          ...computer,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              ...computer,
              kind: "desktop" as const,
              lastSeenAt,
            },
          ],
        };
      }),
    });
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    if (params.hostId !== reachable?.id) {
      return respond(503, {
        error: {
          code: "PROVIDER_UNAVAILABLE",
          message: "Computer presence is temporarily unavailable",
        },
      });
    }
    return respond(
      200,
      computerUseHostSchema.parse({
        ...reachable,
        status: "online",
        lastSeenAt,
        createdAt: lastSeenAt,
        appVersion: "1.9.1",
        osVersion: "macOS 15",
        supportedCapabilities: [],
        permissions: { accessibility: true, screenRecording: true },
      }),
    );
  });

  await setupPage({ context, path: "/connectors?scope=remote-control" });

  await screen.findByText("Online");
  expect(screen.getByText("Studio Mac")).toBeInTheDocument();
  expect(screen.queryByText("Offline")).not.toBeInTheDocument();
  expect(
    screen.queryByText("Computer presence is temporarily unavailable"),
  ).not.toBeInTheDocument();
});

test("the visible directory refreshes when a Desktop installation pairs", async () => {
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
      },
    ],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: paired ? [device] : [] });
  });

  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByRole("heading", { name: "Connect your first device" });
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("computerUseHostsChanged"),
    ).toBeTruthy();
  });
  paired = true;
  context.mocks.ably.trigger("computerUseHostsChanged");
  await screen.findByText("Studio Mac");
});

test.each([
  { desktop: true, terminal: true, links: ["Desktop", "Terminal"] },
  { desktop: true, terminal: false, links: ["Desktop"] },
  { desktop: false, terminal: true, links: ["Terminal"] },
  { desktop: false, terminal: false, links: [] },
])(
  "device row exposes supported links and its menu restores focus (desktop=$desktop, terminal=$terminal)",
  async ({ desktop, terminal, links }) => {
    const user = userEvent.setup();
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, {
        devices: [
          {
            id: deviceId,
            displayName: "Build Mac",
            ownerAccess: true,
            accessAllowed: false,
            accessExpiresAt: null,
            sharing: { scope: "private" },
            services: [{ service: "exec", action: "ask", expiresAt: null }],
            connections: [
              {
                id: deviceId,
                kind: "desktop",
                displayName: "Build Mac",
                lastSeenAt: null,
                supportsRemoteDesktop: desktop,
                supportsTerminal: terminal,
              },
            ],
          },
        ],
      });
    });
    await setupPage({ context, path: "/connectors?scope=remote-control" });
    const trigger = await screen.findByLabelText("More options for Build Mac");
    for (const link of links) {
      await expect(findFastControl("link", link)).resolves.toBeVisible();
    }
    trigger.focus();
    await user.keyboard("{Enter}");
    const menu = await screen.findByRole("menu");
    const items = queryAllByRoleFast("menuitem", menu);
    const labels = [
      "Audit Logs",
      "Share device Only me",
      "Rename",
      "Delete device",
    ];
    expect(items).toHaveLength(labels.length);
    for (const [index, label] of labels.entries()) {
      expect(items[index]).toHaveAccessibleName(label);
    }
    expect(within(menu).getAllByRole("separator")).toHaveLength(3);
    await waitFor(() => {
      expect(items[0]).toHaveFocus();
    });
    await user.keyboard("{Escape}");
    await waitFor(() => {
      expect(trigger).toHaveFocus();
    });
    for (const action of ["Rename", "Delete device"]) {
      await user.keyboard("{Enter}");
      const options = await screen.findByRole("menu");
      await user.click(within(options).getByText(action));
      const dialog = await screen.findByRole("dialog");
      await user.keyboard("{Escape}");
      await waitFor(() => {
        expect(dialog).not.toBeInTheDocument();
        expect(trigger).toHaveFocus();
      });
    }
  },
);

test("a computer row opens permissions directly and changes Control without granting Network", async () => {
  const user = userEvent.setup();
  const device: RemoteDeviceWireItem = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: true,
    accessExpiresAt: null,
    connections: [
      {
        id: deviceId,
        kind: "desktop",
        displayName: "Build Mac",
        lastSeenAt: null,
        supportsRemoteDesktop: true,
        supportsTerminal: true,
      },
    ],
    services: [
      { service: "exec", action: "ask", expiresAt: null },
      { service: "fs", action: "allow", expiresAt: null },
      { service: "forward", action: "ask", expiresAt: null },
      { service: "desktop", action: "deny", expiresAt: null },
    ],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const changes: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      changes.push(body);
      if (body.action === "allow") {
        device.services = device.services?.map((policy) => {
          return body.service === "control" && policy.service !== "forward"
            ? {
                ...policy,
                action: "allow",
                expiresAt:
                  body.expiresIn === "always"
                    ? null
                    : new Date(now() + 3_600_000).toISOString(),
              }
            : policy;
        });
      }
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const permissions = await screen.findByLabelText(
    "Manage Build Mac permissions",
  );
  expect(permissions).toHaveAccessibleDescription("Access still active");
  await expect(findFastControl("link", "Terminal")).resolves.toHaveAttribute(
    "href",
    `/computers?scope=remote-control&pnl_type=terminal&pnl_connectionId=${deviceId}`,
  );
  await user.click(permissions);
  await findFastControl("menuitem", "Stop and ask next time");
  await user.click(await findFastControl("menuitem", "Allow for 1 hour"));
  await waitFor(() => {
    expect(permissions).toHaveAccessibleDescription("1 hour");
  });
  await user.click(permissions);
  await user.click(await screen.findByText("Allow always"));
  await waitFor(() => {
    expect(permissions).toHaveAccessibleDescription("Always allowed");
  });
  expect(changes).toStrictEqual([
    { action: "allow", service: "control", expiresIn: "1h" },
    { action: "allow", service: "control", expiresIn: "always" },
  ]);
});

test("updates the available Mac permission durations and blocks Control", async () => {
  let accessDurations = ["1h", "24h", "7d", "14d"];
  const user = userEvent.setup();
  const changes: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Studio Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          unifiedAccess: true,
          accessDurations,
          batchAccess: true,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Studio Mac",
              lastSeenAt: null,
            },
          ],
          services: [
            { service: "exec", action: "ask", expiresAt: null },
            { service: "fs", action: "ask", expiresAt: null },
          ],
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      changes.push(body);
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  const permissions = await screen.findByLabelText(
    "Manage Studio Mac permissions",
  );
  permissions.focus();
  await user.keyboard("{Enter}");
  const menu = await screen.findByRole("menu");
  expect(within(menu).getByText("Allow for 14 days")).toBeInTheDocument();
  expect(within(menu).queryByText("Allow for 30 days")).not.toBeInTheDocument();
  expect(within(menu).queryByText("Allow always")).not.toBeInTheDocument();
  accessDurations = ["1h"];
  context.mocks.ably.triggerOnChannel(
    "org:org_default",
    "computerAccessLimitChanged",
  );
  await waitFor(() => {
    expect(
      within(menu).queryByText("Allow for 14 days"),
    ).not.toBeInTheDocument();
    expect(within(menu).getByText("Allow for 1 hour")).toBeInTheDocument();
  });
  await user.click(await findFastControl("menuitem", "Block access"));
  await waitFor(() => {
    expect(changes).toStrictEqual([{ service: "control", action: "deny" }]);
  });
  await waitFor(() => {
    expect(permissions).toHaveFocus();
  });
});

test.each([
  "batch",
  "exec",
  "fs",
  "desktop",
  "resources",
  "forward",
  "control",
  "network",
] as const)("a chat requests the displayed scope for %s", async (mode) => {
  const batchAccess = mode === "batch" || mode === "exec";
  const network = mode === "forward" || mode === "network";
  const link = new URL(
    authorizationLink("a0000000-0000-4000-8000-000000000004"),
  );
  if (mode !== "batch") {
    link.searchParams.set("remoteService", mode);
  }
  const changes: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          batchAccess,
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [],
          services: [
            {
              service: "exec",
              action: !network && changes.length ? "allow" : "ask",
              expiresAt: null,
            },
            {
              service: "fs",
              action: "allow",
              expiresAt: null,
            },
            {
              service: "desktop",
              action: !network && changes.length ? "allow" : "ask",
              expiresAt: null,
            },
            {
              service: "forward",
              action: network && changes.length ? "allow" : "ask",
              expiresAt: null,
            },
          ],
          resourcePolicy: {
            action: !network && changes.length ? "allow" : "ask",
            expiresAt: null,
          },
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, params, respond }) => {
      changes.push({ deviceId: params.deviceId, body });
      return respond(204);
    },
  );
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "scoped-approval",
        role: "assistant",
        content: link.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await within(card).findByText("Allow Okou to access Build Mac?");
  await within(card).findByText(
    network
      ? /Network · Forward any reachable TCP port/
      : /Run commands · Access files · Remote desktop · Resources/,
  );
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Allowed");
  expect(changes).toStrictEqual([
    {
      deviceId,
      body: {
        service: network ? "forward" : "control",
        action: "approve",
        threadId: context.resourceId,
      },
    },
  ]);
});

test("an always-allowed Mac can stop TCP forwarding from its permissions menu", async () => {
  const user = userEvent.setup();
  const changes: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          batchAccess: true,
          unifiedAccess: true,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Build Mac",
              lastSeenAt: null,
            },
          ],
          services: [
            { service: "exec", action: "allow", expiresAt: null },
            { service: "fs", action: "allow", expiresAt: null },
            {
              service: "forward",
              action: changes.length ? "ask" : "allow",
              expiresAt: null,
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      changes.push(body);
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await user.click(
    await screen.findByLabelText("Manage Build Mac permissions"),
  );
  await user.click(await findFastControl("menuitem", "Stop network access"));
  await waitFor(() => {
    expect(changes).toStrictEqual([{ service: "forward", action: "ask" }]);
  });
});

test("the owner can select a workspace member without granting any service", async () => {
  const user = userEvent.setup();
  const device: RemoteDeviceWireItem = {
    id: deviceId,
    displayName: "Build Linux",
    accessAllowed: false,
    accessExpiresAt: null,
    sharing: { scope: "private" },
    managed: true,
    services: [{ service: "exec", action: "ask", expiresAt: null }],
    connections: [
      {
        id: deviceId,
        kind: "desktop",
        displayName: "Build Linux",
        lastSeenAt: null,
        supportsRemoteDesktop: false,
      },
    ],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const date = new Date(now()).toISOString();
  context.mocks.api(orgMembersContract.members, ({ respond }) => {
    return respond(200, {
      name: "Workspace",
      role: "member",
      createdAt: date,
      members: [
        {
          userId: "user_lisa",
          email: "lisa@example.test",
          firstName: "Lisa",
          lastName: null,
          role: "member",
          imageUrl: "",
          joinedAt: date,
        },
      ],
    });
  });
  const saved: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.setSharing,
    ({ params, body, respond }) => {
      saved.push({ params: { deviceId: params.deviceId }, body });
      device.sharing = body;
      return respond(204);
    },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByText("Build Linux");
  await user.click(screen.getByLabelText("More options for Build Linux"));
  await user.click(await screen.findByText("Share device"));
  await user.click(await screen.findByText("Specific members"));
  await user.click(await screen.findByText("lisa@example.test"));
  await user.click(await findFastControl("button", "Save"));
  await screen.findByLabelText(
    "Build Linux · Sharing scope · Specific members",
  );
  expect(saved).toStrictEqual([
    {
      params: { deviceId },
      body: { scope: "members", userIds: ["user_lisa"] },
    },
  ]);
});

async function setupSharedMachine(terminal: boolean, desktop = false) {
  const user = userEvent.setup();
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Shared machine",
          accessAllowed: false,
          accessExpiresAt: null,
          sharedWithMe: true,
          ownerAccess: desktop,
          managed: true,
          services: [{ service: "exec", action: "ask", expiresAt: null }],
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Shared machine",
              lastSeenAt: null,
              supportsRemoteDesktop: desktop,
              supportsTerminal: terminal,
            },
          ],
        },
      ],
    });
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("tab", /Shared with me/));
  await screen.findByText("Shared machine");
  return user;
}

test("a recipient can edit permissions from the shared devices tab", async () => {
  const user = await setupSharedMachine(false);
  const button = screen.getByLabelText("Manage Shared machine permissions");
  await user.hover(button);
  await screen.findByText("Manage permissions");
  await user.click(button);
  await expect(
    findFastControl("menuitem", "Allow for 1 hour"),
  ).resolves.toBeEnabled();
});

test("a recipient can open the shared desktop and terminal without agent permissions", async () => {
  await setupSharedMachine(true, true);
  for (const label of ["Desktop", "Terminal"]) {
    await expect(findFastControl("link", label)).resolves.toHaveAttribute(
      "href",
      `/computers?scope=remote-control&pnl_type=${label.toLowerCase()}&pnl_connectionId=${deviceId}`,
    );
  }
});

/** Its first approval fails. The directory follows `policy` as it changes. */
async function openControlRequest(policy: { durations?: string[] }) {
  const link = new URL(authorizationLink(crypto.randomUUID()));
  link.searchParams.set("remoteService", "exec");
  const requests: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          batchAccess: true,
          accessDurations: policy.durations,
          services: [
            {
              service: "exec",
              action: requests.length === 2 ? "allow" : "ask",
              expiresAt: null,
            },
            { service: "forward", action: "deny", expiresAt: null },
          ],
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      requests.push(body);
      if (requests.length === 1) {
        return respond(503, {
          error: { code: "UNAVAILABLE", message: "Unavailable" },
        });
      }
      return respond(204);
    },
  );
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "request",
        role: "assistant",
        content: link.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await within(card).findByText(/Run commands/);
  return { card, requests };
}

test("a failed Control approval can be retried from the card without granting Network", async () => {
  const { card, requests } = await openControlRequest({});
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Could not save the device change.");
  click(await findFastControl("button", "More options", card));
  const day = await findFastControl("menuitem", "Allow for 24 hours");
  expect(requests).toHaveLength(1);
  click(day);
  await within(card).findByText("Allowed");
  const approval = {
    service: "control",
    action: "approve",
    threadId: context.resourceId,
  };
  expect(requests).toStrictEqual([approval, { ...approval, expiresIn: "24h" }]);
});

test("a limit lowered after a failed approval moves the button to a duration still on offer", async () => {
  const policy = { durations: ["1h", "24h"] };
  const { card, requests } = await openControlRequest(policy);
  click(await findFastControl("button", "More options", card));
  click(await findFastControl("menuitem", "Allow for 24 hours"));
  await within(card).findByText("Could not save the device change.");
  await expect(
    findFastControl("button", "Allow for 24 hours", card),
  ).resolves.toBeEnabled();

  policy.durations = ["1h"];
  context.mocks.ably.trigger("remoteDevicesChanged");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Allowed");
  const approval = {
    service: "control",
    action: "approve",
    threadId: context.resourceId,
  };
  expect(requests).toStrictEqual([{ ...approval, expiresIn: "24h" }, approval]);
});

test.each(["offline", "denied"])(
  "a %s node cannot be approved through a direct service link",
  async (state) => {
    installMessageExperienceChat({
      threadId: context.resourceId,
      chatEvents: [],
    });
    const disconnect = mockResourceHost();
    if (state === "offline") {
      disconnect();
    }
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, {
        devices: [
          {
            id: deviceId,
            displayName: "Build Mac",
            accessAllowed: false,
            accessExpiresAt: null,
            connections: [
              {
                id: deviceId,
                kind: "desktop",
                displayName: "Build Mac",
                lastSeenAt: null,
              },
            ],
            services: [
              {
                service: "fs",
                action: state === "denied" ? "deny" : "ask",
                expiresAt: null,
              },
            ],
          },
        ],
      });
    });
    const link = new URL(authorizationLink(crypto.randomUUID()));
    link.searchParams.set("remoteService", "fs");
    await setupPage({
      context,
      path: link.pathname + link.search,
    });
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("This device is unavailable.");
    expect(queryFastControl("button", "Allow for 1 hour", dialog)).toBeNull();
  },
);

test("approves Control access on an Android phone from a chat approval card", async () => {
  const link = new URL(authorizationLink(crypto.randomUUID()));
  link.searchParams.set("remoteService", "control");
  const requests: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Pixel",
          accessAllowed: requests.length > 0,
          accessExpiresAt: null,
          supportsTunnelV3: true,
          serviceSessions: true,
          connections: [
            {
              id: deviceId,
              kind: "android",
              displayName: "Pixel",
              lastSeenAt: null,
            },
          ],
          services: [
            {
              service: "exec",
              action: requests.length > 0 ? "allow" : "ask",
              expiresAt: null,
            },
            {
              service: "fs",
              action: requests.length > 0 ? "allow" : "ask",
              expiresAt: null,
            },
            { service: "forward", action: "ask", expiresAt: null },
          ],
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      requests.push(body);
      return respond(204);
    },
  );
  mockResourceHost();
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "android-request",
        role: "assistant",
        content: link.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await within(card).findByText("Allow Okou to access Pixel?");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Allowed");
  expect(requests).toStrictEqual([
    {
      service: "control",
      action: "approve",
      threadId: context.resourceId,
    },
  ]);
});
