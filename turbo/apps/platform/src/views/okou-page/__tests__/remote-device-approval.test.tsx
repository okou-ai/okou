// @vitest-environment-options {"url":"https://app.okou.ai"}
import {
  chatEventsContract,
  type ChatEventSendBody,
} from "@okouai/api-contracts/contracts/chat-event-send";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import cardStyles from "./remote-device-approval-fixture.css?inline";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { promptEvent, publishRunUpdate } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { mockTunnelNode } from "../../../__tests__/node-tunnel-fixture.ts";
import {
  computerUseHostsContract,
  computerUseHostSchema,
  type ComputerUseHost,
} from "@okouai/api-contracts/contracts/computer-use";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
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

function authorizationLink(
  actionId: string,
  reason = "Read the build log.",
  callbackPrompt?: string,
) {
  const url = new URL(`http://localhost/chats/${context.resourceId}`);
  url.searchParams.set("remoteConnectionApproval", deviceId);
  url.searchParams.set("reason", reason);
  url.searchParams.set("actionId", actionId);
  if (callbackPrompt !== undefined) {
    url.searchParams.set("callbackPrompt", callbackPrompt);
  }
  return url.href;
}

test("the reply carries only missing device requests and keeps each one actionable", async () => {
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
  const first = authorizationLink("a0000000-0000-4000-8000-000000000002");
  const second = authorizationLink(
    "a0000000-0000-4000-8000-000000000003",
    "Check the desktop.",
  );
  const callback = `${second}&threadId=${context.resourceId}&callbackPrompt=`;
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      `Checking the device.\n\n${first}`,
      `${first}\n\n${callback}Resum`,
      `Waiting for approval.\n\n${callback}Resume`,
    ].map((content, index) => {
      return {
        id: `request-${index}`,
        role: "assistant" as const,
        content,
        runId,
        seqId: index + 1,
        createdAt: `2026-11-26T06:00:0${index}Z`,
      };
    }),
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  await screen.findByText("Waiting for approval.");
  await screen.findByText("Read the build log.");
  const cards = screen.getAllByTestId("remote-device-approval-card");
  expect(cards).toHaveLength(2);
  expect(within(cards[0]!).getByText("Check the desktop.")).toBeVisible();
  expect(within(cards[1]!).getByText("Read the build log.")).toBeVisible();
  click(await findFastControl("button", "Cancel", cards[1]!));
  expect(screen.getByTestId("remote-device-approval-card")).toBe(cards[0]);
});

test("a device request keeps its scope visible and reveals the full multiline reason on hover", async () => {
  const user = userEvent.setup();
  const reason =
    "Read the build log and check the failed steps in the release directory.\nLeave the build settings unchanged.";
  const link = new URL(authorizationLink(crypto.randomUUID(), reason));
  link.searchParams.set("remoteService", "exec");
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
          services: [{ service: "exec", action: "ask", expiresAt: null }],
        },
      ],
    });
  });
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
  const title = "Allow access to Build Mac?";
  await within(card).findByText(title);
  const css = document.createElement("style");
  css.textContent = cardStyles;
  document.head.append(css);
  context.signal.addEventListener(
    "abort",
    () => {
      css.remove();
    },
    { once: true },
  );
  const summary = within(card).getByText(/Read the build log/);
  expect(getComputedStyle(summary).whiteSpace).toBe("nowrap");
  expect(getComputedStyle(summary).textOverflow).toBe("ellipsis");
  await user.hover(summary);
  const preview = await screen.findByRole("dialog", {
    name: "Reason for access",
  });
  expect(within(card).getByText("Run commands")).toBeVisible();
  expect(preview).toHaveTextContent("Run commands");
  expect(preview.textContent).toContain(reason);
  await user.keyboard("{Escape}");
  expect(preview).not.toBeInTheDocument();
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
});

