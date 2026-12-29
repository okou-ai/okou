import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { macComputer } from "./desktop-chat-test-helpers.ts";

const context = testContext();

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
