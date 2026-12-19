// @vitest-environment-options {"url":"https://app.okou.ai"}
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import cardStyles from "./remote-device-approval-fixture.css?inline";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { mockRelayNode } from "../../../__tests__/node-tunnel-fixture.ts";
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
  await expect(
    screen.findByLabelText(`Access for Build Mac, until ${expectedUntil}`),
  ).resolves.toBeInTheDocument();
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
  await screen.findByLabelText(/Access for Studio Mac, until/);
  await user.click(screen.getByLabelText("More options for Studio Mac"));
  await user.click(await screen.findByText("Off"));
  await expect(screen.findByText("Access off")).resolves.toBeInTheDocument();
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
              sshDependencyIds: [],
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
  expect(
    screen.getByLabelText("Access for Build Mac, Off"),
  ).toBeInTheDocument();
  current = { ...host, status: "offline" };
  context.mocks.ably.trigger("computerUseHostsChanged");
  await screen.findByText("Offline");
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
              sshDependencyIds: [],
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
  click(await findFastControl("button", "Desktop"));
  const panel = await screen.findByRole("region", { name: "Desktop" });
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
  "device menu prioritizes available links (desktop=$desktop, terminal=$terminal)",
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
                sshDependencyIds: [],
              },
            ],
          },
        ],
      });
    });
    await setupPage({ context, path: "/connectors?scope=remote-control" });
    const trigger = await screen.findByLabelText("More options for Build Mac");
    trigger.focus();
    await user.keyboard("{Enter}");
    const menu = await screen.findByRole("menu");
    const items = queryAllByRoleFast("menuitem", menu);
    const labels = [
      ...links,
      "Share device Only me",
      "Rename",
      "Delete device",
    ];
    expect(items).toHaveLength(labels.length);
    for (const [index, label] of labels.entries()) {
      expect(items[index]).toHaveAccessibleName(label);
    }
    expect(within(menu).getAllByRole("separator")).toHaveLength(
      links.length ? 3 : 2,
    );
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
        sshDependencyIds: [],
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
  await user.click(screen.getByLabelText("More options for Build Mac"));
  await expect(screen.findByText("Terminal")).resolves.toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&terminal=${deviceId}&sidebar=1`,
  );
  expect(screen.queryByText("Desktop")).not.toBeInTheDocument();
  await user.keyboard("{Escape}");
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

test.each([true, false])(
  "manages Mac permissions with batchAccess=%s",
  async (batchAccess) => {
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
            batchAccess,
            connections: [
              {
                id: deviceId,
                kind: "desktop",
                displayName: "Studio Mac",
                lastSeenAt: null,
                sshDependencyIds: [],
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
    if (!batchAccess) {
      await screen.findByText(/Across all your chats/);
    }
    const menu = await screen.findByRole("menu");
    expect(within(menu).getByText("Allow for 14 days")).toBeInTheDocument();
    expect(
      within(menu).queryByText("Allow for 30 days"),
    ).not.toBeInTheDocument();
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
      expect(changes).toStrictEqual([
        { service: batchAccess ? "control" : "mac", action: "deny" },
      ]);
    });
    await waitFor(() => {
      expect(permissions).toHaveFocus();
    });
  },
);

test.each([
  "legacy",
  "batch",
  "exec",
  "fs",
  "desktop",
  "resources",
  "forward",
  "control",
  "network",
] as const)("a chat requests the displayed scope for %s", async (mode) => {
  const unifiedAccess = mode === "legacy";
  const batchAccess = mode === "batch" || mode === "exec";
  const network = mode === "forward" || mode === "network";
  const link = new URL(
    authorizationLink("a0000000-0000-4000-8000-000000000004"),
  );
  if (mode !== "legacy" && mode !== "batch") {
    link.searchParams.set("remoteService", mode);
  }
  const changes: unknown[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          unifiedAccess,
          batchAccess,
          accessAllowed: !unifiedAccess || changes.length > 0,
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
              action: !unifiedAccess || changes.length ? "allow" : "ask",
              expiresAt: null,
            },
            {
              service: "desktop",
              action: !network && changes.length ? "allow" : "ask",
              expiresAt: null,
            },
            {
              service: "forward",
              action:
                (network || unifiedAccess) && changes.length ? "allow" : "ask",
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
  if (unifiedAccess) {
    await within(card).findByText("Allow access to Build Mac?");
    await within(card).findByText(/Across all your chats/);
  } else {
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
  }
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Device access granted");
  expect(within(card).getByText("Build Mac")).toBeVisible();
  expect(changes).toStrictEqual([
    {
      deviceId,
      body: {
        service: unifiedAccess ? "mac" : network ? "forward" : "control",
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
              sshDependencyIds: [],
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
        sshDependencyIds: [],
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
  await screen.findByText("Shared");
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
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await screen.findByText("Shared with me");
  return user;
}

test("a recipient can edit permissions without an empty options menu", async () => {
  const user = await setupSharedMachine(false);
  expect(
    screen.queryByLabelText("More options for Shared machine"),
  ).not.toBeInTheDocument();
  const button = screen.getByLabelText("Manage Shared machine permissions");
  await user.hover(button);
  await screen.findByText("Manage permissions");
  await user.click(button);
  await findFastControl("menuitem", "Allow for 1 hour");
});

test("a shared machine with a terminal keeps only the terminal action in its menu", async () => {
  const user = await setupSharedMachine(true);
  await user.click(screen.getByLabelText("More options for Shared machine"));
  const menu = await screen.findByRole("menu");
  const items = queryAllByRoleFast("menuitem", menu);
  expect(items).toHaveLength(1);
  expect(items[0]).toHaveAccessibleName("Terminal");
  expect(within(menu).queryByRole("separator")).not.toBeInTheDocument();
});

test("a recipient can open the shared desktop and terminal without agent permissions", async () => {
  const user = await setupSharedMachine(true, true);
  await user.click(screen.getByLabelText("More options for Shared machine"));
  const items = queryAllByRoleFast("menuitem", await screen.findByRole("menu"));
  expect(items).toHaveLength(2);
  expect(items[0]).toHaveAccessibleName("Desktop");
  expect(items[0]).toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&desktop=${deviceId}&sidebar=1`,
  );
  expect(items[1]).toHaveAccessibleName("Terminal");
});

