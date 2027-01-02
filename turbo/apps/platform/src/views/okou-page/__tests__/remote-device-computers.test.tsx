// @vitest-environment-options {"url":"https://app.okou.ai"}
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import {
  draftSyncFor,
  nextDraftReceipt,
} from "../../../mocks/handlers/api-chat-threads.ts";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { initSentry } from "../../../lib/sentry.ts";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { PureBrowserIrohDialer } from "@okouai/core/node-tunnel/v3/client";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import {
  pureBrowserIrohDialer$,
  setPureBrowserIrohDialer$,
} from "../../../signals/node-tunnel-transport.ts";
import { mockTunnelNode } from "../../../__tests__/node-tunnel-fixture.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUseHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { productIllustration } from "../../../lib/product-illustrations.ts";
import {
  createRemoteDeviceApprovalHelpers,
  deviceId,
  runId,
} from "./remote-device-approval-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const { mockResourceHost } = createRemoteDeviceApprovalHelpers(context);

async function savePersonalComputer() {
  const resumed = context.mocks.deferred<void>();
  const path = "/connectors?scope=remote-control";
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });
  const requests: (number | undefined)[] = [];
  const host = {
    id: deviceId,
    hostKind: "desktop" as const,
    osVersion: "macOS",
    appVersion: "2.0.0",
    supportedCapabilities: [],
  };
  const connection = {
    id: deviceId,
    accessAllowed: false,
    accessExpiresAt: null,
    ownerAccess: true,
    connections: [
      {
        id: deviceId,
        kind: "desktop" as const,
        supportsTerminal: true,
        lastSeenAt: null,
      },
    ],
  };
  const shared = {
    id: runId,
    displayName: "Team Mac",
    sharedWithMe: true,
    connections: [
      {
        id: runId,
        kind: "standalone" as const,
        displayName: "Team Mac",
        lastSeenAt: null,
      },
    ],
    accessAllowed: false,
    accessExpiresAt: null,
  };
  mockResourceHost();
  let removed = false;
  context.mocks.api(
    remoteDeviceSyncContract.read,
    async ({ query, respond }) => {
      requests.push(query.since);
      expect(query.live).toBe("owned");
      if (query.since === 1) {
        await resumed.promise;
      }
      return respond(200, {
        userId: "test-user-123",
        orgId: "org_default",
        throughSeq: (query.since ?? 0) + 1,
        reset: query.since === undefined,
        more: false,
        deletes: removed ? [deviceId] : [],
        upserts: removed
          ? []
          : [
              {
                ...host,
                displayName: query.since ? "Office Mac" : "Studio Mac",
              },
            ],
        live: { owned: [connection], shared: [] },
      });
    },
  );
  context.mocks.api(remoteDevicesContract.shared, ({ respond }) => {
    return respond(200, { devices: removed ? [shared] : [] });
  });
  await setupPage({ context: first, path });
  await findFastControl("link", /Studio Mac.*Online/);
  first.dispose();
  cleanup();
  return {
    path,
    requests,
    resumed,
    replaceComputer() {
      removed = true;
      context.mocks.ably.trigger("remoteDevicesChanged");
    },
  };
}

test("personal titles survive a restart, replay renames, and require a current connection", async () => {
  const { path, replaceComputer, resumed } = await savePersonalComputer();
  await setupPage({ context, path });
  const saved = await screen.findByText("Studio Mac");
  expect(saved.closest("a,button")).toBeNull();
  resumed.resolve();
  await findFastControl("link", /Office Mac.*Online/);
  replaceComputer();
  await waitFor(() => {
    expect(screen.queryByText("Office Mac")).not.toBeInTheDocument();
  });
  click(await findFastControl("tab", /Shared with me\s*1/));
  await screen.findByText("Team Mac");
  expect(screen.queryByText("Office Mac")).not.toBeInTheDocument();
});

test.each(["readonly", "readwrite"] as const)(
  "a device notification replays the rename after an interrupted %s device transaction",
  async (mode) => {
    const interrupted = context.mocks.deferred<void>();
    const transaction = IDBDatabase.prototype.transaction;
    let interrupt = false;
    vi.spyOn(IDBDatabase.prototype, "transaction").mockImplementation(function (
      this: IDBDatabase,
      ...args
    ) {
      const tx = transaction.apply(this, args);
      if (
        interrupt &&
        this.name === "okou-owned-computers" &&
        tx.mode === mode
      ) {
        interrupt = false;
        queueMicrotask(() => {
          tx.abort();
          interrupted.resolve();
        });
      }
      return tx;
    });
    const { path, requests, resumed } = await savePersonalComputer();
    interrupt = true;
    await setupPage({ context, path });
    async function notifyAfterInterruption() {
      await interrupted.promise;
      context.mocks.ably.trigger("remoteDevicesChanged");
    }
    if (mode === "readonly") {
      await notifyAfterInterruption();
    }
    const saved = await screen.findByText("Studio Mac");
    expect(saved.closest("a,button")).toBeNull();
    resumed.resolve();
    if (mode === "readwrite") {
      await notifyAfterInterruption();
    }
    await findFastControl("link", /Office Mac.*Online/);
    expect(requests).toStrictEqual(
      mode === "readwrite" ? [undefined, 1, 1] : [undefined, 1],
    );
  },
);

function mockResourceDirectory(
  supportsTerminal = true,
  presence?: { channelName: string; clientId: string } | null,
) {
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          ownerAccess: true,
          supportsResources: true,
          serviceSessions: true,
          supportsTunnelV3: true,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [],
          resourcePolicy: { action: "deny", expiresAt: null },
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Build Mac",
              supportsTerminal,
              supportsRemoteDesktop: true,
              lastSeenAt: "2026-03-20T12:00:00.000Z",
              ...(presence !== undefined ? { presence } : {}),
            },
          ],
        },
      ],
    };
  });
}

function mockResourceDevice(
  direct = false,
  endResources?: () => boolean,
  supportsTerminal = false,
  presence?: { channelName: string; clientId: string } | null,
) {
  mockResourceDirectory(supportsTerminal, presence);
  const sample = {
    host: "office",
    os: "macOS",
    cores: 12,
    cpuIdle: 50,
    load: 1,
    memoryAvailable: 2 ** 30,
    memoryTotal: 2 ** 33,
    diskAvailable: 2 ** 31,
    diskTotal: 2 ** 33,
    gpu: null,
    rx: 10,
    tx: 200,
    nodeCpu: 1,
    nodeMemory: 1000,
  };
  return mockTunnelNode(context, {
    nodeId: deviceId,
    direct,
    endResources,
    resources: [{ ...sample, cpuIdle: 83, tx: 100, rx: 5 }],
    fs: () => {
      throw new Error("Unexpected filesystem request");
    },
  });
}

