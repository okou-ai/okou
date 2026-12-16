import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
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
    const displayName = "Work Mac";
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
    featureSwitches: { [FeatureSwitchKey.Computers]: true },
  });
  return await findFastControl("button", "Connect computer");
}

test("a Free admin at the computer limit can open the plan chooser", async () => {
  const connect = await openComputers();
  await screen.findByText("1 of 1 registered");
  click(connect);
  const notice = await screen.findByRole("dialog", {
    name: "Computer limit reached",
  });
  expect(notice).toHaveTextContent("5 computers per person");
  click(await findFastControl("button", "Upgrade to Pro", notice));
  await screen.findByRole("dialog", { name: "Choose a plan" });
});

test("members at the Free limit see admin guidance", async () => {
  click(await openComputers("member"));
  const notice = await screen.findByRole("dialog", {
    name: "Computer limit reached",
  });
  expect(notice).toHaveTextContent("Ask a workspace admin to upgrade.");
  expect(
    queryAllByRoleFast("button", notice).map((button) => {
      return button.textContent;
    }),
  ).not.toContain("Upgrade to Pro");
});

test("a shared computer leaves the Free member's slot available", async () => {
  const connect = await openComputers("member", true);
  await screen.findByText("0 of 1 registered");
  click(connect);
  await expect(screen.findByText("Download for macOS")).resolves.toBeVisible();
});
