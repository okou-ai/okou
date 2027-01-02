import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  connectorAccountsContract,
  type ConnectorAccountConnection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { mockReview, reviewId } from "./chat-action-fixture.ts";
import type { ChatAction } from "@okouai/api-contracts/contracts/chat-actions";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorOpenIdStartContract,
  builtinConnectorOauthStartContract,
  builtinConnectorManualGrantContract,
} from "@okouai/api-contracts/contracts/connectors";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, vi } from "vitest";
import { setupPage, click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-capability-test-helpers.ts";
import {
  captureAuthorizationTabs,
  customConnector,
  mockOAuthCompletions,
  mockSavedConnectorAccounts,
  getConnectorAction,
  queryConnectorAction,
  publicStatusItem,
} from "./connector-page-test-helpers.ts";
const context = testContext();
function accounts(read: () => ConnectorAccountConnection[]) {
  mockSavedConnectorAccounts(context, read);
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      const account = read().find((member) => {
        return member.id === params.connectionId;
      });
      return account
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "No such saved account" },
          });
    },
  );
}
function enter(
  connectorSlug: Extract<
    ChatAction,
    { actionType: "connector.connect" }
  >["arguments"]["connectorSlug"],
  connectionId?: string,
) {
  return setupPage({
    context,
    host: "app.okou.ai",
    path: mockReview(
      context,
      {
        actionType: "connector.connect",
        arguments: { connectorSlug, connectionId },
      },
      reviewId,
      { threadId: RUN_THREAD_ID },
    ),
  });
}
async function action(name: string) {
  const button = await waitFor(() => {
    return getConnectorAction("button", name);
  });
  await waitFor(() => {
    return expect(button).toBeEnabled();
  });
  click(button);
}
test("a denied opener write lets the member continue the same Wati authorization in an isolated window", async () => {
  const connector = publicStatusItem({
    connectorSlug: "wati-mcp",
    label: "Wati",
    authMethods: [
      {
        id: "automatic",
        label: "Connect",
        grantKind: "automatic",
        description: null,
        supportsRefresh: true,
        startOptions: [],
        manualFields: [],
      },
    ],
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector });
  });
  const denied = context.mocks.browser.authWindow();
  Object.defineProperty(denied, "opener", {
    set() {
      throw new DOMException("Cross-origin window", "SecurityError");
    },
  });
  const provider = context.mocks.browser.authWindow();
  provider.opener = window;
  vi.spyOn(window, "open")
    .mockReturnValueOnce(denied)
    .mockReturnValue(provider);
  const telemetry = context.mocks.sentry();
  initSentry();
  const completions = mockOAuthCompletions(context);
  const saved: ConnectorAccountConnection[] = [];
  accounts(() => {
    return saved;
  });
  const firstAttempt = crypto.randomUUID();
  let nextAttempt = firstAttempt;
  context.mocks.api(
    builtinConnectorAutomaticContract.start,
    ({ params, respond }) => {
      const oauthAttemptId = nextAttempt;
      nextAttempt = crypto.randomUUID();
      return respond(200, {
        result: "authorization",
        authorizationUrl: `https://${params.connectorSlug}.example.test/authorize?state=${oauthAttemptId}`,
        oauthAttemptId,
      });
    },
  );

  await enter("wati-mcp");
  await action("Connect");
  const dialog = await screen.findByRole("dialog", {
    name: "Continue connecting Wati",
  });
  expect(denied.closed).toBeTruthy();
  expect(denied.location.href).toBe("about:blank");
  click(getConnectorAction("button", "Open Wati", dialog));
  await waitFor(() => {
    expect(provider.location.href).toBe(
      `https://wati-mcp.example.test/authorize?state=${firstAttempt}`,
    );
    expect(
      context.mocks.ably.hasSubscription("connector:changed"),
    ).toBeTruthy();
  });
  expect(provider.opener).toBeNull();
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: connector.slug },
    { authMethod: "automatic" },
  );
  saved.push(account);
  completions.set(firstAttempt, account.id);
  context.mocks.ably.trigger("connector:changed", {
    connectorSlug: connector.slug,
  });
  await expect(
    screen.findByText("Wati connected"),
  ).resolves.toBeInTheDocument();
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
  expect(
    telemetry.reports.filter((item) => {
      return item.type === "exception";
    }),
  ).toStrictEqual([]);
  provider.close();
});