test("cancelling one device request leaves its policy alone and a later card approves the exact device", async () => {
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
    remoteDevicesContract.approveConnection,
    ({ params, body, respond }) => {
      approvals.push({ threadId: params.threadId, body });
      device.accessAllowed = true;
      device.accessExpiresAt = new Date(now() + 3_600_000).toISOString();
      return respond(200, { ...device });
    },
  );
  const first = authorizationLink("a0000000-0000-4000-8000-000000000002");
  const actionId = "a0000000-0000-4000-8000-000000000003";
  const second = authorizationLink(
    actionId,
    "Check the deployment.",
    "Resume + report",
  );
  const continuations: unknown[] = [];
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      continuations.push(body);
    },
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
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const challenge = createDeferredPromise<void>(context.signal);
  verifySession.mockImplementationOnce(() => {
    return challenge.promise;
  });
  click(await findFastControl("button", "Allow for 1 hour", secondCard!));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  expect(approvals).toStrictEqual([]);
  challenge.resolve(undefined);
  await within(secondCard!).findByText("Device access granted");
  await waitFor(() => {
    expect(continuations).toMatchObject([
      {
        threadId: context.resourceId,
        prompt: "Resume + report",
        clientEventId: actionId,
      },
    ]);
  });
  expect(approvals).toStrictEqual([
    { threadId: context.resourceId, body: { deviceId } },
  ]);
});

test("dismissing identity verification keeps the device request open without an error", async () => {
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
    remoteDevicesContract.approveConnection,
    ({ params, body, respond }) => {
      approvals.push({ threadId: params.threadId, body });
      device.accessAllowed = true;
      device.accessExpiresAt = new Date(now() + 3_600_000).toISOString();
      return respond(200, { ...device });
    },
  );
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: authorizationLink("a0000000-0000-4000-8000-000000000004"),
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  await waitFor(() => {
    expect(
      queryFastControl("button", "Allow for 1 hour", card),
    ).not.toBeDisabled();
  });
  expect(
    within(card).queryByText("Could not save the device change."),
  ).not.toBeInTheDocument();
  expect(approvals).toStrictEqual([]);

  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Device access granted");
  expect(approvals).toStrictEqual([
    { threadId: context.resourceId, body: { deviceId } },
  ]);
});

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
  await screen.findByText("No remote devices yet.");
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
  await screen.findByText("No remote devices yet.");
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("computerUseHostsChanged"),
    ).toBeTruthy();
  });
  paired = true;
  context.mocks.ably.trigger("computerUseHostsChanged");
  await screen.findByText("Studio Mac");
});

test.each(["remoteService", "remoteConnectionApproval"])(
  "rejects an ambiguous computer link with repeated %s",
  async (name) => {
    installMessageExperienceChat({
      threadId: context.resourceId,
      chatEvents: [],
    });
    const url = new URL(authorizationLink(crypto.randomUUID()));
    url.searchParams.set("remoteService", "control");
    url.searchParams.append(
      name,
      name === "remoteService" ? "network" : crypto.randomUUID(),
    );
    await setupPage({ context, path: url.pathname + url.search });
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText(
      "This permission link is invalid or unavailable.",
    );
    expect(queryFastControl("button", "Allow for 1 hour", dialog)).toBeNull();
  },
);

test("a remote callback cannot target another chat or use ambiguous thread claims", async () => {
  const otherThread = crypto.randomUUID();
  const link = authorizationLink(crypto.randomUUID(), "Read logs.", "Resume");
  const invalid = [
    link.replace(context.resourceId, otherThread),
    `${link}&threadId=${otherThread}`,
    `${link}&threadId=${context.resourceId}&threadId=${otherThread}`,
    authorizationLink(crypto.randomUUID(), "Read logs.", " "),
  ];
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "invalid-requests",
        role: "assistant",
        content: invalid.join("\n\n"),
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  await expect(
    screen.findAllByText("Action unavailable"),
  ).resolves.toHaveLength(invalid.length);
  expect(screen.queryByTestId("remote-device-approval-card")).toBeNull();
});