test("reconnects after resource EOF when presence returns and releases the computer on disconnect", async () => {
  const clientId = "test-user-123";
  const channelName = `computer-use-host:${clientId}:org:${deviceId}:first`;
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  let subscriptions = 0;
  const node = mockResourceDevice(
    false,
    () => {
      subscriptions++;
      return subscriptions === 1;
    },
    false,
    { channelName, clientId },
  );
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("link", /Build Mac.*Online/));
  const details = within(
    await screen.findByRole("region", { name: "Build Mac" }),
  );
  await details.findByText("Resources unavailable");
  expect(subscriptions).toBe(1);

  context.mocks.ably.setPresenceMembers(channelName, []);
  await screen.findByText("Offline");
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  await expect(
    details.findByRole("meter", { name: "CPU" }),
  ).resolves.toHaveAttribute("aria-valuenow", "17");
  expect(subscriptions).toBe(2);
  expect(node.activeConnections()).toBe(1);

  click(await findFastControl("button", "Close"));
  context.mocks.ably.setPresenceMembers(channelName, []);
  await screen.findByText("Offline");
  expect(screen.queryByTitle("macOS · office")).not.toBeInTheDocument();
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
  });
});

test.each(["control dial", "resource stream opening"])(
  "a bad bridge reply during %s stops polling until the dashboard becomes visible again",
  async (phase) => {
    const user = userEvent.setup();
    const visibility = context.mocks.browser.visibilityState("visible");
    const telemetry = context.mocks.sentry();
    const node = mockResourceDevice();
    mockResourceHost();
    const failure = new LocalBridgeResponseError(
      "protocol_error",
      "Local bridge sent a binary reply",
    );
    const connect = context.store.get(pureBrowserIrohDialer$);
    const dial = vi
      .fn<PureBrowserIrohDialer>(connect)
      .mockImplementationOnce(async (params) => {
        if (phase === "control dial") {
          throw failure;
        }
        const { link } = await connect(params);
        const open = link.open.bind(link);
        // The control stream opens first, then the resource stream.
        vi.spyOn(link, "open")
          .mockImplementationOnce(open)
          .mockRejectedValueOnce(failure);
        return { link };
      });
    context.store.set(setPureBrowserIrohDialer$, dial);
    await setupPage({ context, path: "/connectors?scope=remote-control" });
    click(await findFastControl("link", /Build Mac.*Online/));
    await screen.findByText("Resources unavailable");

    // Hiding the page immediately would cancel a scheduled redial.
    await user.hover(await findFastControl("button", "Close"));
    expect(screen.getByText("Resources unavailable")).toBeInTheDocument();
    expect(dial).toHaveBeenCalledTimes(1);
    expect(node.activeConnections()).toBe(0);

    visibility.changeTo("hidden");
    visibility.changeTo("visible");
    await screen.findByRole("meter", { name: "CPU" });
    expect(dial).toHaveBeenCalledTimes(2);
    expect(telemetry.reports).toMatchObject([
      { type: "exception", error: failure },
    ]);
  },
);

test.each([
  { phase: "opening", switchTabs: false },
  { phase: "streaming", switchTabs: false },
  { phase: "streaming", switchTabs: true },
])(
  "a resource failure during $phase reports once and recovers (switch tabs on release: $switchTabs)",
  async ({ phase, switchTabs }) => {
    const { reports } = context.mocks.sentry();
    initSentry();
    const visibility = context.mocks.browser.visibilityState("visible");
    const clientId = "test-user-123";
    const channelName = `computer-use-host:${clientId}:org:${deviceId}:recover`;
    context.mocks.ably.setPresenceMembers(channelName, [clientId]);
    let subscriptions = 0;
    const node = mockResourceDevice(
      false,
      () => {
        subscriptions++;
        if (phase === "opening" && subscriptions === 1) {
          node.crash();
        }
        return false;
      },
      false,
      { channelName, clientId },
    );
    await setupPage({ context, path: "/connectors?scope=remote-control" });
    click(await findFastControl("link", /Build Mac.*Online/));
    const details = within(
      await screen.findByRole("region", { name: "Build Mac" }),
    );
    if (phase === "streaming") {
      await details.findByRole("meter", { name: "CPU" });
      if (switchTabs) {
        node.resetSubscription(() => {
          visibility.changeTo("hidden");
          visibility.changeTo("visible");
        });
      } else {
        node.crash();
        await vi.waitUntil(() => {
          return reports.length === 1;
        });
        context.mocks.ably.setPresenceMembers(channelName, []);
        await screen.findByText("Offline");
        context.mocks.ably.setPresenceMembers(channelName, [clientId]);
      }
    } else {
      await details.findByText("Resources unavailable");
      context.mocks.ably.setPresenceMembers(channelName, []);
      await screen.findByText("Offline");
      context.mocks.ably.setPresenceMembers(channelName, [clientId]);
    }
    await waitFor(() => {
      expect(subscriptions).toBe(2);
    });
    await expect(
      details.findByRole("meter", { name: "CPU" }),
    ).resolves.toHaveAttribute("aria-valuenow", "17");
    expect(node.activeConnections()).toBe(1);
    expect(reports).toMatchObject([
      {
        type: "exception",
        error: {
          diagnostics: {
            service: "svc:resources",
            phase,
            owner_closed: false,
          },
        },
      },
    ]);
  },
);

test("owners can inspect live resources with all agent permissions denied", async () => {
  const user = userEvent.setup();
  mockResourceDevice();
  const disconnect = mockResourceHost();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  const preview = await findFastControl("link", /Build Mac.*Online/);
  expect(screen.queryByText("↑ Upload")).not.toBeInTheDocument();
  await user.click(preview);
  const details = within(
    await screen.findByRole("region", { name: "Build Mac" }),
  );
  await expect(
    details.findByRole("meter", { name: "CPU" }),
  ).resolves.toHaveAttribute("aria-valuenow", "17");
  expect(details.getByTitle("macOS · office")).toBeInTheDocument();
  const usage = await findFastControl("button", /System usage/);
  expect(usage).toHaveAttribute("aria-expanded", "false");
  expect(details.queryByText("12 × CPU · Load 1.0")).toBeNull();
  click(usage);
  expect(usage).toHaveAttribute("aria-expanded", "true");
  expect(details.getByText("12 × CPU · Load 1.0")).toBeInTheDocument();
  // Live usage belongs to Dashboard only, with no duplicate in the toolbar.
  expect(details.getAllByText("17%")).toHaveLength(1);
  expect(details.getAllByText("88%")).toHaveLength(1);
  expect(details.getByText("7 GiB / 8 GiB")).toBeInTheDocument();
  expect(details.getByText("6 GiB / 8 GiB")).toBeInTheDocument();
  expect(details.getByRole("meter", { name: "Memory used" })).toHaveAttribute(
    "aria-valuenow",
    "88",
  );
  expect(details.getByRole("meter", { name: "Disk used" })).toHaveAttribute(
    "aria-valuenow",
    "75",
  );
  await details.findByText("Browser");
  // A dial without region metadata still identifies the relay without exposing its host.
  expect(details.getByText("Relay")).toBeInTheDocument();
  expect(details.getByRole("img", { name: "↑ Upload" })).toBeInTheDocument();
  expect(details.getByText("100 B/s")).toBeInTheDocument();
  expect(details.getByRole("img", { name: "↓ Download" })).toBeInTheDocument();
  expect(details.getByText("5 B/s")).toBeInTheDocument();

  await user.click(await findFastControl("button", "Close"));
  disconnect();
  await screen.findByText("Offline");
  expect(screen.queryByText("88%")).not.toBeInTheDocument();
});