test("a blocked popup lets the member open the original authorization from a fresh click", async () => {
  const telemetry = context.mocks.sentry();
  initSentry();
  accounts(() => {
    return [];
  });
  const popup = context.mocks.browser.authWindow();
  vi.spyOn(window, "open").mockReturnValueOnce(null).mockReturnValue(popup);
  const attempt = crypto.randomUUID();
  let nextAttempt = attempt;
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    const oauthAttemptId = nextAttempt;
    nextAttempt = crypto.randomUUID();
    return respond(200, {
      authorizationUrl: `https://notion.example.test/authorize?state=${oauthAttemptId}`,
      oauthAttemptId,
    });
  });
  mockOAuthCompletions(context);
  await enter("notion");
  await action("Connect");
  const dialog = await screen.findByRole("dialog", {
    name: "Continue connecting Notion",
  });
  expect(popup.location.href).toBe("about:blank");
  click(getConnectorAction("button", "Open Notion", dialog));
  expect(popup.location.href).toBe(
    `https://notion.example.test/authorize?state=${attempt}`,
  );
  expect(popup.opener).toBeNull();
  expect(
    telemetry.reports.filter((item) => {
      return item.type === "exception";
    }),
  ).toStrictEqual([]);
  popup.close();
});

test("a blocked popup in an installed app keeps the action open and offers a fresh click", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(display-mode: standalone)";
  });
  context.mocks.browser.open(null);
  accounts(() => {
    return [];
  });
  const authorizationUrl = "https://notion.example.test/authorize";
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    return respond(200, {
      authorizationUrl,
      oauthAttemptId: crypto.randomUUID(),
    });
  });
  await enter("notion");
  const previous = window.location.href;
  await action("Connect");
  const dialog = await screen.findByRole("dialog", {
    name: "Continue connecting Notion",
  });
  const popup = context.mocks.browser.authWindow();
  context.mocks.browser.open(popup);
  click(getConnectorAction("button", "Open Notion", dialog));
  expect(popup.location.href).toBe(authorizationUrl);
  expect(popup.opener).toBeNull();
  expect(window.location.href).toBe(previous);
  popup.close();
});

