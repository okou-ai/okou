import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  auditEventsContract,
  type AuditEvent,
} from "@okouai/api-contracts/contracts/audit-events";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { customConnectorByIdContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

function controlLabel(element: HTMLElement): string {
  return (
    element.getAttribute("aria-label") ??
    element.textContent ??
    ""
  ).trim();
}

function getControl(
  role: "button" | "link" | "radio",
  matcher: string | RegExp,
  container?: HTMLElement,
): HTMLElement {
  const found = queryAllByRoleFast(role, container).find((element) => {
    const text = controlLabel(element);
    return typeof matcher === "string" ? text === matcher : matcher.test(text);
  });
  if (!found) {
    throw new Error(`Could not find ${role} matching ${String(matcher)}`);
  }
  return found;
}

async function findControl(
  role: "button" | "link" | "radio",
  matcher: string | RegExp,
  container?: HTMLElement,
): Promise<HTMLElement> {
  return await waitFor(() => {
    return getControl(role, matcher, container);
  });
}

const THREAD_DEPLOY = "10000000-0000-4000-8000-000000000001";
const THREAD_MEETINGS = "10000000-0000-4000-8000-000000000002";
const DEVICE_MAC = "30000000-0000-4000-8000-000000000011";
const DEVICE_BUILD = "30000000-0000-4000-8000-000000000012";
const CONN_SSH = "40000000-0000-4000-8000-000000000021";
const ACCOUNT_GH = "50000000-0000-4000-8000-000000000031";
const ACCOUNT_GMAIL = "50000000-0000-4000-8000-000000000032";
const ACCOUNT_NOTION = "50000000-0000-4000-8000-000000000033";

const SAMPLE_EVENTS: readonly AuditEvent[] = Object.freeze([
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d337",
    type: "remote_device",
    action: "connection.access_changed",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: null,
    customConnectorId: null,
    customConnectorName: null,
    accountId: null,
    deviceId: DEVICE_MAC,
    deviceName: null,
    connectionId: CONN_SSH,
    connectionKind: "ssh",
    threadId: THREAD_DEPLOY,
    threadTitle: "Review deployment",
    runId: null,
    sessionId: "sess_9911223344",
    requestId: null,
    source: "api.remote_devices",
    details: { allowed: true, displayName: "Yuma Mac" },
    occurredAt: "2026-12-09T10:08:12.000Z",
  },
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d336",
    type: "connector",
    action: "permission.changed",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: "github",
    customConnectorId: null,
    customConnectorName: null,
    accountId: ACCOUNT_GH,
    deviceId: null,
    deviceName: null,
    connectionId: null,
    connectionKind: null,
    threadId: THREAD_DEPLOY,
    threadTitle: "Review deployment",
    runId: null,
    sessionId: null,
    requestId: null,
    source: "api.connector_permissions",
    details: {
      displayName: "Work account",
      permissions: [
        { permission: "repos.write", action: "allow", expiresAt: null },
      ],
    },
    occurredAt: "2026-12-09T10:07:58.000Z",
  },
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d335",
    type: "remote_device",
    action: "device.access_changed",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: null,
    customConnectorId: null,
    customConnectorName: null,
    accountId: null,
    deviceId: DEVICE_MAC,
    deviceName: null,
    connectionId: null,
    connectionKind: null,
    threadId: THREAD_DEPLOY,
    threadTitle: "Review deployment",
    runId: null,
    sessionId: null,
    requestId: null,
    source: "api.remote_devices",
    details: {
      displayName: "Yuma Mac",
      allowed: true,
      permissions: [
        { permission: "exec", action: "allow", expiresAt: null },
        { permission: "fs", action: "allow", expiresAt: null },
      ],
    },
    occurredAt: "2026-12-09T10:06:41.000Z",
  },
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d334",
    type: "connector",
    action: "permission.changed",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: "gmail",
    customConnectorId: null,
    customConnectorName: null,
    accountId: ACCOUNT_GMAIL,
    deviceId: null,
    deviceName: null,
    connectionId: null,
    connectionKind: null,
    threadId: THREAD_MEETINGS,
    threadTitle: "Prepare tomorrow’s meetings",
    runId: null,
    sessionId: null,
    requestId: null,
    source: "api.connector_permissions",
    details: {
      displayName: "Personal account",
      permissions: [
        { permission: "messages.read", action: "allow", expiresAt: null },
      ],
    },
    occurredAt: "2026-12-09T09:52:09.000Z",
  },
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d333",
    type: "remote_device",
    action: "connection.access_changed",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: null,
    customConnectorId: null,
    customConnectorName: null,
    accountId: null,
    deviceId: DEVICE_BUILD,
    deviceName: null,
    connectionId: CONN_SSH,
    connectionKind: "ssh",
    threadId: null,
    threadTitle: null,
    runId: null,
    sessionId: null,
    requestId: null,
    source: "api.remote_devices",
    details: {
      allowed: true,
      displayName: "Build server",
    },
    occurredAt: "2026-12-09T09:48:32.000Z",
  },
  {
    id: "0196d2e4-89b2-7000-8123-4a5a0a90d332",
    type: "connector",
    action: "account.disconnected",
    outcome: "success",
    actorType: "user",
    actorUserId: "user_1",
    connectorSlug: "notion",
    customConnectorId: null,
    customConnectorName: null,
    accountId: ACCOUNT_NOTION,
    deviceId: null,
    deviceName: null,
    connectionId: null,
    connectionKind: null,
    threadId: null,
    threadTitle: null,
    runId: null,
    sessionId: null,
    requestId: null,
    source: "api.connectors",
    details: { displayName: "Project account" },
    occurredAt: "2026-12-09T09:30:24.000Z",
  },
]);

