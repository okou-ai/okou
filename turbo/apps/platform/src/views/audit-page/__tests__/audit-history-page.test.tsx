import {
  auditEventsContract,
  type AuditEvent,
} from "@okouai/api-contracts/contracts/audit-events";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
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

test("shows precise grants before metadata loads, then enriches their descriptions and icons", async () => {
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
  await expect(screen.findByText("repos.read")).resolves.toBeInTheDocument();
  expect(screen.getByText("future.permission")).toBeInTheDocument();
  metadataReady.resolve();
  await page.ready;
  await expect(
    screen.findByText("Read repository data"),
  ).resolves.toBeInTheDocument();
  const row = getControl("button", /Read repository data.*Permission updated/u);
  expect(within(row).getByText("repos.read")).toBeInTheDocument();
  expect(
    within(row).getByText(/Permission allowed · Until/u),
  ).toBeInTheDocument();
  expect(within(row).getByText("Permission denied")).toBeInTheDocument();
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
  await findControl("link", "Shared title");
  const conversations = queryAllByRoleFast("link").filter((link) => {
    return controlLabel(link) === "Shared title";
  });
  expect(conversations).toHaveLength(2);
  expect(conversations[0]).toHaveAttribute("href", `/chats/${THREAD_DEPLOY}`);
  expect(conversations[1]).toHaveAttribute("href", `/chats/${THREAD_MEETINGS}`);
  expect(
    within(conversations[0].closest("article") as HTMLElement).getByText(
      "Yuma Mac",
    ),
  ).toBeInTheDocument();
  expect(
    within(conversations[1].closest("article") as HTMLElement).getByText(
      "Work account",
    ),
  ).toBeInTheDocument();
  expect(screen.getByText("Removed finance account")).toBeInTheDocument();
  expect(screen.getByText("New finance account")).toBeInTheDocument();
  click(getControl("radio", "Connectors"));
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
  expect(screen.queryByRole("heading", { name: "Audit history" })).toBeNull();
});

test("groups allowed changes by conversation and opens their sidebar on selection", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();
  context.mocks.api(auditEventsContract.list, ({ respond }) => {
    return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
  });

  await setupPage({ context, path: "/", featureSwitches: AUDIT_ENABLED });
  const rail = await screen.findByTestId("labeled-nav-rail");
  click(await within(rail).findByLabelText("Audit"));

  await screen.findByRole("heading", { name: "Audit history" });
  expect(window.location.pathname).toBe("/audit");

  const threadLink = await findControl("link", "Review deployment");
  expect(threadLink).toHaveAttribute("href", `/chats/${THREAD_DEPLOY}`);

  expect(threadLink.closest("[data-audit-layout='journey']")).not.toBeNull();
  expect(screen.getByText("3 records on this page")).toBeInTheDocument();
  expect(screen.getByText("Other changes")).toBeInTheDocument();

  const deployCard = threadLink.closest("article");
  expect(deployCard).not.toBeNull();
  const stepButtons = queryAllByRoleFast("button", deployCard as HTMLElement);
  expect(
    stepButtons.map((button) => {
      return button.getAttribute("aria-label");
    }),
  ).toStrictEqual([
    "Yuma Mac · Connection access allowed on Yuma Mac",
    "repos.write · Permission updated on Github",
    "Yuma Mac · Device access approved on Yuma Mac",
  ]);

  click(stepButtons[1]);
  const detailRegion = await screen.findByRole("complementary", {
    name: "Audit event details",
  });
  expect(
    within(detailRegion).getByText("repos.write (allow)"),
  ).toBeInTheDocument();
  expect(
    within(detailRegion).getByRole("heading", { name: "repos.write" }),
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
  await findControl("link", "Review deployment");

  click(getControl("radio", "Connectors"));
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
    "Account access updated",
    "Permission updated",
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
    "Device access updated",
    "Connection access updated",
  ]);
});

test("supports debounced search, cursor pagination, and error retry recovery", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();

  const cursorTwo = "0196d2e4-89b2-7000-8123-4a5a0a90d335";
  const seenBefore: (string | undefined)[] = [];
  const seenSearch: (string | undefined)[] = [];

  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    seenBefore.push(query.before);
    seenSearch.push(query.q);
    if (query.q === "not-found-token") {
      return respond(200, { events: [], nextCursor: null });
    }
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

  const user = userEvent.setup();
  const searchBox = screen.getByPlaceholderText(
    "Search resources, events, or IDs",
  );
  await user.type(searchBox, "not-found-token");
  await screen.findByRole("heading", { name: "No matching activity" });
  expect(seenSearch.at(-1)).toBe("not-found-token");

  click(getControl("button", "Clear filters"));
  await screen.findByText("Showing 1–3");
});

test("keeps loading without entering an error state when typing while a search fetch is in flight", async () => {
  mockNow(new Date("2026-12-09T11:00:00.000Z"), context.signal);
  mockDevices();

  const initialSearchStarted = createDeferredPromise<void>(context.signal);
  const initialSearchGate = createDeferredPromise<void>(context.signal);
  let initialSearchAborted = false;

  context.mocks.api(
    auditEventsContract.list,
    async ({ query, request, respond }) => {
      if (query.q === "git") {
        request.signal.addEventListener(
          "abort",
          () => {
            initialSearchAborted = true;
          },
          { once: true },
        );
        initialSearchStarted.resolve();
        await initialSearchGate.promise;
        return respond(200, { events: [SAMPLE_EVENTS[1]], nextCursor: null });
      }
      return respond(200, { events: [...SAMPLE_EVENTS], nextCursor: null });
    },
  );

  await setupPage({ context, path: "/audit", featureSwitches: AUDIT_ENABLED });
  await screen.findByText("Showing 1–6");

  const user = userEvent.setup();
  const searchBox = screen.getByPlaceholderText(
    "Search resources, events, or IDs",
  );
  await user.type(searchBox, "git");
  await initialSearchStarted.promise;

  fireEvent.change(searchBox, { target: { value: "gith" } });
  fireEvent.change(searchBox, { target: { value: "git" } });
  expect(initialSearchAborted).toBeFalsy();
  expect(
    screen.queryByRole("heading", { name: "Couldn’t load activity" }),
  ).toBeNull();

  initialSearchGate.resolve();
  await screen.findByText("Showing 1–1");
  expect(
    screen.queryByRole("heading", { name: "Couldn’t load activity" }),
  ).toBeNull();
});
