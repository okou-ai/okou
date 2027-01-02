import {
  billingUsagePackCreditsContract,
  billingUsagePackCatalogContract,
  billingUsagePackManagementContract,
  type UsagePackCreditsResponse,
} from "@okouai/api-contracts/contracts/billing";
import {
  usageRecordContract,
  type UsageRecordRow,
} from "@okouai/api-contracts/contracts/usage-record";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import {
  setupPage,
  click,
  queryAllByRoleFast,
  fill,
} from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  action,
  billing,
  setBilling,
  packages,
} from "./workspace-billing-fixtures.ts";
import {
  createChatRunFixtures,
  RUN_PATH,
  RUN_THREAD_ID,
  promptEvent,
  assistantEvent,
  completedEvent,
} from "./chat-run-test-fixtures.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { personalModelProviderAccountsByIdContract as accounts } from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  providerGroup,
  personalAccount,
  serveClaudeLogin,
  usageWindow,
} from "./personal-account-settings-fixtures.ts";

const context = testContext();

const march = "2026-03-21T12:00:00.000Z",
  expiry = "2026-04-01T14:00:00.000Z";
function emptyBalance() {
  return {
    totalCredits: 0,
    bonusCredits: 0,
    purchasedCredits: 0,
    creditGrants: [],
  };
}
function grant(
  grantType: "purchased" | "bonus",
  amount: number,
  remaining = amount,
) {
  return {
    grantType,
    id: grantType + "-march",
    amount,
    remaining,
    createdAt: "2026-03-02T12:00:00Z",
    expiresAt: expiry,
  };
}
function balances(body: UsagePackCreditsResponse) {
  context.mocks.api(billingUsagePackCreditsContract.get, ({ respond }) => {
    return respond(200, body);
  });
}
function settings(role: "member" | "admin", section = "usage", origin = "/") {
  mockNow(new Date(march), context.signal);
  const userId = role === "admin" ? "mira" : "theo";
  context.mocks.data.org({ id: "org_lighthouse", name: "Lighthouse", role });
  context.mocks.data.orgMembers({
    name: "Lighthouse",
    role,
    members: [
      {
        userId: "mira",
        firstName: "Mira",
        lastName: "Patel",
        email: "mira@example.org",
        role: "admin",
        imageUrl: "",
        joinedAt: march,
      },
      {
        userId: "theo",
        firstName: "Theo",
        lastName: "Green",
        email: "theo@example.org",
        role: "member",
        imageUrl: "",
        joinedAt: march,
      },
    ],
  });
  return setupPage({
    context,
    path: origin + "?settings=" + section,
    host: "app.okou.ai",
    auth: {
      user: {
        id: userId,
        fullName: role === "admin" ? "Mira Patel" : "Theo Green",
        email: userId + "@example.org",
      },
      organization: {
        activeOrg: { id: "org_lighthouse", name: "Lighthouse" },
        memberships: [{ id: "org_lighthouse", role: "org:" + role }],
      },
    },
  });
}
test("personal-usage-tab-001 Theo sees each purchased and bonus addition with its expiry and remaining balance", async () => {
  balances({
    purchasedCredits: 20_000,
    totalCredits: 20_400,
    bonusCredits: 400,
    hasUsagePack: true,
    creditGrants: [
      grant("purchased", 25_000, 20_000),
      { ...grant("bonus", 400), expiresAt: "2026-03-28T12:00:00Z" },
    ],
  });
  setBilling(context, () => {
    return billing("pro", { credits: 12_500 });
  });
  await settings("member");
  const card = await screen.findByTestId("usage-pack-credit-card");
  await within(card).findByText("20,400");
  expect(
    within(card).getByTestId("usage-pack-credit-purchased"),
  ).toHaveAccessibleName(/Purchased.*20,000/u);
  expect(within(card).getByText("Credit additions")).toBeInTheDocument();
  const table = within(card).getByRole("table", { name: "Credit additions" });
  expect(
    queryAllByRoleFast("columnheader", table).map((header) => {
      return header.textContent;
    }),
  ).toStrictEqual(["Date", "Expires", "Credits", "Left"]);
  for (const [id, expires, amount, left] of [
    ["purchased-march", "Apr 1, 2026", "+25,000", "20,000"],
    ["bonus-march", "Mar 28, 2026", "+400", "400"],
  ]) {
    const row = within(table).getByTestId("usage-pack-credit-grants-" + id);
    expect(
      queryAllByRoleFast("cell", row).map((cell) => {
        return cell.textContent;
      }),
    ).toStrictEqual(["Mar 2, 2026", expires, amount, left]);
  }
  expect(screen.queryByTestId("credit-balance-info")).toBeNull();
  expect(screen.queryByTestId("credit-balance-see-usage")).toBeNull();
  expect(screen.queryByTestId("usage-pack-credit-configure")).toBeNull();
});
test("personal-usage-tab-007 Theo's one-time bonus remains available without a recurring package", async () => {
  balances({
    ...emptyBalance(),
    totalCredits: 10_000,
    bonusCredits: 10_000,
    hasUsagePack: false,
    creditGrants: [grant("bonus", 10_000)],
  });
  await settings("member");
  const card = await screen.findByTestId("usage-pack-credit-card");
  await expect(
    within(card).findByTestId("usage-pack-credit-bonus"),
  ).resolves.toHaveAccessibleName(/Bonus.*10,000/u);
  const row = within(card).getByTestId("usage-pack-credit-grants-bonus-march");
  expect(within(row).getByText("+10,000")).toBeInTheDocument();
  expect(within(row).getByText("10,000")).toBeInTheDocument();
});
test("personal-usage-tab-006 An Atom-granted Pro administrator can start choosing packages from an empty balance", async () => {
  balances({ ...emptyBalance(), hasUsagePack: false });
  setBilling(context, () => {
    return billing("pro", {
      subscriptionStatus: "atom_grant",
      hasSubscription: false,
    });
  });
  packages(context);
  await settings("admin");
  const card = await screen.findByTestId("usage-pack-credit-card");
  await expect(within(card).findByText("0")).resolves.toBeInTheDocument();
  click(await action("Configure member packages", card));
  await screen.findByRole("heading", { name: "Choose a plan" });
});
test("personal-usage-tab-008 An administrator sees Theo's assigned package and its actual discount on the member step", async () => {
  balances({ ...emptyBalance(), hasUsagePack: true });
  setBilling(context, () => {
    return billing("pro");
  });
  context.mocks.api(billingUsagePackCatalogContract.get, ({ respond }) => {
    return respond(200, {
      teamBasePriceUsd: 160,
      usagePacks: [
        {
          usagePackUsd: 20,
          priceUsd: 20,
          purchasedCredits: 20_000,
          bonusCredits: 400,
          totalCredits: 20_400,
        },
      ],
    });
  });
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(200, {
      tier: "pro",
      currentPeriodEnd: expiry,
      allocations: [
        {
          id: crypto.randomUUID(),
          memberId: "theo",
          usagePackUsd: 20,
          currentPeriodEnd: expiry,
          pendingChange: null,
        },
      ],
    });
  });
  await settings("admin");
  click(
    await action(
      "Configure member packages",
      await screen.findByTestId("usage-pack-credit-card"),
    ),
  );
  await screen.findByText("Step 2 of 3");
  await expect(
    screen.findByRole("combobox", { name: "Usage for Theo Green" }),
  ).resolves.toHaveTextContent("20,400 credits · 2% off");
});
test("personal-usage-tab-009 Mira can distinguish a funded member, an unfunded member, and the organization balance", async () => {
  balances({
    ...emptyBalance(),
    memberCredits: [
      {
        memberId: "theo",
        totalCredits: 20_400,
        purchasedCredits: 20_000,
        bonusCredits: 400,
        creditGrants: [grant("purchased", 20_000), grant("bonus", 400)],
      },
    ],
  });
  setBilling(context, () => {
    return billing("pro", { credits: 12_500 });
  });
  await settings("admin");
  click(await action("View member balances"));
  const dialog = await screen.findByRole("dialog", {
    name: "Member usage pack credits",
  });
  for (const [id, name, amount] of [
    ["theo", "Theo Green", "20,400"],
    ["mira", "Mira Patel", "0"],
  ]) {
    const member = within(dialog).getByTestId("usage-pack-member-credit-" + id);
    for (const label of [name, id + "@example.org", amount]) {
      expect(within(member).getByText(label)).toBeInTheDocument();
    }
  }
  const theo = within(dialog).getByTestId("usage-pack-member-credit-theo");
  click(within(theo).getByTestId("usage-pack-member-theo-grants-toggle"));
  const row = await within(theo).findByText("+20,000");
  const entry = row.parentElement!;
  expect(within(entry).getByText("20,000")).toBeInTheDocument();
  expect(within(entry).getByText("Mar 2, 2026")).toBeInTheDocument();
  expect(within(entry).getByText("Apr 1, 2026")).toBeInTheDocument();
  entry.focus();
  await screen.findByText("Purchased", {
    selector: "[data-slot=tooltip-content] *",
  });
  await screen.findByText("Expires Apr 1, 2026");
  click(await action("Close", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(
    within(await screen.findByTestId("credit-balance-info")).getByText(
      "12,500",
    ),
  ).toBeInTheDocument();
});
function record(
  title: string,
  credits: number,
  date = march,
  threadId = crypto.randomUUID() as string,
): UsageRecordRow {
  return {
    title,
    threadId,
    credits,
    tokens: credits * 2,
    member: null,
    lastActivityAt: date,
    breakdown: [],
  };
}
test("personal-usage-tab-010 Theo's dated records regroup data search and load his seven-day range", async () => {
  const rows = [
    record("March planning", 1083),
    record("Slack recap", 1),
    ...Array.from({ length: 19 }, (_, index) => {
      return record("March check " + String(index + 1), 1);
    }),
  ];
  rows[0]!.breakdown = [
    {
      kind: "connector",
      credits: 480,
      providers: [
        {
          provider: "catalog",
          credits: 480,
          usageKinds: [{ kind: "commerce", credits: 480 }],
        },
      ],
    },
    {
      kind: "other",
      credits: 603,
      providers: [
        {
          provider: "archive",
          credits: 603,
          usageKinds: [
            { kind: "data-search", credits: 600 },
            { kind: "translation", credits: 3 },
          ],
        },
      ],
    },
  ];
  const week = record("March 18 forecast", 4, "2026-03-18T09:00:00Z"),
    audit = record("Feb 28 audit", 32, "2026-02-28T09:00:00Z");
  const source = [...rows, week, audit];
  context.mocks.api(usageRecordContract.get, ({ query, respond }) => {
    expect(query.scope).toBe("mine");
    const start = query.range === "7d" ? "2026-03-15" : "2026-03-21";
    const available = source.filter((row) => {
      return row.lastActivityAt >= start;
    });
    const offset = (query.page - 1) * query.pageSize;
    return respond(200, {
      period: { start, end: "2026-03-22" },
      rows: available.slice(offset, offset + query.pageSize),
      totalCredits: available.reduce((n, row) => {
        return n + row.credits;
      }, 0),
      pagination: {
        page: query.page,
        pageSize: query.pageSize,
        total: available.length,
      },
    });
  });
  await settings("member", "usage-records");
  await screen.findByText("March planning");
  await screen.findByText("Slack recap");
  expect(screen.getByText("21 threads").parentElement).toHaveTextContent(
    /1\.1K credits/u,
  );
  expect(screen.getAllByText("Mar 21").length).toBeGreaterThan(0);
  expect(screen.queryByText("Feb 28 audit")).toBeNull();
  const user = userEvent.setup({ delay: null });
  const connector = screen.getByTestId("usage-kind-segment-connector");
  await user.hover(connector);
  await screen.findByText("Connectors - 1,080");
  const data = await screen.findByText("Data Search");
  expect(data.nextElementSibling).toHaveTextContent(/^1,080$/u);
  expect(screen.queryByText("Translation")).toBeNull();
  await user.unhover(connector);
  const other = screen.getByTestId("usage-kind-segment-other");
  await user.hover(other);
  expect(
    (await screen.findByText("Translation")).nextElementSibling,
  ).toHaveTextContent(/^3$/u);
  await user.unhover(other);
  click(await action("Today"));
  click(
    await within(await screen.findByRole("menu")).findByText("Last 7 days"),
  );
  await action("Last 7 days");
  await screen.findByText("22 threads");
  click(await action("Load more"));
  await screen.findByText("March 18 forecast");
});
test.each([
  { id: "personal-usage-tab-011", activation: "click" },
  { id: "personal-usage-tab-012", activation: "Enter" },
])(
  "$id Theo uses $activation to leave Settings for the metered conversation",
  async ({ activation }) => {
    const runId = crypto.randomUUID();
    createChatRunFixtures(context).installRunChat({
      chatEvents: [
        promptEvent({
          id: crypto.randomUUID(),
          runId,
          seqId: 1,
          text: "Reconcile the variance",
        }),
        assistantEvent({
          id: crypto.randomUUID(),
          runId,
          seqId: 2,
          text: "Variance reconciled",
        }),
        completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }),
      ],
    });
    context.mocks.api(usageRecordContract.get, ({ query, respond }) => {
      expect(query.scope).toBe("mine");
      return respond(200, {
        period: null,
        rows: [record("Investigate variance", 19, march, RUN_THREAD_ID)],
        totalCredits: 19,
        pagination: { page: 1, pageSize: 20, total: 1 },
      });
    });
    // Native anchor activation in happy-dom uses the browsing context's Window.
    const tab = context.mocks.browser.authWindow();
    context.mocks.browser.open(tab);
    vi.spyOn(window.frames, "open").mockReturnValue(tab);
    await settings("member", "usage-records", "/workflows");
    const dialog = await screen.findByRole("dialog", { name: "Settings" });
    await within(dialog).findByText("Investigate variance");
    const link = queryAllByRoleFast("link", dialog).find((el) => {
      return el.textContent === "Investigate variance";
    })!;
    expect(link).toHaveAttribute("href", RUN_PATH);
    expect(location.pathname).toBe("/workflows");
    const user = userEvent.setup({ delay: null });
    const browserGestures = [
      "Meta",
      "Shift",
      "Alt",
      "Control",
      "MouseMiddle",
      "MouseRight",
    ] as const;
    for (const gesture of browserGestures) {
      if (gesture === "MouseMiddle" || gesture === "MouseRight") {
        await user.pointer({ target: link, keys: "[" + gesture + "]" });
      } else {
        await user.keyboard("{" + gesture + ">}");
        await user.pointer({ target: link, keys: "[MouseLeft]" });
        await user.keyboard("{/" + gesture + "}");
      }
      expect(
        within(dialog).getByText("Investigate variance"),
      ).toBeInTheDocument();
      expect(location.pathname).toBe("/workflows");
    }
    if (activation === "Enter") {
      link.focus();
      await user.keyboard("{Enter}");
    } else {
      click(link);
    }
    await screen.findByText("Variance reconciled");
    expect(location.pathname).toBe(RUN_PATH);
    expect(dialog).not.toBeInTheDocument();
  },
);