function mockDevices() {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [] });
  });
}

function mockDeviceHistory(events: readonly AuditEvent[]) {
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    return respond(200, {
      events: events.filter((event) => {
        return !query.deviceId || event.deviceId === query.deviceId;
      }),
      nextCursor: null,
    });
  });
}

function mockGithubCatalog(defaultRead = false) {
  context.mocks.api(
    connectorCatalogContract.permissions,
    ({ params, respond }) => {
      return respond(200, {
        permissions: {
          connectorSlug: params.connectorSlug,
          label: "GitHub",
          icon: {
            url: "https://example.test/github.svg",
            invertInDarkMode: true,
          },
          permissions: [
            { name: "repos.read", description: "Read repository data." },
            { name: "repos.write", description: "Update repository data" },
          ],
          permissionCount: 2,
          categories: null,
          defaultPolicy: {
            permissionDefault: "ask",
            unknownPolicy: "ask",
            permissionOverrides: defaultRead
              ? { allow: ["repos.read"] }
              : undefined,
          },
        },
      });
    },
  );
}

async function openAccessHistory(
  path = "/?settings=access-history",
  permissions = true,
  search = false,
) {
  await setupPage({
    context,
    path,
    featureSwitches: {
      [FeatureSwitchKey.AuditPermissions]: permissions,
      [FeatureSwitchKey.AuditPermissionSearch]: search,
    },
  });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  await within(dialog).findByRole("heading", { name: "Audit Logs" });
  return dialog;
}

function eventItem(row: HTMLElement): HTMLElement {
  const item = row.closest<HTMLElement>("[data-audit-event-id]");
  if (!item) {
    throw new Error("The row is not inside an audit event");
  }
  return item;
}

function hasControl(role: "button" | "link", label: string): boolean {
  return queryAllByRoleFast(role).some((element) => {
    return controlLabel(element) === label;
  });
}

test("opens Audit Logs from the Settings navigation", async () => {
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
  });
  await setupPage({
    context,
    path: "/?settings=preference",
  });
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  click(await findControl("button", "Audit Logs", dialog));

  await within(dialog).findByRole("heading", { name: "Audit Logs" });
  await findControl("button", /^Yuma Mac.*Device access approved/u, dialog);
  expect(new URLSearchParams(window.location.search).get("settings")).toBe(
    "access-history",
  );
});

test.each([
  ["success", /^CLI device approval.*Identity check passed/u],
  ["denied", /^CLI device approval.*Verification required.*Denied/u],
] as const)(
  "distinguishes identity check %s from a completed grant",
  async (outcome, label) => {
    mockDevices();
    context.mocks.api(auditEventsContract.list, ({ respond }) => {
      return respond(200, {
        events: [
          {
            ...SAMPLE_EVENTS[0],
            type: "security",
            action: "verification.checked",
            outcome,
            deviceId: null,
            deviceName: null,
            threadId: null,
            threadTitle: null,
            details: { operation: "cliApproval" },
          },
        ],
        nextCursor: null,
      });
    });
    const dialog = await openAccessHistory();
    const row = await findControl("button", label, dialog);
    click(row);
    expect(queryAllByRoleFast("link", eventItem(row))).toHaveLength(0);
  },
);

