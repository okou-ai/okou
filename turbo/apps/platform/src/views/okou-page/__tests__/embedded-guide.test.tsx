import { screen, waitFor, fireEvent } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { action } from "./workspace-billing-fixtures.ts";

const context = testContext();
const label = "Workspace guide";
function visit(publicMetadata: Record<string, unknown>) {
  return setupPage({
    context,
    host: "app.okou.ai",
    path: "/workflows",
    auth: { user: { id: "robin", fullName: "Robin", publicMetadata } },
  });
}

test("the sidebar omits an unconfigured guide", async () => {
  await visit({});
  expect(screen.queryByTitle(label)).not.toBeInTheDocument();
});
test("the guide accepts badge and close messages only from the mounted first party frame", async () => {
  await visit({ embeds: { guide: { icon: "trophy", label } } });
  const button = await action(label);
  click(button);
  const dialog = await screen.findByRole("dialog", { name: label });
  const frame = dialog.querySelector("iframe");
  if (!frame) {
    throw new Error("Missing guide frame");
  }
  expect(frame.src).toBe("https://www.okou.ai/embedded-guide");
  const messages: unknown[] = [];
  // The DOM test environment does not create a browsing context for a remote frame.
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {
      postMessage: (message: unknown) => {
        messages.push(message);
      },
    },
  });
  const post = (
    origin: string,
    data: unknown,
    source = frame.contentWindow,
  ) => {
    fireEvent(window, new MessageEvent("message", { source, origin, data }));
  };
  const badge = {
    type: "guide.badge",
    label: "Two steps",
    text: "2/3",
    complete: false,
  };
  post("https://other.example", badge);
  post("https://www.okou.ai", badge, window);
  expect(button).not.toHaveTextContent("2/3");
  post("https://www.okou.ai", badge);
  await waitFor(() => {
    expect(button).toHaveTextContent("2/3");
  });
  post("https://www.okou.ai", "guide.close");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
  expect(messages).toContain("guide.dismissed");
  expect(frame).toBeInTheDocument();
  click(button);
  const reopened = await screen.findByRole("dialog", { name: label });
  expect(reopened.querySelector("iframe")).toBe(frame);
});

test("the first verified introduction opens once and reuses the campaign artwork", async () => {
  await visit({ embeds: { guide: { icon: "trophy", label } } });
  const button = await action(label);
  const frame = screen.getAllByTitle(label).find((element) => {
    return element instanceof HTMLIFrameElement;
  });
  if (!frame) {
    throw new Error("The guide must load before its first click");
  }
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {
      postMessage: () => {
        return undefined;
      },
    },
  });
  const origin = "https://www.okou.ai";
  const send = (data: unknown, source = frame.contentWindow) => {
    fireEvent(window, new MessageEvent("message", { origin, source, data }));
  };
  const badge = {
    type: "guide.badge",
    label: "Start a challenge",
    text: "0/3",
    complete: false,
    introduce: true,
    trophy: origin + "/assets/trophy-Ab123.svg",
  };
  send(badge, window);
  expect(button).toHaveAttribute("aria-expanded", "false");
  send(badge);
  await screen.findByRole("dialog", { name: label });
  expect(button.querySelector("img")).toHaveAttribute("src", badge.trophy);
  send("guide.close");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
  const foreign = "https://example.org/assets/trophy-bad.svg";
  send({ ...badge, trophy: foreign });
  await waitFor(() => {
    expect(button.querySelector("img")).not.toHaveAttribute(
      "src",
      badge.trophy,
    );
  });
  expect(button.querySelector("img")).not.toHaveAttribute("src", foreign);
  expect(button).toHaveAttribute("aria-expanded", "false");
  click(button);
  await screen.findByRole("dialog", { name: label });
  send("guide.chat");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
});