test("the exact approval link opens an owner confirmation without a transcript card", async () => {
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
    authorizationLink(
      "a0000000-0000-4000-8000-000000000004",
      "Read the build log.",
      "Resume after approval",
    ),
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
              supportsRemoteDesktop: true,
              displayName: "Desktop",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
  const attempts: string[] = [];
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond, body }) => {
    attempts.push(body.connectionId);
    if (attempts.length === 3) {
      return respond(503, {
        error: { code: "IROH_RELAY_UNAVAILABLE", message: "Relay unavailable" },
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
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", "Desktop"));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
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

test("a temporary grant expires while the chat device panel is open", async () => {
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
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", "Build Mac"));
  await screen.findByRole("combobox", { name: /Build Mac access, Allow/ });

  mockNow(expiresAt, context.signal);

  await expect(
    screen.findByRole("combobox", { name: /Build Mac access, Deny/ }),
  ).resolves.toBeVisible();
});

test("approval card reflects live device access on load and reloads on remoteDevicesChanged", async () => {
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
  await within(card).findByText(
    network
      ? "Network · Allow access to Build Mac?"
      : "Allow access to Build Mac?",
  );
  await within(card).findByText(
    network
      ? /Forward any reachable TCP port/
      : /Run commands · Access files · Remote desktop · Resources/,
  );
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Device access granted");
  expect(within(card).getByText("Build Mac")).toBeVisible();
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
  await screen.findByText("Specific members");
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
  click(await findFastControl("tab", /Devices shared with me/));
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

function mockResourceDirectory() {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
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
              supportsTerminal: true,
              supportsRemoteDesktop: true,
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
}

function mockResourceDevice(direct = false) {
  mockResourceDirectory();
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
  mockTunnelNode(context, {
    nodeId: deviceId,
    direct,
    resources: [{ ...sample, cpuIdle: 83, tx: 100, rx: 5 }],
    fs: () => {
      throw new Error("Unexpected filesystem request");
    },
  });
}

function mockResourceHost() {
  const date = new Date(now()).toISOString();
  const host = computerUseHostSchema.parse({
    id: deviceId,
    displayName: "Build Mac",
    status: "online",
    lastSeenAt: date,
    createdAt: date,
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
  return () => {
    current = { ...host, status: "offline" };
    context.mocks.ably.trigger("computerUseHostsChanged");
  };
}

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
  expect(details.getByText("12 × CPU · Load 1.0")).toBeInTheDocument();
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

  await user.click(await findFastControl("button", "Disconnect"));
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
  await user.click(await findFastControl("button", "Disconnect"));
  await user.click(screen.getByLabelText("Manage Build Mac permissions"));
  await findFastControl("menuitem", "Allow for 1 hour");
});

test("opens terminal and desktop beside the directory and returns to the same device list on close", async () => {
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
    });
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
  await user.click(await findFastControl("button", "Disconnect", panel));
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
  await user.click(await findFastControl("button", "Disconnect", desktop));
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
  await user.click(await findFastControl("button", "Disconnect"));
  await waitFor(() => {
    expect(screen.queryByTitle("macOS · office")).toBeNull();
  });
  await user.click(screen.getByLabelText("Manage Build Mac permissions"));
  await findFastControl("menuitem", "Allow for 1 hour");
});

test.each(["Terminal", "Desktop"])(
  "the dashboard shows live resources before %s requests verification",
  async (tab) => {
    mockResourceDevice();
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

    click(await findFastControl("tab", tab));
    await waitFor(() => {
      expect(verifySession).toHaveBeenCalledTimes(1);
    });
    click(await findFastControl("tab", "Dashboard"));
    await screen.findByTitle("macOS · office");
    expect(verifySession).toHaveBeenCalledTimes(1);
  },
);

test("devices only request resource tickets when selected, including when the endpoint is offline", async () => {
  const user = userEvent.setup();
  mockResourceDirectory();
  mockResourceHost();
  const tickets: string[] = [];
  context.mocks.api(nodeTunnelContract.connectV3, ({ body, respond }) => {
    tickets.push(body.connectionId);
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
  const connectionName = hostKind === "android" ? "Pixel 8" : "Linux server";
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
              id: deviceId,
              displayName: connectionName,
              kind: hostKind,
              lastSeenAt: "2026-12-08T14:45:00Z",
            },
          ],
        },
      ],
    });
  });
  await setupPage({
    context,
    path: `/computers?scope=remote-control&remoteDevice=${deviceId}&remoteResource=${linkKind}:${deviceId}`,
  });
  return screen.findByRole("dialog", { name: connectionName });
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
  "closing a phone's %s link returns directly to the directory",
  async (kind) => {
    const detail = await openConnectionDetails("android", kind);
    expect(detail).toHaveTextContent("Pixel · Android phone");
    click(await findFastControl("button", "Close", detail));
    await waitFor(() => {
      expect(location.search).toBe("?scope=remote-control");
      expect(detail).not.toBeInTheDocument();
    });
  },
);