test("names the granted permissions and expands their details in place", async () => {
  mockNow(new Date("2026-12-09T10:30:00.000Z"), context.signal);
  mockDevices();
  mockGithubCatalog();
  const expiresAt = "2026-12-09T11:07:58.000Z";
  const event: AuditEvent = {
    ...SAMPLE_EVENTS[1],
    requestId: "0196d2e4-89b2-7000-8123-4a5a0a90d321",
    relatedEventIds: [SAMPLE_EVENTS[2].id],
    details: {
      displayName: "Work account",
      permissions: [
        { permission: "repos.read", action: "allow", expiresAt },
        { permission: "repos.write", action: "allow", expiresAt },
      ],
    },
  };
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [event], nextCursor: null });
  });

  const dialog = await openAccessHistory();
  const row = await findControl(
    "button",
    /^Read repository data, Update repository data/u,
    dialog,
  );
  expect(row).toHaveTextContent("2 permissions granted · GitHub");
  expect(row).toHaveTextContent("Review deployment");
  expect(row).toHaveAttribute("aria-expanded", "false");

  click(row);
  await waitFor(() => {
    expect(row).toHaveAttribute("aria-expanded", "true");
  });
  const itemElement = eventItem(row);
  const item = within(itemElement);
  expect(
    item.getAllByRole("listitem").map((grant) => {
      return grant.textContent;
    }),
  ).toStrictEqual([
    "Read repository datarepos.read",
    "Update repository datarepos.write",
  ]);
  expect(item.getByText("Work account")).toBeInTheDocument();
  expect(getControl("link", "Review deployment", itemElement)).toHaveAttribute(
    "href",
    `/chats/${THREAD_DEPLOY}`,
  );
  expect(
    getControl("link", "Manage in Connectors", itemElement),
  ).toHaveAttribute("href", "/connectors?scope=connected&keywords=GitHub");

  click(getControl("button", "Technical details", itemElement));
  await waitFor(() => {
    expect(item.getAllByLabelText("Copy event ID")).toHaveLength(2);
  });
  expect(item.getByLabelText("Copy request ID")).toBeInTheDocument();
});

test("shows saved device names and kinds in rows and distinguishes historical devices in the filter", async () => {
  mockDevices();
  const phoneId = crypto.randomUUID();
  const historicalMacId = "30000000-0000-4000-8000-000000000013";
  const macName = "Yuma MacBook Pro 16-inch";
  mockDeviceHistory([
    {
      ...SAMPLE_EVENTS[2],
      deviceId: phoneId,
      connectionId: phoneId,
      connectionKind: "android",
      deviceName: "Renamed phone",
      details: { displayName: "Pixel", allowed: true },
    },
    {
      ...SAMPLE_EVENTS[4],
      action: "connection.node_removed",
      connectionId: DEVICE_BUILD,
      connectionKind: "standalone",
      deviceName: null,
      details: { displayName: "Build server" },
    },
    {
      ...SAMPLE_EVENTS[0],
      action: "connection.accessed",
      outcome: "failure",
      connectionId: DEVICE_MAC,
      connectionKind: "desktop",
      deviceName: macName,
      threadId: null,
      threadTitle: null,
      details: { operation: "remote_desktop", status: 409 },
    },
    ...(["ssh", "vnc", "ios", null] as const).map((connectionKind) => {
      return {
        ...SAMPLE_EVENTS[0],
        id: crypto.randomUUID(),
        deviceId: historicalMacId,
        deviceName: null,
        connectionId: connectionKind ? crypto.randomUUID() : null,
        connectionKind,
        details: { allowed: true, displayName: macName },
      };
    }),
  ]);

  const dialog = await openAccessHistory();
  const phone = await findControl(
    "button",
    /^Pixel.*Device access approved · Android phone.*Review deployment/u,
    dialog,
  );
  click(phone);
  await findControl("link", "Manage device", eventItem(phone));
  getControl(
    "button",
    /^Build server.*Computer removed · Standalone node/u,
    dialog,
  );
  getControl("button", /^Yuma Mac.*Remote desktop · Desktop.*Failed/u, dialog);
  for (const label of ["SSH", "VNC", "iOS"]) {
    expect(
      within(dialog).getByText(`Connection access allowed · ${label}`),
    ).toBeInTheDocument();
  }
  expect(
    within(dialog).getByText("Connection access allowed"),
  ).toBeInTheDocument();

  const user = userEvent.setup();
  const filter = within(dialog).getByRole("combobox", {
    name: "Connector or device",
  });
  await user.click(filter);
  const options = within(await screen.findByRole("listbox"));
  for (const name of ["Renamed phone", "3000…0012 · Build server", macName]) {
    expect(options.getByRole("option", { name })).toBeInTheDocument();
  }
  const historicalLabel = `3000…0013 · ${macName}`;
  await user.click(options.getByRole("option", { name: historicalLabel }));
  expect(filter).toHaveTextContent(historicalLabel);
});

