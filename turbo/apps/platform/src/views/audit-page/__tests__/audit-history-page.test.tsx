import {
  auditEventsContract,
  type AuditEvent,
} from "@okouai/api-contracts/contracts/audit-events";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";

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

const AUDIT_ENABLED = Object.freeze({
  [FeatureSwitchKey.AuditEvents]: true,
});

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
    deviceName: "Yuma Mac",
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
    deviceName: "Yuma Mac",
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

test("shows a readable permission summary and preserves exact grants in the details", async () => {
  mockDevices();
  const metadataReady = createDeferredPromise<void>(context.signal);
  context.mocks.api(
    connectorCatalogContract.permissions,
    async ({ params, respond }) => {
      await metadataReady.promise;
      return respond(200, {
        permissions: {
          connectorSlug: params.connectorSlug,
          label: "GitHub",
          icon: {
            url: "https://example.test/github-audit.svg",
            invertInDarkMode: true,
          },
          permissions: [
            { name: "repos.read", description: "Read repository data" },
          ],
          permissionCount: 1,
          categories: null,
          defaultPolicy: { permissionDefault: "ask", unknownPolicy: "ask" },
        },
      });
    },
  );
  const event: AuditEvent = {
    ...SAMPLE_EVENTS[1],
    action: "permission.changed",
    outcome: "success",
    actorType: "user",
    accountId: null,
    threadId: null,
    threadTitle: null,
    runId: null,
    details: {
      permissions: [
        {
          permission: "repos.read",
          action: "allow",
          expiresAt: "2026-12-09T11:07:58.000Z",
        },
        { permission: "future.permission", action: "deny", expiresAt: null },
      ],
    },
  };
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [event], nextCursor: null });
  });
  const page = await startPage({
    context,
    path: "/audit",
    featureSwitches: AUDIT_ENABLED,
  });
  await page.content;
  await findControl("button", /Permission updated/u);
  metadataReady.resolve();
  await page.ready;
  const row = await findControl(
    "button",
    /Read repository data.*Permission updated/u,
  );
  expect(row).toHaveTextContent("Read repository data");
  expect(within(row).getByAltText("")).toHaveAttribute(
    "src",
    "https://example.test/github-audit.svg",
  );
  click(row);
  const details = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(within(details).getByText("repos.read (allow)")).toBeInTheDocument();
  expect(
    within(details).getByText("future.permission (deny)"),
  ).toBeInTheDocument();
  expect(within(details).getByText(/Until.*2026/u)).toBeInTheDocument();
});

test("shows a permission batch once with its expiry and copyable audit references", async () => {
  mockDevices();
  const expiresAt = "2026-12-09T11:07:58.000Z";
  const event: AuditEvent = {
    ...SAMPLE_EVENTS[1],
    requestId: "0196d2e4-89b2-7000-8123-4a5a0a90d321",
    relatedEventIds: [SAMPLE_EVENTS[2].id],
    details: {
      permissions: [
        { permission: "repos.read", action: "allow", expiresAt },
        { permission: "repos.write", action: "allow", expiresAt },
      ],
    },
  };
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
            { name: "repos.read", description: "Read repository data" },
            { name: "repos.write", description: "Update repository data" },
          ],
          permissionCount: 2,
          categories: null,
          defaultPolicy: { permissionDefault: "ask", unknownPolicy: "ask" },
        },
      });
    },
  );
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [event], nextCursor: null });
  });
  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  const row = await findControl("button", /GitHub · 2 permissions granted/u);
  expect(row).toHaveTextContent("GitHub");
  expect(row).toHaveTextContent("2 permissions granted");
  click(row);
  const details = within(
    await screen.findByRole("complementary", { name: "Audit event details" }),
  );
  expect(details.getByText("Read repository data")).toBeVisible();
  expect(details.getByText("Update repository data")).toBeVisible();
  expect(details.getByText(/Until.*2026/u)).toBeVisible();
  click(details.getByText("Technical details"));
  expect(details.getAllByLabelText("Copy event ID")).toHaveLength(2);
  expect(details.getByLabelText("Copy request ID")).toBeVisible();
});

