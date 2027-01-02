import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { grokDeviceAuthContract } from "@okouai/api-contracts/contracts/grok-device-auth";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import {
  grokAccount as account,
  providerGroup,
  usageWindow,
} from "./personal-account-settings-fixtures.ts";

const context = testContext();
const browserUrl = "https://accounts.x.ai/device";
const second = Object.freeze({
  ...account,
  id: "da000062-0000-4000-8000-000000000072",
  accountEmail: "second@example.com",
  isActive: false,
});
function openModels(enabled: boolean) {
  return setupPage({
    context,
    path: "/?settings=model",
    featureSwitches: { [FeatureSwitchKey.GrokSubscription]: enabled },
  });
}

test.each([
  { enabled: false, cards: 3 },
  { enabled: true, cards: 4 },
])(
  "Settings reserves $cards provider cards during account loading with Grok additions set to $enabled",
  async ({ enabled, cards }) => {
    const accounts = context.mocks.deferred<void>();
    context.mocks.api(
      personalModelProvidersMainContract.list,
      async ({ respond }) => {
        await accounts.promise;
        return respond(200, { modelProviders: [] });
      },
    );
    try {
      await openModels(enabled);
      const settings = within(
        await screen.findByRole("dialog", { name: "Settings" }),
      );
      const loading = await settings.findByRole("status", {
        name: "Loading accounts…",
      });
      await waitFor(() => {
        return expect(loading.children).toHaveLength(cards);
      });
      accounts.resolve();
      await providerGroup(enabled ? "Grok" : "Google AI");
      expect(settings.getAllByText("No accounts connected.")).toHaveLength(
        cards,
      );
    } finally {
      if (!accounts.settled()) {
        accounts.resolve();
      }
    }
  },
);

test("grok-sign-in-001 hides Grok without the switch or a connected account", async () => {
  await openModels(false);
  await providerGroup("Claude");
  expect(screen.queryByRole("region", { name: "Grok" })).toBeNull();
});

test("grok-sign-in-002 shows device instructions until approval, then displays the connected account", async () => {
  const release = context.mocks.deferred<void>();
  const refresh = context.mocks.deferred<void>();
  const starts: unknown[] = [];
  const completions: string[] = [];
  let connected = false;
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (connected) {
        await refresh.promise;
      }
      return respond(200, {
        modelProviders: connected ? [account] : [],
      });
    },
  );
  context.mocks.api(grokDeviceAuthContract.start, ({ body, respond }) => {
    starts.push(body);
    return respond(200, {
      sessionToken: "session",
      browserUrl,
      verificationCode: "TEST-CODE",
      expiresIn: 120,
      interval: 5,
    });
  });
  context.mocks.api(
    grokDeviceAuthContract.complete,
    async ({ body, respond }) => {
      completions.push(body.sessionToken);
      if (completions.length === 1) {
        return respond(200, { status: "pending", interval: 10 });
      }
      await release.promise;
      connected = true;
      return respond(200, { status: "complete" });
    },
  );
  await openModels(true);
  const group = await providerGroup("Grok");
  expect(group.getByText("No accounts connected.")).toBeInTheDocument();
  expect(group.getByAltText("")).toHaveAttribute(
    "src",
    expect.stringContaining("/settings/icons/grok-"),
  );
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  expect(within(dialog).getByAltText("")).toHaveAttribute(
    "src",
    expect.stringContaining("/settings/icons/grok-"),
  );
  await within(dialog).findByText("TEST-CODE");
  expect(within(dialog).getByText("Device code")).toBeInTheDocument();
  expect(
    within(dialog).getByText(/paste the device code into xAI/u),
  ).toBeInTheDocument();
  const link = await findAction("link", "Open approval page", dialog);
  expect(link).toHaveAttribute("href", browserUrl);
  expect(starts).toStrictEqual([{ scope: "personal", mode: "add" }]);
  release.resolve();
  await screen.findByText("Grok connected");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(group.button("Connect account")).toBeDisabled();
  refresh.resolve();
  const linked = await providerGroup("Grok");
  await linked.findByText(account.accountEmail);
  expect(linked.getByText("Connected")).toBeInTheDocument();
  expect(linked.queryByText("Connect account")).toBeNull();
  expect(linked.queryByText("No accounts connected.")).toBeNull();
  expect(completions).toStrictEqual(["session", "session"]);
});