async function models() {
  await setupPage({ context, path: "/?settings=model" });
}

async function disconnect() {
  const section = await providerGroup("ChatGPT (Codex)");
  await section.findByText("member1@example.test");
  click(section.button("More options"));
  click(
    await within(await screen.findByRole("menu")).findByText(
      "Disconnect account",
      { exact: true },
    ),
  );
  return screen.findByRole("dialog", { name: /Disconnect member1/u });
}
test("personal-providers-tab-006 ChatGPT accounts occupy a labelled table before the empty Claude group", async () => {
  context.mocks.data.personalModelProviders([
    personalAccount("ChatGPT", 1, {
      subscriptionCredits: { balance: 12_345.6, unlimited: false },
      subscriptionUsage: { fiveHour: null, weekly: usageWindow(65, 604_800) },
      subscriptionResetCredits: 1,
    }),
    personalAccount("ChatGPT", 2),
  ]);
  await models();
  const codex = await providerGroup("ChatGPT (Codex)");
  const claude = await providerGroup("Claude");
  await codex.findByText("member2@example.test");
  const heading = codex.getByRole("heading", { name: "ChatGPT (Codex)" });
  expect(
    heading.compareDocumentPosition(claude.getByRole("heading")) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  const table = codex.getByRole("table", { name: "ChatGPT (Codex)" });
  expect(table).toHaveAttribute("aria-labelledby", heading.id);
  expect(
    queryAllByRoleFast("columnheader", table).map((header) => {
      return header.textContent;
    }),
  ).toStrictEqual(["Account", "Plan", "Remaining", "Resets", "More options"]);
  const row = within(table).getByRole("row", {
    name: /member1@example\.test/u,
  });
  const [identity, plan, remaining, resets, actions] = queryAllByRoleFast(
    "cell",
    row,
  );
  expect(identity).toHaveTextContent("member1@example.test");
  expect(identity).toHaveTextContent("Connected · 12,345.6 ChatGPT credits");
  expect(plan).toHaveTextContent("Pro");
  expect(remaining).toHaveTextContent("65%");
  expect(within(resets!).getByLabelText("1 reset left")).toBeEnabled();
  expect(within(actions!).getByLabelText("More options")).toBeEnabled();
  expect(within(table).getByText("member2@example.test")).toBeVisible();
  expect(claude.getByText("No accounts connected.")).toBeVisible();
  expect(claude.queryByRole("table")).toBeNull();
});
test("personal-providers-tab-008 removing a saved account explains the provider subscription and confirms disconnection", async () => {
  context.mocks.data.personalModelProviders([personalAccount("ChatGPT")]);
  await models();
  const dialog = await disconnect();
  expect(
    within(dialog).getByText(
      "This removes the account from Okou. It won’t cancel your subscription with the provider.",
    ),
  ).toBeVisible();
  click(getAction("button", "Disconnect account", dialog));
  await screen.findByText("Account disconnected");
  await (
    await providerGroup("ChatGPT (Codex)")
  ).findByText("No accounts connected.");
  expect(screen.queryByText("member1@example.test")).toBeNull();
  expect(dialog).not.toBeInTheDocument();
});
test("personal-providers-tab-009 a failed disconnection keeps the account available for a confirmed retry", async () => {
  const member = personalAccount("ChatGPT");
  context.mocks.data.personalModelProviders([member]);
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let failing = true;
  context.mocks.api(accounts.delete, async ({ params, respond }) => {
    if (failing) {
      started.resolve();
      await release.promise;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Disconnect failed" },
      });
    }
    if (params.id === member.id) {
      context.mocks.data.personalModelProviders([]);
    }
    return respond(204);
  });
  await models();
  const dialog = await disconnect();
  click(getAction("button", "Disconnect account", dialog));
  await started.promise;
  expect(getAction("button", "Disconnecting…", dialog)).toBeDisabled();
  expect(getAction("button", "Cancel", dialog)).toBeDisabled();
  release.resolve();
  await screen.findByText("Disconnect failed");
  expect(dialog).toBeVisible();
  expect(screen.getByText("member1@example.test")).toBeInTheDocument();
  failing = false;
  click(getAction("button", "Disconnect account", dialog));
  await screen.findByText("Account disconnected");
  await (
    await providerGroup("ChatGPT (Codex)")
  ).findByText("No accounts connected.");
  expect(dialog).not.toBeInTheDocument();
  expect(screen.queryByText("member1@example.test")).toBeNull();
});
test("personal-providers-tab-010 switching ChatGPT accounts preserves both balances and opens exhausted usage", async () => {
  const usage = {
    fiveHour: usageWindow(0, 18_000),
    weekly: usageWindow(0, 604_800),
  };
  context.mocks.data.personalModelProviders([
    personalAccount("ChatGPT", 1, {
      subscriptionCredits: { balance: 1250.5, unlimited: false },
    }),
    personalAccount("ChatGPT", 2, {
      subscriptionCredits: { balance: 0, unlimited: false },
      subscriptionUsage: usage,
    }),
  ]);
  await models();
  const section = await providerGroup("ChatGPT (Codex)");
  await section.findByText("member2@example.test");
  const [a, b] = within(section.getByRole("rowgroup")).getAllByRole("row");
  const select = (row: HTMLElement) => {
    return within(row).getByLabelText(/^(Active|Use):/u, {
      selector: "button",
    });
  };
  expect(select(a!)).toHaveAttribute("aria-pressed", "true");
  click(select(b!));
  await waitFor(() => {
    return expect(select(b!)).toHaveAttribute("aria-pressed", "true");
  });
  expect(select(a!)).toHaveAttribute("aria-pressed", "false");
  expect(a).toHaveTextContent("1,250.5");
  expect(b).toHaveTextContent(/0 ChatGPT credits/u);
  await userEvent.setup().keyboard("{Escape}");
  await waitFor(() => {
    return expect(
      screen.queryByRole("dialog", { name: "Settings" }),
    ).toBeNull();
  });
  click(
    await screen.findByLabelText(/^Subscription usage/u, {
      selector: "button",
    }),
  );
  await screen.findByText("Limit reached");
  expect(screen.getByText("Credits", { exact: true })).toBeVisible();
  expect(screen.getByText("0", { exact: true })).toBeVisible();
});
test("switching accounts still works while the previous API serves Settings", async () => {
  const first = personalAccount("ChatGPT");
  const second = personalAccount("ChatGPT", 2);
  context.mocks.data.personalModelProviders([first, second]);
  context.mocks.api(accounts.select, ({ respond }) => {
    return respond(404, { error: "Not found" });
  });
  const switches: string[] = [];
  context.mocks.api(accounts.activate, ({ params, respond }) => {
    switches.push(params.id);
    const active = { ...second, isActive: true };
    context.mocks.data.personalModelProviders([
      { ...first, isActive: false },
      active,
    ]);
    return respond(200, active);
  });
  await models();
  const section = await providerGroup("ChatGPT (Codex)");
  click(
    await section.findByLabelText("Use: member2@example.test", {
      selector: "button",
    }),
  );
  await section.findByLabelText("Active: member2@example.test", {
    selector: "button",
  });
  expect(switches).toStrictEqual([second.id]);
});