test("identifies shared and denied connections while the device directory loads", async () => {
  const directory = context.mocks.deferred<void>();
  context.mocks.api(remoteDevicesContract.list, async ({ respond }) => {
    await directory.promise;
    return respond(200, {
      devices: [
        {
          id: DEVICE_BUILD,
          displayName: "Shared Linux",
          sharedWithMe: true,
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: DEVICE_BUILD,
              displayName: "Shared Linux",
              kind: "standalone",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
  mockDeviceHistory([
    {
      ...SAMPLE_EVENTS[4],
      action: "connection.accessed",
      connectionId: DEVICE_BUILD,
      connectionKind: "desktop",
      details: { operation: "terminal", status: 200 },
    },
    {
      ...SAMPLE_EVENTS[0],
      action: "connection.accessed",
      outcome: "denied",
      connectionId: DEVICE_MAC,
      connectionKind: "desktop",
      details: { operation: "terminal", status: 404 },
    },
  ]);

  const dialog = await openAccessHistory();
  await findControl("button", /^3000…0011 · Remote device.*Denied/u, dialog);
  const user = userEvent.setup();
  const filter = within(dialog).getByRole("combobox", {
    name: "Connector or device",
  });
  await user.click(filter);
  await user.click(
    await screen.findByRole("option", { name: "3000…0012 · Remote device" }),
  );
  expect(filter).toHaveTextContent(/^3000…0012 · Remote device$/u);
  directory.resolve();
  await waitFor(() => {
    expect(filter).toHaveTextContent("Shared Linux");
  });
  click(await findControl("button", /^3000…0012 · Remote device/u, dialog));
  await findControl("button", "Technical details", dialog);
  expect(hasControl("link", "Manage device")).toBeFalsy();
  await user.click(filter);
  await expect(
    screen.findByRole("option", { name: "3000…0011 · Remote device" }),
  ).resolves.toBeInTheDocument();
});

test("keeps the latest saved device name as older events load and filters change", async () => {
  context.mocks.data.org({ tier: "team" });
  mockDevices();
  const device = {
    deviceId: DEVICE_BUILD,
    connectionId: DEVICE_BUILD,
    connectionKind: "standalone",
    deviceName: null,
  } as const;
  const added: AuditEvent = {
    ...SAMPLE_EVENTS[4],
    ...device,
    action: "connection.node_added",
    details: { displayName: "Test server" },
  };
  const access: AuditEvent = {
    ...SAMPLE_EVENTS[2],
    ...device,
    action: "connection.accessed",
    details: { operation: "terminal", status: 200 },
  };
  const removed: AuditEvent = {
    ...SAMPLE_EVENTS[0],
    ...device,
    action: "connection.node_removed",
    details: { displayName: "Production server" },
  };
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    if (query.page === 3 || query.action === added.action) {
      return respond(200, { events: [added], nextCursor: null });
    }
    if (query.page === 2) {
      return respond(200, { events: [access], nextCursor: access.id });
    }
    return respond(200, { events: [removed], nextCursor: removed.id });
  });

  const dialog = await openAccessHistory();
  await findControl("button", /^Production server.*Computer removed/u, dialog);
  const user = userEvent.setup();
  const filter = within(dialog).getByRole("combobox", {
    name: "Connector or device",
  });
  await user.click(filter);
  await user.click(
    await screen.findByRole("option", { name: /Production server/u }),
  );
  const action = within(dialog).getByRole("combobox", { name: "Event" });
  await user.click(action);
  await user.click(
    await screen.findByRole("option", { name: "Computer added" }),
  );
  await findControl("button", /^Test server.*Computer added/u, dialog);
  expect(filter).toHaveTextContent("Production server");
  await user.click(action);
  await user.click(await screen.findByRole("option", { name: "All events" }));
  click(await findControl("button", "Next page", dialog));
  await findControl("button", /Terminal · Standalone node/u, dialog);
  expect(filter).toHaveTextContent("Production server");
  click(getControl("button", "Next page", dialog));
  await findControl("button", /^Test server.*Computer added/u, dialog);
  expect(filter).toHaveTextContent("Production server");
});

test("names account and computer events by what they changed", async () => {
  mockNow(new Date("2026-12-09T10:30:00.000Z"), context.signal);
  mockDevices();
  const events: AuditEvent[] = [
    {
      ...SAMPLE_EVENTS[0],
      action: "connection.node_removed",
      deviceName: null,
      details: { displayName: "Build server" },
    },
    {
      ...SAMPLE_EVENTS[2],
      action: "connection.node_shared",
      deviceName: null,
      details: { displayName: "Build server" },
    },
    {
      ...SAMPLE_EVENTS[4],
      action: "connection.node_added",
      deviceName: null,
      details: { displayName: "Build server" },
    },
    {
      ...SAMPLE_EVENTS[3],
      type: "remote_device",
      action: "device.access_changed",
      connectorSlug: null,
      accountId: null,
      deviceId: DEVICE_BUILD,
      details: {
        displayName: "Build server",
        permission: "exec",
        allowed: true,
      },
    },
    {
      ...SAMPLE_EVENTS[1],
      action: "account.default_changed",
      details: { displayName: "Personal", isDefault: true },
    },
    {
      ...SAMPLE_EVENTS[3],
      id: "0196d2e4-89b2-7000-8123-4a5a0a90d330",
      action: "account.access_changed",
      details: {
        displayName: "Work",
        allowed: true,
        expiresAt: "2026-12-09T11:00:00.000Z",
      },
    },
  ];
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events, nextCursor: null });
  });

  const dialog = await openAccessHistory();
  for (const label of [
    /^Build server.*Computer removed/u,
    /^Build server.*Computer shared/u,
    /^Build server.*Computer added/u,
    /^Build server · Run commands.*Device access approved/u,
    /^Personal.*Default account changed/u,
  ]) {
    await findControl("button", label, dialog);
  }
  const grant = getControl("button", /^Work.*Account access allowed/u, dialog);
  click(grant);
  const item = within(eventItem(grant));
  const access = await item.findByText("Allowed");
  expect(access.parentElement).toHaveTextContent(/^Allowed · Until /u);
});