test("directed-connect-page-009 Steam OpenID on the connect route binds the issued action to the provider attempt", async () => {
  const attempt = crypto.randomUUID();
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "steam" },
    { authMethod: "openid" },
  );
  const approved = createDeferredPromise<void>(context.signal);
  context.mocks.api(
    connectorAccountsContract.oauthCompletion,
    async ({ params, respond }) => {
      expect(params.attemptId).toBe(attempt);
      await approved.promise;
      return respond(200, { connectionId: account.id });
    },
  );
  accounts(() => {
    return approved.settled() ? [account] : [];
  });
  const loaded = createDeferredPromise<void>(context.signal);
  const provider = "https://steamcommunity.com/openid/login?session=" + attempt;
  context.mocks.api(
    builtinConnectorOpenIdStartContract.start,
    async ({ params, request, respond }) => {
      expect(request.headers.get("X-Okou-Chat-Action")).toBe(reviewId);
      await loaded.promise;
      expect(params.connectorSlug).toBe("steam");
      return respond(200, {
        authorizationUrl: provider,
        oauthAttemptId: attempt,
      });
    },
  );
  context.mocks.http.get(provider, () => {
    return new Response("<button>Confirm Steam sign-in</button>", {
      headers: { "content-type": "text/html" },
    });
  });
  context.mocks.http.get(
    "https://app.okou.ai/connectors/steam/redirecting",
    () => {
      return new Response("<title>Opening Steam</title>", {
        headers: { "content-type": "text/html" },
      });
    },
  );
  const pages = captureAuthorizationTabs();
  await enter("steam");
  await action("Connect");
  await waitFor(() => {
    return expect(
      pages.mock.results.at(-1)?.value.mainFrame.document.title,
    ).toBe("Opening Steam");
  });
  loaded.resolve();
  await waitFor(() => {
    return expect(pages.mock.results.at(-1)?.value.url).toBe(provider);
  });
  const page = pages.mock.results.at(-1)?.value;
  if (!page) {
    throw new Error("Missing Steam page");
  }
  const confirm = await within(page.mainFrame.document.body).findByText(
    "Confirm Steam sign-in",
  );
  confirm.addEventListener(
    "click",
    () => {
      return approved.resolve();
    },
    { once: true },
  );
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("connector:changed"),
    ).toBeTruthy();
  });
  await userEvent.click(confirm);
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "steam" });

  await expect(
    screen.findByText("Steam connected"),
  ).resolves.toBeInTheDocument();
  for (const { value } of pages.mock.results) {
    await value.close();
  }
  pages.mockRestore();
});
test.each([
  ["013", "Reconnect"],
  ["014", "Connect"],
] as const)(
  "directed-connect-page-%s %s the selected Axiom account with the issued action",
  async (_id, actionName) => {
    const reconnect = actionName === "Reconnect";
    const work = connectorAccountFixture(
      { kind: "builtin", connectorSlug: "axiom" },
      { authMethod: "api-token", displayName: "Work", isDefault: !reconnect },
    );
    const personal = connectorAccountFixture(work.target, {
      authMethod: "api-token",
      displayName: "Personal",
    });
    let saved = false;
    accounts(() => {
      return reconnect ? [personal, work] : saved ? [work] : [];
    });
    const request = createDeferredPromise<void>(context.signal),
      save = createDeferredPromise<void>(context.signal);
    const writes: unknown[] = [];
    context.mocks.api(
      builtinConnectorManualGrantContract.connect,
      async ({ params, body, request: http, respond }) => {
        expect(http.headers.get("X-Okou-Chat-Action")).toBe(reviewId);
        writes.push({ slug: params.connectorSlug, ...body });
        request.resolve();
        await save.promise;
        saved = true;
        return respond(200, { connectionId: work.id });
      },
    );
    await enter("axiom", reconnect ? work.id : undefined);
    await action(actionName);
    const dialog = await screen.findByRole("dialog");
    const token = dialog.querySelector('input[type="password"]');
    if (!(token instanceof HTMLInputElement)) {
      throw new Error("Missing Axiom token field");
    }
    expect(within(dialog).getByText("API Token")).toBeInTheDocument();
    await userEvent.type(token, "test-axiom-input");
    click(getConnectorAction("button", "Save", dialog));
    await request.promise;
    expect(writes).toStrictEqual([
      expect.objectContaining({
        slug: "axiom",
        authMethod: "api-token",
        values: { apiToken: "test-axiom-input" },
        account: reconnect
          ? { intent: "reconnect", connectionId: work.id }
          : { intent: "add" },
      }),
    ]);
    save.resolve();

    await expect(
      screen.findByText("Axiom connected successfully"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      return expect(dialog).not.toBeInTheDocument();
    });
  },
);
function githubMethods() {
  const github = publicStatusItem({
    connectorSlug: "github",
    label: "GitHub",
    authMethods: [
      {
        id: "oauth",
        label: "OAuth",
        description: "Sign in",
        grantKind: "auth-code",
        supportsRefresh: true,
        startOptions: [],
        manualFields: [],
      },
      {
        id: "api-token",
        label: "API Token",
        description: "Use a saved token",
        grantKind: "manual",
        supportsRefresh: false,
        startOptions: [],
        manualFields: [
          {
            id: "token",
            label: "GitHub token",
            placeholder: "Enter your GitHub token",
            required: true,
            inputType: "password",
          },
        ],
      },
    ],
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: github });
  });
}
test("directed-connect-page-011 The invalid saved GitHub token opens its missing credential field", async () => {
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "github" },
    {
      authMethod: "api-token",
      connectionStatus: "reconnect-required",
      reconnectReason: "configuration_invalid",
      missingRequiredFields: ["token"],
    },
  );
  accounts(() => {
    return [account];
  });
  githubMethods();
  await enter("github");
  await action("Reconnect");
  const dialog = await screen.findByRole("dialog");
  await expect(
    within(dialog).findByText("Account status unavailable"),
  ).resolves.toBeInTheDocument();
  expect(
    within(dialog).getByPlaceholderText("Enter your GitHub token"),
  ).toBeInTheDocument();
});

