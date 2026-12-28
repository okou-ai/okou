import { screen, waitFor, within } from "@testing-library/react";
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
  click(await findAction("button", "Preview template " + deck.title));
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