test("replaces old rows with the activity skeleton while switching tabs", async () => {
  mockDevices();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(auditEventsContract.list, async ({ query, respond }) => {
    if (query.type === "remote_device") {
      await gate.promise;
    }
    return respond(200, { events: [SAMPLE_EVENTS[0]], nextCursor: null });
  });

  const dialog = await openAccessHistory();
  const row = await findControl("button", /^Yuma Mac/u, dialog);
  click(getControl("radio", "Remote devices", dialog));
  const skeleton = await within(dialog).findByRole("status", {
    name: "Loading activity…",
  });
  expect(row).not.toBeInTheDocument();
  expect(getControl("radio", "Connectors", dialog)).toBeEnabled();

  gate.resolve();
  await findControl("button", /^Yuma Mac/u, dialog);
  expect(skeleton).not.toBeInTheDocument();
});

test.each([
  ["desktop", /^Work Pixel.*Terminal · Desktop.*Denied/u],
  ["android", /^Work Pixel.*Terminal · Android phone.*Denied/u],
] as const)(
  "filters by a linked phone and opens its details from a recorded %s event",
  async (connectionKind, rowLabel) => {
    const id = crypto.randomUUID();
    const displayName = "Work Pixel";
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, {
        devices: [
          {
            id,
            displayName,
            accessAllowed: false,
            accessExpiresAt: null,
            services: [],
            connections: [
              {
                id,
                displayName,
                kind: "android",
                lastSeenAt: null,
              },
            ],
          },
        ],
      });
    });
    const event: AuditEvent = {
      ...SAMPLE_EVENTS[4],
      action: "connection.accessed",
      outcome: "denied",
      deviceId: id,
      deviceName: displayName,
      connectionId: id,
      connectionKind,
      details: { operation: "terminal", status: 404 },
    };
    context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
      return respond(200, {
        events: query.deviceId === id ? [event] : [],
        nextCursor: null,
      });
    });

    const dialog = await openAccessHistory();
    const user = userEvent.setup();
    await user.click(
      await screen.findByRole("combobox", { name: "Connector or device" }),
    );
    await user.click(await screen.findByRole("option", { name: displayName }));
    const row = await findControl("button", rowLabel, dialog);
    click(row);
    await user.click(
      await findControl("link", "Manage device", eventItem(row)),
    );
    const phone = await screen.findByRole("dialog", { name: displayName });
    expect(
      within(phone).getByRole("textbox", { name: "Device name" }),
    ).toHaveValue(displayName);
    expect(phone).toHaveTextContent("Android phone");
    click(getControl("button", "Close", phone));
    await waitFor(() => {
      expect(location.search).toBe("?scope=remote-control");
    });
  },
);

test("offers the events of each resource type and filters by the chosen one", async () => {
  mockDevices();
  const actions: (string | undefined)[] = [];
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    actions.push(query.action);
    return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
  });

  await openAccessHistory();
  const user = userEvent.setup();
  const eventsSelect = await screen.findByRole("combobox", { name: "Event" });
  await user.click(eventsSelect);
  expect(
    screen.getAllByRole("option").map((option) => {
      return option.textContent;
    }),
  ).toStrictEqual([
    "All events",
    "Identity check",
    "Account connected",
    "Account disconnected",
    "Default account changed",
    "Account access allowed",
    "Permission granted",
    "Computer added",
    "Computer removed",
    "Computer shared",
    "Connection accessed",
    "Device access approved",
    "Computer access limit changed",
    "Connection access allowed",
  ]);
  await user.click(screen.getByRole("option", { name: "Permission granted" }));
  await waitFor(() => {
    expect(actions.at(-1)).toBe("permission.changed");
  });

  click(getControl("radio", "Remote devices"));
  await waitFor(() => {
    expect(actions.at(-1)).toBeUndefined();
  });
  await user.click(eventsSelect);
  expect(
    screen.getAllByRole("option").map((option) => {
      return option.textContent;
    }),
  ).toStrictEqual([
    "All events",
    "Computer added",
    "Computer removed",
    "Computer shared",
    "Connection accessed",
    "Device access approved",
    "Computer access limit changed",
    "Connection access allowed",
  ]);
});

