import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { macComputer } from "./desktop-chat-test-helpers.ts";
import { connectedPersonalCodexProvider } from "./sidebar-account-test-helpers.ts";

const context = testContext();

test("the Mac workspace sidebar offers updates between the account and subscription usage", async () => {
  const { open } = macComputer({ availableUpdateVersion: "1.2.4" });
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    return respond(200, { subscriptions: [connectedPersonalCodexProvider()] });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });

  const account = await findFastControl("button", "Test User");
  const reminder = await findFastControl("button", "Update");
  const usage = await findFastControl("button", "Subscription usage");
  expect(account.closest("footer")).toContainElement(reminder);
  expect(account).toAppearBefore(reminder);
  expect(reminder).toAppearBefore(usage);
  await userEvent.hover(reminder);
  await expect(
    screen.findByText("Okou 1.2.4 is available"),
  ).resolves.toBeInTheDocument();
  click(reminder);
  expect(open).toHaveBeenCalledExactlyOnceWith("updates");
});

test("the Mac rail announces an available version and opens the native updater only on click", async () => {
  const { open, update } = macComputer();
  await setupPage({ context, path: "/" });
  expect(queryFastControl("button", "Update")).toBeNull();

  update({ availableUpdateVersion: "1.2.4" });
  const reminder = await findFastControl("button", "Update");
  await userEvent.hover(reminder);
  await screen.findByText("Okou 1.2.4 is available");
  expect(open).not.toHaveBeenCalled();
  click(reminder);
  expect(open).toHaveBeenCalledExactlyOnceWith("updates");

  update({});
  await waitFor(() => {
    expect(queryFastControl("button", "Update")).toBeNull();
  });
});

test("the sidebar hides updates when the Mac cannot check for them", async () => {
  macComputer({ availableUpdateVersion: "1.2.4", canCheckForUpdates: false });
  await setupPage({ context, path: "/" });
  expect(queryFastControl("button", "Update")).toBeNull();
});