function mockResourceDirectory(serviceSessions = false) {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          ownerAccess: true,
          supportsResources: true,
          serviceSessions,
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
              sshDependencyIds: [],
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
}

function mockResourceDevice(
  bundleResourceGrant = false,
  link: { transport: string; country?: string; colo?: string } = {
    transport: "Relay",
    country: "US",
    colo: "SEA",
  },
  serviceSessions = false,
) {
  context.mocks.api(nodeTunnelContract.relayCity, ({ query, respond }) => {
    return respond(200, { city: query.colo === "SEA" ? "Seattle" : null });
  });
  mockResourceDirectory(serviceSessions);
  const sample = {
    host: "office",
    os: "macOS",
    cores: 12,
    link,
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
  mockRelayNode(context, {
    nodeId: deviceId,
    bundleResourceGrant,
    serviceSessions,
    resources: [
      // The initial spike should be outside both 30-second peaks by the final frame.
      { ...sample, tx: 900, rx: 800 },
      ...Array.from({ length: 29 }, () => {
        return sample;
      }),
      { ...sample, cpuIdle: 83, tx: 100, rx: 5 },
    ],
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
  const preview = await findFastControl("button", /Build Mac.*Resources/);
  expect(screen.queryByText("↑ Upload")).not.toBeInTheDocument();
  await user.click(preview);
  const details = within(
    await screen.findByRole("dialog", { name: "Build Mac · Resources" }),
  );
  await details.findByText("17%");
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
  const relay = await findFastControl("button", "Relay");
  expect(details.getByText("Browser")).toAppearBefore(relay);
  expect(relay).toAppearBefore(details.getByText("Computer"));
  expect(screen.queryByText("SEA")).not.toBeInTheDocument();
  await user.hover(relay);
  const location = within(await screen.findByRole("dialog", { name: "Relay" }));
  await location.findByText("Seattle");
  expect(location.getByText("SEA")).toBeInTheDocument();
  expect(location.getByText("United States")).toBeInTheDocument();
  expect(location.getByText("US")).toBeInTheDocument();
  await user.keyboard("{Escape}");
  expect(details.getByRole("img", { name: "↑ Upload" })).toBeInTheDocument();
  expect(details.getByText("100 B/s")).toBeInTheDocument();
  expect(details.getByText("Peak 200 B/s")).toBeInTheDocument();
  expect(details.getByRole("img", { name: "↓ Download" })).toBeInTheDocument();
  expect(details.getByText("5 B/s")).toBeInTheDocument();
  expect(details.getByText("Peak 10 B/s")).toBeInTheDocument();

  expect(screen.queryByText("Rename")).not.toBeInTheDocument();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByTitle("macOS · office")).not.toBeInTheDocument();
  });
  await user.click(preview);
  await screen.findByTitle("macOS · office");
  await user.keyboard("{Escape}");
  await user.click(screen.getByLabelText("More options for Build Mac"));
  await screen.findByText("Rename");
  expect(screen.queryByTitle("macOS · office")).not.toBeInTheDocument();
  await user.keyboard("{Escape}");
  disconnect();
  await screen.findByText("Offline");
  expect(screen.queryByText("88%")).not.toBeInTheDocument();
});

