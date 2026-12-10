import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createComposerConnectorHelpers,
  SCOUT_THREAD_ID,
} from "./chat-composer-connectors-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

test.each([
  { name: "new chat", path: "/", remoteDevices: true },
  {
    name: "existing chat with the legacy device menu",
    path: `/chats/${SCOUT_THREAD_ID}`,
    remoteDevices: false,
  },
])("Connect a computer from the connector menu in $name", async (fixture) => {
  createComposerConnectorHelpers(context).installComposerConnectorFixture({
    threadId: SCOUT_THREAD_ID,
    catalog: [],
    accounts: [],
  });
  await setupPage({
    context,
    path: fixture.path,
    featureSwitches: {
      [FeatureSwitchKey.RemoteDevices]: fixture.remoteDevices,
    },
  });
  const trigger = await findFastControl("button", "Connectors");
  click(trigger);
  const menu = await screen.findByRole("dialog", { name: "Connectors" });
  const connect = await findFastControl("button", "Connect my computer", menu);
  connect.focus();
  await userEvent.keyboard("{Enter}");

  const guide = await screen.findByRole("dialog", {
    name: "Install and sign in",
  });
  await expect(
    findFastControl("link", "Download for macOS", guide),
  ).resolves.toHaveAttribute(
    "href",
    expect.stringContaining("/api/desktop/updates/stable/darwin/arm64/dmg"),
  );
  click(await findFastControl("button", "Continue", guide));
  await within(guide).findByText("Allow access and stay online");
  click(await findFastControl("button", "Continue", guide));
  await within(guide).findByText(
    "Open Connectors in the chat message box, then allow access to your computer under Remote devices.",
  );
  click(await findFastControl("button", "Done", guide));
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });

  click(trigger);
  const reopenedMenu = await screen.findByRole("dialog", {
    name: "Connectors",
  });
  click(await findFastControl("button", "Connect my computer", reopenedMenu));
  await screen.findByRole("dialog", { name: "Install and sign in" });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
});