test("a direct connection appears between the browser and the computer", async () => {
  mockResourceDevice(true);
  mockResourceHost();
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("link", /Build Mac.*Online/));
  const dashboard = within(
    await screen.findByRole("region", { name: "Build Mac" }),
  );
  click(await findFastControl("button", /System usage/));
  const direct = await dashboard.findByText("Direct");
  expect(dashboard.getByText("Browser")).toAppearBefore(direct);
  expect(direct).toAppearBefore(dashboard.getByText("Computer"));
});

test("a missing resource endpoint leaves the machine online and management accessible", async () => {
  const user = userEvent.setup();
  mockResourceDirectory();
  mockResourceHost();
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Connection not found" },
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  const trigger = await findFastControl("link", /Build Mac.*Online/);
  expect(trigger).not.toHaveTextContent(/CPU usage|Memory usage|—/);
  expect(screen.getByText("Online")).toBeInTheDocument();
  await user.click(trigger);
  await screen.findByText("Resources unavailable");
  await user.click(await findFastControl("button", "Close"));
  await user.click(screen.getByLabelText("Manage Build Mac permissions"));
  await findFastControl("menuitem", "Allow for 1 hour");
});

test("opens terminal and desktop beside the directory and returns to the same device list on close", async () => {
  const user = userEvent.setup();
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          ownerAccess: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              supportsTerminal: true,
              supportsRemoteDesktop: true,
              displayName: "Build Mac",
              lastSeenAt: null,
            },
          ],
        },
      ],
    };
  });
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(403, {
      error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED", message: "Denied" },
    });
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await user.click(await findFastControl("link", "Terminal"));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByText("Access denied.");
  expect(
    screen.getByLabelText("More options for Build Mac"),
  ).toBeInTheDocument();
  await user.click(await findFastControl("button", "Close", panel));
  await waitFor(() => {
    expect(location.search).toBe("?scope=remote-control");
  });
  expect(
    screen.getByLabelText("More options for Build Mac"),
  ).toBeInTheDocument();
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "Offline" },
    });
  });
  await user.click(await findFastControl("link", "Desktop"));
  const desktop = await screen.findByRole("region", { name: "Build Mac" });
  await within(desktop).findByText(/Device unavailable/);
  expect(
    screen.getByLabelText("More options for Build Mac"),
  ).toBeInTheDocument();
  await user.click(await findFastControl("button", "Close", desktop));
  await waitFor(() => {
    expect(location.search).toBe("?scope=remote-control");
  });
});

test("the sidebar opens one resource stream and closes independently", async () => {
  const user = userEvent.setup();
  const analytics = context.mocks.posthog();
  mockResourceDevice();
  mockResourceHost();
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/connectors?scope=remote-control",
  });
  const link = await findFastControl("link", /Build Mac.*Online/);
  await user.click(link);
  const sidebar = within(
    await screen.findByRole("region", { name: "Build Mac" }),
  );
  await sidebar.findByTitle("macOS · office");
  expect(
    analytics.events
      .filter((event) => {
        return event.name === "node_resource_startup";
      })
      .map((event) => {
        return event.properties;
      }),
  ).toStrictEqual([
    expect.objectContaining({
      service_version: 1,
      transport: "iroh-relay",
      authenticated_ms: expect.any(Number),
      first_data_ms: expect.any(Number),
    }),
  ]);
  expect(sidebar.getByRole("meter", { name: "CPU" })).toBeInTheDocument();
  await user.click(await findFastControl("button", "Close"));
  await waitFor(() => {
    expect(screen.queryByTitle("macOS · office")).toBeNull();
  });
  await user.click(screen.getByLabelText("Manage Build Mac permissions"));
  await findFastControl("menuitem", "Allow for 1 hour");
});

test.each(["Terminal", "Desktop"])(
  "the dashboard shows live resources before %s requests verification",
  async (tab) => {
    mockResourceDevice(false, undefined, true);
    mockResourceHost();
    context.mocks.api(orgContract.reverification, ({ respond }) => {
      return respond(200, { enabled: true, required: true });
    });
    verifySession.mockRejectedValueOnce(
      new ClerkRuntimeError("User cancelled attempted verification", {
        code: "reverification_cancelled",
      }),
    );
    await setupPage({
      context,
      path: "/connectors?scope=remote-control",
    });
    click(await findFastControl("link", /Build Mac.*Online/));
    await screen.findByTitle("macOS · office");
    expect(verifySession).not.toHaveBeenCalled();

    click(await findFastControl("button", "New"));
    click(
      await findFastControl(
        "menuitem",
        tab === "Terminal" ? "New terminal" : "New desktop",
      ),
    );
    await waitFor(() => {
      expect(verifySession).toHaveBeenCalledTimes(1);
    });
    click(await findFastControl("button", "Build Mac"));
    await screen.findByTitle("macOS · office");
    expect(verifySession).toHaveBeenCalledTimes(1);
  },
);

test("devices only request resource tickets when selected, including when the endpoint is offline", async () => {
  const user = userEvent.setup();
  mockResourceDirectory(false);
  mockResourceHost();
  const tickets: string[] = [];
  context.mocks.api(nodeTunnelContract.connectV3, ({ body, respond }) => {
    tickets.push(body.deviceId);
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Connection not found" },
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  const link = await findFastControl("link", /Build Mac.*Online/);
  await user.hover(link);
  await user.click(screen.getByLabelText("Manage Build Mac permissions"));
  await findFastControl("menuitem", "Allow for 1 hour");
  await user.keyboard("{Escape}");
  expect(tickets).toStrictEqual([]);
  await user.click(link);
  await screen.findByText("Resources unavailable");
  expect(tickets).toStrictEqual([deviceId]);
});

async function openConnectionDetails(
  hostKind: "standalone" | "android",
  linkKind: string,
) {
  const displayName = hostKind === "android" ? "Pixel" : "Build node";
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: deviceId,
              displayName,
              kind: hostKind,
              lastSeenAt: "2026-12-08T14:45:00Z",
            },
          ],
        },
      ],
    };
  });
  await setupPage({
    context,
    path: `/computers?scope=remote-control&remoteDevice=${deviceId}&remoteResource=${linkKind}:${deviceId}`,
  });
  return screen.findByRole("dialog", { name: displayName });
}