test.each(["limited-free-1", "pro"] as const)(
  "opens the plan chooser from the %s audit logs preview",
  async (tier) => {
    context.mocks.data.org({ tier, role: "admin" });
    mockDevices();
    context.mocks.api(auditEventsContract.list, ({ respond }) => {
      return respond(200, {
        events: SAMPLE_EVENTS.slice(0, 3),
        nextCursor: null,
      });
    });
    const dialog = await openAccessHistory();
    const upgrade = await findControl("button", "Upgrade to Team", dialog);
    expect(hasControl("button", "Next page")).toBeFalsy();
    click(upgrade);
    await expect(
      screen.findByRole("dialog", { name: "Choose a plan" }),
    ).resolves.toBeInTheDocument();
  },
);

test("directs members to an admin for the full audit logs", async () => {
  context.mocks.data.org({ tier: "pro", role: "member" });
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, {
      events: SAMPLE_EVENTS.slice(0, 3),
      nextCursor: null,
    });
  });
  const dialog = await openAccessHistory();
  await within(dialog).findByText("Ask a workspace admin to upgrade to Team.");
  expect(hasControl("button", "Upgrade to Team")).toBeFalsy();
});

test("page navigation replaces rows, retries the same URL and returns to the first page", async () => {
  context.mocks.data.org({ tier: "team" });
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();
  const cursor = "0196d2e4-89b2-7000-8123-4a5a0a90d334";
  const cutoffs: (string | undefined)[] = [];
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    cutoffs.push(query.until);
    if (query.page === 2) {
      return respond(200, { events: [SAMPLE_EVENTS[4]], nextCursor: null });
    }
    return respond(200, {
      events: SAMPLE_EVENTS.slice(0, 3),
      nextCursor: cursor,
    });
  });
  // The first request for each page fails once.
  const failing = new Set(["first", "later"]);
  context.mocks.http.get("*/api/audit-events", ({ request }) => {
    const page =
      new URL(request.url).searchParams.get("page") === "2" ? "later" : "first";
    if (!failing.delete(page)) {
      return undefined;
    }
    return HttpResponse.json(
      { error: { code: "INTERNAL_ERROR", message: "Temporary error" } },
      { status: 500 },
    );
  });

  const dialog = await openAccessHistory();
  await within(dialog).findByText("Couldn’t load activity");
  click(getControl("button", "Try again", dialog));
  const firstRow = await findControl("button", /^Yuma Mac/u, dialog);

  mockNow(new Date("2026-12-09T11:05:00.000Z"), context.signal);
  click(await findControl("button", "Next page", dialog));
  click(await findControl("button", "Try again", dialog));
  await findControl("button", /^Build server/u, dialog);

  expect(firstRow).not.toBeInTheDocument();
  expect(cutoffs).toStrictEqual([
    "2026-12-09T11:00:00.000Z",
    "2026-12-09T11:00:00.000Z",
  ]);
  expect(new URLSearchParams(window.location.search).get("auditPage")).toBe(
    "2",
  );
  expect(getControl("button", "Next page", dialog)).toBeDisabled();
  click(getControl("button", "Previous page", dialog));
  await findControl("button", /^Yuma Mac/u, dialog);
  expect(
    new URLSearchParams(window.location.search).has("auditPage"),
  ).toBeFalsy();
});

test("a link to page two restores the audit filters and a new filter starts at page one", async () => {
  context.mocks.data.org({ tier: "team" });
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    const second = query.page === 2 && query.type === "remote_device";
    return respond(200, {
      events: [second ? SAMPLE_EVENTS[4] : SAMPLE_EVENTS[0]],
      nextCursor: null,
    });
  });
  const dialog = await openAccessHistory(
    "/?settings=access-history&auditPage=2&auditType=remote_device&keep=1",
  );
  await findControl("button", /^Build server/u, dialog);
  expect(getControl("radio", "Remote devices", dialog)).toHaveAttribute(
    "aria-checked",
    "true",
  );
  click(getControl("radio", "Connectors", dialog));
  await findControl("button", /^Yuma Mac/u, dialog);
  const params = new URLSearchParams(window.location.search);
  expect(params.get("auditType")).toBe("connector");
  expect(params.has("auditPage")).toBeFalsy();
  expect(params.get("keep")).toBe("1");
});

test("keeps all three activity filters available when the permissions tab is disabled", async () => {
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [SAMPLE_EVENTS[0]], nextCursor: null });
  });
  const dialog = await openAccessHistory("/?settings=access-history", false);
  await findControl("button", /^Yuma Mac/u, dialog);
  expect(queryAllByRoleFast("radio", dialog).map(controlLabel)).toStrictEqual([
    "All activity",
    "Connectors",
    "Remote devices",
  ]);
});