test("Add node provides a direct Mac download and copies the Linux installer verbatim", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  click(await findFastControl("button", "Connect device"));
  const dialog = await screen.findByRole("dialog", { name: "Add node" });
  await expect(
    findFastControl("link", "Download for macOS", dialog),
  ).resolves.toHaveAttribute(
    "href",
    expect.stringContaining("/api/desktop/updates/stable/darwin/arm64/dmg"),
  );
  const command = "curl -fsSL https://node.okou.ai | sh";
  expect(within(dialog).getByText(command)).toBeInTheDocument();
  click(await findFastControl("button", "Copy command", dialog));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([command]);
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

test("a malformed device approval URL explains why access cannot be granted", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  const url = new URL(authorizationLink("bad-id"));
  await setupPage({ context, path: url.pathname + url.search });
  const dialog = await screen.findByRole("dialog");
  expect(
    within(dialog).getByText("This permission link is invalid or unavailable."),
  ).toBeInTheDocument();
});

test("opening Terminal from Computers targets the selected computer without leaving the chat", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  mockResourceDirectory();
  mockResourceHost();
  context.mocks.api(nodeTunnelContract.connectV3, ({ body, respond }) => {
    return body.connectionId === deviceId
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
  click(await findFastControl("button", "Disconnect", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
});

function installControlApproval(prompt?: string) {
  const actionId = crypto.randomUUID();
  const link = new URL(authorizationLink(actionId, "Run the build.", prompt));
  link.searchParams.set("remoteService", "control");
  let granted = false;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services: [
            {
              service: "exec",
              expiresAt: null,
              action: granted ? "allow" : "ask",
            },
          ],
        },
      ],
    });
  });
  const chatEvents: MockChatEventInput[] = [
    {
      id: "approval-message",
      role: "assistant",
      content: link.href,
      runId,
      seqId: 1,
      createdAt: "2026-11-26T06:00:00Z",
    },
  ];
  const sends: unknown[] = [];
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      sends.push(body);
    },
    chatEvents,
  });
  return {
    actionId,
    chatEvents,
    link,
    sends,
    setGranted(value: boolean) {
      granted = value;
    },
  };
}

async function loseApprovalResponse(prompt?: string) {
  const { actionId, setGranted, sends } = installControlApproval(prompt);
  context.mocks.http.put(
    `*/api/remote-devices/${deviceId}/service-access`,
    () => {
      setGranted(true);
      return HttpResponse.error();
    },
  );
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Could not save the device change.");
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Device access granted");
  expect(within(card).queryByRole("alert")).toBeNull();
  return { card, actionId, sends, setGranted };
}

test.each(["inline", "dialog"])(
  "an already granted %s request offers only the outstanding follow-up and tracks its chat receipt",
  async (presentation) => {
    const prompt = "Resume the build";
    const { actionId, link, setGranted, sends, chatEvents } =
      installControlApproval(prompt);
    setGranted(true);
    if (presentation === "dialog") {
      chatEvents.length = 0;
    }
    await setupPage({
      context,
      path:
        presentation === "dialog" ? link.pathname + link.search : link.pathname,
    });
    const card =
      presentation === "dialog"
        ? await screen.findByRole("dialog")
        : await screen.findByTestId("remote-device-approval-card");
    await within(card).findByText("Device access granted");
    await expect(
      findFastControl("button", "Continue task", card),
    ).resolves.toBeEnabled();
    chatEvents.push(
      promptEvent({
        id: actionId,
        seqId: presentation === "dialog" ? 1 : 3,
        text: prompt,
        createdAt: "2026-11-26T06:00:03Z",
      }),
    );
    publishRunUpdate(context.resourceId);
    await screen.findByText(prompt);
    await waitFor(() => {
      expect(queryFastControl("button", "Continue task", card)).toBeNull();
    });
    expect(within(card).getByText("Device access granted")).toBeInTheDocument();
    expect(sends).toStrictEqual([]);
  },
);

