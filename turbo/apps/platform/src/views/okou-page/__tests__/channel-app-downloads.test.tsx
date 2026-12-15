import { createCanvas, loadImage } from "@napi-rs/canvas";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import jsQR from "jsqr";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createChatLifecycleHelpers } from "./chat-lifecycle-test-helpers.ts";
import {
  findAction,
  getAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();
const browser = createChatLifecycleHelpers(context);

async function openChannels(enabled: boolean) {
  await setupPage({
    context,
    path: "/works",
    featureSwitches: { [FeatureSwitchKey.ChannelAppDownloads]: enabled },
  });
}

test("Channels keeps its existing content when app downloads are disabled", async () => {
  await openChannels(false);
  await screen.findByText("Connect with Okou through these channels");
  expect(screen.getByText("Slack")).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Okou apps" })).toBeNull();
});

test("A user opens the iOS download QR code only when they need it", async () => {
  await openChannels(true);
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(
    within(apps).getByText("Run commands and work with local files"),
  ).toBeInTheDocument();
  const download = await findAction("link", "macOS", apps);
  expect(download).toHaveAttribute(
    "href",
    "http://localhost:3000/api/desktop/updates/stable/darwin/arm64/dmg",
  );
  expect(download).toHaveAttribute("target", "_blank");
  expect(screen.getByText("Other channels")).toBeInTheDocument();
  expect(
    screen.queryByRole("img", { name: "TestFlight download QR code" }),
  ).toBeNull();

  click(getAction("button", "Get for iOS", apps));
  const dialog = await screen.findByRole("dialog", {
    name: "Get Okou for iOS",
  });
  const qr = within(dialog).getByRole("img", {
    name: "TestFlight download QR code",
  });
  const image = await loadImage(
    Buffer.from(new XMLSerializer().serializeToString(qr)),
  );
  const canvas = createCanvas(384, 384);
  const drawing = canvas.getContext("2d");
  drawing.drawImage(image, 0, 0, 384, 384);
  const pixels = drawing.getImageData(0, 0, 384, 384);
  expect(jsQR(pixels.data, pixels.width, pixels.height)?.data).toBe(
    "https://testflight.apple.com/join/3PE6Vyrz",
  );
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Get Okou for iOS" }),
    ).toBeNull();
  });
  expect(getAction("button", "Get for iOS", apps)).toHaveFocus();
});

test("An Intel Mac user sees the compatibility requirement instead of an incompatible installer", async () => {
  browser.mockMacUserAgentData("x86");
  await openChannels(true);
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  const requirement = await findAction(
    "button",
    "Requires an Apple silicon Mac",
    apps,
  );
  expect(requirement).toBeDisabled();
  expect(queryAction("link", "macOS", apps)).toBeNull();
  expect(getAction("button", "Get for iOS", apps)).toBeEnabled();
});

test("A user can open and copy the Linux install command from the computer card", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openChannels(true);
  const apps = await screen.findByRole("region", { name: "Okou apps" });
  expect(
    within(apps).getByRole("heading", { name: "Okou for computer" }),
  ).toBeInTheDocument();
  expect(within(apps).queryByText(/Apple silicon/)).toBeNull();
  const command = "curl -fsSL https://node.okou.ai | sh";
  expect(screen.queryByText(command)).toBeNull();
  click(getAction("button", "Linux", apps));
  const dialog = await screen.findByRole("dialog", { name: "Linux" });
  expect(within(dialog).getByText(command)).toBeInTheDocument();
  click(getAction("button", "Copy command", dialog));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([command]);
  });
});