test("keeps same-title conversations separate and renders added and deleted accounts by snapshot name", async () => {
  mockDevices();
  const events: AuditEvent[] = [
    { ...SAMPLE_EVENTS[2], threadTitle: "Shared title" },
    {
      ...SAMPLE_EVENTS[1],
      action: "account.access_changed",
      outcome: "success",
      actorType: "user",
      threadId: THREAD_MEETINGS,
      threadTitle: "Shared title",
      runId: null,
      details: { displayName: "Work account", allowed: true },
    },
    {
      ...SAMPLE_EVENTS[5],
      connectorSlug: "stripe",
      accountId: null,
      details: { displayName: "Removed finance account" },
    },
    {
      ...SAMPLE_EVENTS[5],
      id: "0196d2e4-89b2-7000-8123-4a5a0a90d331",
      action: "account.connected",
      connectorSlug: "stripe",
      details: { displayName: "New finance account", authMethod: "oauth" },
    },
  ];
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    return respond(200, {
      events: events.filter((event) => {
        return !query.type || query.type === event.type;
      }),
      nextCursor: null,
    });
  });
  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  for (const [name, thread] of [
    ["Yuma Mac", THREAD_DEPLOY],
    ["Work account", THREAD_MEETINGS],
  ] as const) {
    click(await screen.findByText(name));
    await expect(findControl("link", "Shared title")).resolves.toHaveAttribute(
      "href",
      `/chats/${thread}`,
    );
    click(getControl("button", "Close event details"));
  }
  expect(screen.getByText("Removed finance account")).toBeInTheDocument();
  expect(screen.getByText("New finance account")).toBeInTheDocument();
  click(await findControl("button", "Filters"));
  click(await findControl("radio", "Connectors"));
  await findControl(
    "button",
    /Removed finance account · Account disconnected/u,
  );
  click(
    getControl("button", /Removed finance account · Account disconnected/u),
  );
  const details = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(
    within(details).getByRole("heading", { name: "Removed finance account" }),
  ).toBeInTheDocument();
});

test("hides the Audit rail entry and renders NotFound when AuditEvents is disabled", async () => {
  let requested = false;
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    requested = true;
    return respond(200, { events: [], nextCursor: null });
  });

  await setupPage({
    context,
    path: "/audit",
    featureSwitches: { [FeatureSwitchKey.AuditEvents]: false },
  });

  const rail = await screen.findByTestId("labeled-nav-rail");
  expect(within(rail).queryByLabelText("Audit")).toBeNull();
  expect(requested).toBeFalsy();
  expect(
    screen.queryByRole("heading", { name: "Activity history" }),
  ).toBeNull();
});

test("opens the originating conversation and permission details from a daily entry", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
  });

  await setupPage({ context, path: "/", featureSwitches: AUDIT_ENABLED });
  const rail = await screen.findByTestId("labeled-nav-rail");
  click(await within(rail).findByLabelText("Audit"));

  await screen.findByRole("heading", { name: "Activity history" });
  expect(window.location.pathname).toBe("/audit");

  click(await findControl("button", /Permission granted on Github/u));
  await expect(
    findControl("link", "Review deployment"),
  ).resolves.toHaveAttribute("href", `/chats/${THREAD_DEPLOY}`);
  const detailRegion = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(within(detailRegion).getByRole("listitem")).toHaveTextContent(
    "repos.write",
  );
  expect(
    within(detailRegion).getByRole("heading", { name: "Work account" }),
  ).toBeInTheDocument();
  expect(
    within(detailRegion).getByText(
      "Only your activity in this workspace is shown.",
    ),
  ).toBeInTheDocument();

  click(getControl("button", "Close event details", detailRegion));
  await waitFor(() => {
    expect(
      screen.queryByRole("complementary", { name: "Audit event details" }),
    ).toBeNull();
  });
});

test("opens one page sidebar for either resource type and returns focus on close", async () => {
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    const events = SAMPLE_EVENTS.filter((event) => {
      return !query.type || event.type === query.type;
    });
    return respond(200, { events, nextCursor: null });
  });
  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });

  click(await findControl("button", "Filters"));
  click(await findControl("radio", "Connectors"));
  const row = await findControl(
    "button",
    /Project account · Account disconnected/u,
  );
  expect(
    screen.queryByRole("complementary", { name: "Audit event details" }),
  ).toBeNull();
  click(row);
  const details = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(
    within(details).getByRole("heading", { name: "Project account" }),
  ).toBeInTheDocument();
  expect(row.closest("[data-audit-layout='resource']")).not.toBeNull();
  expect(details.closest("[data-audit-layout='resource']")).toBeNull();
  expect(details).toHaveFocus();

  click(getControl("button", "Close event details", details));
  await waitFor(() => {
    expect(row).toHaveFocus();
  });

  click(getControl("radio", "Remote devices"));
  const remoteRow = await findControl(
    "button",
    /Yuma Mac · Device access approved/u,
  );
  click(remoteRow);
  const remoteDetails = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(
    within(remoteDetails).getByRole("heading", { name: "Yuma Mac" }),
  ).toBeInTheDocument();
  expect(remoteDetails).toHaveTextContent("exec (allow)");
  expect(remoteDetails).toHaveTextContent("fs (allow)");
  expect(remoteDetails.closest("[data-audit-layout='resource']")).toBeNull();
  await userEvent.setup().keyboard("{Escape}");
  await waitFor(() => {
    expect(remoteRow).toHaveFocus();
  });
});