test.each(["on load", "on click"])(
  "a server receipt found %s prevents a duplicate follow-up before history catches up",
  async (timing) => {
    const { actionId, setGranted, sends } =
      installControlApproval("Resume the build");
    setGranted(true);
    const lookup = context.mocks.deferred<void>();
    const requested = context.mocks.deferred<void>();
    let recorded = timing === "on load";
    context.mocks.api(
      chatInputStatusContract.get,
      async ({ params, respond }) => {
        expect(params).toMatchObject({
          threadId: context.resourceId,
          eventId: actionId,
        });
        if (!recorded) {
          return respond(200, {
            threadId: params.threadId,
            eventId: params.eventId,
            status: "unavailable",
            input: null,
            replacement: null,
            runId: null,
            terminal: null,
          });
        }
        requested.resolve();
        await lookup.promise;
        return respond(200, {
          threadId: params.threadId,
          eventId: params.eventId,
          status: "queued",
          input: {
            eventId: actionId,
            seqId: 3,
            createdAt: "2026-11-26T06:00:03Z",
          },
          replacement: null,
          runId: null,
          terminal: null,
        });
      },
    );
    await setupPage({ context, path: `/chats/${context.resourceId}` });
    const card = await screen.findByTestId("remote-device-approval-card");
    await within(card).findByText("Device access granted");
    if (timing === "on click") {
      const resume = await findFastControl("button", "Continue task", card);
      recorded = true;
      click(resume);
    }
    await requested.promise;
    const busy = card.querySelector("[aria-busy]");
    expect(busy).toHaveAttribute("aria-busy", "true");
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    lookup.resolve();
    await waitFor(() => {
      expect(busy).toHaveAttribute("aria-busy", "false");
    });
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    expect(sends).toStrictEqual([]);
  },
);

test("a grant from another client after verification fails offers a manual follow-up", async () => {
  const { setGranted, sends } = installControlApproval("Resume the build");
  context.mocks.http.get(`*${orgContract.reverification.path}`, () => {
    return HttpResponse.error();
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  const allow = await findFastControl("button", "Allow for 1 hour", card);
  click(allow);
  await within(card).findByText("Could not save the device change.");
  expect(allow).toBeEnabled();

  setGranted(true);
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Device access granted");
  expect(within(card).queryByRole("alert")).toBeNull();
  await expect(
    findFastControl("button", "Continue task", card),
  ).resolves.toBeEnabled();
  expect(sends).toStrictEqual([]);
});

test("a live grant supersedes a lost approval response without a follow-up", async () => {
  const { card, setGranted } = await loseApprovalResponse();
  expect(queryFastControl("button", "Continue task", card)).toBeNull();

  setGranted(false);
  context.mocks.ably.trigger("remoteDevicesChanged");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByRole("alert")).toBeNull();
});

test("a recovered grant lets the user resume only the original follow-up", async () => {
  const prompt = "Resume the build";
  const { card, actionId, sends } = await loseApprovalResponse(prompt);
  expect(sends).toStrictEqual([]);
  click(await findFastControl("button", "Continue task", card));
  await waitFor(() => {
    expect(sends).toMatchObject([
      { threadId: context.resourceId, prompt, clientEventId: actionId },
    ]);
  });
});

test("a disconnected receipt check keeps the recovered grant and offers a retry", async () => {
  const { card, sends } = await loseApprovalResponse("Resume the build");
  const resume = await findFastControl("button", "Continue task", card);
  context.mocks.http.get(`*${chatInputStatusContract.get.path}`, () => {
    return HttpResponse.error();
  });
  click(resume);
  await within(card).findByText(
    "Device access was granted. The task could not continue.",
  );
  expect(within(card).getByText("Device access granted")).toBeInTheDocument();
  expect(queryFastControl("button", "Continue task", card)).toBeNull();
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  click(await findFastControl("button", "Retry", card));
  await expect(
    findFastControl("button", "Continue task", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByRole("alert")).toBeNull();
  expect(sends).toStrictEqual([]);
});

test("Continue task cannot grant access again if the user revokes it during the receipt check", async () => {
  const { card, sends, setGranted } =
    await loseApprovalResponse("Resume the build");
  const resume = await findFastControl("button", "Continue task", card);
  const receipt = context.mocks.deferred<void>();
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      await receipt.promise;
      return respond(200, {
        threadId: params.threadId,
        eventId: params.eventId,
        status: "unavailable",
        input: null,
        replacement: null,
        runId: null,
        terminal: null,
      });
    },
  );
  click(resume);
  setGranted(false);
  context.mocks.ably.trigger("remoteDevicesChanged");
  const allow = await findFastControl("button", "Allow for 1 hour", card);
  receipt.resolve();
  await waitFor(() => {
    expect(allow).toBeEnabled();
  });
  expect(within(card).queryByRole("alert")).toBeNull();
  expect(sends).toStrictEqual([]);
});

