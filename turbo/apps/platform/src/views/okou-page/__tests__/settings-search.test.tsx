import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { defaultBillingStatus } from "../../../mocks/handlers/api-billing.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  antigravityAccount,
  grokAccount,
} from "./personal-account-settings-fixtures.ts";

const context = testContext();

async function openSettings(
  section: string,
  switches?: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  await setupPage({
    context,
    path: `/?settings=${section}`,
    featureSwitches: {
      [FeatureSwitchKey.OkouDebug]: true,
      [FeatureSwitchKey.CustomShortcuts]: true,
      ...switches,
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
  ).resolves.toBeInTheDocument();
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
  expect(within(settings).getByRole("navigation")).toBeInTheDocument();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(settings).not.toBeInTheDocument();
  });
});

test.each([
  { enabled: "Grok", hidden: "Google AI", aliases: [] },
  { enabled: "Google AI", hidden: "Grok", aliases: ["agy", "Gemini"] },
])(
  "without shortcuts, search offers $enabled and omits $hidden when neither has accounts",
  async ({ enabled, hidden, aliases }) => {
    const { settings, search } = await openSettings("preference", {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: false,
      [FeatureSwitchKey.GrokSubscription]: enabled === "Grok",
      [FeatureSwitchKey.GeminiAntigravity]: enabled === "Google AI",
    });
    const results = within(settings);
    for (const term of aliases) {
      await fill(search, term);
      await results.findByRole("option", { name: /^Use more models/u });
    }
    await fill(search, enabled);
    click(await results.findByRole("option", { name: /^Use more models/u }));
    const card = await results.findByRole("region", { name: enabled });
    expect(within(card).getByText("Connect account")).toBeInTheDocument();
    await fill(search, hidden);
    await expect(
      results.findByText("No results found"),
    ).resolves.toBeInTheDocument();
  },
);

test.each([
  {
    title: "Grok",
    term: "grok",
    identity: grokAccount.label,
    list: { subscriptions: [], grokAccounts: [grokAccount] },
  },
  {
    title: "Google AI",
    term: "Antigravity",
    identity: "pilot@gmail.com",
    list: { subscriptions: [antigravityAccount()] },
  },
])(
  "Enter opens an existing $title account after returning to a late search result",
  async ({ title, term, identity, list }) => {
    const accounts = context.mocks.deferred<void>();
    context.mocks.api(
      thirdPartySubscriptionsMainContract.list,
      async ({ respond }) => {
        await accounts.promise;
        return respond(200, list);
      },
    );
    const { settings, search } = await openSettings("preference", {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: false,
      [FeatureSwitchKey.GrokSubscription]: false,
      [FeatureSwitchKey.GeminiAntigravity]: false,
    });
    const results = within(settings);
    await fill(search, term);
    search.blur();
    accounts.resolve();
    await results.findByRole("option", { name: /^Use more models/u });
    expect(search).not.toHaveFocus();
    search.focus();
    await userEvent.keyboard("{Enter}");
    const card = within(await results.findByRole("region", { name: title }));
    expect(card.getByText(identity)).toBeInTheDocument();
    expect(card.queryByText("Connect account")).toBeNull();
  },
);

test("Enter opens a Grok result that disappeared and returned without editing the query", async () => {
  let linked = true;
  context.mocks.api(thirdPartySubscriptionsMainContract.list, ({ respond }) => {
    return respond(200, {
      subscriptions: [],
      ...(linked ? { grokAccounts: [grokAccount] } : {}),
    });
  });
  const { settings, search } = await openSettings("preference", {
    [FeatureSwitchKey.GrokSubscription]: false,
  });
  const results = within(settings);
  const match = { name: /^Use more models/u };
  await fill(search, "grok");
  await results.findByRole("option", match);
  linked = false;
  context.mocks.ably.trigger("runModelsChanged");
  await results.findByText("No results found");
  linked = true;
  context.mocks.ably.trigger("runModelsChanged");
  await results.findByRole("option", match);
  await userEvent.keyboard("{Enter}");
  const card = await results.findByRole("region", { name: "Grok" });
  expect(within(card).getByText(grokAccount.label)).toBeInTheDocument();
});

test("A member never finds a setting that only administrators have", async () => {
  context.mocks.data.org({ role: "member" });
  const { settings, search } = await openSettings("preference");
  await fill(search, "delete workspace");
  await expect(
    within(settings).findByText("No results found"),
  ).resolves.toBeInTheDocument();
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

test("The closest name comes first, whatever the punctuation", async () => {
  const { settings, search } = await openSettings("general");
  await fill(search, "theme");
  await within(settings).findByRole("option", { name: /^Color theme/u });
  expect(resultNames(settings).slice(0, 2)).toStrictEqual([
    expect.stringMatching(/^Theme/u),
    expect.stringMatching(/^Color theme/u),
  ]);
  // The label is set with a curly apostrophe, which nobody types.
  await fill(search, "what's new");
  await waitFor(() => {
    return expect(resultNames(settings)[0]).toMatch(/^What’s new/u);
  });
  await fill(search, "?");
  await expect(
    within(settings).findByText("No results found"),
  ).resolves.toBeInTheDocument();
});

test("Clearing the search returns to the field and brings the pages back", async () => {
  const { settings, search } = await openSettings("general");
  await fill(search, "theme");
  await within(settings).findByRole("option", { name: /^Theme/u });
  const [clear] = queryAllByRoleFast("button", settings).filter((button) => {
    return button.getAttribute("aria-label") === "Clear search";
  });
  if (!clear) {
    throw new Error("Expected a button that clears the search");
  }
  await userEvent.click(clear);
  expect(within(settings).getByRole("navigation")).toBeInTheDocument();
  expect(search).toHaveValue("");
  expect(search).toHaveFocus();
});

test("A setting that is still loading does not take focus from someone typing", async () => {
  context.mocks.data.org({ role: "admin" });
  const billing = context.mocks.deferred<void>();
  context.mocks.api(billingStatusContract.get, async ({ respond }) => {
    await billing.promise;
    return respond(200, defaultBillingStatus());
  });
  const { settings, search } = await openSettings("general");
  await fill(search, "payment methods");
  click(
    await within(settings).findByRole("option", { name: /^Payment methods/u }),
  );
  await fill(search, "theme");
  billing.resolve();
  await within(settings).findByText("Payment methods");
  expect(search).toHaveFocus();
});

test("A result stops being the current one once the page changes", async () => {
  const { settings, search } = await openSettings("general");
  await fill(search, "image generation");
  click(
    await within(settings).findByRole("option", { name: /^Image generation/u }),
  );
  await waitFor(() => {
    return expect(
      within(settings).getByRole("option", { current: true }),
    ).toHaveTextContent(/^Image generation/u);
  });
  const usage = await within(settings).findByText("View usage");
  click(usage);
  await within(settings).findByRole("heading", { name: "Credit usage" });
  expect(within(settings).queryByRole("option", { current: true })).toBeNull();
});