test.each(["desktop", "standalone"])(
  "closing a standalone Node's %s link returns to its settings",
  async (kind) => {
    const detail = await openConnectionDetails("standalone", kind);
    expect(detail).toHaveTextContent("Build node · Computer use");
    expect(within(detail).getByText(/Last seen/)).toBeVisible();
    click(await findFastControl("button", "Close", detail));
    await expect(
      screen.findByRole("textbox", { name: "Device name" }),
    ).resolves.toHaveValue("Build node");
  },
);

test.each(["desktop", "android"])(
  "closing a phone's %s link returns to its settings",
  async (kind) => {
    const detail = await openConnectionDetails("android", kind);
    expect(detail).toHaveTextContent("Pixel · Android phone");
    click(await findFastControl("button", "Close", detail));
    await expect(
      screen.findByRole("textbox", { name: "Device name" }),
    ).resolves.toHaveValue("Pixel");
  },
);

function ownedComputer(
  id: string,
  displayName: string,
  kind: "desktop" | "standalone" = "desktop",
): RemoteDeviceWireItem {
  return {
    id,
    displayName,
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [
      {
        id,
        displayName,
        kind,
        lastSeenAt: null,
        presence: { channelName: `presence:${id}`, clientId: id },
      },
    ],
  };
}

test("Connecting the first computer keeps the dialog open until that computer is connected", async () => {
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  const devices: RemoteDeviceWireItem[] = [];
  mockDeviceDirectory(context, () => {
    return { devices };
  });
  await setupPage({ context, path: "/computers" });
  await screen.findByRole("heading", { name: "Connect your first device" });
  click(await findFastControl("button", "Connect device"));
  const dialog = await screen.findByRole("dialog", { name: "Connect device" });
  const download = await findFastControl("link", "Download for macOS", dialog);
  expect(download).toHaveAttribute(
    "href",
    expect.stringContaining("/api/desktop/updates/stable/darwin/arm64/dmg"),
  );
  expect(
    within(dialog).getByText("Your device comes online"),
  ).toBeInTheDocument();
  click(download);
  await expect(
    within(dialog).findByText("Waiting for your device…"),
  ).resolves.toBeInTheDocument();

  devices.push(ownedComputer(crypto.randomUUID(), "MacBook Pro"));
  context.mocks.ably.trigger("computerUseHostsChanged");
  await within(dialog).findByText("MacBook Pro");
  await expect(
    within(dialog).findByText("Online"),
  ).resolves.toBeInTheDocument();
  expect(
    within(dialog).queryByText("Waiting for your device…"),
  ).not.toBeInTheDocument();
  click(await findFastControl("button", "Done", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(
    screen.queryByRole("heading", { name: "Connect your first device" }),
  ).not.toBeInTheDocument();
});

test("Connecting another computer ignores the ones already linked and starts over when reopened", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const devices = [ownedComputer(crypto.randomUUID(), "Studio Mac")];
  mockDeviceDirectory(context, () => {
    return { devices };
  });
  await setupPage({ context, path: "/computers" });
  await screen.findByText("Studio Mac");
  click(await findFastControl("button", "Connect device"));
  const dialog = await screen.findByRole("dialog", { name: "Connect device" });
  click(await findFastControl("radio", "Linux", dialog));
  const command = "curl -fsSL https://node.okou.ai | sh";
  expect(within(dialog).getByText(command)).toBeInTheDocument();
  click(await findFastControl("button", "Copy command", dialog));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([command]);
  });
  await within(dialog).findByText("Waiting for your device…");
  expect(within(dialog).queryByText("Studio Mac")).not.toBeInTheDocument();

  devices.push(
    ownedComputer(crypto.randomUUID(), "build-server", "standalone"),
  );
  context.mocks.ably.trigger("computerUseHostsChanged");
  await within(dialog).findByText("build-server");
  click(await findFastControl("button", "Done", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });

  const connect = await findFastControl("button", "Connect device");
  connect.focus();
  await userEvent.keyboard("{Enter}");
  const reopened = await screen.findByRole("dialog", {
    name: "Connect device",
  });
  expect(
    within(reopened).getByText("Your device comes online"),
  ).toBeInTheDocument();
  expect(within(reopened).queryByText("build-server")).not.toBeInTheDocument();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(connect).toHaveFocus();
  });
});

test("an offline node opens last seen information and its history stays scoped to that device", async () => {
  mockResourceDirectory();
  const offline = mockResourceHost();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control&keywords=Build",
  });
  await findFastControl("link", /Build Mac.*Online/);
  await findFastControl("link", "Desktop");
  offline();
  click(await findFastControl("button", /Build Mac.*Offline/));
  expect(queryFastControl("link", "Desktop")).toBeNull();
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  expect(within(dialog).getByText(/Last seen/)).toBeInTheDocument();
  click(await findFastControl("button", "Close", dialog));
  const historyQueries: { type?: string; deviceId?: string }[] = [];
  context.mocks.api(auditEventsContract.list, ({ query, respond }) => {
    historyQueries.push({ type: query.type, deviceId: query.deviceId });
    return respond(200, { events: [], nextCursor: null });
  });
  click(await screen.findByLabelText("More options for Build Mac"));
  click(await findFastControl("menuitem", "Audit Logs"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByRole("heading", { name: "Audit Logs" });
  await waitFor(() => {
    expect(historyQueries).toContainEqual({ type: "remote_device", deviceId });
  });
});

test("opening Terminal from Computers targets the selected computer without leaving the chat", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  mockResourceDirectory();
  mockResourceHost();
  context.mocks.api(nodeTunnelContract.connectV3, ({ body, respond }) => {
    return body.deviceId === deviceId
      ? respond(403, {
          error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED", message: "Denied" },
        })
      : respond(409, { error: { code: "HOST_OFFLINE", message: "Offline" } });
  });
  const path = "/chats/" + context.resourceId;
  await setupPage({
    context,
    path,
  });
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", "Terminal"));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByText("Access denied.");
  expect(location.pathname).toBe(path);
});

test("opening a node from Computers keeps the current chat and opens its Dashboard", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  mockResourceDevice();
  mockResourceHost();
  const path = `/chats/${context.resourceId}`;
  await setupPage({
    context,
    path,
  });
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", /Build Mac.*Online/));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByTitle("macOS · office");
  expect(location.pathname).toBe(path);
  click(await findFastControl("button", "Close", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
});

test("an offline node sidebar renders the offline illustration and automatic reconnect guidance", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  mockResourceDevice();
  const offline = mockResourceHost();
  const path = `/chats/${context.resourceId}`;
  await setupPage({
    context,
    path,
  });
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", /Build Mac.*Online/));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await within(panel).findByTitle("macOS · office");
  offline();
  await within(panel).findByText("Offline");
  expect(
    within(panel).getByText(
      "Check that the device is awake, connected to the internet and running Okou. If the device is updating, it will come back online automatically in a few minutes.",
    ),
  ).toBeInTheDocument();
  expect(within(panel).getByRole("presentation")).toHaveAttribute(
    "src",
    productIllustration("device-offline", "light").src,
  );
});