test("shows effective account and service permissions independently of the historical activity filters", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockGithubCatalog(true);
  const until = "2026-12-09T12:00:00.000Z";
  const expired = "2026-12-09T10:00:00.000Z";
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [SAMPLE_EVENTS[0]], nextCursor: null });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_MAC,
          displayName: "Studio Mac",
          connections: [],
          accessAllowed: false,
          accessExpiresAt: null,
          services: [
            { service: "fs", action: "allow", expiresAt: until },
            { service: "exec", action: "deny", expiresAt: null },
            { service: "desktop", action: "allow", expiresAt: expired },
            { service: "forward", action: "ask", expiresAt: null },
          ],
        },
        {
          id: crypto.randomUUID(),
          displayName: "Work Pixel",
          connections: [
            {
              id: crypto.randomUUID(),
              displayName: "Work Pixel",
              kind: "android",
              lastSeenAt: null,
            },
          ],
          accessAllowed: true,
          accessExpiresAt: null,
          services: [
            { service: "exec", action: "ask", expiresAt: null },
            { service: "fs", action: "allow", expiresAt: null },
            { service: "forward", action: "ask", expiresAt: null },
          ],
        },
      ],
    });
  });
  const target = { kind: "builtin", connectorSlug: "github" } as const;
  const account = {
    connectionId: ACCOUNT_GH,
    displayName: "Team account",
    authMethod: "oauth",
    externalId: null,
    externalEmail: null,
    externalUsername: null,
    enabled: true,
  };
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        {
          target,
          label: "GitHub",
          icon: null,
          hasPermissions: true,
          accounts: [
            account,
            {
              ...account,
              connectionId: ACCOUNT_GMAIL,
              displayName: "Disabled account",
              enabled: false,
            },
          ],
        },
      ]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: ACCOUNT_GH,
          allowed: true,
          enabled: true,
          expiresAt: null,
        },
      ]);
    },
  );
  context.mocks.api(connectorPermissionsContract.get, ({ respond }) => {
    return respond(200, {
      target,
      grants: [
        { permission: "repos.read", action: "deny", expiresAt: null },
        { permission: "repos.write", action: "allow", expiresAt: until },
      ],
    });
  });
  const dialog = await openAccessHistory();
  const user = userEvent.setup();
  await user.click(getControl("radio", "Remote devices", dialog));
  await findControl("button", /^Yuma Mac/u, dialog);
  await user.keyboard("{ArrowRight}");
  expect(getControl("radio", "Current permissions", dialog)).toHaveFocus();
  const github = await findControl("button", /^GitHub/u, dialog);
  expect(github).toHaveTextContent("Team account");
  expect(dialog).not.toHaveTextContent("Disabled account");
  expect(dialog).not.toHaveTextContent("Yuma Mac");
  expect(
    within(dialog).queryByRole("combobox", { name: "Event" }),
  ).not.toBeInTheDocument();
  // Search rolls out behind its own switch, off here.
  expect(
    within(dialog).queryByRole("textbox", { name: "Search" }),
  ).not.toBeInTheDocument();
  const mac = await findControl("button", /^Studio Mac/u, dialog);
  expect(mac).toHaveTextContent(/Studio MacAccess files$/u);
  const pixel = await findControl("button", /^Work Pixel/u, dialog);
  expect(pixel).toHaveTextContent(/Work PixelAccess files$/u);
  click(github);
  await within(dialog).findByText("Update repository data");
  expect(dialog).not.toHaveTextContent("Read repository data");
  expect(dialog).toHaveTextContent("Until ");
  click(getControl("radio", "Remote devices", dialog));
  await findControl("button", /^Yuma Mac/u, dialog);
  expect(getControl("radio", "Remote devices", dialog)).toHaveAttribute(
    "aria-checked",
    "true",
  );
});

