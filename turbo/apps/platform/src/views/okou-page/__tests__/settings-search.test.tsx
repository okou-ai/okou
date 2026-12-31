import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  matchedParts,
  searchSettings,
} from "../components/settings/settings-search-match.ts";

const context = testContext();

async function openSettings(section: string) {
  await setupPage({
    context,
    path: `/?settings=${section}`,
    featureSwitches: {
      [FeatureSwitchKey.OkouDebug]: true,
      [FeatureSwitchKey.CustomShortcuts]: true,
    },
  });
  const settings = await screen.findByRole("dialog");
  const search = await within(settings).findByRole("combobox", {
    name: "Search settings",
  });
  return { settings, search };
}

function resultNames(settings: HTMLElement) {
  return within(settings)
    .queryAllByRole("option")
    .map((option) => {
      return option.textContent;
    });
}

test("Enter opens the page of the best match and lands on the setting", async () => {
  context.mocks.data.org({ role: "admin" });
  const { settings, search } = await openSettings("general");
  await fill(search, "color");
  await within(settings).findByRole("option", { name: /^Color theme/u });
  await userEvent.keyboard("{Enter}");
  await expect(
    within(settings).findByRole("heading", { name: "Preference" }),
  ).resolves.toBeVisible();
  await waitFor(() => {
    return expect(document.activeElement).toHaveTextContent(/^Color theme/u);
  });
  // The search stays, so the next result is one click away.
  expect(search).toHaveValue("color");
});

test("Escape clears the search before it closes Settings", async () => {
  const { settings, search } = await openSettings("preference");
  await fill(search, "theme");
  await within(settings).findByRole("option", { name: /^Theme/u });
  expect(within(settings).queryByRole("navigation")).toBeNull();
  await userEvent.keyboard("{Escape}");
  expect(search).toHaveValue("");
  expect(within(settings).getByRole("navigation")).toBeVisible();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(settings).not.toBeInTheDocument();
  });
});

test("A member never finds a setting that only administrators have", async () => {
  context.mocks.data.org({ role: "member" });
  const { settings, search } = await openSettings("preference");
  await fill(search, "delete workspace");
  await expect(
    within(settings).findByText("No results found"),
  ).resolves.toBeVisible();
  await fill(search, "openrouter");
  await waitFor(() => {
    return expect(resultNames(settings)).toStrictEqual([]);
  });
});

test("Every kind of row can be landed on", async () => {
  context.mocks.data.org({ role: "admin" });
  const { settings, search } = await openSettings("preference");
  const rows = [
    ["morning brief", /^Morning brief/u],
    ["send message with", /^Send message with/u],
    ["image generation", /^Image generation/u],
    ["indexeddb", /^IndexedDB storage/u],
    ["link transactions", /^(?:Link transactions|Purchase requests)/u],
    ["new chat", /^New chat/u],
    ["use more models", /^Use more models/u],
    ["payment methods", /^Payment methods/u],
  ] as const;
  for (const [query, row] of rows) {
    await fill(search, query);
    await waitFor(() => {
      return expect(resultNames(settings)[0]?.toLowerCase()).toContain(query);
    });
    const [best] = within(settings).getAllByRole("option");
    if (!best) {
      throw new Error(`No result for ${query}`);
    }
    click(best);
    await waitFor(() => {
      return expect(document.activeElement).toHaveTextContent(row);
    });
  }
});

function find(
  items: readonly { names: readonly string[]; terms: readonly string[] }[],
  query: string,
) {
  return searchSettings(items, query).map(({ names }) => {
    return names[0];
  });
}

test("The closest name comes first, and one letter only matches where a word begins", () => {
  const items = ["Email updates", "Email", "Theme", "Color theme"].map(
    (name) => {
      return { names: [name], terms: name === "Theme" ? ["Dark"] : [] };
    },
  );
  expect(find(items, "email")).toStrictEqual(["Email", "Email updates"]);
  expect(find(items, "theme")).toStrictEqual(["Theme", "Color theme"]);
  expect(find(items, "dark")).toStrictEqual(["Theme"]);
  expect(find(items, "m")).toStrictEqual([]);
});

test("A setting answers to its own language, to English and without accents", () => {
  const items = [
    { names: ["时区", "Time zone"], terms: [] },
    { names: ["Thème", "Theme"], terms: ["Foncé"] },
  ];
  expect(find(items, "区")).toStrictEqual(["时区"]);
  expect(find(items, "zone")).toStrictEqual(["时区"]);
  expect(find(items, "fonce")).toStrictEqual(["Thème"]);
  expect(matchedParts("Thème", "them")).toStrictEqual([
    { start: 0, text: "Thèm", matched: true },
    { start: 4, text: "e", matched: false },
  ]);
});