test("the device tabs show owner sharing scopes and reveal shared search results", async () => {
  function device(displayName: string): RemoteDeviceWireItem {
    const id = crypto.randomUUID();
    return {
      id,
      displayName,
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [
        {
          id,
          displayName,
          kind: "desktop",
          lastSeenAt: null,
        },
      ],
    };
  }
  const devices: RemoteDeviceWireItem[] = [
    { ...device("Work laptop"), sharing: { scope: "private" } },
    { ...device("Office server"), sharing: { scope: "organization" } },
    {
      ...device("Build node"),
      sharing: { scope: "members", userIds: ["member"] },
    },
    { ...device("Studio Mac"), sharedWithMe: true },
  ];
  mockDeviceDirectory(context, () => {
    return { devices };
  });
  await setupPage({
    context,
    path: "/computers",
  });
  const mine = await findFastControl("tab", /My devices\s*3/);
  expect(mine).toHaveAttribute("aria-selected", "true");
  const panel = within(screen.getByRole("tabpanel", { name: /My devices/ }));
  expect(
    panel.getByLabelText("Work laptop · Sharing scope · Only me"),
  ).toBeInTheDocument();
  expect(
    panel.getByLabelText("Office server · Sharing scope · Entire organization"),
  ).toBeInTheDocument();
  expect(
    panel.getByLabelText("Build node · Sharing scope · Specific members"),
  ).toBeInTheDocument();
  const sharedName = /Shared with me\s*1/;
  click(await findFastControl("tab", sharedName));
  await screen.findByText("Studio Mac");
  expect(screen.queryByText("Work laptop")).toBeNull();
  click(mine);
  await screen.findByText("Work laptop");
  fireEvent.input(screen.getByRole("textbox", { name: "Search devices" }), {
    target: { value: "Studio" },
  });
  await waitFor(() => {
    expect(screen.getByText("Studio Mac")).toBeInTheDocument();
    expect(queryFastControl("tab", sharedName)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
});

test("An empty Devices page has one connection action that opens the install dialog", async () => {
  mockDeviceDirectory(context, () => {
    return { devices: [] };
  });
  await setupPage({
    context,
    path: "/computers",
  });
  await screen.findByRole("heading", { name: "Connect your first device" });
  expect(screen.getAllByText("Connect device")).toHaveLength(1);
  click(await findFastControl("button", "Connect device"));
  await expect(
    screen.findByRole("dialog", { name: "Connect device" }),
  ).resolves.toBeInTheDocument();
});

function mockPersonalComputerUsage() {
  const chat = mockChatLifecycle(context, {
    threadId: context.resourceId,
    threadTitle: "Review launch notes",
    activeRunIds: [runId],
  });
  context.mocks.api(runsQueueContract.getQueue, ({ respond }) => {
    return respond(200, {
      concurrency: {
        tier: "team",
        limit: 10,
        active: 3,
        available: 7,
        memberUsage: [
          { userId: "test-user-123", displayName: "Alex", active: 2 },
          { userId: "peer", displayName: "Jules", active: 1 },
        ],
      },
      runningTasks: [],
    });
  });
  return chat;
}

test("Devices keeps the device route and opens a matching device without showing workspace usage", async () => {
  mockResourceDevice();
  mockResourceHost();
  await setupPage({
    context,
    path: "/computers",
  });
  await screen.findByRole("heading", { name: "Remote devices" });
  await expect(findFastControl("link", "Devices")).resolves.toHaveAttribute(
    "href",
    "/computers",
  );
  await findFastControl("button", "Connect device");
  fireEvent.input(screen.getByRole("textbox", { name: "Search devices" }), {
    target: { value: "Build" },
  });
  await waitFor(() => {
    expect(new URLSearchParams(location.search).get("keywords")).toBe("Build");
  });
  click(await findFastControl("link", /Build Mac.*Online/));
  await screen.findByRole("region", { name: "Build Mac" });
  expect(location.pathname).toBe("/computers");
  expect(new URLSearchParams(location.search).get("keywords")).toBe("Build");
  expect(screen.queryByText("My active chats")).toBeNull();
});

test("Mobile Devices keeps the current tab and a single connection action above the device list", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(display-mode: standalone)";
  });
  mockResourceDevice();
  mockResourceHost();
  await setupPage({
    context,
    path: "/computers",
  });
  const tabs = await screen.findByRole("navigation", {
    name: "Main navigation",
  });
  await expect(
    findFastControl("link", "Devices", tabs),
  ).resolves.toHaveAttribute("aria-current", "page");
  await findFastControl("link", /Build Mac.*Online/);
  expect(screen.getAllByText("Connect device")).toHaveLength(1);
  click(await findFastControl("button", "Connect device"));
  await expect(
    screen.findByRole("dialog", { name: "Connect device" }),
  ).resolves.toBeInTheDocument();
});

test("Workspace Computers shows personal chats separately from the workspace counts and opens a chat", async () => {
  context.mocks.data.org({ role: "admin" });
  mockPersonalComputerUsage();
  await setupPage({
    context,
    path: "/computers?settings=general",
  });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("button", "Computers", settings));
  const view = within(settings);
  await view.findByText("3 of 10 in use");
  expect(new URLSearchParams(location.search).get("settings")).toBe(
    "computers",
  );
  const counts = view.getByText("Available").closest('[role="status"]');
  expect(counts).toHaveTextContent(/You2/);
  expect(counts).toHaveTextContent(/Other members1/);
  expect(counts).toHaveTextContent(/Available7/);
  expect(view.queryByText("Jules")).toBeNull();
  await view.findByRole("heading", { name: "My active chats 1" });
  expect(view.getByText(/Only recent active chats/)).toBeInTheDocument();
  click(await findFastControl("link", "Review launch notes", settings));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + context.resourceId);
    expect(screen.queryByRole("dialog", { name: "Settings" })).toBeNull();
  });
  expect(new URLSearchParams(location.search).has("settings")).toBeFalsy();
});

test("A member can open a personal active chat from usage without seeing billing actions or other names", async () => {
  context.mocks.data.org({ role: "member" });
  mockPersonalComputerUsage();
  await setupPage({
    context,
    path: "/?pnl_type=queue",
  });
  const drawer = await screen.findByRole("complementary", {
    name: "Okou Computers",
  });
  const view = within(drawer);
  await view.findByText("3 of 10 in use");
  expect(view.queryByText("Manage computers")).toBeNull();
  expect(view.queryByText("Add cloud computers")).toBeNull();
  expect(view.queryByText("Jules")).toBeNull();
  click(await findFastControl("link", "Review launch notes", drawer));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + context.resourceId);
    expect(new URLSearchParams(location.search).has("pnl_type")).toBeFalsy();
  });
});

