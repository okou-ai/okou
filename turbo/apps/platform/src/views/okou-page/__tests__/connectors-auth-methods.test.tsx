import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorCatalogContract,
  type PublicConnectorCatalogAuthMethodDetail,
} from "@okouai/api-contracts/contracts/connector-catalog";
import {
  builtinConnectorManualGrantContract,
  builtinConnectorOauthStartContract,
  builtinConnectorOauthDeviceAuthSessionContract,
} from "@okouai/api-contracts/contracts/connectors";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import {
  findButton,
  findEnabledButton,
  queryButton,
} from "./chat-run-test-fixtures.ts";
import { findNamedLink } from "./chat-attachment-test-helpers.ts";
import {
  publicStatusItem,
  getConnectorAction,
  mockPublicConnectorStatus,
  mockSavedConnectorAccounts,
} from "./connector-page-test-helpers.ts";
const context = testContext();

function catalog(
  slug: string,
  label: string,
  ...methods: PublicConnectorCatalogAuthMethodDetail[]
) {
  const item = publicStatusItem({
    connectorSlug: slug,
    label,
    authMethods: methods,
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: item });
  });
  mockPublicConnectorStatus(context, [item]);
}
const manual = {
  id: "api-token",
  label: "Provider token",
  description: null,
  grantKind: "manual",
  supportsRefresh: false,
  startOptions: [],
  manualFields: [
    {
      id: "token",
      label: "Token",
      required: true,
      placeholder: null,
      inputType: "password",
    },
  ],
} as const;
test("connectors-auth-methods-003 Mercury identifies its banking partners on the card and inside the connect dialog", async () => {
  catalog("mercury", "Mercury", {
    ...manual,
    startOptions: [],
    manualFields: [...manual.manualFields],
  });
  await setupPage({ context, path: "/connectors" });
  const disclosure =
    "Mercury is a fintech company, not an FDIC-insured bank. Banking services provided through Choice Financial Group and Column N.A., Members FDIC.";
  const region = { name: "Mercury banking disclosure" };
  const card = await screen.findByRole("region", region);
  expect(card).toHaveTextContent(disclosure);
  await expect(
    findNamedLink("Powered by Mercury", card),
  ).resolves.toHaveAttribute("href", "https://mercury.com");
  click(await findButton("Connect Mercury"));
  const form = await screen.findByRole("dialog", { name: "Mercury" });
  const inside = within(form).getByRole("region", region);
  expect(inside).toHaveTextContent(disclosure);
  await expect(
    findNamedLink("Powered by Mercury", inside),
  ).resolves.toHaveAttribute("href", "https://mercury.com");
});

test("connectors-auth-methods-012 PlayStation presents the provider's instructions alongside code entry", async () => {
  const opened = context.mocks.browser.open();
  const url = "https://playstation.example.test/authorize";
  catalog("playstation", "PlayStation", {
    id: "cli",
    grantKind: "external-code",
    label: "Console sign-in",
    description: `Follow [PlayStation instructions](${url}) to retrieve a code.`,
    supportsRefresh: true,
    startOptions: [],
    manualFields: [],
  });
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect PlayStation"));
  click(await findButton("Start PlayStation sign-in"));
  const dialog = screen.getByRole("dialog", { name: "PlayStation" });
  click(await findEnabledButton("Open PlayStation sign-in", dialog));
  expect(opened.calls).toMatchObject([
    { target: "_blank", features: "noopener,noreferrer" },
  ]);
  await expect(
    findNamedLink("PlayStation instructions", dialog),
  ).resolves.toHaveAttribute("href", url);
  expect(
    within(dialog).getByRole("textbox", { name: "Code" }),
  ).toBeInTheDocument();
});