test("closing Grok after approval keeps Connect disabled through cancellation and account confirmation", async () => {
  const approved = context.mocks.deferred<void>();
  const completion = context.mocks.deferred<void>();
  const cancel = context.mocks.deferred<void>();
  const refreshing = context.mocks.deferred<void>();
  const refresh = context.mocks.deferred<void>();
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "approved",
      browserUrl,
      verificationCode: "TEST-CODE",
      expiresIn: 120,
      interval: 1,
    });
  });
  context.mocks.api(grokDeviceAuthContract.complete, async ({ respond }) => {
    approved.resolve();
    await completion.promise;
    return respond(200, { status: "complete" });
  });
  context.mocks.api(grokDeviceAuthContract.cancel, async ({ respond }) => {
    await cancel.promise;
    return respond(200, { status: "cancelled" });
  });
  context.mocks.api(
    personalModelProvidersMainContract.list,
    async ({ respond }) => {
      if (!approved.settled()) {
        return respond(200, { modelProviders: [] });
      }
      refreshing.resolve();
      await refresh.promise;
      return respond(200, { modelProviders: [account] });
    },
  );

  await openModels(true);
  const group = await providerGroup("Grok");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await approved.promise;
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  completion.resolve();
  expect(group.button("Connect account")).toBeDisabled();
  expect(
    (await providerGroup("Claude")).button("Connect account"),
  ).toBeEnabled();
  cancel.resolve();
  await refreshing.promise;
  expect(group.button("Connect account")).toBeDisabled();
  refresh.resolve();
  await group.findByText(account.accountEmail);
  expect(group.queryByText("Connect account")).toBeNull();
});

test("grok-sign-in-003 allows reconnect, cancel and removal of an existing identity with the switch off", async () => {
  const starts: unknown[] = [];
  const cancellations: string[] = [];
  const release = context.mocks.deferred<void>();
  let connected = true;
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: connected ? [account] : [],
    });
  });
  context.mocks.api(grokDeviceAuthContract.start, ({ body, respond }) => {
    starts.push(body);
    if (starts.length === 1) {
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: "Unavailable" },
      });
    }
    return respond(200, {
      sessionToken: "reconnect",
      browserUrl,
      verificationCode: "RECONNECT",
      expiresIn: 120,
      interval: 5,
    });
  });
  context.mocks.api(grokDeviceAuthContract.complete, async ({ respond }) => {
    await release.promise;
    return respond(200, { status: "pending", interval: 5 });
  });
  context.mocks.api(grokDeviceAuthContract.cancel, ({ body, respond }) => {
    cancellations.push(body.sessionToken);
    return respond(200, { status: "cancelled" });
  });
  context.mocks.api(
    personalModelProviderAccountsByIdContract.delete,
    ({ params, respond }) => {
      if (params.id === account.id) {
        connected = false;
      }
      return respond(204);
    },
  );
  await openModels(false);
  const group = await providerGroup("Grok");
  expect(group.queryByText("Connect account")).toBeNull();
  click(group.button("More options"));
  click(await within(await screen.findByRole("menu")).findByText("Reconnect"));
  const dialog = await screen.findByRole("dialog", { name: "Reconnect Grok" });
  click(await findAction("button", "Reconnect Grok", dialog));
  await within(dialog).findByText("RECONNECT");
  const reconnect = {
    scope: "personal",
    mode: "reconnect",
    modelProviderId: account.id,
  };
  expect(starts).toStrictEqual([reconnect, reconnect]);
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(cancellations).toStrictEqual(["reconnect"]);
  });
  release.resolve();
  click((await providerGroup("Grok")).button("More options"));
  click(
    await within(await screen.findByRole("menu")).findByText(
      "Disconnect account",
    ),
  );
  const remove = await screen.findByRole("dialog", {
    name: /Disconnect tester/u,
  });
  click(getAction("button", "Disconnect account", remove));
  await waitFor(() => {
    expect(screen.queryByRole("region", { name: "Grok" })).toBeNull();
  });
});

test("reconnecting a second Grok account works while the first cancellation is pending", async () => {
  const cancel = context.mocks.deferred<void>();
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    const first = cancel.settled()
      ? { ...account, accountEmail: "updated@example.com" }
      : account;
    return respond(200, { modelProviders: [first, second] });
  });
  context.mocks.api(grokDeviceAuthContract.start, ({ body, respond }) => {
    const id = body.modelProviderId;
    return respond(200, {
      sessionToken: `session-${id}`,
      browserUrl,
      verificationCode: id === second.id ? "SECOND" : "FIRST",
      expiresIn: 120,
      interval: 5,
    });
  });
  context.mocks.api(grokDeviceAuthContract.complete, ({ never }) => {
    return never();
  });
  context.mocks.api(grokDeviceAuthContract.cancel, async ({ respond }) => {
    await cancel.promise;
    return respond(200, { status: "cancelled" });
  });
  await openModels(false);
  const group = await providerGroup("Grok");
  async function reconnect(index: number) {
    click(group.getAllByLabelText("More options")[index]!);
    click(
      await within(await screen.findByRole("menu")).findByText("Reconnect"),
    );
    return screen.findByRole("dialog", { name: "Reconnect Grok" });
  }
  const first = await reconnect(0);
  await within(first).findByText("FIRST");
  click(getAction("button", "Close", first));
  await waitFor(() => {
    expect(first).not.toBeInTheDocument();
  });
  const next = await reconnect(1);
  await within(next).findByText("SECOND");
  cancel.resolve();
  await group.findByText("updated@example.com");
  expect(within(next).getByText("SECOND")).toBeInTheDocument();
});

