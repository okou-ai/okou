// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  promptEvent,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();

const WIDE_TABLE = [
  "| Service | Region | Latency | Owner | Status |",
  "| --- | --- | --- | --- | --- |",
  "| Checkout | us-east-1 | 18ms | Rivera | Healthy |",
  "| Billing | eu-west-1 | 24ms | Chen | Degraded |",
].join("\n");

async function renderTableChat(text: string, enabled: boolean) {
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Summarize service health",
      }),
      assistantEvent({ id: crypto.randomUUID(), runId, seqId: 2, text }),
      completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }),
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches: {
      [FeatureSwitchKey.MarkdownTableReader]: enabled,
    },
  });
  await screen.findByText("2 rows · 5 columns").catch(() => {
    return screen.findByRole("table");
  });
}

function findButtonByLabel(
  label: string,
  container: HTMLElement = document.body,
) {
  return queryAllByRoleFast("button", container).find((button) => {
    return button.getAttribute("aria-label") === label;
  });
}

test("hides table reader controls when the beta feature switch is off", async () => {
  await renderTableChat(WIDE_TABLE, false);
  expect(
    screen.queryByRole("radiogroup", { name: "Table view" }),
  ).not.toBeInTheDocument();
  expect(findButtonByLabel("Expand table")).toBeUndefined();
});

test("switches between table and bullet list in CSS without remounting table cells", async () => {
  await renderTableChat(WIDE_TABLE, true);
  const table = screen.getByRole("table");
  const firstRowPrimary = within(table).getByText("Checkout");
  const firstRowSecondary = within(table).getByText("us-east-1");
  expect(firstRowPrimary).not.toHaveAttribute("data-column-label");
  expect(firstRowSecondary).toHaveAttribute("data-column-label", "Region");

  const card = table.closest(".group\\/table");
  expect(card).toBeInstanceOf(HTMLElement);

  const listRadio = screen.getByRole("radio", { name: "Bullet list" });
  const tableRadio = screen.getByRole("radio", { name: "Table" });
  expect(tableRadio).toBeChecked();

  click(listRadio);
  expect(listRadio).toBeChecked();
  expect(card).toHaveAttribute("data-table-view", "list");
  // Same DOM instances remain mounted; only the card attribute flips.
  expect(screen.getByRole("table")).toBe(table);
  expect(within(table).getByText("Checkout")).toBe(firstRowPrimary);
  expect(within(table).getByText("us-east-1")).toBe(firstRowSecondary);

  click(tableRadio);
  expect(tableRadio).toBeChecked();
  expect(card).toHaveAttribute("data-table-view", "table");
  expect(screen.getByRole("table")).toBe(table);
});

test("omits bullet-list toggle on single-column tables", async () => {
  await renderTableChat("| Invoice |\n| --- |\n| March |", true);
  await screen.findByText("1 row · 1 column");
  expect(
    screen.queryByRole("radiogroup", { name: "Table view" }),
  ).not.toBeInTheDocument();
  expect(findButtonByLabel("Expand table")).toBeInTheDocument();
});

test("preserves card head offset on expand and clamps head into view when collapsing from mid-list", async () => {
  await renderTableChat(WIDE_TABLE, true);
  const table = screen.getByRole("table");
  const card = table.closest(".group\\/table") as HTMLElement;
  const scroller = document.createElement("div");
  scroller.style.overflowY = "auto";
  card.parentElement?.insertBefore(scroller, card);
  scroller.appendChild(card);

  let scrollTop = 200;
  let cardDocTop = 320;
  let cardHeight = 240;
  Object.defineProperty(scroller, "scrollTop", {
    configurable: true,
    get() {
      return scrollTop;
    },
    set(value: number) {
      scrollTop = value;
    },
  });
  scroller.getBoundingClientRect = () => {
    return new DOMRect(0, 100, 720, 600);
  };
  card.getBoundingClientRect = () => {
    const isList = card.dataset.tableView === "list";
    const height = isList ? 1200 : cardHeight;
    // Simulate a downward layout shift during expansion before restoration.
    const drift = isList ? 40 : 0;
    return new DOMRect(0, 100 + (cardDocTop - scrollTop) + drift, 720, height);
  };

  // Case 1: Card head is visible (prevTop = 120). Expanding downward keeps head stationary.
  click(screen.getByRole("radio", { name: "Bullet list" }));
  expect(scrollTop).toBe(240);

  // Case 2: User scrolls deep into the tall bullet list (card head is now -700px above viewport),
  // then collapses back to a 240px table. Head clamps to 0 (top of scroller) instead of vanishing.
  scrollTop = 1020;
  cardDocTop = 320;
  cardHeight = 240;
  click(screen.getByRole("radio", { name: "Table" }));
  expect(scrollTop).toBe(320);
});

test("opens wide table dialog with dimensions and export, and restores focus on Escape", async () => {
  await renderTableChat(WIDE_TABLE, true);
  const expandButton = await findFastControl("button", "Expand table");
  expandButton.focus();
  click(expandButton);

  const dialog = await screen.findByRole("dialog", {
    name: "2 rows · 5 columns",
  });
  expect(within(dialog).getByText("Checkout")).toBeInTheDocument();
  expect(within(dialog).getByText("Degraded")).toBeInTheDocument();
  expect(findButtonByLabel("Export", dialog)).toBeInTheDocument();
  expect(findButtonByLabel("Close", dialog)).toBeInTheDocument();

  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(expandButton).toHaveFocus();
  });
});