test("Completing a chat updates the active list while the queue still reports occupied slots", async () => {
  const chat = mockPersonalComputerUsage();
  await setupPage({ context, path: "/?pnl_type=queue" });
  const drawer = await screen.findByRole("complementary", {
    name: "Okou Computers",
  });
  const view = within(drawer);
  await view.findByRole("heading", { name: "My active chats 1" });
  await view.findByText("3 of 10 in use");
  chat.completeRun();
  await view.findByRole("heading", { name: "My active chats 0" });
  expect(view.getByText("3 of 10 in use")).toBeInTheDocument();
  expect(
    view.getByText(/Only recent active chats appear here/),
  ).toBeInTheDocument();
});

test("The Devices link opens the device directory", async () => {
  await setupPage({
    context,
    path: "/connectors",
  });
  await findFastControl("radio", "Discover");

  await expect(findFastControl("link", "Devices")).resolves.toHaveAttribute(
    "href",
    "/computers",
  );
});

async function openComputerChat() {
  const expiresAt = new Date(now() + 3_600_000).toISOString();
  const extended = new Date(now() + 24 * 3_600_000).toISOString();
  let device: RemoteDeviceWireItem = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: true,
    accessExpiresAt: expiresAt,
    services: [{ service: "exec", action: "allow", expiresAt }],
    connections: [
      {
        id: deviceId,
        displayName: "Build Mac",
        kind: "desktop",
        lastSeenAt: null,
      },
    ],
  };
  mockDeviceDirectory(context, () => {
    return { devices: [device] };
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, params, respond }) => {
      if (
        params.deviceId === deviceId &&
        body.service === "control" &&
        body.action === "allow" &&
        body.expiresIn === "24h"
      ) {
        device = {
          ...device,
          accessExpiresAt: extended,
          services: [{ service: "exec", action: "allow", expiresAt: extended }],
        };
      }
      return respond(204);
    },
  );
  mockResourceHost();
  await setupPage({
    context,
    path: "/computers",
  });
  await screen.findByText("Build Mac");
  const newChat = await findFastControl("button", "New chat");
  expect(newChat).toHaveTextContent(/^$/);
  click(newChat);
  const dialog = await screen.findByRole("dialog", { name: "New chat" });
  return { dialog };
}

test("starting a computer chat seeds a removable reference and shows its remaining access time", async () => {
  const { dialog } = await openComputerChat();
  await within(dialog).findByText("1 hour", { exact: false });
  const user = userEvent.setup({ delay: null });
  const editor = await within(dialog).findByRole("textbox", {
    name: "Message",
  });
  await user.click(editor);
  const selection = document.getSelection();
  selection?.selectAllChildren(editor);
  selection?.collapseToEnd();
  await user.paste("Inspect disk space");
  const extend = await findFastControl("button", "Extend access", dialog);
  await user.click(extend);
  await user.click(await screen.findByText("Allow for 24 hours"));
  await within(dialog).findByText("24 hours", { exact: false });
  await waitFor(() => {
    expect(extend).toHaveFocus();
  });
  expect(editor).toHaveTextContent("Inspect disk space");
  const chip = await findFastControl("button", "Build Mac", dialog);
  click(chip);
  click(await screen.findByText("Remove reference"));
  await waitFor(() => {
    expect(chip).not.toBeInTheDocument();
  });
  expect(within(dialog).queryByText("Extend access")).toBeNull();
});

test("sending from Computers opens the new thread without clearing the workspace draft", async () => {
  const saved: unknown[] = [];
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    saved.push(body);
    return respond(200, nextDraftReceipt(body.sync, body.sent));
  });
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    onSendRequest(body) {
      sent.resolve(body);
    },
  });
  const { dialog } = await openComputerChat();
  const user = userEvent.setup({ delay: null });
  const editor = await within(dialog).findByRole("textbox", {
    name: "Message",
  });
  expect(editor.querySelector("[data-computer-task-hint]")).toHaveAttribute(
    "data-computer-task-hint",
    "What should I do on this device?",
  );
  await expect(
    findFastControl("button", "Send", dialog),
  ).resolves.toBeDisabled();
  await user.click(editor);
  const selection = document.getSelection();
  selection?.selectAllChildren(editor);
  selection?.collapseToEnd();
  fireEvent(document, new Event("selectionchange"));
  await user.paste("Check disk space");
  await waitFor(() => {
    expect(editor).toHaveTextContent("Check disk space");
  });
  click(await findFastControl("button", "Send", dialog));
  await expect(sent.promise).resolves.toMatchObject({
    userMessage: {
      parts: [
        { type: "remote_device", deviceId, nameSnapshot: "Build Mac" },
        { type: "text", text: expect.stringContaining("Check disk space") },
      ],
    },
  });
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/chats\//);
  });
  expect(saved).toStrictEqual([]);
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findFastControl("button", "Build Mac"));
  await screen.findByText("Agent access");
  expect(screen.queryByText("Remove reference")).toBeNull();
});

async function openSavedComputerReference(
  access: Pick<RemoteDeviceWireItem, "services" | "resourcePolicy"> = {},
  chromeEnabled = false,
) {
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          ...access,
          software: {
            product: "desktop",
            version: "1.0.0",
            supportsRemoteUpdate: true,
          },
          connections: [
            {
              id: deviceId,
              displayName: "Build Mac",
              kind: "desktop",
              lastSeenAt: null,
            },
          ],
        },
      ],
    };
  });
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: {
        version: 1 as const,
        parts: [
          {
            type: "text" as const,
            text: "@Build Mac",
            remoteDeviceId: deviceId,
          },
          { type: "text" as const, text: " compare with @Build Mac" },
        ],
      },
      draftAttachments: null,
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.OkouChromeExtension]: chromeEnabled,
    },
  });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  click(await findFastControl("button", "Build Mac", editor));
  return editor;
}

function openChromeReference() {
  return openSavedComputerReference(
    {
      services: [
        { service: "exec", action: "allow", expiresAt: null },
        { service: "fs", action: "allow", expiresAt: null },
        { service: "desktop", action: "allow", expiresAt: null },
        { service: "forward", action: "ask", expiresAt: null },
      ],
      resourcePolicy: { action: "allow", expiresAt: null },
    },
    true,
  );
}

async function startProfileDiscovery(phase: "handshake" | "read") {
  const { reports } = context.mocks.sentry();
  initSentry();
  const node = mockTunnelNode(context, {
    nodeId: deviceId,
    chromeProfiles() {
      return [
        { profileId: "11223300-0000-4000-8000-000000000001", name: "Work" },
      ];
    },
    fs: () => {
      throw new Error("Unexpected filesystem access");
    },
  });
  const pending =
    phase === "handshake"
      ? node.withholdNextWelcome()
      : node.withholdNextProfileList();
  await openChromeReference();
  click(await screen.findByText("Chrome profiles"));
  await pending;
  expect(node.activeConnections()).toBe(1);
  return { node, reports };
}

