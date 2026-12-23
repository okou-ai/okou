import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse } from "msw";
import { fireEvent, screen, waitFor } from "@testing-library/react";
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
  expect(
    fireEvent.keyDown(second, { key: "ArrowLeft", altKey: true }),
  ).toBeTruthy();
  expect(second).toHaveAttribute("aria-pressed", "true");
  fireEvent.keyDown(second, { key: "ArrowRight" });
  expect(getAction("button", "3 / 3 · Film")).toHaveFocus();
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

function loaded(image: Element | null, width: number, height: number) {
  if (!(image instanceof HTMLImageElement)) {
    throw new Error("Expected a gallery preview");
  }
  Object.defineProperties(image, {
    naturalWidth: { value: width },
    naturalHeight: { value: height },
  });
  fireEvent.load(image);
}

test("a wide cover separates from the next eight squares while the viewer retains every image", async () => {
  context.mocks.http.get(prefix + ":name", () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  const labels = [
    "Train",
    "Island",
    "Books",
    "Snow",
    "Sun",
    "Field",
    "Dusk",
    "Moon",
    "Path",
  ];
  await reply(
    labels
      .map((name) => {
        return `[${name}](${prefix}${name}.png)`;
      })
      .join(" · "),
  );
  const train = await screen.findByRole("img", { name: "Train" });
  for (const name of labels.slice(1)) {
    const button = await findAction(
      "button",
      `${labels.indexOf(name) + 1} / 9 · ${name}`,
    );
    loaded(button.querySelector("img"), 128, 128);
  }
  loaded(getAction("button", "1 / 9 · Train").querySelector("img"), 128, 51);
  const square = await screen.findByRole("img", { name: "Island" });
  expect(train).toAppearBefore(square);
  expect(getAction("button", "1 / 8 · Island")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(getAction("button", "8 / 8 · Path"));
  await expect(
    screen.findByRole("img", { name: "Path" }),
  ).resolves.toBeVisible();
  expect(train).toBeVisible();
  click(train);
  const viewer = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Next image artifact", viewer));
  await waitFor(() => {
    expect(viewer.querySelector("img")).toHaveAttribute(
      "src",
      expect.stringContaining("Island.png"),
    );
  });
});

test("a ten percent spread keeps the first frame and a wider spread starts a fresh row", async () => {
  await reply(
    `[A](${prefix}a.png) · [B](${prefix}b.png) · [C](${prefix}c.png) · [D](${prefix}d.png)`,
  );
  await screen.findByRole("img", { name: "A" });
  for (const [name, width] of [
    ["1 / 4 · A", 100],
    ["2 / 4 · B", 110],
    ["3 / 4 · C", 116],
  ] as const) {
    loaded(getAction("button", name).querySelector("img"), width, 100);
  }
  await waitFor(() => {
    expect(
      getAction("button", "2 / 2 · D").querySelector("img"),
    ).toBeInTheDocument();
  });
  loaded(getAction("button", "2 / 2 · D").querySelector("img"), 120, 100);
  const first = screen
    .getByRole("img", { name: "A" })
    .closest('[data-slot="chat-card"]');
  const other = await screen.findByRole("img", { name: "C" });
  expect(first).toHaveStyle({ aspectRatio: "1" });
  click(getAction("button", "2 / 2 · B"));
  loaded(await screen.findByRole("img", { name: "B" }), 1100, 1000);
  expect(first).toHaveStyle({ aspectRatio: "1" });
  expect(other).toBeVisible();
  click(getAction("button", "2 / 2 · D"));
  expect(screen.getByRole("img", { name: "B" })).toBeVisible();
});

test("a selection made before a late split follows the image and both rows still swipe", async () => {
  await reply(
    `[A](${prefix}a.png) · [B](${prefix}b.png) · [C](${prefix}c.png) · [D](${prefix}d.png)`,
  );
  click(await findAction("button", "4 / 4 · D"));
  await screen.findByRole("img", { name: "D" });
  loaded(getAction("button", "1 / 4 · A").querySelector("img"), 128, 128);
  loaded(getAction("button", "2 / 4 · B").querySelector("img"), 128, 128);
  loaded(getAction("button", "3 / 4 · C").querySelector("img"), 128, 64);
  await waitFor(() => {
    expect(
      getAction("button", "2 / 2 · D").querySelector("img"),
    ).toBeInTheDocument();
  });
  loaded(getAction("button", "2 / 2 · D").querySelector("img"), 128, 64);
  expect(getAction("button", "2 / 2 · D")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  const first = await screen.findByRole("img", { name: "A" });
  fireEvent.touchStart(first, { touches: [{ clientX: 180, clientY: 120 }] });
  fireEvent.touchEnd(first, {
    changedTouches: [{ clientX: 60, clientY: 125 }],
  });
  expect(getAction("button", "2 / 2 · B")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  const fourth = await screen.findByRole("img", { name: "D" });
  fireEvent.touchStart(fourth, { touches: [{ clientX: 60, clientY: 120 }] });
  fireEvent.touchEnd(fourth, {
    changedTouches: [{ clientX: 180, clientY: 125 }],
  });
  expect(getAction("button", "1 / 2 · C")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  expect(getAction("button", "2 / 2 · B")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("a failed standalone image keeps its measured frame and original destination", async () => {
  await reply(`[Letter](${prefix}letter.png)`);
  const image = await screen.findByRole("img", { name: "Letter" });
  loaded(image, 900, 1200);
  const frame = image.closest('[data-slot="chat-card"]');
  expect(frame).toHaveStyle({ aspectRatio: "0.75" });
  fireEvent.error(image);
  expect(screen.getByText("Letter").closest("a")).toHaveAttribute(
    "href",
    prefix + "letter.png",
  );
  expect(frame).toHaveStyle({ aspectRatio: "0.75" });
});

test("split explicit images open in message order", async () => {
  context.mocks.http.get("https://static.okou.io/illustrations/:name", () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  await reply(
    "![Train](https://static.okou.io/illustrations/train) · ![Book](https://static.okou.io/illustrations/book)",
  );
  const train = await screen.findByRole("img", { name: "Train" });
  loaded(getAction("button", "1 / 2 · Train").querySelector("img"), 128, 51);
  loaded(getAction("button", "2 / 2 · Book").querySelector("img"), 128, 128);
  await expect(
    screen.findByRole("img", { name: "Book" }),
  ).resolves.toBeVisible();
  click(train);
  const viewer = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Next image artifact", viewer));
  await waitFor(() => {
    expect(viewer.querySelector("img")).toHaveAttribute(
      "src",
      expect.stringContaining("/illustrations/book"),
    );
  });
});