test("A Stripe credential connects with the issued action", async () => {
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "stripe" },
    { authMethod: "api-token" },
  );
  const grant = context.mocks.deferred<void>();
  const submitted = context.mocks.deferred<{ slug: string; method: string }>();
  accounts(() => {
    return grant.settled() ? [account] : [];
  });
  context.mocks.api(
    builtinConnectorManualGrantContract.connect,
    async ({ params, body, request: http, respond }) => {
      expect(http.headers.get("X-Okou-Chat-Action")).toBe(reviewId);
      submitted.resolve({
        slug: params.connectorSlug,
        method: body.authMethod,
      });
      await grant.promise;
      return respond(200, { connectionId: account.id });
    },
  );
  await enter("stripe");
  await action("Connect");
  const dialog = await screen.findByRole("dialog");
  await userEvent.click(getConnectorAction("tab", "API Key", dialog));
  const field = within(dialog)
    .getByRole("tabpanel")
    .querySelector<HTMLInputElement>('input[type="password"]');
  if (!field) {
    throw new Error("Missing Stripe credential field");
  }
  await userEvent.type(field, "local-stripe-fixture");
  click(getConnectorAction("button", "Save", dialog));
  try {
    await expect(submitted.promise).resolves.toStrictEqual({
      slug: "stripe",
      method: "api-token",
    });
    grant.resolve();

    await waitFor(() => {
      return expect(dialog).not.toBeInTheDocument();
    });
  } finally {
    if (!grant.settled()) {
      grant.resolve();
    }
  }
});

test("The expired GitHub OAuth account offers reconnection without switching to token entry", async () => {
  const expired = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "github" },
    {
      authMethod: "oauth",
      connectionStatus: "reconnect-required",
      reconnectReason: "credential_expired",
    },
  );
  const completed = context.mocks.deferred<void>();
  accounts(() => {
    return [
      completed.settled()
        ? { ...expired, connectionStatus: "connected", reconnectReason: null }
        : expired,
    ];
  });
  githubMethods();
  const target = context.mocks.deferred<unknown>();
  const authWindow = context.mocks.browser.authWindow();
  Object.defineProperty(authWindow, "location", {
    value: { href: "about:blank" },
  });
  context.mocks.browser.open(authWindow);
  const destination = "https://github.example.test/authorize/dispatch";
  const attemptId = crypto.randomUUID();
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, respond }) => {
      target.resolve(body.account);
      return respond(200, {
        authorizationUrl: destination,
        oauthAttemptId: attemptId,
      });
    },
  );
  context.mocks.api(
    connectorAccountsContract.oauthCompletion,
    async ({ params, respond }) => {
      expect(params.attemptId).toBe(attemptId);
      await completed.promise;
      return respond(200, { connectionId: expired.id });
    },
  );
  await enter("github");
  await action("Reconnect");
  expect(screen.queryByRole("dialog")).toBeNull();
  await expect(target.promise).resolves.toStrictEqual({
    intent: "reconnect",
    connectionId: expired.id,
  });
  await waitFor(() => {
    return expect(authWindow.location.href).toBe(destination);
  });
  await waitFor(() => {
    return expect(
      context.mocks.ably.hasSubscription("connector:changed"),
    ).toBeTruthy();
  });
  completed.resolve();
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await screen.findByText("GitHub connected");
  authWindow.close();
});

test("Reopening a manual custom directed-connect dialog clears unsaved credential input", async () => {
  const connector = customConnector({
    slug: "_acme-search",
    displayName: "Acme Search",
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  accounts(() => {
    return [];
  });
  await enter("_acme-search");
  await action("Connect");
  const firstDialog = await screen.findByRole("dialog");
  const firstInput = firstDialog.querySelector<HTMLInputElement>(
    'input[type="password"]',
  );
  if (!firstInput) {
    throw new Error("Missing custom connector secret input");
  }
  await userEvent.type(firstInput, "stale-secret");
  expect(firstInput).toHaveValue("stale-secret");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(firstDialog).not.toBeInTheDocument();
  });
  await action("Connect");
  const secondDialog = await screen.findByRole("dialog");
  const secondInput = secondDialog.querySelector<HTMLInputElement>(
    'input[type="password"]',
  );
  if (!secondInput) {
    throw new Error("Missing reopened custom connector secret input");
  }
  expect(secondInput).toHaveValue("");
});

