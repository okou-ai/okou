import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { completedMarkdownReply } from "./markdown-page-test-helpers.ts";

const context = testContext();
const prefix = "https://cdn.okou.io/artifacts/field-team/run/";

function reply(markdown: string, enabled = true) {
  return setupPage({
    context,
    path: completedMarkdownReply(context, markdown),
    featureSwitches: { [FeatureSwitchKey.ChatMediaGallery]: enabled },
  });
}

test("adjacent image and video links switch in place without moving across prose", async () => {
  await reply(
    [
      `Before [01](${prefix}one.png) · **[02](${prefix}two.jpg)**`,
      `[Film](${prefix}movie.mp4) after`,
      `![Another](${prefix}three.png)`,
    ].join("\n\n"),
  );

  const first = await screen.findByRole("img", { name: "01" });
  expect(first).toHaveAttribute("src", expect.stringContaining("/run/one.png"));
  expect(screen.getByText("Before")).toAppearBefore(first);
  expect(screen.getByText("after")).toAppearAfter(first);
  const second = getAction("button", "2 / 3 · 02");
  click(second);
  expect(second).toHaveAttribute("aria-pressed", "true");
  const selected = await screen.findByRole("img", { name: "02" });
  expect(selected).toHaveAttribute(
    "src",
    expect.stringContaining("/run/two.jpg"),
  );
  expect(first).not.toBeInTheDocument();
  fireEvent.keyDown(second, { key: "ArrowRight" });
  const film = await screen.findByLabelText("Film");
  expect(film).toHaveAttribute("src", prefix + "movie.mp4");
  expect(film).toHaveAttribute("controls");
  expect(screen.getByRole("img", { name: "Another" })).toBeVisible();
  click(getAction("button", "1 / 3 · 01"));
  expect(film).not.toBeInTheDocument();
});

test("gallery leaves archives, external links, code and linked images actionable", async () => {
  await reply(
    [
      `[Download](${prefix}set.zip) · [Long](${prefix}page.png)`,
      "[Outside](https://example.org/a.png)",
      `[![Cover](${prefix}cover.png)](https://example.org/)`,
      `\`[Sample](${prefix}sample.png)\``,
    ].join("\n\n"),
  );
  const long = await screen.findByRole("img", { name: "Long" });
  expect(long).toBeVisible();
  expect(getAction("link", "Long")).toHaveAttribute(
    "href",
    prefix + "page.png",
  );
  expect(getAction("link", "Download")).toHaveAttribute(
    "href",
    prefix + "set.zip",
  );
  expect(getAction("link", "Outside")).toHaveAttribute(
    "href",
    "https://example.org/a.png",
  );
  expect(
    screen.getByRole("img", { name: "Cover" }).closest("a"),
  ).toHaveAttribute("href", "https://example.org/");
  expect(screen.getByText(`[Sample](${prefix}sample.png)`)).toBeVisible();
});

test("turning the gallery off keeps inline links as links", async () => {
  await reply(`[01](${prefix}one.png) · [02](${prefix}two.mp4)`, false);
  const first = await findAction("link", "01");
  expect(first).toHaveAttribute("href", prefix + "one.png");
  expect(getAction("link", "02")).toHaveAttribute("href", prefix + "two.mp4");
});

test("a horizontal swipe switches the gallery while vertical scrolling leaves the page selected", async () => {
  await reply(`[01](${prefix}one.png) · [02](${prefix}two.jpg)`);
  const first = await screen.findByRole("img", { name: "01" });
  fireEvent.touchStart(first, { touches: [{ clientX: 180, clientY: 120 }] });
  fireEvent.touchEnd(first, {
    changedTouches: [{ clientX: 130, clientY: 320 }],
  });
  expect(getAction("button", "1 / 2 · 01")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  fireEvent.touchStart(first, { touches: [{ clientX: 180, clientY: 120 }] });
  fireEvent.touchEnd(first, {
    changedTouches: [{ clientX: 60, clientY: 125 }],
  });
  expect(getAction("button", "2 / 2 · 02")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  const second = await screen.findByRole("img", { name: "02" });
  fireEvent.error(second);
  expect(second).not.toBeInTheDocument();
  expect(screen.getByText("02").closest("a")).toHaveAttribute(
    "href",
    prefix + "two.jpg",
  );
});

test("the strip thumbnail holds the frame until the selected image loads", async () => {
  await reply(`[01](${prefix}one.png) · [02](${prefix}two.jpg)`);
  const second = await findAction("button", "2 / 2 · 02");
  click(second);
  const selected = await screen.findByRole("img", { name: "02" });
  const frame = selected.closest("a");
  const placeholder = frame?.querySelector('img[aria-hidden="true"]');
  expect(placeholder).toHaveAttribute(
    "src",
    second.querySelector("img")?.getAttribute("src"),
  );
  Object.defineProperties(selected, {
    naturalWidth: { value: 900 },
    naturalHeight: { value: 1600 },
  });
  fireEvent.load(selected);
  expect(placeholder).not.toBeInTheDocument();
  expect(selected).toBeVisible();
});

test("gallery thumbnails resize supported direct images and retain external URLs", async () => {
  const asset = "https://static.okou.io/illustrations/letter.png";
  const outside = "https://images.example.org/cover.jpg";
  await reply(`![Letter](${asset}) · ![Cover](${outside})`);
  const frame = await screen.findByRole("img", { name: "Letter" });
  expect(frame).toHaveAttribute(
    "src",
    expect.stringContaining("width=1080,height=2160"),
  );
  expect(frame.closest("a")).toHaveAttribute("href", asset);
  const small = getAction("button", "1 / 2 · Letter").querySelector("img");
  expect(small).toHaveAttribute(
    "src",
    expect.stringContaining("width=128,height=128"),
  );
  const cover = getAction("button", "2 / 2 · Cover");
  expect(cover.querySelector("img")).toHaveAttribute("src", outside);
  click(cover);
  const external = await screen.findByRole("img", { name: "Cover" });
  expect(external).toHaveAttribute("src", outside);
});

test("cancelled and short drags keep the selection and never mount an adjacent player", async () => {
  await reply(`[Photo](${prefix}one.png) · [Film](${prefix}movie.mp4)`);
  const photo = await screen.findByRole("img", { name: "Photo" });
  const start = { touches: [{ clientX: 210, clientY: 100 }] };
  const drag = [{ clientX: 100, clientY: 102 }];
  fireEvent.touchStart(photo, start);
  fireEvent.touchMove(photo, { touches: drag });
  expect(screen.queryByLabelText("Film")).toBeNull();
  fireEvent.touchCancel(photo);
  fireEvent.touchEnd(photo, { changedTouches: drag });
  fireEvent.touchStart(photo, start);
  fireEvent.touchEnd(photo, {
    changedTouches: [{ clientX: 195, clientY: 101 }],
  });
  expect(getAction("button", "1 / 2 · Photo")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(getAction("button", "2 / 2 · Film"));
  const video = await screen.findByLabelText("Film");
  expect(video).toHaveAttribute("controls");
});