test("a direct connection appears between the browser and the computer", async () => {
  mockResourceDevice(false, { transport: "WebRTC" });
  mockResourceHost();
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("button", /Build Mac.*Resources/));
  const direct = await screen.findByText("Direct");
  expect(screen.getByText("Browser")).toAppearBefore(direct);
  expect(direct).toAppearBefore(screen.getByText("Computer"));
});

test("a relay with an unmapped edge and no exit country still shows the edge code on tap", async () => {
  mockResourceDevice(false, { transport: "Relay", colo: "ZZZ" });
  mockResourceHost();
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  click(await findFastControl("button", /Build Mac.*Resources/));
  click(await findFastControl("button", "Relay"));
  const location = within(await screen.findByRole("dialog", { name: "Relay" }));
  expect(location.getByText("Unknown")).toBeInTheDocument();
  expect(location.getByText("ZZZ")).toBeInTheDocument();
});

test("a missing resource endpoint leaves the machine online and management accessible", async () => {
  const user = userEvent.setup();
  mockResourceDirectory();
  mockResourceHost();
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Connection not found" },
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
  });
  const trigger = await findFastControl("button", /Build Mac.*Resources/);
  expect(trigger).not.toHaveTextContent(/CPU usage|Memory usage|—/);
  expect(screen.getByText("Online")).toBeInTheDocument();
  await user.click(trigger);
  await screen.findByText("Resources unavailable");
  await user.keyboard("{Escape}");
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
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(nodeTunnelContract.openTerminal, ({ respond }) => {
    return respond(403, {
      error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED", message: "Denied" },
    });
  });
  context.mocks.api(nodeTunnelContract.openDesktop, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "Offline" },
    });
  });
  await setupPage({ context, path: "/connectors?scope=remote-control" });
  await user.click(await screen.findByLabelText("More options for Build Mac"));
  await user.click(await screen.findByText("Terminal"));
  const panel = await screen.findByRole("region", { name: "Terminal" });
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
  await user.click(screen.getByLabelText("More options for Build Mac"));
  await user.click(await screen.findByText("Desktop"));
  const desktop = await screen.findByRole("region", { name: "Desktop" });
  await within(desktop).findByText(/Device unavailable/);
  expect(
    screen.getByLabelText("More options for Build Mac"),
  ).toBeInTheDocument();
  await user.click(await findFastControl("button", "Disconnect", desktop));
  await waitFor(() => {
    expect(location.search).toBe("?scope=remote-control");
  });
});

