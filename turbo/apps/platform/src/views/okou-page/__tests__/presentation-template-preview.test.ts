import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { deck, serveDeck } from "./template-submission-fixtures.ts";

const context = testContext();

test("switching themes keeps the current reveal and revisiting the slide starts it over", async () => {
  serveDeck(
    context,
    `<section data-slide>Overview</section>
     <section data-slide style="background-color:var(--bg)">
       <p data-beat="1">Revenue</p>
       <p data-beat="2">Expenses</p>
     </section>`,
  );
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", deck.title));
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("1 / 2");
  const stage = within(dialog).getByRole("group", {
    name: deck.title + " slide preview",
  });
  const activeSlide = () => {
    const frame = within(stage).getByTitle<HTMLIFrameElement>(
      deck.title + " HTML preview",
    );
    return within(frame.contentDocument!.body);
  };

  click(getAction("button", "Preview next slide", dialog));
  await waitFor(() => {
    expect(activeSlide().getByText("Revenue")).toHaveAttribute(
      "aria-hidden",
      "true",
    );
  });
  click(stage);
  expect(activeSlide().getByText("Revenue")).not.toHaveAttribute("aria-hidden");

  click(getAction("button", "Deep dive", dialog));
  const revenue = activeSlide().getByText("Revenue");
  const slide = revenue.closest("section")!;
  expect(
    slide.ownerDocument.defaultView!.getComputedStyle(slide).backgroundColor,
  ).toBe("#0E2A33");
  expect(revenue).not.toHaveAttribute("aria-hidden");
  expect(activeSlide().getByText("Expenses")).toHaveAttribute(
    "aria-hidden",
    "true",
  );
  click(stage);
  expect(activeSlide().getByText("Expenses")).not.toHaveAttribute(
    "aria-hidden",
  );

  click(getAction("button", "Preview previous slide", dialog));
  expect(activeSlide().getByText("Overview")).toBeInTheDocument();
  click(getAction("button", "Preview next slide", dialog));
  expect(activeSlide().getByText("Revenue")).toHaveAttribute(
    "aria-hidden",
    "true",
  );
});

test("reopening a themed template reuses cached slides, strips Google Fonts from thumbnails, and never flashes default-theme thumbnails", async () => {
  let fetchCount = 0;
  const gate = context.mocks.deferred<void>();
  context.mocks.http.get(deck.embedUrl, async () => {
    fetchCount += 1;
    await gate.promise;
    return HttpResponse.html(
      `<!doctype html><html><head>
        <link rel="preconnect" href="https://fonts.googleapis.com" />
        <link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Poppins:wght@400&display=swap" />
      </head><body>
        <section data-slide style="background-color:var(--bg)">Slide 1</section>
        <section data-slide style="background-color:var(--bg)">Slide 2</section>
      </body></html>`,
    );
  });

  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", deck.title));
  const dialog = await screen.findByRole("dialog");

  // Pick a non-default theme before the HTML response resolves: slide 1 keeps
  // its themed cover image, while slide 2 shows a theme-colored placeholder
  // rather than the default-theme static PNG.
  click(await findAction("button", "Deep dive", dialog));
  const firstThumb = getAction("button", "Preview slide 1", dialog);
  const secondThumb = getAction("button", "Preview slide 2", dialog);
  expect(firstThumb.querySelector("img")).not.toBeNull();
  expect(secondThumb.querySelector("img")).toBeNull();
  expect(
    secondThumb.querySelector('[data-template-theme-placeholder="ocean-deep"]'),
  ).not.toBeNull();

  // Stage keeps full Google Fonts while thumbnails drop external font links.
  gate.resolve();
  await within(dialog).findByText("1 / 2");
  const stageFrame = within(dialog).getByTitle<HTMLIFrameElement>(
    `${deck.title} HTML preview`,
  );
  const secondThumbFrame = await waitFor(() => {
    const frame = secondThumb.querySelector("iframe");
    expect(frame).not.toBeNull();
    return frame!;
  });
  expect(stageFrame.getAttribute("srcdoc")).toContain("fonts.googleapis.com");
  expect(secondThumbFrame.getAttribute("srcdoc")).not.toContain(
    "fonts.googleapis.com",
  );
  expect(secondThumbFrame).toHaveAttribute("loading", "eager");
  await waitFor(() => {
    const doc = secondThumbFrame.contentDocument!;
    expect(
      doc.defaultView!.getComputedStyle(doc.querySelector("section")!)
        .backgroundColor,
    ).toBe("#0E2A33");
  });

  // Confirm theme, close dialog, and reopen: cached slides resolve without a
  // second HTTP request.
  click(getAction("button", "Use this template", dialog));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });

  click(await findAction("button", deck.title));
  const reopened = await screen.findByRole("dialog");
  await within(reopened).findByText("1 / 2");
  const reopenedSecondThumb = getAction("button", "Preview slide 2", reopened);
  expect(reopenedSecondThumb.querySelector("img")).toBeNull();
  expect(reopenedSecondThumb.querySelector("iframe")).not.toBeNull();
  expect(fetchCount).toBe(1);
});

test("non-default themed thumbnails fall back to static images when HTML preview loading fails", async () => {
  context.mocks.http.get(deck.embedUrl, () => {
    return new HttpResponse("unavailable", { status: 500 });
  });

  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Presentation"));
  click(await findAction("button", deck.title));
  const dialog = await screen.findByRole("dialog");
  click(await findAction("button", "Deep dive", dialog));

  const secondThumb = getAction("button", "Preview slide 2", dialog);
  await waitFor(() => {
    expect(secondThumb.querySelector("img")).not.toBeNull();
  });
  expect(
    secondThumb.querySelector("[data-template-theme-placeholder]"),
  ).toBeNull();
});