test("The member can return to the original chat without starting a connection", async () => {
  accounts(() => {
    return [];
  });
  githubMethods();
  const popup = context.mocks.browser.open(null);
  await enter("github");
  await screen.findByRole("heading", { name: "Connect GitHub" });
  expect(getConnectorAction("button", "Connect")).toBeEnabled();
  const back = getConnectorAction("link", "Return to Okou");
  expect(back).toHaveAttribute("href", RUN_PATH);
  expect(back).toHaveAttribute("target", "_blank");
  expect(back).toHaveAttribute("rel", "noopener noreferrer");
  expect(popup.calls).toHaveLength(0);
});

test("A connected account without a source chat can return to the Okou home page", async () => {
  const account = connectorAccountFixture({
    kind: "builtin",
    connectorSlug: "github",
  });
  accounts(() => {
    return [account];
  });
  githubMethods();
  await setupPage({
    context,
    path: mockReview(context, {
      actionType: "connector.connect",
      arguments: { connectorSlug: "github" },
    }),
  });
  await screen.findByText("GitHub connected");
  expect(getConnectorAction("button", "Reconnect")).toBeEnabled();
  const back = getConnectorAction("link", "Return to Okou");
  expect(back).toHaveAttribute("href", "/");
  expect(back).toHaveAttribute("target", "_blank");
});

test("Reopening a completed connection lets the member return to the original conversation", async () => {
  const path = mockReview(
    context,
    { actionType: "connector.connect", arguments: { connectorSlug: "github" } },
    reviewId,
    { threadId: RUN_THREAD_ID, status: "completed" },
  );
  await setupPage({ context, path, host: "app.okou.ai" });
  await screen.findByRole("heading", { name: "Connection request completed" });
  const link = await screen.findByText("Return to Okou", { selector: "a" });
  expect(link).toHaveAttribute("href", RUN_PATH);
  expect(link).toHaveAttribute("target", "_blank");
  const navigation = vi.fn<(event: Event) => void>((event) => {
    expect(event.defaultPrevented).toBeFalsy();
    event.preventDefault();
  });
  document.addEventListener("click", navigation, {
    once: true,
    signal: context.signal,
  });
  link.focus();
  await userEvent.keyboard("{Enter}");
  expect(navigation).toHaveBeenCalledOnce();
  expect(location.pathname).toBe(path);
});

test("the original chat displays the completed connector receipt without another return link", async () => {
  const path = mockReview(
    context,
    { actionType: "connector.connect", arguments: { connectorSlug: "github" } },
    reviewId,
    { threadId: RUN_THREAD_ID, status: "completed" },
  );
  createChatCapabilityHelpers(context).installCapabilityChat({
    events: completedConversation(
      "Connect GitHub.\n\nhttps://app.okou.ai" + path,
    ),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText("Connect GitHub.");
  const card = within(await screen.findByTestId("chat-action-card"));
  await card.findByText("Review requested");
  expect(card.queryByText("Return to Okou")).toBeNull();
});

test("An exact expired account link identifies Personal without claiming success", async () => {
  const personal = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "github" },
    {
      displayName: "Personal",
      isDefault: false,
      connectionStatus: "reconnect-required",
      reconnectReason: "credential_expired",
    },
  );
  const work = connectorAccountFixture(personal.target, {
    displayName: "Work",
  });
  accounts(() => {
    return [work, personal];
  });
  githubMethods();
  await enter("github", personal.id);
  await screen.findByText("Personal");
  expect(screen.getByText("Reconnect required")).toBeInTheDocument();
  expect(screen.queryByText("GitHub connected")).toBeNull();
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
});