test("a delayed chat receipt retires the failed follow-up after device approval", async () => {
  const prompt = "Resume the build";
  const { actionId, setGranted, chatEvents } = installControlApproval(prompt);
  context.mocks.api(remoteDevicesContract.setServiceAccess, ({ respond }) => {
    setGranted(true);
    return respond(204);
  });
  context.mocks.http.post("*/api/chat/events", () => {
    return HttpResponse.error();
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText(
    "Device access was granted. The task could not continue.",
  );
  expect(queryFastControl("button", "Continue task", card)).toBeEnabled();
  chatEvents.push(
    promptEvent({
      id: actionId,
      seqId: 3,
      text: prompt,
      createdAt: "2026-11-26T06:00:03Z",
    }),
  );
  publishRunUpdate(context.resourceId);
  await screen.findByText(prompt);
  await waitFor(() => {
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    expect(within(card).queryByRole("alert")).toBeNull();
  });
  expect(within(card).getByText("Device access granted")).toBeInTheDocument();
});

test("a failed Control approval can be retried from the card without granting Network", async () => {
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
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Could not save the device change.");
  click(within(card).getByLabelText("Permission duration"));
  click(await screen.findByRole("option", { name: "24 hours" }));
  const retry = await findFastControl("button", "Allow for 24 hours", card);
  expect(retry).toBeEnabled();
  expect(requests).toHaveLength(1);
  click(retry);
  await within(card).findByText("Device access granted");
  const approval = {
    service: "control",
    action: "approve",
    threadId: context.resourceId,
  };
  expect(requests).toStrictEqual([approval, { ...approval, expiresIn: "24h" }]);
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
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices });
  });
  await setupPage({
    context,
    path: "/computers",
  });
  const mine = await findFastControl("tab", /My devices\s*3/);
  expect(mine).toHaveAttribute("aria-selected", "true");
  const panel = within(screen.getByRole("tabpanel", { name: /My devices/ }));
  expect(panel.getByText("Only me")).toBeVisible();
  expect(panel.getByText("Entire organization")).toBeVisible();
  expect(panel.getByText("Specific members")).toBeVisible();
  click(await findFastControl("tab", /Devices shared with me\s*1/));
  await screen.findByText("Studio Mac");
  expect(screen.queryByText("Work laptop")).toBeNull();
  click(mine);
  await screen.findByText("Work laptop");
  fireEvent.input(screen.getByRole("textbox", { name: "Search devices" }), {
    target: { value: "Studio" },
  });
  await waitFor(() => {
    expect(screen.getByText("Studio Mac")).toBeVisible();
    expect(queryFastControl("tab", /Devices shared with me/)).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
});

test("Computers separates workspace capacity from personal chats and opens a device beside the list", async () => {
  const chat = mockChatLifecycle(context, {
    threadId: context.resourceId,
    threadTitle: "Review launch notes",
    activeRunIds: [runId],
  });
  mockResourceDevice();
  mockResourceHost();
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
  await setupPage({
    context,
    path: "/computers",
  });
  const usageSummary = (await screen.findByText("Working for you")).closest(
    '[role="status"]',
  );
  expect(usageSummary).toHaveTextContent(/2\s*Working for you/);
  expect(
    screen.getByText(
      /Sharing cloud computers doesn’t give other members access to your data or chats/,
    ),
  ).toBeVisible();
  expect(usageSummary).toHaveTextContent(/1\s*Other members/);
  expect(usageSummary).toHaveTextContent(/7\s*Available now/);
  await screen.findByRole("heading", { name: "My active chats 1" });
  await expect(
    findFastControl("link", "Review launch notes"),
  ).resolves.toHaveAttribute("href", "/chats/" + context.resourceId);
  const search = screen.getByRole("textbox", {
    name: "Search devices",
  });
  fireEvent.input(search, { target: { value: "Build" } });
  await waitFor(() => {
    expect(new URLSearchParams(location.search).get("keywords")).toBe("Build");
  });
  expect(
    screen.getByRole("heading", { name: "My active chats 1" }),
  ).toBeVisible();
  expect(screen.getByText("Review launch notes")).toBeVisible();
  expect(screen.queryByText("No devices shared with you")).toBeNull();
  chat.completeRun();
  await screen.findByRole("heading", { name: "My active chats 0" });
  expect(screen.queryByText(/No active chats/)).toBeNull();
  expect(usageSummary).toHaveTextContent(/2\s*Working for you/);
  expect(
    screen.getByText(/Only recent active chats appear here/),
  ).toBeVisible();
  await click(await findFastControl("link", /Build Mac.*Online/));
  await screen.findByRole("region", { name: "Build Mac" });
  expect(location.pathname).toBe("/computers");
  expect(new URLSearchParams(location.search).get("keywords")).toBe("Build");
  expect(screen.getByText("My active chats")).toBeInTheDocument();
});

