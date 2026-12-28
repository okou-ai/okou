import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse } from "msw";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
  queryAction,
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

test("keeps the list marker, caption and supporting links together", async () => {
  await reply(
    [
      `- [Web](${prefix}wide.png)，共享设备样例排序正确。`,
      `- **[组合态](${prefix}one.png)** · [发送成功](${prefix}two.jpg) · [真机验收记录](${prefix}notes.pdf)`,
      `- ![图示](${prefix}inline.png)，仍在条目内。`,
    ].join("\n"),
  );
  const web = await findAction("link", "Web");
  expect(web.closest("li")).toHaveTextContent("Web，共享设备样例排序正确。");
  expect(getAction("link", "组合态").closest("li")).toHaveTextContent(
    "组合态 · 发送成功 · 真机验收记录",
  );
  expect(getAction("link", "图示").closest("li")).toHaveTextContent(
    "图示，仍在条目内。",
  );
  expect(screen.queryByRole("img", { name: "Web" })).toBeNull();
});

test("nine numbered references stay inline, even when the gallery is enabled", async () => {
  context.mocks.http.get(prefix + ":name", () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  const links = Array.from({ length: 9 }, (_, index) => {
    return `[${index + 1}](${prefix}${index + 1}.png)`;
  });
  await reply(`- ${links.join(" · ")}`);
  const first = await findAction("link", "1");
  expect(first.closest("li")).toHaveTextContent(
    "1 · 2 · 3 · 4 · 5 · 6 · 7 · 8 · 9",
  );
  expect(getAction("link", "9")).toHaveAttribute("href", prefix + "9.png");
  expect(queryAction("button", "1 / 9 · 1")).toBeNull();
  click(getAction("link", "8"));
  const viewer = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Next image artifact", viewer));
  await waitFor(() => {
    expect(viewer.querySelector("img")).toHaveAttribute(
      "src",
      expect.stringContaining("9.png"),
    );
  });
});

test("prose, headings and linked images separate standalone preview runs", async () => {
  await reply(
    [
      `![Before](${prefix}first.png)`,
      `Read ![Example](${prefix}mixed.png) here.`,
      `![After](${prefix}last.png)`,
      "## Results",
      `![Final](${prefix}result.png)`,
    ].join("\n\n"),
  );
  await screen.findByRole("img", { name: "Before" });
  expect(getAction("link", "Example").closest("p")).toHaveTextContent(
    "Read Example here.",
  );
  await screen.findByRole("img", { name: "After" });
  await screen.findByRole("img", { name: "Final" });
});

test("adjacent image and video previews switch in place without moving across prose", async () => {
  await reply(
    [
      "Before",
      `![01](${prefix}one.png)`,
      `![02](${prefix}two.jpg)`,
      `![Film](${prefix}movie.mp4)`,
      "after",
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
  expect(screen.queryByRole("img", { name: "01" })).toBeNull();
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

test("returning to a failed video after loading another lets the reader retry playback", async () => {
  await reply(`![Lake](${prefix}lake.mp4)\n\n![Trail](${prefix}trail.mp4)`);
  const lake = await screen.findByLabelText("Lake");
  fireEvent.error(lake);
  expect(screen.getByText("Lake").closest("a")).toHaveAttribute(
    "href",
    prefix + "lake.mp4",
  );

  click(getAction("button", "2 / 2 · Trail"));
  const trail = await screen.findByLabelText("Trail");
  Object.defineProperties(trail, {
    videoWidth: { value: 640 },
    videoHeight: { value: 400 },
  });
  fireEvent.loadedMetadata(trail);
  click(getAction("button", "1 / 2 · Lake"));
  const retry = await screen.findByLabelText("Lake");
  expect(retry).toHaveAttribute("src", prefix + "lake.mp4");
  expect(retry).toHaveAttribute("controls");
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
  await findAction("link", "Long");
  expect(screen.queryByRole("img", { name: "Long" })).toBeNull();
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
  await reply(`![01](${prefix}one.png)\n\n![02](${prefix}two.jpg)`);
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

test("a prepared neighbour stays sharp on a swipe and a return tap, even when other images finish late", async () => {
  await reply(
    `![A](${prefix}a.png)\n\n![B](${prefix}b.png)\n\n![C](${prefix}c.png)`,
  );
  const first = await screen.findByRole("img", { name: "A" });
  const next = await screen.findByAltText("B");
  expect(next).toHaveAttribute("src", expect.stringContaining("width=1080"));
  expect(screen.queryByAltText("C")).toBeNull();
  loaded(next, 1080, 720);
  loaded(first, 1080, 810);
  expect(screen.queryByRole("img", { name: "B" })).toBeNull();
  fireEvent.touchStart(first, { touches: [{ clientX: 160, clientY: 110 }] });
  fireEvent.touchEnd(first, {
    changedTouches: [{ clientX: 60, clientY: 110 }],
  });
  loaded(await screen.findByAltText("C"), 1080, 900);
  const selected = screen.getByRole("img", { name: "B" });
  expect(
    selected.closest("a")?.querySelector('img[aria-hidden="true"]'),
  ).toBeNull();
  click(getAction("button", "1 / 3 · A"));
  const again = screen.getByRole("img", { name: "A" });
  expect(
    again.closest("a")?.querySelector('img[aria-hidden="true"]'),
  ).toBeNull();
});

test("a failed neighbour can retry on selection without obscuring the active image", async () => {
  await reply(`![A](${prefix}a.png)\n\n![B](${prefix}b.png)`);
  const first = await screen.findByRole("img", { name: "A" });
  loaded(first, 1080, 720);
  fireEvent.error(await screen.findByAltText("B"));
  expect(screen.getByRole("img", { name: "A" })).toBeVisible();
  click(getAction("button", "2 / 2 · B"));
  const retry = await screen.findByRole("img", { name: "B" });
  loaded(retry, 1080, 810);
  expect(retry).toBeVisible();
});

test("the gallery reuses a tall attachment preview while the selected image loads", async () => {
  await reply(`![01](${prefix}one.png)\n\n![02](${prefix}two.jpg)`);
  const second = await findAction("button", "2 / 2 · 02");
  loaded(getAction("button", "1 / 2 · 01").querySelector("img"), 128, 278);
  click(second);
  const selected = await screen.findByRole("img", { name: "02" });
  const frame = selected.closest("a");
  const placeholder = frame?.querySelector('img[aria-hidden="true"]');
  const thumbnail = second.querySelector("img");
  loaded(thumbnail, 128, 1782);
  expect(second).toHaveAttribute("aria-pressed", "true");
  expect(thumbnail).toHaveAttribute(
    "src",
    expect.stringContaining("width=128,height=2048,fit=scale-down"),
  );
  expect(placeholder).toHaveAttribute("src", thumbnail?.getAttribute("src"));
  Object.defineProperties(selected, {
    naturalWidth: { value: 155 },
    naturalHeight: { value: 2160 },
  });
  fireEvent.load(selected);
  expect(placeholder).not.toBeInTheDocument();
  expect(selected).toBeVisible();
});

test("gallery thumbnails resize supported direct images and retain external URLs", async () => {
  const asset = "https://static.okou.io/illustrations/letter.png";
  const outside = "https://images.example.org/cover.jpg";
  await reply(`![Letter](${asset})\n\n![Cover](${outside})`);
  const frame = await screen.findByRole("img", { name: "Letter" });
  expect(frame).toHaveAttribute(
    "src",
    expect.stringContaining("width=1080,height=2160"),
  );
  expect(frame.closest("a")).toHaveAttribute("href", asset);
  const small = getAction("button", "1 / 2 · Letter").querySelector("img");
  expect(small).toHaveAttribute(
    "src",
    expect.stringContaining("width=128,height=2048,fit=scale-down"),
  );
  const cover = getAction("button", "2 / 2 · Cover");
  expect(cover.querySelector("img")).toHaveAttribute("src", outside);
  click(cover);
  const external = await screen.findByRole("img", { name: "Cover" });
  expect(external).toHaveAttribute("src", outside);
});

test("cancelled and short drags keep the selection and never mount an adjacent player", async () => {
  await reply(`![Photo](${prefix}one.png)\n\n![Film](${prefix}movie.mp4)`);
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

test("a wide cover and eight squares stay together in message and viewer order", async () => {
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
        return `![${name}](${prefix}${name}.png)`;
      })
      .join("\n\n"),
  );
  loaded(await screen.findByRole("img", { name: "Train" }), 1080, 432);
  for (const name of labels.slice(1)) {
    const button = await findAction(
      "button",
      `${labels.indexOf(name) + 1} / 9 · ${name}`,
    );
    loaded(button.querySelector("img"), 128, 128);
  }
  loaded(getAction("button", "1 / 9 · Train").querySelector("img"), 128, 51);
  expect(getAction("button", "1 / 9 · Train")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(getAction("button", "9 / 9 · Path"));
  await expect(
    screen.findByRole("img", { name: "Path" }),
  ).resolves.toBeVisible();
  click(getAction("button", "1 / 9 · Train"));
  const train = await screen.findByRole("img", { name: "Train" });
  expect(
    train.closest("a")?.querySelector('img[aria-hidden="true"]'),
  ).toBeNull();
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

test("portrait thumbnails without preset dimensions narrow the gallery to the widest image", async () => {
  await reply(`![A](${prefix}a.png)\n\n![B](${prefix}b.png)`);
  const first = await findAction("button", "1 / 2 · A");
  const second = getAction("button", "2 / 2 · B");
  loaded(second.querySelector("img"), 150, 200);
  loaded(first.querySelector("img"), 100, 200);
  const preview = screen.getByRole("img", { name: "A" });
  expect(preview.closest("[style*='aspect-ratio']")).toHaveStyle({
    aspectRatio: "0.75",
  });
});

test("late thumbnails preserve the selection and swipe order across different shapes", async () => {
  await reply(
    `![A](${prefix}a.png)\n\n![B](${prefix}b.png)\n\n![C](${prefix}c.png)`,
  );
  const selectSecond = await findAction("button", "2 / 3 · B");
  click(selectSecond);
  const second = await screen.findByRole("img", { name: "B" });
  loaded(getAction("button", "1 / 3 · A").querySelector("img"), 128, 64);
  loaded(getAction("button", "2 / 3 · B").querySelector("img"), 64, 128);
  loaded(getAction("button", "3 / 3 · C").querySelector("img"), 128, 128);
  expect(getAction("button", "2 / 3 · B")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  fireEvent.touchStart(second, { touches: [{ clientX: 180, clientY: 120 }] });
  fireEvent.touchEnd(second, {
    changedTouches: [{ clientX: 60, clientY: 120 }],
  });
  await expect(screen.findByRole("img", { name: "C" })).resolves.toBeVisible();
});

test("a failed standalone image keeps its original destination", async () => {
  await reply(`![Letter](${prefix}letter.png)`);
  const image = await screen.findByRole("img", { name: "Letter" });
  loaded(image, 900, 1200);
  fireEvent.error(image);
  const fallback = screen.getByText("Letter");
  expect(fallback.closest("a")).toHaveAttribute("href", prefix + "letter.png");
});

test("explicit images open in message order", async () => {
  context.mocks.http.get("https://static.okou.io/illustrations/:name", () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  await reply(
    "![Train](https://static.okou.io/illustrations/train)\n\n![Book](https://static.okou.io/illustrations/book)",
  );
  const train = await screen.findByRole("img", { name: "Train" });
  loaded(getAction("button", "1 / 2 · Train").querySelector("img"), 128, 51);
  loaded(getAction("button", "2 / 2 · Book").querySelector("img"), 128, 128);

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

test("sized previews separate consecutive heights before load and keep viewer order", async () => {
  context.mocks.http.get(prefix + ":name", () => {
    return new HttpResponse(null, { headers: { "Content-Type": "image/png" } });
  });
  await reply(
    [
      `![Train](<${prefix}train.png> "1600x900")`,
      `![Beach](<${prefix}beach.png> "800x450")`,
      `![Book](<${prefix}book.png> "900x1200")`,
      `![Letter](<${prefix}letter.png> "750x1000")`,
      `![Sky](<${prefix}sky.png> "1600x900")`,
    ].join("\n\n"),
  );

  await screen.findByRole("img", { name: "Train" });
  const book = getAction("button", "1 / 2 · Book");
  expect(book).toHaveAttribute("aria-pressed", "true");
  expect(screen.getByRole("img", { name: "Sky" })).toBeVisible();
  click(getAction("button", "2 / 2 · Beach"));
  const beach = await screen.findByRole("img", { name: "Beach" });
  loaded(beach, 800, 450);
  expect(book).toHaveAttribute("aria-pressed", "true");
  expect(beach.closest("a")).toHaveAttribute("href", prefix + "beach.png");
  click(beach);
  const viewer = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Next image artifact", viewer));
  await waitFor(() => {
    expect(viewer.querySelector("img")).toHaveAttribute(
      "src",
      expect.stringContaining("book.png"),
    );
  });
});

test("includes exactly 10% across the entire row and keeps long previews together", async () => {
  await reply(
    [
      `<img alt="A" src="${prefix}a.png" width="480" height="700">`,
      `![B](${prefix}b.png "480x770")`,
      `![C](${prefix}c.png "480x771")`,
      `![Phone](${prefix}phone.png "1080x2160")`,
      `![D](${prefix}d.png "1080x15040")`,
      `![E](${prefix}e.png "1080x2400")`,
    ].join("\n\n"),
  );
  await screen.findByRole("img", { name: "A" });
  click(getAction("button", "2 / 2 · B"));
  await expect(screen.findByRole("img", { name: "B" })).resolves.toBeVisible();
  expect(screen.getByRole("img", { name: "C" })).toBeVisible();
  expect(screen.getByRole("img", { name: "Phone" })).toBeVisible();
  await expect(
    screen.findByRole("img", { name: "D" }),
  ).resolves.toHaveAttribute(
    "src",
    expect.stringContaining("width=588,fit=scale-down"),
  );
  click(getAction("button", "2 / 2 · E"));
  await expect(screen.findByRole("img", { name: "E" })).resolves.toBeVisible();
});

test("ordinary titles and invalid sizes never split a legacy gallery", async () => {
  await reply(
    `![One](${prefix}a.png "10x0")\n\n![Two](${prefix}b.png "A 2x3 print")\n\n![Three](${prefix}c.png "4x5.5")`,
  );
  await findAction("button", "1 / 3 · One");
  click(getAction("button", "3 / 3 · Three"));
  await expect(
    screen.findByRole("img", { name: "Three" }),
  ).resolves.toBeVisible();
});

test("marked rows show the image beside its own title and description", async () => {
  await reply(
    [
      `![Style](<${prefix}style.png> "image_list 600x600") Use soft light.`,
      `![Shape](<${prefix}shape.png> "image_list") Keep a clear outline.`,
      `![Evidence](<${prefix}e.png> "image_list") See [details](${prefix}notes.pdf)`,
    ].join("\n\n"),
  );
  const first = await screen.findByRole("img", { name: "Style" });
  expect(first.closest("a")).toHaveAttribute("href", prefix + "style.png");
  expect(screen.getByText("Style")).toAppearBefore(
    screen.getByText("Use soft light."),
  );
  expect(screen.getByText("Use soft light.")).toAppearBefore(
    screen.getByText("Shape"),
  );
  expect(screen.getByText("Keep a clear outline.")).toBeVisible();
  expect(getAction("link", "details")).toHaveAttribute(
    "href",
    prefix + "notes.pdf",
  );
  expect(getAction("link", "Evidence")).toBeVisible();
});

test("comparison grids show all sizes together and stop before a normal gallery", async () => {
  await reply(
    [
      `![Tall](${prefix}tall.png "image_grid 100x200")`,
      `![Wide](${prefix}wide.png "image_grid 500x200")`,
      `![Square](${prefix}square.png "image_grid")`,
      `![A](${prefix}a.png)`,
      `![B](${prefix}b.png)`,
    ].join("\n\n"),
  );
  for (const label of ["Tall", "Wide", "Square"]) {
    await screen.findByRole("img", { name: label });
  }
  expect(getAction("button", "1 / 2 · A")).toBeVisible();
});

function replyWithInlineZoom(markdown: string, inlineZoom = true) {
  return setupPage({
    context,
    path: completedMarkdownReply(context, markdown),
    featureSwitches: {
      [FeatureSwitchKey.ChatMediaGallery]: true,
      [FeatureSwitchKey.ChatInlineImageZoom]: inlineZoom,
    },
  });
}

test("inline image zoom stays disabled when the feature switch is off", async () => {
  await replyWithInlineZoom(`![Card](${prefix}card.png)`, false);
  const image = await screen.findByRole("img", { name: "Card" });
  expect(screen.queryByTestId("chat-inline-zoom-controls")).toBeNull();
  expect(image.closest("a")).toHaveAttribute("href", prefix + "card.png");
});

test("inline image zoom supports double-click, controls, dragging, Escape reset, and opening the sidebar preview", async () => {
  await replyWithInlineZoom(`![Card](${prefix}card.png)`);
  const image = await screen.findByRole("img", { name: "Card" });
  loaded(image, 1200, 800);

  const frame = await screen.findByTestId("chat-inline-zoom-frame");
  const canvas = screen.getByTestId("chat-inline-zoom-canvas");
  const transform = screen.getByTestId("chat-inline-zoom-transform");
  Object.defineProperties(frame, {
    clientWidth: { value: 400, configurable: true },
    clientHeight: { value: 300, configurable: true },
  });
  frame.getBoundingClientRect = () => {
    return new DOMRect(0, 0, 400, 300);
  };
  canvas.getBoundingClientRect = () => {
    return new DOMRect(0, 0, 400, 300);
  };

  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "100%",
  );
  expect(screen.getByTestId("chat-inline-zoom-out")).toBeDisabled();
  expect(screen.queryByTestId("chat-inline-zoom-reset")).toBeNull();
  // Full-resolution image is not requested until the reader zooms in.
  expect(frame.querySelectorAll("img")).toHaveLength(1);

  // Double-click zooms to 180% anchored near the bottom-right quadrant without opening the sidebar.
  fireEvent.doubleClick(canvas, { clientX: 300, clientY: 225 });
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "180%",
  );
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  expect(screen.getByTestId("chat-inline-zoom-reset")).toBeEnabled();
  expect(transform.style.transform).toContain("scale(1.8)");
  expect(frame.querySelectorAll("img")).toHaveLength(2);

  // Dragging pans the zoomed image within its clamped bounds.
  fireEvent.pointerDown(canvas, {
    button: 0,
    pointerId: 1,
    clientX: 200,
    clientY: 150,
  });
  fireEvent.pointerMove(canvas, {
    pointerId: 1,
    clientX: 260,
    clientY: 180,
  });
  fireEvent.pointerUp(canvas, { pointerId: 1, clientX: 260, clientY: 180 });
  const pannedTransform = transform.style.transform;
  expect(pannedTransform).toContain("scale(1.8)");

  // Pressing Escape resets zoom back to 100%.
  fireEvent.keyDown(canvas, { key: "Escape" });
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "100%",
  );
  expect(screen.queryByTestId("chat-inline-zoom-reset")).toBeNull();

  // Button zoom-in steps from 100% -> 140%, and double-clicking while zoomed resets to 100%.
  click(screen.getByTestId("chat-inline-zoom-in"));
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "140%",
  );
  fireEvent.doubleClick(canvas, { clientX: 200, clientY: 150 });
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "100%",
  );

  // Top-right Expand link still opens the full sidebar preview.
  click(getAction("link", "Preview Card"));
  await screen.findByTestId("artifact-sidebar");
});

test("inline image zoom leaves normal wheel scrolling alone, zooms on Ctrl+wheel, and resets on slide switch", async () => {
  await replyWithInlineZoom(
    `![First](${prefix}first.png)\n\n![Second](${prefix}second.png)`,
  );
  const first = await screen.findByRole("img", { name: "First" });
  loaded(first, 1200, 800);

  const frame = await screen.findByTestId("chat-inline-zoom-frame");
  Object.defineProperties(frame, {
    clientWidth: { value: 400, configurable: true },
    clientHeight: { value: 300, configurable: true },
  });
  frame.getBoundingClientRect = () => {
    return new DOMRect(0, 0, 400, 300);
  };

  const wheelOn = (
    target: HTMLElement,
    deltaY: number,
    opts: WheelEventInit = {},
  ) => {
    // Happy DOM's WheelEvent drops modifier keys; preserve pointer modifiers and wheel units.
    const event = new MouseEvent("wheel", {
      bubbles: true,
      cancelable: true,
      ...opts,
    });
    Object.defineProperties(event, {
      deltaX: { value: 0 },
      deltaY: { value: deltaY },
      deltaMode: { value: opts.deltaMode ?? 0 },
    });
    fireEvent(target, event);
    return event;
  };

  // Ordinary wheel scrolling must not be prevented or zoom the image.
  const normalWheel = wheelOn(frame, -120);
  expect(normalWheel.defaultPrevented).toBeFalsy();
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "100%",
  );

  // Pinch / Ctrl+wheel prevents page zoom and zooms the image in place.
  const pinchWheel = wheelOn(frame, -60, {
    ctrlKey: true,
    clientX: 200,
    clientY: 150,
  });
  expect(pinchWheel.defaultPrevented).toBeTruthy();
  expect(Number(frame.dataset.zoomScale)).toBeGreaterThan(1);

  // Switching to the second slide resets inline zoom back to 100%.
  click(getAction("button", "2 / 2 · Second"));
  await screen.findByRole("img", { name: "Second" });
  expect(screen.getByTestId("chat-inline-zoom-level")).toHaveTextContent(
    "100%",
  );
});
