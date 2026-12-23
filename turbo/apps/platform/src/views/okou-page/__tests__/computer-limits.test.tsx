import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";

import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { billing, packages, setBilling } from "./workspace-billing-fixtures.ts";

const context = testContext();

async function openComputers(
  role: "admin" | "member" = "admin",
  shared = false,
) {
  context.mocks.data.org({
    tier: "limited-free-1",
    role,
    computerLimit: 1,
    computerUpgrade: { tier: "pro", limit: 5 },
  });
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  packages(context);
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    const id = crypto.randomUUID();
    const displayName = shared ? "Shared Node" : "Work Mac";
    const devices = [
      {
        id,
        displayName,
        sharedWithMe: shared,
        accessAllowed: false,
        accessExpiresAt: null,
        connections: [
          {
            id,
            kind: "desktop" as const,
            hostKind: shared ? ("standalone" as const) : ("desktop" as const),
            displayName,
            lastSeenAt: null,
            sshDependencyIds: [],
          },
        ],
      },
    ];
    return respond(200, { devices });
  });
  await setupPage({
    context,
    path: "/computers",
  });
  return await findFastControl("button", "Connect device");
}

test("owned phones and standalone Nodes count toward the limit but only computers offer chat", async () => {
  context.mocks.data.org({
    computerLimit: 3,
    role: "admin",
    tier: "limited-free-1",
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    const devices = (["desktop", "standalone", "android"] as const).map(
      (hostKind) => {
        const id = crypto.randomUUID();
        const displayName = {
          desktop: "Work Mac",
          standalone: "Linux Node",
          android: "Pixel",
        }[hostKind];
        return {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [],
          connections: [
            {
              id,
              displayName,
              kind: "desktop" as const,
              hostKind,
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        };
      },
    );
    return respond(200, { devices });
  });
  await setupPage({ context, path: "/computers" });
  await screen.findByText("3 of 3 registered");
  expect(screen.getByText("Pixel")).toBeVisible();
  expect(screen.getByText("Android phone")).toBeVisible();
  await expect(findFastControl("link", /Work Mac/)).resolves.toBeVisible();
  await expect(findFastControl("link", /Linux Node/)).resolves.toBeVisible();
  expect(queryFastControl("link", /Pixel/)).toBeNull();
  expect(
    queryAllByRoleFast("button").filter((button) => {
      return button.getAttribute("aria-label") === "New chat";
    }),
  ).toHaveLength(2);
});

test("a Free admin at the computer limit can open the plan chooser", async () => {
  const connect = await openComputers();
  await screen.findByText("1 of 1 registered");
  click(connect);
  const notice = await screen.findByRole("dialog", {
    name: "Device limit reached",
  });
  expect(notice).toHaveTextContent("5 devices per person");
  click(await findFastControl("button", "Upgrade to Pro", notice));
  await screen.findByRole("dialog", { name: "Choose a plan" });
});

test("members at the Free limit see admin guidance", async () => {
  click(await openComputers("member"));
  const notice = await screen.findByRole("dialog", {
    name: "Device limit reached",
  });
  expect(notice).toHaveTextContent("Ask a workspace admin to upgrade.");
  expect(
    queryAllByRoleFast("button", notice).map((button) => {
      return button.textContent;
    }),
  ).not.toContain("Upgrade to Pro");
});

test("a shared standalone Node leaves the Free member's slot available", async () => {
  const connect = await openComputers("member", true);
  await screen.findByText("0 of 1 registered");
  click(await findFastControl("tab", /Devices shared with me/));
  await expect(screen.findByText("Shared Node")).resolves.toBeVisible();
  click(connect);
  await expect(screen.findByText("Download for macOS")).resolves.toBeVisible();
});