test("connectors-auth-methods-017 Live mode submits the chosen Stripe device option and reports an unavailable poll", async () => {
  catalog("stripe", "Stripe", {
    id: "cli",
    grantKind: "device-auth",
    label: "Device",
    description: null,
    supportsRefresh: false,
    manualFields: [],
    startOptions: [
      {
        id: "mode",
        kind: "select",
        label: "Mode",
        required: true,
        defaultValue: null,
        options: [
          { label: "Test", value: "test" },
          { label: "Live", value: "live" },
        ],
      },
    ],
  });
  let selected: string | undefined;
  context.mocks.api(
    builtinConnectorOauthDeviceAuthSessionContract.create,
    ({ body, respond }) => {
      selected = body.options?.mode;
      return respond(200, {
        connectorSlug: "stripe",
        sessionId: crypto.randomUUID(),
        sessionToken: "fixture-session",
        status: "pending",
        userCode: "VERIFY",
        verificationUri: "https://stripe.example.test/device",
        expiresIn: 60,
        interval: 1,
      });
    },
  );
  const popup = context.mocks.browser.authWindow();
  popup.opener = window;
  context.mocks.browser.open(popup);
  const opened = context.mocks.deferred<void>();
  let pending = true;
  context.mocks.api(
    builtinConnectorOauthDeviceAuthSessionContract.poll,
    async ({ respond }) => {
      if (pending) {
        pending = false;
        return respond(200, { status: "pending", interval: 5 });
      }
      await opened.promise;
      return respond(500, {
        error: {
          code: "UNAVAILABLE",
          message: "Stripe device authorization is unavailable",
        },
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Stripe"));
  const form = await screen.findByRole("dialog", { name: "Stripe" });
  const action = queryButton("Connect Stripe", form);
  expect(action).toBeDisabled();
  click(within(form).getByRole("combobox"));
  click(await screen.findByRole("option", { name: "Live" }));
  expect(action).toBeEnabled();
  click(action!);
  click(await findEnabledButton("Open verification page", form));
  expect(popup.location.href).toBe("https://stripe.example.test/device");
  expect(popup.opener).toBeNull();
  opened.resolve();
  await screen.findByText(/Stripe device authorization is unavailable/);
  expect(selected).toBe("live");
});

test("connectors-auth-methods-018 Notion launches the catalog OAuth method for the app callback", async () => {
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  const launch = context.mocks.browser.open(popup);
  const url = "https://notion.example.test/grant";
  const startUrls: string[] = [];
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ request, params, body, respond }) => {
      startUrls.push(request.url);
      return respond(200, {
        authorizationUrl:
          params.connectorSlug === "notion" && body.callbackTarget === "app"
            ? url
            : "https://invalid.example.test/",
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage({ context, host: "app.okou.ai", path: "/connectors" });
  click(await findButton("Connect Notion"));
  await waitFor(() => {
    return expect(popup.location.href).toBe(url);
  });
  expect(startUrls).toStrictEqual([
    "https://api.okou.ai/api/connectors/notion/oauth/start",
  ]);
  expect(launch.calls).toHaveLength(1);
  expect(
    screen.queryByRole("dialog", { name: "Notion" }),
  ).not.toBeInTheDocument();
  popup.close();
});

function ahrefsAccounts() {
  const saved: ReturnType<typeof connectorAccountFixture>[] = [];
  mockSavedConnectorAccounts(context, () => {
    return saved;
  });
  context.mocks.api(
    builtinConnectorManualGrantContract.connect,
    ({ params, body, respond }) => {
      const account = connectorAccountFixture(
        { kind: "builtin", connectorSlug: params.connectorSlug },
        { authMethod: body.authMethod, isDefault: saved.length === 0 },
      );
      saved.push(account);
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: params.connectorSlug,
      });
      return respond(200, { connectionId: account.id });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      const account = saved.find((item) => {
        return item.id === params.connectionId;
      });
      return account
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown account" },
          });
    },
  );
  return saved;
}

test("cancelling identity verification keeps the connector token ready to retry", async () => {
  const saved = ahrefsAccounts();
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const cancel = context.mocks.deferred<void>();
  verifySession.mockImplementationOnce(async () => {
    await cancel.promise;
    throw new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    });
  });
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Ahrefs"));
  const dialog = await screen.findByRole("dialog", { name: "Ahrefs" });
  const token = within(dialog).getByPlaceholderText("your-ahrefs-api-token");
  await fill(token, "fixture-key-only");
  click(await findButton("Save"));
  await waitFor(() => {
    expect(dialog).not.toBeVisible();
  });
  await userEvent.keyboard("{Escape}");
  cancel.resolve();
  await findEnabledButton("Save", dialog);
  expect(dialog).toBeVisible();
  expect(token).toHaveValue("fixture-key-only");
  expect(saved).toHaveLength(0);
});

test("connectors-auth-methods-015 retrying saves the same Ahrefs account with its trimmed name", async () => {
  const saved = ahrefsAccounts();
  let accountId: string | undefined;
  context.mocks.api(
    connectorAccountsContract.rename,
    ({ params, body, respond }) => {
      if (!accountId) {
        accountId = params.connectionId;
        return respond(400, {
          error: { code: "INVALID", message: "Rename failed" },
        });
      }
      if (accountId !== params.connectionId) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Another account" },
        });
      }
      const account = saved.find((item) => {
        return item.id === params.connectionId;
      })!;
      account.displayName = body.displayName;
      return respond(200, account);
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Ahrefs"));
  await fill(
    await screen.findByPlaceholderText("your-ahrefs-api-token"),
    "fixture-key-only",
  );
  click(await findButton("Save"));
  const naming = await screen.findByRole("dialog", {
    name: "Name your Ahrefs account",
  });
  const field = within(naming).getByRole("textbox", { name: "Account name" });
  await fill(field, " Work ");
  click(await findEnabledButton("Save", naming));
  await screen.findByText("Rename failed");
  expect(field).toHaveValue(" Work ");
  click(await findEnabledButton("Save", naming));
  await waitFor(() => {
    return expect(naming).not.toBeInTheDocument();
  });
  expect(saved[0]?.displayName).toBe("Work");
  click(await findButton("Manage Ahrefs accounts"));
  await screen.findByRole("group", { name: "Work" });
});