test.each([
  ["navigation", "handshake"],
  ["navigation", "read"],
  ["reload", "handshake"],
  ["reload", "read"],
] as const)(
  "route %s releases Chrome profile discovery during a pending %s",
  async (action, phase) => {
    const { node, reports } = await startProfileDiscovery(phase);
    if (action === "navigation") {
      click(await findFastControl("link", "Artifacts"));
      await screen.findByRole("searchbox", { name: "Search artifacts" });
      click(await findFastControl("link", "Okou"));
    } else {
      window.dispatchEvent(new PopStateEvent("popstate"));
    }
    await waitFor(() => {
      expect(node.activeConnections()).toBe(0);
    });
    const editor = await screen.findByRole("textbox", { name: "Message" });
    click(await findFastControl("button", "Build Mac", editor));
    click(await screen.findByText("Chrome profiles"));
    await screen.findByText("112233");
    expect(node.activeConnections()).toBe(0);
    expect(reports).toStrictEqual([]);
  },
);

test.each(["handshake", "read"] as const)(
  "a peer disconnect during Chrome profile %s is reported on the active page",
  async (phase) => {
    const { node, reports } = await startProfileDiscovery(phase);
    node.crash();
    await screen.findByText(
      "Connect a Chrome profile in Okou Desktop and try again.",
    );
    expect(node.activeConnections()).toBe(0);
    expect(reports).toMatchObject([
      {
        type: "exception",
        error:
          phase === "handshake"
            ? { code: "handshake_closed" }
            : { message: "Node offline" },
      },
    ]);
  },
);

test("Chrome profile discovery can be retried after connecting a profile", async () => {
  let available = false;
  mockTunnelNode(context, {
    nodeId: deviceId,
    chromeProfiles() {
      return available
        ? [{ profileId: "11223300-0000-4000-8000-000000000001", name: "Work" }]
        : [];
    },
    fs: () => {
      throw new Error("Unexpected filesystem access");
    },
  });
  await openChromeReference();
  const discover = await screen.findByText("Chrome profiles");
  click(discover);
  await expect(
    screen.findByText(
      "Connect a Chrome profile in Okou Desktop and try again.",
    ),
  ).resolves.toBeInTheDocument();

  available = true;
  click(screen.getByText("Chrome profiles"));
  await expect(screen.findByText("112233")).resolves.toBeInTheDocument();
});

test("a computer reference sends both selected Chrome profiles even with identical names", async () => {
  const profiles = [
    { profileId: "11223300-0000-4000-8000-000000000001", name: "Work" },
    { profileId: "44556600-0000-4000-8000-000000000002", name: "Work" },
  ];
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    onSendRequest(body) {
      sent.resolve(body);
    },
  });
  mockTunnelNode(context, {
    nodeId: deviceId,
    chromeProfiles() {
      return profiles;
    },
    fs: () => {
      throw new Error("Unexpected filesystem access");
    },
  });
  const editor = await openChromeReference();
  const user = userEvent.setup({ delay: null });
  await user.click(await screen.findByText("Chrome profiles"));
  await user.click(await screen.findByText("112233"));
  await user.click(await screen.findByText("445566"));
  await user.click(await screen.findByText("Apply selection"));
  await waitFor(() => {
    expect(editor).toHaveTextContent("112233");
    expect(editor).toHaveTextContent("445566");
  });
  click(await findFastControl("button", "Send"));
  await expect(sent.promise).resolves.toMatchObject({
    userMessage: {
      parts: [
        { type: "remote_device", deviceId, chromeProfiles: profiles },
        { type: "text", text: expect.stringContaining("compare with") },
      ],
    },
  });
});

test("a composer reference grants Control directly without changing an active Network grant", async () => {
  const changes: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      changes.push(body);
      return respond(204);
    },
  );
  const editor = await openSavedComputerReference({
    services: [
      { service: "exec", action: "ask", expiresAt: null },
      { service: "fs", action: "ask", expiresAt: null },
      { service: "desktop", action: "ask", expiresAt: null },
      { service: "forward", action: "allow", expiresAt: null },
    ],
    resourcePolicy: { action: "ask", expiresAt: null },
  });
  const user = userEvent.setup();
  const menu = within(await screen.findByRole("dialog"));
  expect(menu.getByText("Agent access")).toBeInTheDocument();
  expect(menu.queryByText("Network")).not.toBeInTheDocument();
  await user.click(await menu.findByText("Allow for 1 hour"));
  await waitFor(() => {
    expect(changes).toStrictEqual([
      { service: "control", action: "allow", expiresIn: "1h" },
    ]);
  });
  expect(editor).toHaveTextContent("compare with @Build Mac");
});

test("a saved computer reference reopens as a chip and plain text stays literal", async () => {
  const editor = await openSavedComputerReference();
  click(await screen.findByText("Remove reference"));
  await waitFor(() => {
    expect(editor).toHaveTextContent(/^compare with @Build Mac$/);
  });
});

test("an Android phone participates in the Computers panel and inline mentions without opening a browser dashboard", async () => {
  const changes: unknown[] = [];
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Pixel",
          accessAllowed: false,
          accessExpiresAt: null,
          supportsTunnelV3: true,
          serviceSessions: true,
          services: [
            { service: "exec", action: "ask", expiresAt: null },
            { service: "fs", action: "ask", expiresAt: null },
            { service: "forward", action: "ask", expiresAt: null },
          ],
          connections: [
            {
              id: deviceId,
              displayName: "Pixel",
              kind: "android",
              lastSeenAt: null,
            },
          ],
        },
      ],
    };
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, respond }) => {
      changes.push(body);
      return respond(204);
    },
  );
  mockResourceHost();
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });

  // Chat Computers panel includes Pixel with permission controls and no dashboard button.
  click(await findFastControl("button", "Remote devices"));
  await screen.findByText("Pixel");
  expect(queryFastControl("button", /Pixel.*Online/)).toBeNull();
  expect(queryFastControl("button", "Terminal")).toBeNull();
  expect(queryFastControl("button", "Desktop")).toBeNull();
  const user = userEvent.setup({ delay: null });
  await user.click(screen.getByLabelText("Manage Pixel permissions"));
  await user.click(await findFastControl("menuitem", "Allow for 1 hour"));
  await waitFor(() => {
    expect(changes).toStrictEqual([
      { service: "control", action: "allow", expiresIn: "1h" },
    ]);
  });

  // Mentioning @Pixel inserts an inline chip whose menu omits dashboard and Chrome profiles.
  const editor = await screen.findByRole("textbox", { name: "Message" });
  await user.click(editor);
  await user.type(editor, "@Pix");
  const suggestions = await screen.findByTestId("chat-thread-suggestion-menu");
  click(await within(suggestions).findByText("Pixel"));
  click(await findFastControl("button", "Pixel", editor));
  const dialog = await screen.findByRole("dialog");
  const menu = within(dialog);
  expect(menu.getByText("Agent access")).toBeInTheDocument();
  expect(menu.getByText("Remove reference")).toBeInTheDocument();
  expect(queryFastControl("button", /Pixel/, dialog)).toBeNull();
  expect(menu.queryByText("Chrome profiles")).toBeNull();
});