test("shows the Node action and saved name even after removal and describes command access", async () => {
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
      details: {
        displayName: "Build server",
        permission: "exec",
        allowed: true,
      },
    },
  ];
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events, nextCursor: null });
  });
  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  for (const label of [
    "Node added",
    "Node shared",
    "Node removed",
    "Run commands",
  ]) {
    const row = await findControl("button", new RegExp(label, "u"));
    expect(row).toHaveTextContent("Build server");
    expect(row).toHaveTextContent(label);
  }
});

test("distinguishes a default account change from a temporary access grant", async () => {
  mockDevices();
  const events: AuditEvent[] = [
    {
      ...SAMPLE_EVENTS[1],
      action: "account.default_changed",
      details: { displayName: "Personal", isDefault: true },
    },
    {
      ...SAMPLE_EVENTS[3],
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
  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  const changed = await findControl("button", /Default account changed/u);
  expect(changed).toHaveTextContent("Personal");
  const grant = getControl("button", /Account access allowed/u);
  expect(grant).toHaveTextContent("Work");
  click(grant);
  const details = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(within(details).getByText(/Until.*2026/u)).toBeInTheDocument();
});

test("offers account lifecycle and explicit allow event filters for each resource type", async () => {
  mockDevices();
  const actions: (string | undefined)[] = [];
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    actions.push(query.action);
    return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
  });
  await setupPage({
    context,
    path: "/audit?action=request.completed",
    featureSwitches: AUDIT_ENABLED,
  });
  const user = userEvent.setup();
  await user.click(await findControl("button", "Filters"));
  const eventsSelect = await screen.findByRole("combobox", {
    name: "All events",
  });
  await user.click(eventsSelect);
  expect(
    screen.getAllByRole("option").map((option) => {
      return option.textContent;
    }),
  ).toStrictEqual([
    "All events",
    "Account connected",
    "Account disconnected",
    "Default account changed",
    "Account access updated",
    "Permission updated",
    "Node added",
    "Node removed",
    "Node shared",
    "Device access updated",
    "Connection access updated",
  ]);
  await user.click(screen.getByRole("option", { name: "Permission updated" }));
  await waitFor(() => {
    expect(actions.at(-1)).toBe("permission.changed");
  });
  expect(window.location.search).toBe("?action=permission.changed");
  click(getControl("radio", "Remote devices"));
  await user.click(eventsSelect);
  expect(
    screen.getAllByRole("option").map((option) => {
      return option.textContent;
    }),
  ).toStrictEqual([
    "All events",
    "Node added",
    "Node removed",
    "Node shared",
    "Device access updated",
    "Connection access updated",
  ]);
});

test("supports cursor pagination and error retry recovery", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();

  const cursorTwo = "0196d2e4-89b2-7000-8123-4a5a0a90d335";
  const seenBefore: (string | undefined)[] = [];

  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    seenBefore.push(query.before);
    if (query.before === cursorTwo) {
      return respond(200, { events: [SAMPLE_EVENTS[3]], nextCursor: null });
    }
    return respond(200, {
      events: SAMPLE_EVENTS.slice(0, 3),
      nextCursor: cursorTwo,
    });
  });
  let failNext = true;
  context.mocks.http.get("*/api/audit-events", () => {
    if (!failNext) {
      return undefined;
    }
    failNext = false;
    return HttpResponse.json(
      { error: { code: "INTERNAL_ERROR", message: "Temporary error" } },
      { status: 500 },
    );
  });

  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  await screen.findByRole("heading", { name: "Couldn’t load activity" });
  click(getControl("button", "Try again"));

  await screen.findByText("Showing 1–3");
  expect(getControl("button", "Previous")).toBeDisabled();
  expect(getControl("button", "Next")).toBeEnabled();

  click(getControl("button", "Next"));
  await screen.findByText("Showing 26–26");
  expect(getControl("button", "Next")).toBeDisabled();
  expect(getControl("button", "Previous")).toBeEnabled();

  click(getControl("button", "Previous"));
  await screen.findByText("Showing 1–3");
  expect(seenBefore).toStrictEqual([undefined, cursorTwo, undefined]);
});
