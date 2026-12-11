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

test("keeps the inline table as a table and offers the list view only in the expanded dialog", async () => {
  await renderTableChat(WIDE_TABLE, true);
  const inlineTable = screen.getByRole("table");
  expect(
    screen.queryByRole("radiogroup", { name: "Table view" }),
  ).not.toBeInTheDocument();

  const expandButton = await findFastControl("button", "Expand table");
  expandButton.focus();
  click(expandButton);

  const dialog = await screen.findByRole("dialog", {
    name: "2 rows · 5 columns",
  });
  const dialogTable = within(dialog).getByRole("table");
  expect(dialogTable).not.toBe(inlineTable);
  const primaryCell = within(dialogTable).getByText("Checkout");
  const secondaryCell = within(dialogTable).getByText("us-east-1");
  expect(primaryCell).not.toHaveAttribute("data-column-label");
  expect(secondaryCell).toHaveAttribute("data-column-label", "Region");
  expect(findButtonByLabel("Export", dialog)).toBeInTheDocument();

  const tableRadio = within(dialog).getByRole("radio", { name: "Table" });
  const listRadio = within(dialog).getByRole("radio", { name: "Bullet list" });
  expect(tableRadio).toBeChecked();

  click(listRadio);
  expect(listRadio).toBeChecked();
  // The checked segment restyles the same nodes through CSS; nothing remounts.
  expect(within(dialog).getByRole("table")).toBe(dialogTable);
  expect(within(dialogTable).getByText("Checkout")).toBe(primaryCell);
  expect(within(dialogTable).getByText("us-east-1")).toBe(secondaryCell);

  click(tableRadio);
  expect(tableRadio).toBeChecked();
  expect(within(dialog).getByRole("table")).toBe(dialogTable);

  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(expandButton).toHaveFocus();
  });
  expect(screen.getByRole("table")).toBe(inlineTable);
});

test("omits the list view toggle for single-column tables", async () => {
  await renderTableChat("| Invoice |\n| --- |\n| March |", true);
  await screen.findByText("1 row · 1 column");
  click(await findFastControl("button", "Expand table"));

  const dialog = await screen.findByRole("dialog", {
    name: "1 row · 1 column",
  });
  expect(within(dialog).getByText("March")).toBeInTheDocument();
  expect(
    within(dialog).queryByRole("radiogroup", { name: "Table view" }),
  ).not.toBeInTheDocument();
});