test("computer presence updates live from Ably without per-host HTTP reads and rebinds on endpoint change", async () => {
  const clientId = "test-user-123";
  let channelName = `computer-use-host:${clientId}:org:${deviceId}:ep1`;
  let presence: { channelName: string; clientId: string } | null = {
    channelName,
    clientId,
  };
  let hostReads = 0;
  context.mocks.api(computerUseHostsContract.get, ({ respond }) => {
    hostReads++;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Unexpected legacy host read" },
    });
  });
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          ownerAccess: true,
          supportsResources: true,
          serviceSessions: true,
          supportsTunnelV3: true,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [],
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Build Mac",
              supportsTerminal: true,
              supportsRemoteDesktop: true,
              lastSeenAt: "2026-03-20T12:00:00.000Z",
              presence,
            },
          ],
        },
      ],
    };
  });

  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await findFastControl("link", /Build Mac.*Online/);
  expect(hostReads).toBe(0);

  context.mocks.ably.setPresenceMembers(channelName, []);
  await findFastControl("button", /Build Mac.*Offline/);

  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  await findFastControl("link", /Build Mac.*Online/);

  // Endpoint rotation rebinds to the new Ably presence channel.
  channelName = `computer-use-host:${clientId}:org:${deviceId}:ep2`;
  presence = { channelName, clientId };
  context.mocks.ably.setPresenceMembers(channelName, []);
  context.mocks.ably.trigger("computerUseHostsChanged");
  await findFastControl("button", /Build Mac.*Offline/);

  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  await findFastControl("link", /Build Mac.*Online/);

  // A null presence target reports offline immediately without HTTP fallback.
  presence = null;
  context.mocks.ably.trigger("computerUseHostsChanged");
  await findFastControl("button", /Build Mac.*Offline/);
  expect(hostReads).toBe(0);
});

test("device sidebar renders cached owned rows in final single-line layout while shared devices load independently", async () => {
  const firstId = crypto.randomUUID();
  const secondId = crypto.randomUUID();
  const sharedId = crypto.randomUUID();
  const syncGate = context.mocks.deferred<void>();
  const sharedGate = context.mocks.deferred<void>();
  let holdNextSync = false;
  let holdShared = false;
  const first = createTestRuntime(context, { preserveStorageOnDispose: true });

  context.mocks.api(
    remoteDeviceSyncContract.read,
    async ({ query, respond }) => {
      if (holdNextSync) {
        await syncGate.promise;
      }
      return respond(200, {
        userId: "test-user-123",
        orgId: "org_default",
        throughSeq: 1,
        reset: query.since === undefined,
        more: false,
        deletes: [],
        upserts:
          query.since === undefined
            ? [
                {
                  id: secondId,
                  displayName: "Beta Mac",
                  hostKind: "desktop",
                  appVersion: "2.0.0",
                  osVersion: "macOS 26.6.2 (Build 25G83)",
                  supportedCapabilities: [],
                },
                {
                  id: firstId,
                  displayName: "Alpha Node",
                  hostKind: "standalone",
                  appVersion: "2.0.0",
                  osVersion: "Linux 7.0.0",
                  supportedCapabilities: ["node.team.v1"],
                  sharing: { scope: "organization" },
                },
              ]
            : [],
        live: {
          owned: [
            {
              id: firstId,
              ownerAccess: true,
              accessAllowed: false,
              accessExpiresAt: null,
              sharing: { scope: "organization" },
              connections: [
                {
                  id: firstId,
                  kind: "standalone",
                  lastSeenAt: "2026-03-20T12:00:00.000Z",
                  presence: null,
                },
              ],
            },
            {
              id: secondId,
              ownerAccess: true,
              accessAllowed: false,
              accessExpiresAt: null,
              connections: [
                {
                  id: secondId,
                  kind: "desktop",
                  lastSeenAt: "2026-03-20T12:00:00.000Z",
                  presence: null,
                },
              ],
            },
          ],
          shared: [],
        },
      });
    },
  );
  context.mocks.api(remoteDevicesContract.shared, async ({ respond }) => {
    if (holdShared) {
      await sharedGate.promise;
    }
    return respond(200, {
      devices: [
        {
          id: sharedId,
          displayName: "Shared Studio",
          sharedWithMe: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: sharedId,
              kind: "standalone",
              displayName: "Shared Studio",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });

  await setupPage({
    context: first,
    path: "/?sb_type=devices",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  await findFastControl("button", /Alpha Node/);
  first.dispose();
  cleanup();

  holdNextSync = true;
  holdShared = true;
  await setupPage({
    context,
    path: "/?sb_type=devices",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  // Before live sync resolves, cached owned devices render directly as single-line
  // DirectoryRow buttons in final name order without the legacy osVersion card.
  const alphaBtn = await findFastControl("button", /Alpha Node/);
  const betaBtn = await findFastControl("button", /Beta Mac/);
  expect(
    alphaBtn.compareDocumentPosition(betaBtn) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(screen.queryByText(/Build 25G83/)).not.toBeInTheDocument();
  expect(screen.queryByText("Shared Studio")).not.toBeInTheDocument();

  // Resolving owned sync keeps the same DOM row buttons and order intact.
  syncGate.resolve();
  await waitFor(() => {
    expect(
      screen.getByLabelText("More options for Alpha Node"),
    ).toBeInTheDocument();
  });
  expect(screen.queryByText("Shared Studio")).not.toBeInTheDocument();

  // Resolving shared devices appends the independent Shared with me section.
  sharedGate.resolve();
  await findFastControl("button", /Shared Studio/);
});

test("device presence subscribes only while the device sidebar is open", async () => {
  const clientId = "test-user-123";
  const channelName = `computer-use-host:${clientId}:org:${deviceId}:ep-sidebar`;
  context.mocks.ably.setPresenceMembers(channelName, [clientId]);
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Sidebar Mac",
          ownerAccess: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Sidebar Mac",
              lastSeenAt: "2026-03-20T12:00:00.000Z",
              presence: { channelName, clientId },
            },
          ],
        },
      ],
    };
  });

  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  // Opening Chats with no device panel creates zero device presence subscriptions.
  expect(context.mocks.ably.presenceListeners(channelName)).toBe(0);

  // Switching to Devices subscribes; switching back to Chats releases immediately.
  click(await findFastControl("button", "Device"));
  const row = await findFastControl("button", /Sidebar Mac/);
  await waitFor(() => {
    expect(row).toHaveAccessibleDescription("Online");
    expect(context.mocks.ably.presenceListeners(channelName)).toBe(1);
  });

  click(await findFastControl("button", "Connector"));
  await waitFor(() => {
    expect(context.mocks.ably.presenceListeners(channelName)).toBe(0);
  });
});