test("personal-providers-tab-011 an external workspace member can connect each empty personal group", async () => {
  const org = { id: "org_guest", name: "Partner team" };
  context.mocks.data.org({ ...org, role: "member" });
  await setupPage({
    context,
    path: "/?settings=model",
    auth: {
      user: { id: "member_guest", fullName: "Grace Park" },
      organization: { activeOrg: org, memberships: [{ id: org.id }] },
    },
  });
  for (const name of ["Claude", "ChatGPT (Codex)", "Google AI"]) {
    const section = await providerGroup(name);
    await section.findByText("No accounts connected.");
    expect(section.button("Connect account")).toBeEnabled();
  }
});
test("personal-providers-tab-012 Claude add mode is personal and cancellation restores the group action", async () => {
  const request = serveClaudeLogin(context);
  await models();
  const area = await providerGroup("Claude");
  await area.findByText("No accounts connected.");
  click(area.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Claude" });
  await within(dialog).findByRole("textbox");
  expect(within(dialog).getByText("claude auth login")).toBeInTheDocument();
  expect(request()).toMatchObject({ scope: "personal", mode: "add" });
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(area.button("Connect account")).toBeEnabled();
  });
});
test("personal-providers-tab-013 submitting the code adds the Pro identity and both usage windows", async () => {
  serveClaudeLogin(context);
  const member = personalAccount("Claude", 3, {
    subscriptionUsage: {
      fiveHour: usageWindow(88, 18_000),
      weekly: usageWindow(76, 604_800),
    },
  });
  context.mocks.api(
    claudeCodeDeviceAuthContract.complete,
    ({ body, respond }) => {
      if (body.authorizationCode === "local-approval") {
        context.mocks.data.personalModelProviders([member]);
      }
      return respond(200, {
        status: "complete",
        created: true,
        provider: member,
      });
    },
  );
  await models();
  const area = await providerGroup("Claude");
  await area.findByText("No accounts connected.");
  click(area.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Claude" });
  await fill(await within(dialog).findByRole("textbox"), "local-approval");
  click(getAction("button", "Connect", dialog));
  await screen.findByText("Claude connected");
  await area.findByText("member3@example.test");
  const row = within(within(area.getByRole("rowgroup")).getByRole("row"));
  expect(row.getByText("Pro")).toBeVisible();
  expect(
    row.getByRole("progressbar", { name: /5h remaining/u }),
  ).toHaveAttribute("aria-valuenow", "88");
  expect(
    row.getByRole("progressbar", { name: /Week remaining/u }),
  ).toHaveAttribute("aria-valuenow", "76");
});

test("Models shows remaining percentages inline and opens exact quota and credit times without resetting", async () => {
  mockNow(new Date(march), context.signal);
  const member = personalAccount("ChatGPT", 1, {
    subscriptionUsage: {
      fiveHour: { ...usageWindow(72, 18_000), resetAt: "2026-03-21T15:00:00Z" },
      weekly: usageWindow(46, 604_800),
    },
    subscriptionUsageCachedAt: march,
    subscriptionResetCredits: 3,
    subscriptionResetCreditsNextExpiresAt: expiry,
  });
  context.mocks.data.personalModelProviders([member]);
  await models();
  const group = await providerGroup("ChatGPT (Codex)");
  const row = within(await group.findByTestId("oauth-account-" + member.id));
  expect(row.queryByText(/^Updated at /u)).toBeNull();
  expect(row.getByText("72%")).toBeVisible();
  expect(row.getByText("46%")).toBeVisible();
  expect(row.getByText("3 resets left")).toBeVisible();
  const user = userEvent.setup();
  await user.click(row.getByLabelText(/5h remaining/u, { selector: "button" }));
  const panel = await screen.findByRole("dialog", { name: /5h remaining/u });
  expect(within(panel).queryByText(/72%/u)).toBeNull();
  expect(within(panel).getByText("3 resets left")).toBeVisible();
  expect(within(panel).getByText(/^Updated at .*2026/u)).toHaveAttribute(
    "datetime",
    march,
  );
  expect(within(panel).getByText(/^Credits expire:.*Apr.*2026/u)).toBeVisible();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(
    row.getByLabelText("3 resets left", { selector: "button" }),
  ).toBeEnabled();
});

test.each([
  {
    provider: "ChatGPT (Codex)",
    account: personalAccount("ChatGPT"),
    start: /Unknown/u,
  },
  {
    provider: "Claude",
    account: personalAccount("Claude", 1, {
      subscriptionUsage: { fiveHour: usageWindow(53, 18_000), weekly: null },
      subscriptionUsageCachedAt: march,
    }),
    start: /5h remaining/u,
  },
])(
  "$provider keeps the 5h details focused as the weekly limit appears and disappears",
  async ({ provider, account, start }) => {
    context.mocks.data.personalModelProviders([account]);
    await models();
    const group = await providerGroup(provider);
    const user = userEvent.setup();
    const button = await group.findByLabelText(start, { selector: "button" });
    button.focus();
    await user.keyboard("{Enter}");
    await expect(
      screen.findByRole("dialog", { name: start }),
    ).resolves.toHaveFocus();

    for (const [remaining, weekly] of [
      [48, null],
      [41, usageWindow(71, 604_800)],
      [39, null],
    ] as const) {
      context.mocks.data.personalModelProviders([
        {
          ...account,
          subscriptionUsage: {
            fiveHour: usageWindow(remaining, 18_000),
            weekly,
          },
          subscriptionUsageCachedAt: march,
        },
      ]);
      context.mocks.ably.trigger("runModelsChanged");
      await group.findByText(`${remaining}%`);
      expect(
        screen.getByRole("dialog", { name: /5h remaining/u }),
      ).toHaveFocus();
    }
    await user.keyboard("{Escape}");
    expect(button).toHaveFocus();
  },
);

test("Reopening Models after a 5h reset shows the full ring until a new report arrives", async () => {
  const resetAt = "2026-03-21T14:31:00.000Z";
  mockNow(Date.parse(resetAt) - 50, context.signal);
  const weekly = { ...usageWindow(74.9, 604_800), resetAt: expiry };
  const member = personalAccount("Claude", 1, {
    type: "antigravity",
    planType: "ultra",
    subscriptionUsage: {
      fiveHour: { ...usageWindow(0, 18_000), resetAt },
      weekly,
    },
    subscriptionUsageCachedAt: march,
  });
  context.mocks.data.personalModelProviders([member]);
  await models();
  const settingsPanel = await screen.findByRole("dialog", { name: "Settings" });
  const initial = await providerGroup("Google AI");
  await initial.findByText("0%");
  click(getAction("button", "Close", settingsPanel));
  mockNow(new Date(resetAt), context.signal);
  click(await findAction("button", "Test User"));
  click(within(await screen.findByRole("menu")).getByText("Settings"));
  const reopened = await screen.findByRole("dialog", { name: "Settings" });
  click(await findAction("button", "Models", reopened));
  const group = await providerGroup("Google AI");
  const row = within(await group.findByTestId("oauth-account-" + member.id));
  await row.findByText("100%");
  expect(
    row.getByRole("progressbar", { name: /5h remaining/u }),
  ).toHaveAttribute("aria-valuenow", "100");
  expect(row.getByText("74.9%")).toBeInTheDocument();

  context.mocks.data.personalModelProviders([
    {
      ...member,
      subscriptionUsageCachedAt: resetAt,
      subscriptionUsage: {
        fiveHour: {
          ...usageWindow(93, 18_000),
          resetAt: "2026-03-21T19:31:00Z",
        },
        weekly,
      },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await row.findByText("93%");
  expect(row.queryByText("100%")).toBeNull();
  expect(row.getByText("74.9%")).toBeInTheDocument();
});

test("Models restores elapsed rings on load without overriding an exhausted week", async () => {
  mockNow(new Date(march), context.signal);
  const observedAt = "2026-03-21T09:00:00Z";
  const fiveHour = {
    ...usageWindow(0, 18_000),
    resetAt: "2026-03-21T11:00:00Z",
  };
  const weekly = { ...usageWindow(0, 604_800), resetAt: expiry };
  const available = personalAccount("Claude", 1, {
    subscriptionUsage: null,
    subscriptionUsageBeforeReset: {
      observedAt,
      fiveHour,
      weekly: { ...weekly, resetAt: march },
    },
  });
  const blocked = personalAccount("Claude", 2, {
    subscriptionUsage: { fiveHour: null, weekly },
    subscriptionUsageCachedAt: observedAt,
    subscriptionUsageBeforeReset: { observedAt, fiveHour, weekly },
  });
  context.mocks.data.personalModelProviders([available, blocked]);
  await models();
  const group = await providerGroup("Claude");
  const row = within(await group.findByTestId("oauth-account-" + available.id));
  expect(row.getAllByText("100%")).toHaveLength(2);
  const other = within(group.getByTestId("oauth-account-" + blocked.id));
  expect(other.getAllByText("0%")).toHaveLength(2);
  click(row.getByLabelText(/5h remaining/u, { selector: "button" }));
  const details = within(
    await screen.findByRole("dialog", { name: /5h remaining/u }),
  );
  expect(details.getByText("Reset time passed")).toBeInTheDocument();
  expect(details.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    observedAt,
  );
});

test("Models restores only Codex windows observed before the last confirmed global reset", async () => {
  mockNow(new Date(march), context.signal);
  const before = "2026-03-19T10:00:00Z";
  const reset = "2026-03-21T07:32:02Z";
  const exhausted = {
    fiveHour: null,
    weekly: { ...usageWindow(0, 604_800), resetAt: expiry },
  };
  const old = personalAccount("ChatGPT", 1, {
    subscriptionUsage: exhausted,
    subscriptionUsageCachedAt: before,
    subscriptionResetCredits: 2,
  });
  const current = personalAccount("ChatGPT", 2, {
    subscriptionUsage: { fiveHour: null, weekly: usageWindow(55, 604_800) },
    subscriptionUsageCachedAt: reset,
  });
  const partial = personalAccount("ChatGPT", 3, {
    subscriptionUsage: exhausted,
    subscriptionUsageCachedAt: before,
    subscriptionUsageBeforeReset: {
      observedAt: before,
      fiveHour: { ...usageWindow(0, 18_000), resetAt: "2026-03-19T11:00:00Z" },
      weekly: exhausted.weekly,
    },
  });
  const claude = personalAccount("Claude", 4, {
    subscriptionUsage: exhausted,
    subscriptionUsageCachedAt: before,
  });
  const confirmation = context.mocks.deferred<void>();
  context.mocks.http.get("https://codex-reset.com/api/forecast", async () => {
    await confirmation.promise;
    return HttpResponse.json({
      last_reset_at: reset,
      official_signal: { at: "2026-03-21T09:00:00Z" },
    });
  });
  context.mocks.data.personalModelProviders([old, current, partial, claude]);
  await models();
  const group = await providerGroup("ChatGPT (Codex)");
  const row = within(await group.findByTestId("oauth-account-" + old.id));
  expect(row.getByText("0%")).toBeInTheDocument();
  confirmation.resolve();
  await row.findByText("100%");
  expect(group.getByText(/Mar 21/u, { selector: "time" })).toHaveAttribute(
    "datetime",
    reset,
  );
  expect(
    row.getByRole("progressbar", { name: /Week remaining/u }),
  ).toHaveAttribute("aria-valuenow", "100");
  expect(row.queryByText(/^Updated at /u)).toBeNull();
  expect(row.getByText("2 resets left")).toBeInTheDocument();
  expect(group.getByText("codex-reset.com")).toHaveAttribute(
    "href",
    "https://codex-reset.com/",
  );
  expect(group.getByText("55%")).toBeInTheDocument();
  expect(
    within(group.getByTestId("oauth-account-" + partial.id)).getAllByText(
      "100%",
    ),
  ).toHaveLength(2);
  expect((await providerGroup("Claude")).getByText("0%")).toBeInTheDocument();

  click(row.getByLabelText(/Week remaining/u, { selector: "button" }));
  const details = within(
    await screen.findByRole("dialog", { name: /Week remaining/u }),
  );
  expect(
    details.getByText("Estimated until Codex reports usage."),
  ).toBeInTheDocument();
  expect(details.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    before,
  );
  await userEvent.setup({ delay: null }).keyboard("{Escape}");

  context.mocks.data.personalModelProviders([
    {
      ...old,
      subscriptionUsageCachedAt: march,
      subscriptionUsage: { fiveHour: null, weekly: usageWindow(71, 604_800) },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await row.findByText("71%");
  expect(group.queryByText("codex-reset.com")).toBeNull();
});

test("Models picks up a new anonymous Codex reset after a clock correction", async () => {
  mockNow(new Date(march), context.signal);
  mockMonotonicNow(0, context.signal);
  const forecast = "https://codex-reset.com/api/forecast";
  const requests: Request[] = [];
  let publishedReset = "2026-03-21T07:32:02Z";
  context.mocks.http.get(forecast, ({ request }) => {
    requests.push(request);
    return HttpResponse.json({ last_reset_at: publishedReset });
  });
  context.mocks.data.personalModelProviders([
    personalAccount("ChatGPT", 1, {
      subscriptionUsageCachedAt: "2026-03-21T06:00:00Z",
      subscriptionUsage: { fiveHour: null, weekly: usageWindow(0, 604_800) },
    }),
  ]);
  await models();
  const dialog = await screen.findByRole("dialog", { name: "Settings" });
  await (await providerGroup("ChatGPT (Codex)")).findByText("100%");
  click(getAction("button", "Preference", dialog));
  await within(dialog).findByRole("heading", { name: "Preference" });
  publishedReset = "2026-03-21T10:30:00Z";
  mockNow(new Date("2026-03-21T11:00:00Z"), context.signal);
  mockMonotonicNow(60_000, context.signal);
  click(getAction("button", "Models", dialog));
  const codex = await providerGroup("ChatGPT (Codex)");
  const expectReset = () => {
    return waitFor(() => {
      expect(codex.getByText(/Mar 21/u, { selector: "time" })).toHaveAttribute(
        "datetime",
        publishedReset,
      );
    });
  };
  await expectReset();
  // The next reset also arrives while Models stays open.
  publishedReset = "2026-03-21T10:45:00Z";
  mockMonotonicNow(120_000, context.signal);
  await expectReset();
  for (const request of requests) {
    expect(request.url).toBe(forecast);
    expect(request.credentials).toBe("omit");
    expect(request.referrerPolicy).toBe("no-referrer");
    expect(request.headers.has("authorization")).toBeFalsy();
  }
});

test("Models shows unknown until Codex reports a balance, including a real zero", async () => {
  const empty = personalAccount("ChatGPT", 1, {
    subscriptionUsage: null,
    subscriptionUsageCachedAt: null,
    subscriptionNextResetAt: null,
  });
  const offline = personalAccount("ChatGPT", 2, { needsReconnect: true });
  const failed = personalAccount("ChatGPT", 3, {
    lastRefreshErrorCode: "refresh_token_expired",
  });
  context.mocks.data.personalModelProviders([empty, offline, failed]);
  await models();
  const group = await providerGroup("ChatGPT (Codex)");
  const row = within(await group.findByTestId("oauth-account-" + empty.id));
  expect(row.getByText("Unknown")).toBeInTheDocument();
  expect(row.queryByText(/%/u)).toBeNull();
  expect(row.queryByRole("progressbar")).toBeNull();
  expect(group.button("Reconnect")).toBeEnabled();
  expect(group.getAllByText("Unknown")).toHaveLength(1);
  const user = userEvent.setup({ delay: null });
  await user.hover(row.getByText("Unknown"));
  const hint = "Usage updates when you use this account.";
  await expect(screen.findByText(hint)).resolves.toBeInTheDocument();

  context.mocks.data.personalModelProviders([
    {
      ...empty,
      subscriptionUsageCachedAt: march,
      subscriptionUsage: { fiveHour: null, weekly: usageWindow(0, 604_800) },
    },
  ]);
  context.mocks.ably.trigger("runModelsChanged");
  await row.findByText("0%");
  expect(row.queryByText("Unknown")).toBeNull();
  expect(screen.queryByText(hint)).toBeNull();
  const details = screen.getByRole("dialog", { name: /Week remaining/u });
  expect(within(details).getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    march,
  );
  expect(
    row.getByRole("progressbar", { name: /Week remaining/u }),
  ).toHaveAttribute("aria-valuenow", "0");
});

test("Models distinguishes an older quota with unknown resets from an account with no resets", async () => {
  mockNow(new Date(march), context.signal);
  const unknown = personalAccount("ChatGPT", 1, {
    subscriptionUsage: { fiveHour: usageWindow(40, 18_000), weekly: null },
    subscriptionUsageCachedAt: "2026-03-19T12:00:00Z",
    subscriptionResetCredits: null,
  });
  const empty = personalAccount("ChatGPT", 2, {
    subscriptionResetCredits: 0,
    subscriptionUsage: null,
  });
  context.mocks.data.personalModelProviders([unknown, empty]);
  await models();
  const group = await providerGroup("ChatGPT (Codex)");
  const row = within(await group.findByTestId("oauth-account-" + unknown.id));
  expect(row.getByText(/^Updated at .*Mar/u)).toBeVisible();
  expect(row.getByText("Resets —")).toBeVisible();
  const other = within(group.getByTestId("oauth-account-" + empty.id));
  expect(other.queryByText(/^Updated at /u)).toBeNull();
  expect(other.queryByText(/resets/iu)).toBeNull();

  click(row.getByLabelText(/5h remaining/u, { selector: "button" }));
  const details = within(
    await screen.findByRole("dialog", { name: /5h remaining/u }),
  );
  expect(row.getByText("40%")).toBeVisible();
  expect(details.queryByText(/^Credits expire:/u)).toBeNull();
});

test("ChatGPT fallback usage in Models omits rings for hourly and daily resets while preserving five-hour and weekly resets", async () => {
  mockNow(new Date(march), context.signal);
  const resetAt = "2026-03-22T00:00:00Z";
  const hourly = personalAccount("ChatGPT", 1, {
    subscriptionUsage: null,
    subscriptionCredits: null,
    subscriptionResetPeriod: "hourly",
    subscriptionNextResetAt: resetAt,
  });
  const daily = personalAccount("ChatGPT", 2, {
    subscriptionUsage: null,
    subscriptionCredits: null,
    subscriptionResetPeriod: "daily",
    subscriptionNextResetAt: resetAt,
  });
  const fiveHour = personalAccount("ChatGPT", 3, {
    subscriptionUsage: null,
    subscriptionCredits: null,
    subscriptionResetPeriod: "5-hour window",
    subscriptionNextResetAt: resetAt,
  });
  const weekly = personalAccount("ChatGPT", 4, {
    subscriptionUsage: null,
    subscriptionCredits: null,
    subscriptionResetPeriod: "weekly",
    subscriptionNextResetAt: resetAt,
  });
  context.mocks.data.personalModelProviders([hourly, daily, fiveHour, weekly]);
  await models();
  const codex = await providerGroup("ChatGPT (Codex)");
  await codex.findByText("member4@example.test");

  for (const member of [hourly, daily]) {
    const row = codex.getByTestId("oauth-account-" + member.id);
    const usageCell = queryAllByRoleFast("cell", row)[2]!;
    expect(within(usageCell).getByText("—")).toBeInTheDocument();
    expect(within(usageCell).queryByRole("progressbar")).toBeNull();
  }

  const fiveHourRow = within(codex.getByTestId("oauth-account-" + fiveHour.id));
  expect(
    fiveHourRow.getByRole("progressbar", { name: /5h remaining/u }),
  ).toBeInTheDocument();
  expect(
    fiveHourRow.queryByRole("progressbar", { name: /Week remaining/u }),
  ).toBeNull();

  const weeklyRow = within(codex.getByTestId("oauth-account-" + weekly.id));
  expect(
    weeklyRow.getByRole("progressbar", { name: /Week remaining/u }),
  ).toBeInTheDocument();
  expect(
    weeklyRow.queryByRole("progressbar", { name: /5h remaining/u }),
  ).toBeNull();
});

test("Claude model-scoped weekly ring renders compact initial and keyboard-accessible details in Models settings", async () => {
  mockNow(new Date(march), context.signal);
  const resetAt = "2026-03-26T09:00:00Z";
  const claude = personalAccount("Claude", 1, {
    subscriptionUsage: {
      fiveHour: usageWindow(88, 18_000),
      weekly: usageWindow(76, 604_800),
      modelWindows: [
        {
          key: "fable",
          label: "Fable",
          ...usageWindow(35, 604_800),
          resetAt,
        },
      ],
    },
  });
  context.mocks.data.personalModelProviders([claude]);
  await models();
  const section = await providerGroup("Claude");
  await section.findByText("member1@example.test");

  const row = within(section.getByTestId("oauth-account-" + claude.id));
  const fiveHourRing = row.getByRole("progressbar", { name: /5h remaining/u });
  const weekRing = row.getByRole("progressbar", { name: /Week remaining/u });
  const fableRing = row.getByRole("progressbar", {
    name: /Fable weekly remaining/u,
  });

  expect(fiveHourRing).toHaveAttribute("aria-valuenow", "88");
  expect(fiveHourRing).toHaveTextContent("5h");
  expect(weekRing).toHaveAttribute("aria-valuenow", "76");
  expect(weekRing).toHaveTextContent("W");
  expect(fableRing).toHaveAttribute("aria-valuenow", "35");
  expect(fableRing).toHaveTextContent("F");

  row.getByLabelText(/Fable weekly remaining/u, { selector: "button" }).focus();
  await userEvent.setup().keyboard("{Enter}");
  await expect(screen.findByText("Fable weekly")).resolves.toBeInTheDocument();
  expect(row.getByText("35%")).toBeVisible();
});

test("Exhausted overall Claude weekly quota clamps both 5h and model-scoped rings to zero in Models settings", async () => {
  mockNow(new Date(march), context.signal);
  const weeklyReset = "2026-03-26T09:00:00Z";
  const claude = personalAccount("Claude", 1, {
    subscriptionUsage: {
      fiveHour: usageWindow(80, 18_000),
      weekly: { ...usageWindow(0, 604_800), resetAt: weeklyReset },
      modelWindows: [
        {
          key: "fable",
          label: "Fable",
          ...usageWindow(45, 604_800),
        },
      ],
    },
  });
  context.mocks.data.personalModelProviders([claude]);
  await models();
  const section = await providerGroup("Claude");
  await section.findByText("member1@example.test");

  const row = within(section.getByTestId("oauth-account-" + claude.id));
  const fiveHourRing = row.getByRole("progressbar", { name: /5h remaining/u });
  const weekRing = row.getByRole("progressbar", { name: /Week remaining/u });
  const fableRing = row.getByRole("progressbar", {
    name: /Fable weekly remaining/u,
  });

  expect(fiveHourRing).toHaveAttribute("aria-valuenow", "0");
  expect(weekRing).toHaveAttribute("aria-valuenow", "0");
  expect(fableRing).toHaveAttribute("aria-valuenow", "0");

  await userEvent.setup().hover(fableRing);
  await expect(screen.findByText("Fable weekly")).resolves.toBeInTheDocument();
  expect(row.getAllByText("0%")).toHaveLength(3);
});

test("Disconnecting a Codex account restores Connect account alongside a hidden account", async () => {
  const hidden = personalAccount("ChatGPT", 1, {
    hideAccountIdentity: true,
    accountEmail: null,
    workspaceName: null,
  });
  const other = personalAccount("ChatGPT", 2, {
    hideAccountIdentity: false,
    accountEmail: null,
    workspaceName: null,
    needsReconnect: true,
  });
  context.mocks.data.personalModelProviders([hidden, other]);
  await models();
  const codex = await providerGroup("ChatGPT (Codex)");
  const row = within(await codex.findByTestId("oauth-account-" + other.id));
  expect(codex.queryByText("Connect account")).toBeNull();
  expect(codex.button("Reconnect")).toBeEnabled();
  click(row.getByLabelText("More options", { selector: "button" }));
  click(
    await within(await screen.findByRole("menu")).findByText(
      "Disconnect account",
      { exact: true },
    ),
  );
  const dialog = await screen.findByRole("dialog", {
    name: "Disconnect ChatGPT (Codex)?",
  });
  click(getAction("button", "Disconnect account", dialog));
  await codex.findByText("Connect account");
  expect(codex.button("Connect account")).toBeEnabled();
  expect(codex.getByTestId("oauth-account-" + hidden.id)).toBeInTheDocument();
});

test("Hidden subscription accounts omit the account name line while preserving status, plan, usage rings, and actions", async () => {
  mockNow(new Date(march), context.signal);
  const hidden = personalAccount("ChatGPT", 1, {
    hideAccountIdentity: true,
    accountEmail: null,
    workspaceName: null,
    planType: "pro",
    isActive: false,
    subscriptionUsage: {
      fiveHour: usageWindow(75, 18_000),
      weekly: usageWindow(50, 604_800),
    },
  });
  const active = personalAccount("ChatGPT", 2, {
    isActive: true,
    subscriptionUsage: {
      fiveHour: usageWindow(90, 18_000),
      weekly: usageWindow(80, 604_800),
    },
  });
  context.mocks.data.personalModelProviders([hidden, active]);
  await models();

  const codex = await providerGroup("ChatGPT (Codex)");
  await codex.findByText("member2@example.test");
  const hiddenRow = within(codex.getByTestId("oauth-account-" + hidden.id));

  expect(hiddenRow.queryByText(/Account \d+/u)).toBeNull();
  expect(hiddenRow.getByText("Connected")).toBeInTheDocument();
  expect(hiddenRow.getByText("Pro")).toBeInTheDocument();
  expect(
    hiddenRow.getByRole("progressbar", { name: /5h remaining/u }),
  ).toHaveAttribute("aria-valuenow", "75");

  const activateButton = hiddenRow.getByLabelText("Use: Account 2", {
    selector: "button",
  });
  expect(activateButton).toHaveAttribute("aria-pressed", "false");
  activateButton.focus();
  await expect(screen.findByText("Use")).resolves.toBeInTheDocument();
  expect(screen.queryByText("Use: Account 2")).toBeNull();

  click(hiddenRow.getByLabelText("More options", { selector: "button" }));
  click(
    await within(await screen.findByRole("menu")).findByText(
      "Disconnect account",
      { exact: true },
    ),
  );
  const disconnectDialog = within(
    await screen.findByRole("dialog", { name: "Disconnect ChatGPT (Codex)?" }),
  );
  expect(
    disconnectDialog.getByText("Disconnect ChatGPT (Codex)?"),
  ).toBeInTheDocument();
  expect(disconnectDialog.queryByText(/Account \d+/u)).toBeNull();
});