test("connectors-auth-methods-016 a pending save for the first Ahrefs account leaves the replacement naming prompt intact", async () => {
  const resume = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  const saved = ahrefsAccounts();
  context.mocks.api(
    connectorAccountsContract.rename,
    async ({ params, body, respond }) => {
      started.resolve();
      await resume.promise;
      const account = saved.find((item) => {
        return item.id === params.connectionId;
      })!;
      account.displayName = body.displayName;
      return respond(200, account);
    },
  );
  async function submitCredentials(value: string) {
    await fill(
      await screen.findByPlaceholderText("your-ahrefs-api-token"),
      value,
    );
    click(await findButton("Save"));
    return screen.findByRole("dialog", { name: "Name your Ahrefs account" });
  }
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Ahrefs"));
  const first = await submitCredentials("first-fixture");
  await fill(
    within(first).getByRole("textbox", { name: "Account name" }),
    "First account",
  );
  click(await findEnabledButton("Save", first));
  await started.promise;
  click(await findButton("Skip"));
  click(await findButton("Manage Ahrefs accounts"));
  click(await findButton("Add account"));
  const second = await submitCredentials("second-fixture");
  const draft = within(second).getByRole("textbox", { name: "Account name" });
  await fill(draft, "Second account draft");
  resume.resolve();

  await waitFor(() => {
    expect(saved[0]?.displayName).toBe("First account");
  });
  await expect(findEnabledButton("Save", second)).resolves.toBeInTheDocument();
  expect(draft).toHaveValue("Second account draft");
  click(await findButton("Skip"));
  click(await findButton("Manage Ahrefs accounts"));
  await screen.findByRole("group", { name: "First account" });
  expect(
    saved.map((item) => {
      return item.displayName;
    }),
  ).toStrictEqual(["First account", null]);
});

test("connectors-auth-methods-019 naming prompt fills the name from a preset and saves a blank name as unnamed", async () => {
  const saved = ahrefsAccounts();
  const renamed: (string | null)[] = [];
  context.mocks.api(
    connectorAccountsContract.rename,
    ({ params, body, respond }) => {
      const account = saved.find((item) => {
        return item.id === params.connectionId;
      })!;
      account.displayName = body.displayName;
      renamed.push(body.displayName);
      return respond(200, account);
    },
  );
  await setupPage({ context, path: "/connectors" });

  // First account: a preset fills the name field and marks itself pressed.
  click(await findButton("Connect Ahrefs"));
  await fill(
    await screen.findByPlaceholderText("your-ahrefs-api-token"),
    "preset-fixture",
  );
  click(await findButton("Save"));
  const firstPrompt = await screen.findByRole("dialog", {
    name: "Name your Ahrefs account",
  });
  const firstInput = within(firstPrompt).getByRole("textbox", {
    name: "Account name",
  });
  expect(firstInput).toHaveValue("");
  const work = await findEnabledButton("Work", firstPrompt);
  expect(work).toHaveAttribute("aria-pressed", "false");
  click(work);
  expect(firstInput).toHaveValue("Work");
  expect(work).toHaveAttribute("aria-pressed", "true");
  click(await findEnabledButton("Save", firstPrompt));
  await waitFor(() => {
    return expect(firstPrompt).not.toBeInTheDocument();
  });

  // Second account: saving an empty name leaves the account unnamed.
  click(await findButton("Manage Ahrefs accounts"));
  click(await findButton("Add account"));
  await fill(
    await screen.findByPlaceholderText("your-ahrefs-api-token"),
    "blank-name-fixture",
  );
  click(await findButton("Save"));
  const secondPrompt = await screen.findByRole("dialog", {
    name: "Name your Ahrefs account",
  });
  expect(
    within(secondPrompt).getByRole("textbox", { name: "Account name" }),
  ).toHaveValue("");
  click(await findEnabledButton("Save", secondPrompt));
  await waitFor(() => {
    return expect(secondPrompt).not.toBeInTheDocument();
  });

  expect(renamed).toStrictEqual(["Work", null]);
});

