// @vitest-environment-options {"url":"https://app.okou.ai"}
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import {
  chatActionsContract,
  type ChatAction,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { deviceId } from "./remote-device-approval-test-helpers.ts";
import {
  actionLink,
  approval,
  approvalCard,
  chatWithActions,
  installApproval,
  standalone,
} from "./approval-story.ts";
import { reviewId, mockReview } from "./chat-action-fixture.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
test("opening an approved computer in Chat handles a lost grant and reconnects only on request", async () => {
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              supportsRemoteDesktop: true,
              displayName: "Desktop",
              lastSeenAt: null,
            },
          ],
        },
      ],
    };
  });
  const attempts: string[] = [];
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond, body }) => {
    attempts.push(body.deviceId);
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
  const popout = await findFastControl("link", "Open in a new window", panel);
  expect(popout).toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&desktop=${deviceId}`,
  );
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Device unavailable/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Could not connect to the desktop/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Close", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(attempts).toStrictEqual([deviceId, deviceId, deviceId]);
});

test.each([
  { reopen: false, view: "open" },
  { reopen: true, view: "reopened" },
])(
  "the $view chat device permissions menu reflects a temporary grant expiring",
  async ({ reopen }) => {
    const start = Date.parse("2026-11-27T02:00:00Z");
    const expiresAt = start + 100;
    mockNow(start, context.signal);
    mockDeviceDirectory(context, () => {
      return {
        devices: [
          {
            id: deviceId,
            displayName: "Build Mac",
            accessAllowed: true,
            accessExpiresAt: new Date(expiresAt).toISOString(),
            services: [
              {
                service: "exec",
                action: "allow",
                expiresAt: new Date(expiresAt).toISOString(),
              },
            ],
            connections: [],
          },
        ],
      };
    });
    installMessageExperienceChat({
      threadId: context.resourceId,
      chatEvents: [],
    });
    await setupPage({ context, path: `/chats/${context.resourceId}` });
    click(await findFastControl("button", "Remote devices"));
    const user = userEvent.setup({ delay: null });
    const permissions = await findFastControl(
      "button",
      "Build Mac permissions",
    );
    await user.click(permissions);
    await findFastControl("menuitem", "Stop and ask next time");
    if (reopen) {
      await user.keyboard("{Escape}");
    }
    mockNow(expiresAt, context.signal);
    if (reopen) {
      await user.click(permissions);
    }
    await expect(
      findFastControl("menuitem", "Ask every time"),
    ).resolves.toBeInTheDocument();
  },
);

type Items = Extract<
  ChatAction,
  { actionType: "remote.access" }
>["arguments"]["items"];
function control(): Items[number] {
  return {
    deviceId,
    service: "control",
    reason: "Inspect logs",
    operations: ["exec", "fs", "desktop", "resources"],
  };
}
function network(): Items[number] {
  return {
    deviceId,
    service: "network",
    reason: "Reach local server",
    operations: ["forward"],
  };
}
function remote(
  items: Items,
  durations: Extract<
    ChatActionView["dialog"]["actions"][number],
    { id: "approve" }
  >["durations"] = ["1h", "24h"],
  name = "Build Mac",
) {
  return approval(
    { actionType: "remote.access", arguments: { items } },
    {
      title: "Access on " + name,
      description: items[0]!.reason,
      details: items.map((item) => {
        return (
          name +
          " · " +
          item.service +
          " (" +
          item.operations.join(", ") +
          ") — " +
          item.reason
        );
      }),
      actions: [{ id: "approve", durations }, { id: "deny" }],
      reviewRequired: items.length > 1,
    },
  );
}

test.each([
  "exec",
  "fs",
  "desktop",
  "resources",
  "forward",
  "control",
  "network",
  "batch",
] as const)(
  "a request for %s confirms just the displayed scope and policy",
  async (mode) => {
    const user = userEvent.setup();
    const items: Items =
      mode === "batch"
        ? [control(), network()]
        : mode === "forward" || mode === "network"
          ? [network()]
          : mode === "control"
            ? [control()]
            : [{ ...control(), operations: [mode] }];
    const view = remote(items);
    const { writes } = installApproval(context, view);
    await chatWithActions(context, actionLink);
    const card = await approvalCard(view.dialog.title);
    await user.click(
      card.getByText(view.dialog.reviewRequired ? "Review" : "Details"),
    );
    const dialog = within(await screen.findByRole("dialog"));
    for (const detail of view.dialog.details) {
      expect(dialog.getByText(detail)).toBeInTheDocument();
    }
    expect(dialog.queryAllByRole("listitem")).toHaveLength(items.length);
    await user.click(dialog.getByLabelText(/more/i));
    await user.click(await screen.findByText(/24 hours/i));
    expect(writes).toStrictEqual([]);
    await user.click(dialog.getByText(/24 hours/i));
    await card.findByText("Approved · Task queued");
    expect(writes).toStrictEqual([
      {
        id: reviewId,
        decision: {
          choice: "approve",
          duration: "24h",
          reviewedPolicy: "1h,24h",
        },
      },
    ]);
  },
);
test("grouped approvals preview names, require review before choosing a duration", async () => {
  const user = userEvent.setup();
  const view = remote([control(), network()]);
  view.dialog = {
    ...view.dialog,
    details: [],
    reviewRequired: false,
    groups: [
      {
        type: "group",
        title: "Devices",
        description: "Run commands",
        icon: "terminal",
        previewCount: 1,
        items: [{ label: "Build Mac" }, { label: "Test Mac" }],
      },
      {
        type: "group",
        title: "Network",
        description: "Forward traffic",
        previewCount: 0,
        items: [{ label: "Workstation" }],
      },
    ],
  };
  const { writes } = installApproval(context, view);
  await chatWithActions(context, actionLink);
  const card = await approvalCard(view.dialog.title);
  await user.click(card.getByText("Review"));
  const panel = await screen.findByRole("dialog");
  const dialog = within(panel);
  expect(dialog.getByText("Build Mac")).toBeInTheDocument();
  expect(dialog.queryByText("Test Mac")).toBeNull();
  expect(dialog.queryByText("Workstation")).toBeNull();
  const more = await findFastControl("button", /show more/i, panel);
  more.focus();
  await user.keyboard("{Enter}");
  expect(dialog.getByText("Test Mac")).toBeInTheDocument();
  await user.click(dialog.getByText("Forward traffic"));
  expect(dialog.getByText("Workstation")).toBeInTheDocument();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(card.getByText("Review")).toHaveFocus();
  });
  await user.click(card.getByText("Review"));
  const reopened = within(await screen.findByRole("dialog"));
  await user.click(reopened.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  expect(writes).toStrictEqual([]);
  await user.click(reopened.getByText(/24 hours/i));
  await card.findByText("Approved · Task queued");
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(writes).toStrictEqual([
    {
      id: reviewId,
      decision: {
        choice: "approve",
        duration: "24h",
        reviewedPolicy: "1h,24h",
      },
    },
  ]);
});

test("the standalone device batch requires review of both services even with one duration", async () => {
  const user = userEvent.setup();
  const view = remote([control(), network()], ["1h"]);
  const { path, writes } = installApproval(context, view);
  await standalone(context, path);
  const card = await approvalCard(view.dialog.title);
  expect(card.queryByLabelText(/more/i)).toBeNull();
  await user.click(card.getByText("Review"));
  const dialog = within(await screen.findByRole("dialog"));
  expect(dialog.getByText(/exec, fs, desktop, resources/u)).toBeInTheDocument();
  expect(dialog.getByText(/forward/u)).toBeInTheDocument();
  expect(writes).toStrictEqual([]);
  await user.click(dialog.getByText("Deny"));
  await card.findByText("Denied");
  expect(writes).toStrictEqual([
    { id: reviewId, decision: { choice: "deny" } },
  ]);
});
test("dismissing identity verification keeps the device request open without an error", async () => {
  const user = userEvent.setup();
  const view = remote([control()], ["1h"], "Android phone");
  const { writes } = installApproval(context, view);
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  await chatWithActions(context, actionLink);
  const card = await approvalCard(view.dialog.title);
  await user.click(card.getByText(/1 hour/i));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  await waitFor(() => {
    expect(card.getByText(/1 hour/i).closest("button")).toBeEnabled();
  });
  expect(writes).toStrictEqual([]);
  expect(card.queryByText(/Could not submit/u)).toBeNull();
  await user.click(card.getByText(/1 hour/i));
  await card.findByText("Approved · Task queued");
  expect(writes).toStrictEqual([
    {
      id: reviewId,
      decision: { choice: "approve", duration: "1h", reviewedPolicy: "1h" },
    },
  ]);
});
test("a changed device policy cannot silently substitute a shorter grant for the one displayed", async () => {
  const user = userEvent.setup();
  const view = remote([control()]);
  const writes: unknown[] = [];
  let narrow = false;
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, narrow ? remote([control()], ["1h"]) : view);
  });
  context.mocks.api(chatActionsContract.decide, ({ body, respond }) => {
    writes.push(body);
    if (!narrow) {
      narrow = true;
      return respond(409, { error: { code: "CONFLICT", message: "Changed" } });
    }
    return respond(200, {
      ...view,
      status: "approved",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chatWithActions(context, actionLink);
  const card = await approvalCard(view.dialog.title);
  await user.click(card.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  await user.click(card.getByText(/24 hours/i));
  const modal = within(await screen.findByRole("dialog"));
  await modal.findByText("Options changed. Review before approving.");
  expect(modal.queryByText(/24 hours/i)).toBeNull();
  expect(writes).toStrictEqual([
    { choice: "approve", duration: "24h", reviewedPolicy: "1h,24h" },
  ]);
  await user.click(await modal.findByText(/1 hour/i));
  await card.findByText("Approved");
  expect(writes[1]).toStrictEqual({
    choice: "approve",
    duration: "1h",
    reviewedPolicy: "1h",
  });
});
test.each(["chat", "standalone"])(
  "a device that is no longer available cannot be granted from %s",
  async (entry) => {
    const path = mockReview(context, null);
    if (entry === "chat") {
      await chatWithActions(context, actionLink);
    } else {
      await standalone(context, path);
    }
    expect(screen.queryByText(/Allow for/u)).toBeNull();
    expect(screen.queryByText(/Inspect logs/u)).toBeNull();
  },
);
