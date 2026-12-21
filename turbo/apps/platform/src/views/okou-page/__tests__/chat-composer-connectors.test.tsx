import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";

import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

import {
  createMessageExperienceHelpers,
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();

async function openComputersSidebar(mobile = false) {
  context.mocks.browser.matchMedia((query) => {
    return !mobile && query.startsWith("(min-width:");
  });
  createMessageExperienceHelpers(context).installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: crypto.randomUUID(),
          displayName: "Home",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services: [{ service: "exec", action: "ask", expiresAt: null }],
        },
        {
          id: "b2000000-0000-4000-8000-000000000002",
          displayName: "Lab",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
        {
          id: "b2000000-0000-4000-8000-000000000001",
          displayName: "Office Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: "b2000000-0000-4000-8000-000000000001",
              kind: "desktop",
              displayName: "Office Mac",
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  await setupPage({
    context,
    path: `/chats/${context.resourceId}`,
    host: "app.okou.ai",
  });
  const editor = await findComposer();
  await fill(editor, "Keep this draft");
  const name = "Remote devices";
  if (mobile) {
    click(await findFastControl("button", "More actions"));
    const menu = await screen.findByRole("menu");
    click(await within(menu).findByText(name));
  } else {
    click(await findFastControl("button", name));
  }
  const panel = await screen.findByRole("complementary", {
    name,
  });
  return { editor, panel };
}

test("Find a computer in a chat and inspect the scope of device access without losing the draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const sidebar = within(panel);
  await expect(
    findFastControl("button", /Office Mac/, panel),
  ).resolves.toBeInTheDocument();
  await fill(sidebar.getByRole("searchbox"), "Office");
  expect(queryFastControl("button", /Home/, panel)).toBeNull();
  await fill(sidebar.getByRole("searchbox"), "Lab");
  click(await findFastControl("button", "Lab", panel));
  await expect(findFastControl("link", "Lab", panel)).resolves.toHaveAttribute(
    "href",
    expect.stringContaining(
      "remoteDevice=b2000000-0000-4000-8000-000000000002",
    ),
  );
  expect(
    sidebar.getByText(
      "Revocation blocks new access across chats. Existing connections may stay open.",
    ),
  ).toBeInTheDocument();
  click(await findFastControl("button", "Close remote devices", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Manage device permissions from a collapsed sidebar row without losing the search or draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const search = within(panel).getByRole("searchbox");
  await fill(search, "Home");
  const row = await findFastControl("button", "Home", panel);
  const permissions = await findFastControl(
    "button",
    "Home permissions",
    panel,
  );
  await userEvent.click(permissions);
  await findFastControl("menuitem", "Allow for 1 hour");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(permissions).toHaveFocus();
  });
  expect(row).toHaveAttribute("aria-expanded", "false");
  expect(search).toHaveValue("Home");
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Computers in the chat sidebar keeps the draft and separates owned and shared devices", async () => {
  const { editor, panel } = await openComputersSidebar(true);
  const sidebar = within(panel);
  await sidebar.findByText("My devices");
  await sidebar.findByText("Devices shared with me");
  expect(sidebar.queryByText("Okou Computers")).toBeNull();
  expect(sidebar.queryByText(/active in workspace/)).toBeNull();
  await sidebar.findByText("Office Mac");
  expect(editor).toHaveTextContent("Keep this draft");
});