test("closing a failed Grok start keeps the confirmed accounts available for retry", async () => {
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    return respond(503, {
      error: { code: "PROVIDER_UNAVAILABLE", message: "Grok unavailable" },
    });
  });
  await openModels(true);
  const group = await providerGroup("Grok");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await within(dialog).findByText("Grok unavailable");
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Accounts unavailable" },
    });
  });
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(group.button("Connect account"));
  await expect(
    screen.findByRole("dialog", { name: "Connect Grok" }),
  ).resolves.toBeInTheDocument();
});

test("grok-sign-in-004 retries a failed poll with a new sign-in and shows a subsequent denial", async () => {
  let attempt = 0;
  const polls: unknown[] = [];
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    attempt += 1;
    return respond(200, {
      sessionToken: `session-${attempt}`,
      browserUrl,
      verificationCode: `CODE-${attempt}`,
      expiresIn: 120,
      interval: 5,
    });
  });
  context.mocks.http.post(
    "*/api/model-providers/grok/device-auth/sessions/complete",
    async ({ request }) => {
      polls.push(await request.json());
      if (polls.length === 1) {
        return HttpResponse.json(
          { error: { code: "INTERNAL_ERROR", message: "Upstream error" } },
          { status: 500 },
        );
      }
      return HttpResponse.json(
        {
          error: {
            code: "GROK_SIGN_IN_DENIED",
            message: "Grok sign-in was denied",
          },
        },
        { status: 400 },
      );
    },
  );
  await openModels(true);
  click((await providerGroup("Grok")).button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Connection failed. Start again to retry.",
  );
  click(getAction("button", "Sign in with Grok", dialog));
  await within(dialog).findByText(
    "Connection was denied. Start again to retry.",
  );
  expect(polls).toStrictEqual([
    { sessionToken: "session-1" },
    { sessionToken: "session-2" },
  ]);
});

test("grok-sign-in-005 a failed Lab switch refresh does not hide connected accounts", async () => {
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, { modelProviders: [account] });
  });
  await setupPage({ context, path: "/_/lab" });
  const toggle = await screen.findByRole("switch", {
    name: FeatureSwitchKey.GrokSubscription,
  });
  const reload = context.mocks.deferred<void>();
  context.mocks.http.get("*" + featureSwitchesContract.enabled.path, () => {
    reload.resolve();
    return HttpResponse.error();
  });
  click(toggle);
  await reload.promise;
  click(await findAction("button", "Test User"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findAction("button", "Models", settings));
  await providerGroup("Claude");
  const group = await providerGroup("Grok");
  expect(group.getByText(account.accountEmail)).toBeInTheDocument();
  expect(group.queryByText("Connect account")).toBeNull();
});

test("grok-sign-in-006 shows the same expiry message when the server ends sign-in early", async () => {
  context.mocks.api(grokDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "early-expiry",
      browserUrl,
      verificationCode: "TEST-CODE",
      expiresIn: 120,
      interval: 5,
    });
  });
  context.mocks.api(grokDeviceAuthContract.complete, ({ respond }) => {
    return respond(400, {
      error: { code: "GROK_SIGN_IN_EXPIRED", message: "Grok sign-in expired" },
    });
  });
  await openModels(true);
  click((await providerGroup("Grok")).button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Grok" });
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Connection session expired. Start again to retry.",
  );
});

test("Grok accounts show their own plan, allowance and reconnect state in the subscription table", async () => {
  const window = {
    usedPercent: 25,
    remainingPercent: 75,
    resetAt: null,
    windowSeconds: null,
  };
  context.mocks.data.personalModelProviders([
    {
      ...account,
      planType: "Pro",
      subscriptionUsage: { fiveHour: null, weekly: null, monthly: window },
    },
    {
      ...second,
      accountEmail: null,
      accountLabel: "verified-subject",
      subscriptionUsage: {
        fiveHour: null,
        weekly: {
          ...window,
          remainingPercent: 40,
          usedPercent: 60,
          windowSeconds: 604_800,
        },
      },
    },
    {
      ...second,
      id: "da000062-0000-4000-8000-000000000073",
      needsReconnect: true,
    },
  ]);
  await openModels(false);
  const group = await providerGroup("Grok");
  const current = within(group.getByTestId(`oauth-account-${account.id}`));
  expect(current.getByText("Pro")).toBeInTheDocument();
  expect(
    current.getByRole("progressbar", { name: /Month remaining/u }),
  ).toHaveAttribute("aria-valuenow", "75");
  const other = within(group.getByTestId(`oauth-account-${second.id}`));
  expect(other.getByText("verified-subject")).toBeInTheDocument();
  expect(
    other.getByRole("progressbar", { name: /Week remaining/u }),
  ).toHaveAttribute("aria-valuenow", "40");
  expect(group.button("Reconnect")).toBeEnabled();
});