test("A missing exact account has a recovery link", async () => {
  accounts(() => {
    return [];
  });
  githubMethods();
  await enter("github", crypto.randomUUID());
  const manage = await screen.findByText("Manage accounts", { selector: "a" });
  expect(manage).toHaveAttribute("target", "_blank");
  expect(manage).toHaveAttribute("rel", "noopener noreferrer");
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
  expect(screen.queryByText("Reconnect")).toBeNull();
});

test("An unavailable saved token method cannot switch to the remaining OAuth method", async () => {
  const saved = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "github" },
    {
      authMethod: "api-token",
      displayName: "Personal",
      isDefault: false,
      connectionStatus: "reconnect-required",
      reconnectReason: "credential_expired",
    },
  );
  accounts(() => {
    return [saved];
  });
  const github = publicStatusItem({
    connectorSlug: "github",
    label: "GitHub",
    singleAuthCodeAuthMethodId: "oauth",
    authMethods: [
      {
        id: "oauth",
        label: "OAuth",
        description: null,
        grantKind: "auth-code",
        supportsRefresh: true,
        startOptions: [],
        manualFields: [],
      },
    ],
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: github });
  });
  await enter("github", saved.id);
  await action("Reconnect");
  await screen.findByText("Connection methods unavailable");
  expect(
    within(screen.getByRole("dialog")).queryByText("Reconnect", {
      selector: "button",
    }),
  ).toBeNull();
});

test.each([
  ["expired", "Connection request expired"],
  ["cancelled", "Connection request cancelled"],
] as const)(
  "Reopening a connection marked %s preserves the source chat without reusing the authorization",
  async (status, title) => {
    const path = mockReview(
      context,
      {
        actionType: "connector.connect",
        arguments: { connectorSlug: "google-sheets" },
      },
      reviewId,
      { threadId: RUN_THREAD_ID, status },
    );
    await setupPage({ context, path });
    await screen.findByRole("heading", { name: title });
    expect(screen.getByText("Google Sheets")).toBeInTheDocument();
    expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
      "href",
      RUN_PATH,
    );
    expect(
      queryConnectorAction("link", "Reconnect")?.getAttribute("href"),
    ).toBe(
      status === "expired" ? "/connectors?keywords=google-sheets" : undefined,
    );
    expect(queryConnectorAction("button", "Connect")).toBeNull();
  },
);

test("A completed authorization returns to the trusted chat without starting another attempt", async () => {
  const path = mockReview(
    context,
    {
      actionType: "connector.authorize",
      arguments: { attemptId: crypto.randomUUID() },
    },
    reviewId,
    { threadId: RUN_THREAD_ID, status: "completed", continued: true },
  );
  await setupPage({ context, path });
  await screen.findByRole("heading", { name: "Connection request completed" });
  expect(screen.getByText(/Task queued/u)).toBeInTheDocument();
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
  expect(queryConnectorAction("button", "Connect")).toBeNull();
});

test("An unavailable authorization can return to its verified conversation", async () => {
  const path = mockReview(
    context,
    {
      actionType: "connector.authorize",
      arguments: { attemptId: crypto.randomUUID() },
    },
    reviewId,
    { threadId: RUN_THREAD_ID },
  );
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, { results: [] });
  });
  await setupPage({ context, path });
  await screen.findByText(/This link may have expired/u);
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
  expect(getConnectorAction("button", "Switch account")).toBeEnabled();
});

test("Query parameters on an action URL are ignored and cannot override the return destination", async () => {
  const path = mockReview(
    context,
    {
      actionType: "connector.connect",
      arguments: { connectorSlug: "google-sheets" },
    },
    reviewId,
    { threadId: RUN_THREAD_ID, status: "completed" },
  );
  await setupPage({
    context,
    path: path + "?utm_source=chatgpt.com&threadId=" + crypto.randomUUID(),
  });
  await screen.findByRole("heading", { name: "Connection request completed" });
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    RUN_PATH,
  );
});

test("A malformed action path shows the invalid link page", async () => {
  await setupPage({ context, path: "/actions/not-a-uuid" });
  await screen.findByRole("heading", { name: "Invalid link" });
  expect(getConnectorAction("link", "Return to Okou")).toHaveAttribute(
    "href",
    "/",
  );
  expect(getConnectorAction("link", "Browse workflows")).toHaveAttribute(
    "href",
    "/workflows",
  );
});