test("The Computer link opens the device directory", async () => {
  await setupPage({
    context,
    path: "/connectors",
  });
  await findFastControl("radio", "Discover");

  await expect(findFastControl("link", "Computer")).resolves.toHaveAttribute(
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
    connections: [
      {
        id: deviceId,
        displayName: "Build Mac",
        kind: "desktop",
        lastSeenAt: null,
      },
    ],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  context.mocks.api(
    remoteDevicesContract.setAccess,
    ({ body, params, respond }) => {
      if (
        params.deviceId === deviceId &&
        body.mode === "for" &&
        body.hours === 24
      ) {
        device = { ...device, accessExpiresAt: extended };
      }
      return respond(200, device);
    },
  );
  mockResourceHost();
  await setupPage({
    context,
    path: "/computers",
  });
  const row = (await screen.findByText("Build Mac")).closest(
    "a",
  )?.parentElement;
  if (!row) {
    throw new Error("Missing computer row");
  }
  const newChat = await findFastControl("button", "New chat", row);
  expect(newChat).toHaveTextContent(/^$/);
  await click(newChat);
  const dialog = await screen.findByRole("dialog", { name: "New chat" });
  return { dialog, expiresAt, extended };
}

test("starting a computer chat seeds a removable reference and shows its grant deadline", async () => {
  const { dialog, expiresAt, extended } = await openComputerChat();
  await within(dialog).findByText(formatLocalDateTime(expiresAt), {
    exact: false,
  });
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
  await within(dialog).findByText(formatLocalDateTime(extended), {
    exact: false,
  });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(extend).toHaveFocus();
  });
  expect(editor).toHaveTextContent("Inspect disk space");
  const chip = await findFastControl("button", "Build Mac", dialog);
  await click(chip);
  await click(await screen.findByText("Remove reference"));
  await waitFor(() => {
    expect(chip).not.toBeInTheDocument();
  });
  expect(within(dialog).queryByText("Extend access")).toBeNull();
});

test("sending from Computers opens the new thread without clearing the workspace draft", async () => {
  const saved: unknown[] = [];
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    saved.push(body);
    return respond(204);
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
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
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
    });
  });
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      draftUserMessage: {
        version: 1,
        parts: [
          { type: "text", text: "@Build Mac", remoteDeviceId: deviceId },
          { type: "text", text: " compare with @Build Mac" },
        ],
      },
      draftAttachments: null,
    });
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

function installRemoteBatch() {
  const url = new URL("/remote/permissions/batch", "https://app.okou.ai");
  const request = {
    threadId: context.resourceId,
    actionId: runId,
    callbackPrompt: "Resume the build",
    items: JSON.stringify([
      {
        deviceId,
        service: "control",
        reason: "Run the build",
        operations: ["exec"],
      },
      {
        deviceId,
        service: "network",
        reason: "Check the preview",
        operations: ["forward"],
      },
    ]),
  };
  url.search = new URLSearchParams(request).toString();
  const services: RemoteDeviceWireItem["services"] = [
    { service: "exec", action: "ask", expiresAt: null },
    { service: "forward", action: "ask", expiresAt: null },
  ];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services,
          accessDurations: ["1h", "24h"],
        },
      ],
    });
  });
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  return { url, request, services };
}