test("Models keeps the reported Grok period, reset and update time without assuming a balance", async () => {
  const observedAt = "2026-12-01T09:00:00Z";
  mockNow(new Date("2026-12-01T10:00:00Z"), context.signal);
  context.mocks.data.personalModelProviders([
    {
      ...account,
      planType: "Pro",
      subscriptionUsageCachedAt: observedAt,
      subscriptionNextResetAt: new Date(2026, 11, 18, 9).toISOString(),
    },
    {
      ...second,
      subscriptionUsageCachedAt: "2026-11-29T09:00:00Z",
      subscriptionUsage: {
        fiveHour: null,
        weekly: null,
        monthly: {
          remainingPercent: null,
          usedPercent: null,
          windowSeconds: null,
          resetAt: null,
        },
      },
    },
  ]);
  await openModels(false);
  const group = await providerGroup("Grok");
  const current = within(group.getByTestId(`oauth-account-${account.id}`));
  expect(current.getByText("Pro")).toBeInTheDocument();
  expect(current.queryByRole("progressbar")).toBeNull();
  const other = within(group.getByTestId(`oauth-account-${second.id}`));
  expect(
    other.getByRole("progressbar", { name: /Month remaining/u }),
  ).not.toHaveAttribute("aria-valuenow");
  expect(other.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    "2026-11-29T09:00:00Z",
  );
  click(current.getByText("Unknown"));
  const details = within(
    await screen.findByRole("dialog", { name: "Unknown" }),
  );
  expect(details.getByText(/Dec 18/u)).toBeInTheDocument();
  expect(details.getByText(/^Updated at /u)).toHaveAttribute(
    "datetime",
    observedAt,
  );
});

test.each(["finished", "failed", "pending"] as const)(
  "grok-sign-in-007 switching with additions off follows the new list when the superseded read is %s",
  async (firstRead) => {
    const refreshing = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    const obsolete = context.mocks.deferred<void>();
    let notified = false;
    let activeId: string = account.id;
    context.mocks.api(
      personalModelProvidersMainContract.list,
      async ({ respond }) => {
        if (activeId === second.id) {
          // Selection also publishes runModelsChanged. Supersede the switch's
          // read before it returns, then hold the list the page will display.
          if (!notified) {
            notified = true;
            context.mocks.ably.trigger("runModelsChanged");
            await refreshing.promise;
            if (firstRead === "pending") {
              await obsolete.promise;
            }
            if (firstRead === "failed") {
              return respond(401, {
                error: { code: "UNAUTHORIZED", message: "Session expired" },
              });
            }
          } else {
            if (!refreshing.settled()) {
              refreshing.resolve();
            }
            await release.promise;
          }
        }
        return respond(200, {
          modelProviders: [account, second].map((item) => {
            const remaining = item.id === account.id ? 8 : 63;
            return {
              ...item,
              isActive: item.id === activeId,
              subscriptionUsage: {
                fiveHour: null,
                weekly: usageWindow(remaining, 604_800),
              },
            };
          }),
        });
      },
    );
    context.mocks.api(
      personalModelProviderAccountsByIdContract.select,
      ({ params, respond }) => {
        activeId = params.id;
        return respond(204);
      },
    );
    await openModels(false);
    const group = await providerGroup("Grok");
    try {
      await userEvent.click(group.button("Use: second@example.com"));
      await refreshing.promise;
      expect(group.button("Use: second@example.com")).toBeDisabled();
      expect(screen.queryByText("Active account switched")).toBeNull();
      release.resolve();
      await screen.findByText("Active account switched");
    } finally {
      if (!release.settled()) {
        release.resolve();
      }
      obsolete.resolve();
    }
    await waitFor(() => {
      expect(group.button("Active: second@example.com")).toHaveAttribute(
        "aria-pressed",
        "true",
      );
    });
    expect(group.button("Use: tester@example.com")).toBeEnabled();
    expect(group.getAllByText("Connected")).toHaveLength(2);
    click(
      getAction(
        "button",
        "Close",
        screen.getByRole("dialog", { name: "Settings" }),
      ),
    );
    await expect(
      findAction("button", "Subscription usage"),
    ).resolves.toHaveAccessibleDescription("Grok: 63% left");
  },
);