test.each([false, true])(
  "the sidebar opens one resource stream and closes independently with service sessions %s",
  async (serviceSessions) => {
    const user = userEvent.setup();
    const analytics = context.mocks.posthog();
    mockResourceDevice(true, undefined, serviceSessions);
    // A bundled grant must be usable even if the standalone Pipe endpoint is down.
    context.mocks.api(nodeTunnelContract.createPipe, ({ respond }) => {
      return respond(503, {
        error: { code: "UNAVAILABLE", message: "Unavailable" },
      });
    });
    mockResourceHost();
    await setupPage({
      context,
      host: "app.okou.ai",
      path: "/connectors?scope=remote-control",
      featureSwitches: { [FeatureSwitchKey.Computers]: true },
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
        bundled: true,
        service_version: serviceSessions ? 1 : 0,
        transport: "relay",
        grant_ms: expect.any(Number),
        relay_start_ms: expect.any(Number),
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
  },
);

test.each(["Terminal", "Desktop"])(
  "the dashboard shows live resources before %s requests verification",
  async (tab) => {
    mockResourceDevice(true, undefined, true);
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
      featureSwitches: { [FeatureSwitchKey.Computers]: true },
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
  context.mocks.api(nodeTunnelContract.createTicket, ({ body, respond }) => {
    tickets.push(body.connectionId);
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Connection not found" },
    });
  });
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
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

test("Add node provides a direct Mac download and copies the Linux installer verbatim", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await setupPage({
    context,
    path: "/connectors?scope=remote-control",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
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
    featureSwitches: {
      [FeatureSwitchKey.Computers]: true,
    },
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
  context.mocks.api(nodeTunnelContract.openTerminal, ({ body, respond }) => {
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
    featureSwitches: {
      [FeatureSwitchKey.Computers]: true,
    },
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
    featureSwitches: {
      [FeatureSwitchKey.Computers]: true,
    },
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
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Device access granted");
  const approval = {
    service: "control",
    action: "approve",
    threadId: context.resourceId,
  };
  expect(requests).toStrictEqual([approval, approval]);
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
                sshDependencyIds: [],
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
      featureSwitches: { [FeatureSwitchKey.Computers]: true },
    });
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("This device is unavailable.");
    expect(queryFastControl("button", "Allow for 1 hour", dialog)).toBeNull();
  },
);

test("Computers is unavailable by direct URL without the beta", async () => {
  await setupPage({ context, path: "/computers" });
  await screen.findByText("That page isn't here.");
  expect(screen.queryByText("My active chats")).toBeNull();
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
          sshDependencyIds: [],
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
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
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
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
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
  await expect(findFastControl("link", "New chat")).resolves.toHaveAttribute(
    "href",
    "/",
  );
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

test("The Computers beta moves the directory out of Connectors", async () => {
  await setupPage({
    context,
    path: "/connectors",
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  await findFastControl("radio", "Discover");
  expect(queryFastControl("radio", "Remote access")).toBeNull();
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
        sshDependencyIds: [],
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
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  const row = (await screen.findByText("Build Mac")).closest(
    "a",
  )?.parentElement;
  if (!row) {
    throw new Error("Missing computer row");
  }
  await click(await findFastControl("button", "New chat", row));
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
          connections: [
            {
              id: deviceId,
              displayName: "Build Mac",
              kind: "desktop",
              sshDependencyIds: [],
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
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  const editor = await screen.findByRole("textbox", { name: "Message" });
  click(await findFastControl("button", "Build Mac", editor));
  return editor;
}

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
            { service: "exec", action: "ask", expiresAt: null },
            { service: "forward", action: "ask", expiresAt: null },
          ],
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
  return { url, request };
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

test("a disabled remote batch link stays unavailable on the standalone page", async () => {
  const { url } = installRemoteBatch();
  await setupPage({
    context,
    path: url.pathname + url.search,
    featureSwitches: { [FeatureSwitchKey.RemoteBatchApproval]: false },
  });
  await expect(
    screen.findByText("This device is unavailable."),
  ).resolves.toBeVisible();
  expect(
    screen.queryByRole("combobox", { name: "Permission duration" }),
  ).toBeNull();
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