test("manual method tabs keep credentials with the method that issued them", async () => {
  const method = (
    id: string,
    label: string,
  ): PublicConnectorCatalogAuthMethodDetail => {
    return {
      ...manual,
      id,
      label,
      description: "Create the key for this method.",
      startOptions: [],
      manualFields: [
        { ...manual.manualFields[0], id: "apiKey", label: "API key" },
      ],
    };
  };
  catalog(
    "blueshift",
    "Blueshift",
    method("event-api-key", "Event API key"),
    method("user-api-key", "User API key"),
  );
  const submitted = context.mocks.deferred<{
    method: string;
    key: string | undefined;
  }>();
  context.mocks.api(
    builtinConnectorManualGrantContract.connect,
    ({ body, respond }) => {
      submitted.resolve({ method: body.authMethod, key: body.values.apiKey });
      return respond(400, {
        error: { code: "INVALID", message: "Key rejected" },
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Blueshift"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect Blueshift",
  });
  const panel = () => {
    return within(dialog).getByRole("tabpanel");
  };
  const field = () => {
    return within(panel()).getByLabelText("API key");
  };
  await fill(field(), "event-key-fixture");
  click(getConnectorAction("tab", "User API key", dialog));
  expect(field()).toHaveValue("");
  await fill(field(), "user-key-fixture");
  click(getConnectorAction("tab", "Event API key", dialog));
  expect(field()).toHaveValue("event-key-fixture");
  click(getConnectorAction("button", "Save", panel()));
  await expect(submitted.promise).resolves.toStrictEqual({
    method: "event-api-key",
    key: "event-key-fixture",
  });
  await expect(within(panel()).findByRole("alert")).resolves.toHaveTextContent(
    "Key rejected",
  );
});

test("the recommended TikTok method opens the provider after visiting its token setup", async () => {
  const authorizationUrl = "https://tiktok.example.test/authorize";
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  catalog(
    "tiktok",
    "TikTok",
    {
      ...manual,
      id: "access-token",
      label: "OAuth Access Token",
      description: "Use a token issued to your app.",
      startOptions: [],
      manualFields: [...manual.manualFields],
    },
    {
      id: "oauth",
      label: "OAuth (Recommended)",
      description: null,
      grantKind: "auth-code",
      supportsRefresh: true,
      startOptions: [],
      manualFields: [],
    },
  );
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ params, body, respond }) => {
      expect(params.connectorSlug).toBe("tiktok");
      expect(body.authMethod).toBe("oauth");
      return respond(200, {
        authorizationUrl,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect TikTok"));
  const dialog = await screen.findByRole("dialog", { name: "Connect TikTok" });
  const [providerTab, tokenTab] = queryAllByRoleFast("tab", dialog);
  expect(providerTab).toHaveAccessibleName("Via TikTok");
  expect(providerTab).toHaveAttribute("aria-selected", "true");
  expect(tokenTab).toHaveAccessibleName("Access token");
  click(tokenTab);
  const tokenPanel = within(dialog).getByRole("tabpanel");
  click(within(tokenPanel).getByText("How to get a token"));
  expect(tokenPanel.querySelector("details")).toHaveAttribute("open");
  click(providerTab);
  click(await findEnabledButton("Continue to TikTok", dialog));
  await waitFor(() => {
    return expect(popup.location.href).toBe(authorizationUrl);
  });
  popup.close();
});

test("dismissing the follow-up dialog after identity verification leaves the connect dialog ready", async () => {
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const challenge = context.mocks.deferred<void>();
  verifySession.mockImplementationOnce(() => {
    return challenge.promise;
  });
  context.mocks.browser.open(context.mocks.browser.authWindow());
  catalog(
    "tiktok",
    "TikTok",
    {
      id: "oauth",
      label: "OAuth",
      description: null,
      grantKind: "auth-code",
      supportsRefresh: true,
      startOptions: [],
      manualFields: [],
    },
    { ...manual, startOptions: [], manualFields: [...manual.manualFields] },
  );
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    return respond(200, {
      authorizationUrl: "https://tiktok.example.test/authorize",
      oauthAttemptId: crypto.randomUUID(),
    });
  });
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect TikTok"));
  const dialog = await screen.findByRole("dialog", { name: "Connect TikTok" });
  click(await findEnabledButton("Continue to TikTok", dialog));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  challenge.resolve();
  const followUp = await screen.findByRole("dialog", {
    name: "Continue connecting TikTok",
  });
  click(await findEnabledButton("Cancel", followUp));
  expect(followUp).not.toBeInTheDocument();
  await findEnabledButton("Continue to TikTok", dialog);
  expect(within(dialog).queryByRole("alert")).not.toBeInTheDocument();
});