test("searches current permissions by connector, account and device, and clears the search on leaving the tab", async () => {
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [SAMPLE_EVENTS[0]], nextCursor: null });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_MAC,
          displayName: "Studio Mac",
          connections: [],
          accessAllowed: false,
          accessExpiresAt: null,
          services: [{ service: "fs", action: "allow", expiresAt: null }],
        },
      ],
    });
  });
  const account = {
    authMethod: "oauth",
    externalId: null,
    externalEmail: null,
    externalUsername: null,
    enabled: true,
  } as const;
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        {
          target: { kind: "builtin", connectorSlug: "github" },
          label: "GitHub",
          icon: null,
          hasPermissions: true,
          accounts: [
            { ...account, connectionId: ACCOUNT_GH, displayName: "Team" },
          ],
        },
        {
          target: { kind: "builtin", connectorSlug: "google-calendar" },
          label: "Google Calendar",
          icon: null,
          hasPermissions: true,
          accounts: [
            { ...account, connectionId: ACCOUNT_GMAIL, displayName: "Yuma" },
          ],
        },
      ]);
    },
  );
  const dialog = await openAccessHistory(
    "/?settings=access-history",
    true,
    true,
  );
  const user = userEvent.setup();
  click(getControl("radio", "Current permissions", dialog));
  await findControl("button", /^Studio Mac/u, dialog);
  const search = within(dialog).getByRole("textbox", { name: "Search" });
  function rows() {
    return queryAllByRoleFast("button", dialog)
      .filter((element) => {
        return (
          element.hasAttribute("aria-expanded") &&
          element.closest("section") !== null
        );
      })
      .map((element) => {
        return element.textContent;
      });
  }
  expect(rows()).toStrictEqual([
    "GitHubTeam",
    "Google CalendarYuma",
    "Studio MacAccess files",
  ]);

  await fill(search, "yuma");
  expect(rows()).toStrictEqual(["Google CalendarYuma"]);
  await fill(search, "gc");
  expect(rows()).toStrictEqual(["Google CalendarYuma"]);
  await fill(search, "files");
  expect(rows()).toStrictEqual(["Studio MacAccess files"]);
  expect(
    within(dialog).queryByRole("heading", { name: "Connectors" }),
  ).not.toBeInTheDocument();
  await fill(search, "files linux");
  expect(rows()).toStrictEqual([]);
  const noResults = within(dialog)
    .getByText("No matching connectors or devices")
    .closest<HTMLElement>("[role=status]");
  if (!noResults) {
    throw new Error("The no-results state is not a status");
  }
  click(getControl("button", "Clear search", noResults));
  expect(search).toHaveValue("");
  expect(search).toHaveFocus();
  expect(rows()).toHaveLength(3);

  await fill(search, "gc");
  await user.click(getControl("button", "Clear search", dialog));
  expect(search).toHaveValue("");
  expect(search).toHaveFocus();
  expect(rows()).toHaveLength(3);

  await fill(search, "github");
  click(getControl("radio", "Remote devices", dialog));
  await findControl("button", /^Yuma Mac/u, dialog);
  expect(
    within(dialog).queryByRole("textbox", { name: "Search" }),
  ).not.toBeInTheDocument();
  click(getControl("radio", "Current permissions", dialog));
  await findControl("button", /^Studio Mac/u, dialog);
  expect(within(dialog).getByRole("textbox", { name: "Search" })).toHaveValue(
    "",
  );
});

test("distinguishes an unavailable permission overview from an empty one and allows retry", async () => {
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [], nextCursor: null });
  });
  let failNext = false;
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      if (failNext) {
        failNext = false;
        return respond(503, {
          error: { code: "INTERNAL_ERROR", message: "Temporary error" },
        });
      }
      return respond(200, []);
    },
  );
  const dialog = await openAccessHistory();
  failNext = true;
  click(getControl("radio", "Current permissions", dialog));
  await within(dialog).findByText("Couldn’t load permissions");
  click(getControl("button", "Try again", dialog));
  await within(dialog).findByText("No active permissions");
  expect(dialog).not.toHaveTextContent("Couldn’t load permissions");
});

test("shows custom connector defaults and drops temporary grants when the panel reopens after expiry", async () => {
  mockDevices();
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  const target = { kind: "custom", customConnectorId: ACCOUNT_NOTION } as const;
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [], nextCursor: null });
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        {
          target,
          label: "Workspace documents",
          icon: null,
          hasPermissions: false,
          accounts: [
            {
              connectionId: ACCOUNT_GH,
              displayName: null,
              authMethod: "api",
              externalId: null,
              externalEmail: "work@example.test",
              externalUsername: null,
              enabled: true,
            },
          ],
        },
      ]);
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: ACCOUNT_GH,
          allowed: true,
          enabled: true,
          expiresAt: null,
        },
      ]);
    },
  );
  let detailReads = 0;
  context.mocks.api(customConnectorByIdContract.permissions, ({ respond }) => {
    detailReads++;
    if (detailReads === 1) {
      return respond(500, {
        error: { code: "INTERNAL_ERROR", message: "Unavailable" },
      });
    }
    return respond(200, {
      ref: "builtin:feishu@1",
      permissions: [
        { name: "doc.read", description: "Read documents" },
        { name: "doc.update", description: "Update documents" },
      ],
      defaultPolicies: { "doc.read": "allow", "doc.update": "ask" },
    });
  });
  context.mocks.api(connectorPermissionsContract.get, ({ respond }) => {
    return respond(200, {
      target,
      grants: [
        {
          permission: "doc.update",
          action: "allow",
          expiresAt: "2026-12-09T12:00:00.000Z",
        },
      ],
    });
  });
  const dialog = await openAccessHistory(
    "/?settings=access-history&auditPermissions=1",
  );
  const documents = await findControl("button", /Workspace documents/u, dialog);
  expect(documents).toHaveTextContent("work@example.test");
  expect(detailReads).toBe(0);
  click(documents);
  await within(dialog).findByText("Couldn’t load permissions");
  click(getControl("button", "Try again", dialog));
  await within(dialog).findByText("Update documents");
  click(documents);
  await waitFor(() => {
    expect(
      within(dialog).queryByText("Read documents"),
    ).not.toBeInTheDocument();
  });
  mockNow(new Date("2026-12-09T12:01:00.000Z"), context.signal);
  click(documents);
  await within(dialog).findByText("Read documents");
  expect(dialog).not.toHaveTextContent("Update documents");
});