test("one remote card reviews both services and submits a single selected duration", async () => {
  const { url, request } = installRemoteBatch();
  const submissions: unknown[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    submissions.push(body);
    return respond(409, {
      error: { code: "CONFLICT", message: "Scope changed" },
    });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "remote-batch",
        role: "assistant",
        content: url.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Review permissions"));
  const review = await screen.findByRole("dialog");
  expect(within(review).getByText("Run the build")).toBeVisible();
  expect(within(review).getByText("Check the preview")).toBeVisible();
  const user = userEvent.setup();
  await user.click(
    within(review).getByRole("combobox", { name: "Permission duration" }),
  );
  await user.click(await screen.findByRole("option", { name: "24 hours" }));
  click(await findFastControl("button", "Allow all 2 permissions", review));
  await waitFor(() => {
    expect(submissions).toStrictEqual([{ ...request, expiresIn: "24h" }]);
  });
  await expect(within(review).findByRole("alert")).resolves.toBeVisible();
});

test("the standalone remote review groups services under one computer", async () => {
  const { url } = installRemoteBatch();
  await setupPage({ context, path: url.pathname + url.search });
  await expect(screen.findByText("Build Mac")).resolves.toBeVisible();
  expect(screen.getByText("Check the preview")).toBeVisible();
  await expect(
    findFastControl("button", "Allow all 2 permissions"),
  ).resolves.toBeEnabled();
});

test("an existing remote follow-up receipt prevents grants from a stale standalone page", async () => {
  const { url } = installRemoteBatch();
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "revoked",
      input: {
        eventId: params.eventId,
        seqId: 3,
        createdAt: "2026-11-26T06:00:00Z",
      },
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  await setupPage({ context, path: url.pathname + url.search });
  click(await findFastControl("button", "Allow all 2 permissions"));
  await expect(screen.findByText("Follow-up revoked")).resolves.toBeVisible();
  expect(screen.queryByText("Allow all 2 permissions")).toBeNull();
});

test("a remote batch retries only the follow-up after the grant succeeds", async () => {
  const { url, request, services } = installRemoteBatch();
  const durations: string[] = [];
  const sends: ChatEventSendBody[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    durations.push(body.expiresIn);
    for (const service of services) {
      service.action = "allow";
      service.expiresAt = new Date(now() + 24 * 3_600_000).toISOString();
    }
    return respond(204);
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    if (sends.length === 1) {
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Chat unavailable" },
      });
    }
    return respond(201, { threadId: request.threadId });
  });
  await setupPage({ context, path: url.pathname + url.search });
  const duration = await screen.findByLabelText("Permission duration");
  expect(duration).toHaveTextContent("1 hour");
  click(duration);
  click(await screen.findByRole("option", { name: "24 hours" }));
  expect(duration).toHaveTextContent("24 hours");
  expect(durations).toStrictEqual([]);
  click(await findFastControl("button", "Allow all 2 permissions"));
  await screen.findByText(
    "Device access was granted. The task could not continue.",
  );
  click(await findFastControl("button", "Continue task"));
  await expect(
    screen.findByText("Chat continued"),
  ).resolves.toBeInTheDocument();

  expect(durations).toStrictEqual(["24h"]);
  const callback = {
    threadId: request.threadId,
    prompt: request.callbackPrompt,
    clientEventId: request.actionId,
  };
  expect(sends).toMatchObject([callback, callback]);
});

test("a confirmed batch resumes the original chat once using its approval id", async () => {
  const { url, request } = installRemoteBatch();
  const approvals: unknown[] = [];
  const sends: unknown[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    approvals.push(body);
    return respond(204);
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      sends.push(body);
    },
    chatEvents: [
      {
        id: "batch-allow",
        role: "assistant",
        content: url.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Review permissions"));
  const dialog = await screen.findByRole("dialog");
  click(await findFastControl("button", "Allow all 2 permissions", dialog));
  await waitFor(() => {
    expect(sends).toMatchObject([
      {
        threadId: request.threadId,
        prompt: request.callbackPrompt,
        clientEventId: request.actionId,
      },
    ]);
  });
  expect(approvals).toStrictEqual([{ ...request, expiresIn: "1h" }]);
});
