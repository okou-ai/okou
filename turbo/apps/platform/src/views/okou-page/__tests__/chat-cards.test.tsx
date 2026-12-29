import {
  customConnectorsContract,
  customConnectorOAuth2Contract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  customConnector,
  customConnectorAccount,
  mcpCustomConnector,
  mockOAuthCompletions,
  mockSavedConnectorAccounts,
} from "./connector-page-test-helpers.ts";
import {
  connectorCatalogContract,
  type PublicConnectorCatalogAuthMethodDetail,
} from "@okouai/api-contracts/contracts/connector-catalog";
import {
  browserAuthMethod,
  catalogConnector,
  connectedConnectorResponse,
  connectorActionUrl,
} from "./chat-capability-connector-test-helpers.ts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { mockAuthorizationCallbackThread } from "./authorization-callback-test-helpers.ts";
import {
  builtinConnectorsMainContract,
  builtinConnectorManualGrantContract,
  builtinConnectorOauthStartContract,
} from "@okouai/api-contracts/contracts/connectors";

import {
  connectorAccountsContract,
  type ConnectorAccountConnection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { bankingWorkspaceContract } from "@okouai/api-contracts/contracts/banking";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { verifySession } from "../../../test/mocks/clerk-react.ts";

import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  findLink,
  queryButton,
  publishRunUpdate,
  revokedInputEvent,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const permit =
  "/connectors/permissions?orgId=org_default&userId=test-user-123&connectorSlug=slack&permission=files:read";
const github = "/connectors/github/authorize?threadId=" + RUN_THREAD_ID;
const origin = "https://app.okou.ai";
const ref = "https://handbook.example/references";
const ticks = String.fromCharCode(96);
type CallbackReceipt = {
  threadId?: string;
  prompt?: string;
  clientEventId?: string;
};
function installChat(
  text: string,
  onSendRequest?: (body: CallbackReceipt) => void,
) {
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({ id: "review-copy", runId, seqId: 1, text }),
    completedEvent({ id: "review-done", runId, seqId: 2 }),
  ];
  return createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
    ...(onSendRequest ? { onSendRequest } : {}),
  });
}
async function open(
  text: string,
  onSendRequest?: (body: CallbackReceipt) => void,
) {
  const lifecycle = installChat(text, onSendRequest);
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  return lifecycle;
}
function follows(earlier: Element, later: Element) {
  expect(earlier.compareDocumentPosition(later)).toBe(
    Node.DOCUMENT_POSITION_FOLLOWING,
  );
}
async function permission() {
  const card = await screen.findByTestId("permission-action-card");
  expect(card).toHaveTextContent(/slack/i);
  expect(card).toHaveTextContent(/files:read|shared files/i);
  return card;
}
async function githubCard() {
  const card = await screen.findByTestId("connector-action-card");
  expect(within(card).getByText("GitHub")).toBeInTheDocument();
  return card;
}
function connectorCardPair(
  testId: "connector-action-card" | "connector-account-action-card",
) {
  return waitFor(() => {
    const cards = screen.getAllByTestId(testId);
    expect(cards).toHaveLength(2);
    return [cards[0]!, cards[1]!] as const;
  });
}
function targets(url: string) {
  return queryAllByRoleFast("link").filter((link) => {
    return link.getAttribute("href") === url;
  });
}

test("Connect opens the original confirmation and keeps the second account hint even with a default", async () => {
  context.mocks.api(builtinConnectorsMainContract.list, ({ respond }) => {
    return respond(200, {
      connectors: [
        connectedConnectorResponse({
          slug: "google-workspace-drive-mcp",
          authMethod: "oauth",
        }),
      ],
    });
  });
  const path = "/connectors/oauth/confirm?attemptId=";
  const firstId = crypto.randomUUID();
  const first = origin + path + firstId;
  const second = path + crypto.randomUUID();
  const custom = acmeOAuthConnector();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [custom] });
  });
  context.mocks.api(connectorAccountsContract.inspect, ({ body, respond }) => {
    const drive = body.oauthAttemptId === firstId;
    expect(body.selections).toStrictEqual([]);
    return respond(200, {
      results: [],
      pendingAuthorization: {
        target: drive
          ? { kind: "builtin", connectorSlug: "google-workspace-drive-mcp" }
          : { kind: "custom", customConnectorId: custom.id },
        connector: drive ? "Google Drive" : custom.displayName,
        account: { intent: "add" },
        source: "agent",
        authMethod: "oauth",
        family: drive ? "builtin" : "custom",
        scopes: [],
      },
    });
  });
  const hint = "Connect **Google Drive** using second@example.test";
  await open(`[${hint}](${first})\n\n${second}`);
  const [labeled, bare] = await connectorCardPair("connector-action-card");
  const label = screen.getByText("Google Drive", { selector: "strong" });
  expect(label.closest("p")).toHaveTextContent(
    "Connect Google Drive using second@example.test",
  );
  follows(label, labeled);
  await waitFor(() => {
    expect(labeled.querySelector("img")).toHaveAttribute(
      "src",
      "https://api.okou.ai/api/connector-catalog/google-workspace-drive-mcp/icon",
    );
    expect(within(bare).getByLabelText(custom.displayName)).toBeInTheDocument();
  });
  for (const [card, destination] of [
    [labeled, first],
    [bare, second],
  ] as const) {
    expect(card).toHaveTextContent("Connect account");
    const link = within(card).getByText("Connect", { selector: "a" });
    expect(link).toHaveAttribute("href", destination);
    expect(link).toHaveAttribute("target", "_blank");
  }
});

test("a confirmation uses the verified provider even with a misleading label and keeps an expired link usable", async () => {
  const path = "/connectors/oauth/confirm?attemptId=";
  const active = crypto.randomUUID();
  const expired = path + crypto.randomUUID();
  context.mocks.api(connectorAccountsContract.inspect, ({ body, respond }) => {
    if (body.oauthAttemptId !== active) {
      return respond(200, { results: [] });
    }
    return respond(200, {
      results: [],
      pendingAuthorization: {
        target: { kind: "builtin", connectorSlug: "github" },
        connector: "GitHub",
        account: { intent: "reconnect", connectionId: crypto.randomUUID() },
        source: "cli",
        authMethod: "oauth",
        family: "builtin",
        scopes: [],
      },
    });
  });
  await open(`[Connect Google Drive](${path}${active})\n\n${expired}`);
  const [current, missing] = await connectorCardPair("connector-action-card");
  await waitFor(() => {
    expect(current.querySelector("img")).toHaveAttribute(
      "src",
      "https://api.okou.ai/api/connector-catalog/github/icon",
    );
    expect(missing.querySelector("img")).not.toBeInTheDocument();
    expect(missing.querySelector("svg")).toBeVisible();
  });
  expect(
    within(missing).getByText("Connect", { selector: "a" }),
  ).toHaveAttribute("href", expired);
});

test("confirmation cards keep punctuation inside an explicit destination and ignore it after a bare URL", async () => {
  const path = "/connectors/oauth/confirm?attemptId=" + crypto.randomUUID();
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, { results: [] });
  });
  await open(`[Choose](${origin}${path}.)\n\n${path}.`);
  await expect(
    screen.findByTestId("unavailable-action-card"),
  ).resolves.toBeInTheDocument();
  const card = await screen.findByTestId("connector-action-card");
  expect(within(card).getByText("Connect", { selector: "a" })).toHaveAttribute(
    "href",
    path,
  );
});

test("ambiguous confirmation attempts are unavailable and other origins remain links", async () => {
  const path = "/connectors/oauth/confirm?attemptId=" + crypto.randomUUID();
  const external = "https://other.example" + path;
  await open(
    `${path}&attemptId=${crypto.randomUUID()}\n\n[Other site](${external})\n\n[Relative](.${path})`,
  );
  const unavailable = await screen.findByTestId("unavailable-action-card");
  expect(unavailable).toBeInTheDocument();
  const other = await findLink("Other site");
  expect(other).toHaveAttribute("href", external);
  await expect(findLink("Relative")).resolves.toHaveAttribute(
    "href",
    "." + path,
  );
});

test("chat-cards-002 a reference sentence remains readable above its actionable Slack request", async () => {
  await open(
    "Consult the [release manual](" +
      ref +
      ") before sharing.\n\n[Allow access](" +
      permit +
      ")",
  );
  const card = await permission();
  const link = await findLink("release manual");
  expect(link).toHaveAttribute("href", ref);
  const sentence = link.closest("p");
  expect(sentence).toHaveTextContent(
    "Consult the release manual before sharing.",
  );
  follows(sentence!, card);
  await waitFor(() => {
    expect(queryButton("Allow for 1 hour", card)).toBeEnabled();
  });
});
test("chat-cards-003 formatted action labels keep their emphasis and cards follow the message order", async () => {
  await open(
    "**Review [the patch](" +
      github +
      ") then [the attachments](" +
      permit +
      ").**\n\n[Authorize again](" +
      github +
      ")",
  );
  const slack = await permission();
  await waitFor(() => {
    expect(screen.getAllByTestId("connector-action-card")).toHaveLength(2);
  });
  const [first, last] = screen.getAllByTestId("connector-action-card");
  expect(first).toHaveTextContent("GitHub");
  expect(last).toHaveTextContent("GitHub");
  expect(
    screen.getByText(/Review the patch then the attachments/, {
      selector: "strong",
    }),
  ).toBeInTheDocument();
  follows(first!, slack);
  follows(slack, last!);
});
test("chat-cards-007 Chinese punctuation and a reference preceding a relative permission card stay in the sentence", async () => {
  await open("审批：" + permit + "，详见[发布说明](" + ref + ")。");
  const card = await permission();
  const link = await findLink("发布说明");
  expect(link).toHaveAttribute("href", ref);
  expect(link.closest("p")).toHaveTextContent("审批：，详见发布说明。");
  follows(link, card);
});
test("chat-cards-009 embedded permission paths stay literal and an external redirect remains navigable", async () => {
  const fragments = [
    "word" + permit,
    "record_" + permit,
    "/archive" + permit,
    "next=" + permit,
    "mail@domain" + permit,
  ];
  const destination =
    "https://redirect.example/?next=" + encodeURIComponent(permit);
  await open(
    fragments.join(" ") + " [External destination](" + destination + ")",
  );
  const link = await findLink("External destination");
  expect(link).toHaveAttribute("href", destination);
  for (const fragment of fragments) {
    expect(link.closest("p")).toHaveTextContent(fragment);
  }
  expect(
    screen.queryByTestId("permission-action-card"),
  ).not.toBeInTheDocument();
});
test("chat-cards-010 a bare GitHub action leaves the Chinese continuation in the transcript", async () => {
  await open(origin + github + "，完成后继续核对。");
  await githubCard();
  expect(screen.getByText(/，完成后继续核对。/)).toBeInTheDocument();
});
test("Escaped and heading-like labels remain literal across valid and mismatched thread actions", async () => {
  const mismatch = github.replace(
    RUN_THREAD_ID,
    "82000000-0000-4000-8000-000000000019",
  );
  await open(
    String.raw`Read [Review \[patch\]](` +
      github +
      ") now.\n\nChoose [# Other chat](" +
      mismatch +
      ") later.\n\nSee [www.portal.example][other]\n\n[other]: " +
      mismatch +
      "\n\n[patch]: " +
      ref,
  );
  await githubCard();
  await waitFor(() => {
    expect(screen.getAllByTestId("unavailable-action-card")).toHaveLength(2);
  });
  expect(targets(ref)).toHaveLength(0);
  for (const label of [
    "Review [patch]",
    "# Other chat",
    "www.portal.example",
  ]) {
    expect(
      screen.getByText((_, el) => {
        return el?.tagName === "P" && el.textContent?.includes(label) === true;
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(label, { selector: "a,h1,h2,h3,h4,h5,h6" }),
    ).not.toBeInTheDocument();
  }
});
test("chat-cards-012 examples, an image and table links stay content alongside one live GitHub card", async () => {
  const imageUrl = origin + permit;
  await open(
    [
      ticks.repeat(3),
      origin + permit,
      ticks.repeat(3),
      "",
      ticks + github + ticks + " text_" + permit,
      "",
      "    " + origin + github,
      "",
      "![Overview diagram](" + imageUrl + ")",
      "",
      "| Action | Example |",
      "| --- | --- |",
      "| [Table grant](" + permit + ") | [Table login](" + github + ") |",
      "",
      "[Continue review](" + github + ")",
    ].join("\n"),
  );
  await githubCard();
  expect(screen.getAllByTestId("connector-action-card")).toHaveLength(1);
  expect(
    screen.queryByTestId("permission-action-card"),
  ).not.toBeInTheDocument();
  const examples = screen
    .getAllByText(
      (_, el) => {
        return el?.tagName === "CODE";
      },
      { selector: "code" },
    )
    .map((el) => {
      return el.textContent?.trim();
    });
  expect(examples).toStrictEqual(
    expect.arrayContaining([origin + permit, github, origin + github]),
  );
  expect(
    screen.getByText("text_" + permit, { exact: false }),
  ).toHaveTextContent("text_" + permit);
  expect(screen.getByAltText("Overview diagram")).toHaveAttribute(
    "src",
    imageUrl,
  );
  const links = queryAllByRoleFast("link", screen.getByRole("table"));
  expect(
    links.find((link) => {
      return link.textContent?.trim() === "Table grant";
    }),
  ).toHaveAttribute("href", permit);
  expect(
    links.find((link) => {
      return link.textContent?.trim() === "Table login";
    }),
  ).toHaveAttribute("href", github);
});
test("chat-cards-013 a GitHub action keeps its decoded hash and ampersand as label text", async () => {
  await open(
    "Please choose [&#35; Review &#38; approve](" + github + ") today.",
  );
  await githubCard();
  expect(
    screen.getByText("Please choose # Review & approve today."),
  ).toBeInTheDocument();
});
test("chat-cards-014 a multiline code span preserves both URLs beside a real permission request", async () => {
  await open(
    "Use " +
      ticks +
      origin +
      github +
      "\n" +
      ref +
      ticks +
      " for comparison.\n\n[Read the files](" +
      permit +
      ")",
  );
  await permission();
  const code = screen.getByText(/\/connectors\/github\//, { selector: "code" });
  expect(code).toHaveTextContent(origin + github + " " + ref);
  expect(screen.queryByTestId("connector-action-card")).not.toBeInTheDocument();
});
test("chat-cards-017 indented examples keep their order around one actionable paragraph", async () => {
  await open(
    "    " +
      permit +
      "\n\nReview [this connection](" +
      github +
      ").\n\n    " +
      github,
  );
  await githubCard();
  const a = screen.getByText(
    (_, el) => {
      return el?.textContent?.trim() === permit;
    },
    { selector: "pre code" },
  );
  const b = screen.getByText(
    (_, el) => {
      return el?.textContent?.trim() === github;
    },
    { selector: "pre code" },
  );
  follows(a, b);
  expect(screen.getAllByTestId("connector-action-card")).toHaveLength(1);
  expect(
    screen.queryByTestId("permission-action-card"),
  ).not.toBeInTheDocument();
});

const workId = "f0000000-0000-4000-8000-000000000022";
function workAccount(): ConnectorAccountConnection {
  return {
    id: workId,
    target: { kind: "builtin", connectorSlug: "github" },
    displayName: "Work GitHub",
    isDefault: false,
    authMethod: "oauth",
    connectionStatus: "reconnect-required",
    reconnectReason: null,
    externalId: workId,
    externalUsername: null,
    externalEmail: null,
    oauthScopes: null,
    tokenExpiresAt: null,
    createdAt: "2026-09-01T00:00:00Z",
    updatedAt: "2026-09-01T00:00:00Z",
    missingRequiredFields: [],
    configuredFieldKeys: [],
  };
}
function reconnectRequest(id: string) {
  return (
    "/connectors/github/reconnect/" +
    id +
    "?" +
    new URLSearchParams({
      threadId: RUN_THREAD_ID,
      callbackPrompt: "Continue account maintenance",
    }).toString()
  );
}
function reconnectAccount() {
  const work = workAccount();
  let available = true;
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return available && params.connectionId === work.id
        ? respond(200, work)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Account removed" },
          });
    },
  );
  return {
    remove: () => {
      available = false;
    },
  };
}
async function reconnectCard() {
  const card = await screen.findByTestId("connector-action-card");
  expect(card).toHaveTextContent("GitHub · Work GitHub");
  return findEnabledButton("Reconnect", card);
}
test.each([
  { title: "chat-cards-022 the exact account", target: "exact" },
  { title: "The expired default account", target: "default" },
] as const)(
  "$title reconnects in one click with its saved OAuth method before the chat resumes",
  async ({ target }) => {
    const account = {
      ...workAccount(),
      scopeMismatch: false,
      isDefault: target === "default",
    };
    const attempt = crypto.randomUUID();
    const callback = "Continue account maintenance";
    const authorization = "https://github.example.test/login/renew";
    const popup = context.mocks.browser.authWindow();
    const destination = { href: "about:blank" };
    Object.defineProperty(popup, "location", { value: destination });
    context.mocks.browser.open(popup);
    const catalog = catalogConnector({
      slug: "github",
      label: "GitHub",
      method: browserAuthMethod(),
    });
    context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
      return respond(200, {
        connector: {
          ...catalog,
          authMethods: [browserAuthMethod("alternate"), browserAuthMethod()],
          singleAuthCodeAuthMethodId: null,
        },
      });
    });
    context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
      return respond(200, account);
    });
    context.mocks.api(connectorAccountsContract.connections, ({ respond }) => {
      return respond(200, {
        connections: [account],
        defaultConnection: account.isDefault ? account : null,
        nextCursor: null,
      });
    });
    context.mocks.api(builtinConnectorsMainContract.list, ({ respond }) => {
      return respond(200, {
        connectors: [
          connectedConnectorResponse({
            id: account.id,
            slug: "github",
            authMethod: "oauth",
            updatedAt: account.updatedAt,
            reconnectRequired:
              account.connectionStatus === "reconnect-required",
          }),
        ],
      });
    });
    context.mocks.api(
      builtinConnectorOauthStartContract.start,
      ({ body, params, respond }) => {
        expect(params.connectorSlug).toBe("github");
        expect(body.authMethod).toBe("oauth");
        expect(body.account).toStrictEqual({
          intent: "reconnect",
          connectionId: account.id,
        });
        return respond(200, {
          authorizationUrl: authorization,
          oauthAttemptId: attempt,
          connectionId: account.id,
        });
      },
    );
    const early = context.mocks.deferred<void>();
    context.mocks.api(
      connectorAccountsContract.oauthCompletion,
      ({ params, respond }) => {
        expect(params.attemptId).toBe(attempt);
        if (account.connectionStatus === "connected") {
          return respond(200, { connectionId: account.id });
        }
        early.resolve();
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Authorization pending" },
        });
      },
    );
    const action =
      target === "exact"
        ? origin + reconnectRequest(account.id)
        : connectorActionUrl({ slug: "github", callbackPrompt: callback });
    await open(action);
    const sent = context.mocks.deferred<string>();
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      expect(body.threadId).toBe(RUN_THREAD_ID);
      const expectedId =
        target === "exact"
          ? "9148b345-42a2-3383-bf30-32e5410143d0"
          : "bdf48060-39e6-3cea-8eec-2bfaf4f9c0d1";
      expect(body).toMatchObject({
        clientEventId: expectedId,
        chatThreadSortEventId: expectedId,
      });
      if (typeof body.prompt === "string") {
        sent.resolve(body.prompt);
      }
      return respond(201, { threadId: RUN_THREAD_ID });
    });
    const card = await screen.findByTestId("connector-action-card");
    expect(card).toHaveTextContent(
      target === "exact" ? "Work GitHub" : "GitHub",
    );
    click(await findEnabledButton("Reconnect", card));
    await waitFor(() => {
      return expect(destination.href).toBe(authorization);
    });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    context.mocks.ably.trigger("connector:changed", {
      connectorSlug: "github",
    });
    await waitFor(() => {
      expect(early.settled()).toBeTruthy();
    });
    expect(sent.settled()).toBeFalsy();
    account.connectionStatus = "connected";
    account.updatedAt = "2026-09-02T12:00:00.000Z";
    context.mocks.ably.trigger("connector:changed", {
      connectorSlug: "github",
    });
    if (target === "exact") {
      popup.close();
    }
    await expect(sent.promise).resolves.toBe(callback);
    expect(location.pathname).toBe(RUN_PATH);
  },
);
const acmeProvider = "https://provider.example.test/authorize";
function acmeOAuthConnector() {
  return customConnector({
    slug: "_renamed-acme",
    displayName: "Acme",
    fields: [],
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "acme",
      authorizationUrl: acmeProvider,
      tokenUrl: "https://provider.example.test/token",
      tokenEndpointAuthMethod: "client_secret_basic",
      pkceMethod: "S256",
      scopes: ["read", "write"],
      authorizationParams: {},
    },
  });
}
function workAcmeAccount(connectorId: string) {
  return customConnectorAccount(connectorId, {
    authMethod: "oauth",
    isDefault: false,
    displayName: "Work Acme",
    connectionStatus: "reconnect-required",
  });
}
function requireIdentityVerification() {
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const challenge = context.mocks.deferred<void>();
  verifySession.mockImplementationOnce(() => {
    return challenge.promise;
  });
  return challenge;
}
function trackedAuthWindow() {
  const popup = context.mocks.browser.authWindow();
  const destination = { href: "about:blank" };
  Object.defineProperty(popup, "location", { value: destination });
  return { popup, destination };
}
const renewedGithub = "https://github.example.test/login/renew";
async function verifiedGithubReconnect() {
  const account = { ...workAccount(), scopeMismatch: false };
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, {
      connector: catalogConnector({
        slug: "github",
        label: "GitHub",
        method: browserAuthMethod(),
      }),
    });
  });
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    return respond(200, {
      authorizationUrl: renewedGithub,
      oauthAttemptId: crypto.randomUUID(),
      connectionId: account.id,
    });
  });
  const challenge = requireIdentityVerification();
  await open(origin + reconnectRequest(account.id));
  const first = trackedAuthWindow();
  const opens = context.mocks.browser.open(first.popup);
  click(await reconnectCard());
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  expect(first.popup.closed).toBeTruthy();
  expect(new URL(first.destination.href).pathname).toBe(
    "/connectors/github/redirecting",
  );
  challenge.resolve();
  const dialog = await screen.findByRole("dialog", {
    name: "Continue reconnecting GitHub",
  });
  expect(within(dialog).getByText("Work GitHub")).toBeInTheDocument();
  expect(opens.calls).toHaveLength(1);
  return dialog;
}
test("Reconnect opens the provider from the dialog that follows identity verification", async () => {
  const dialog = await verifiedGithubReconnect();
  const provider = trackedAuthWindow();
  const opened = context.mocks.browser.open(provider.popup);
  click(await findEnabledButton("Open GitHub", dialog));
  expect(dialog).not.toBeInTheDocument();
  expect(provider.destination.href).toBe(renewedGithub);
  expect(opened.calls).toMatchObject([{ url: "about:blank" }]);
  expect(provider.popup.closed).toBeFalsy();
});
test("a blocked popup after verification explains how to retry and releases Reconnect", async () => {
  const telemetry = context.mocks.sentry();
  initSentry();
  const dialog = await verifiedGithubReconnect();
  context.mocks.browser.open(null);
  click(await findEnabledButton("Open GitHub", dialog));
  await expect(
    screen.findByText(/allow pop-ups for this site/i),
  ).resolves.toBeInTheDocument();
  await expect(reconnectCard()).resolves.toBeEnabled();
  expect(dialog).not.toBeInTheDocument();
  expect(
    telemetry.reports.filter((item) => {
      return item.type === "exception";
    }),
  ).toStrictEqual([]);
});
test("an authorization navigation fault closes the blank tab and releases Reconnect", async () => {
  const telemetry = context.mocks.sentry();
  initSentry();
  const dialog = await verifiedGithubReconnect();
  const popup = context.mocks.browser.authWindow();
  const fault = new Error("Authorization navigation failed");
  Object.defineProperty(popup.location, "href", {
    set() {
      throw fault;
    },
  });
  context.mocks.browser.open(popup);
  click(await findEnabledButton("Open GitHub", dialog));
  await expect(reconnectCard()).resolves.toBeEnabled();
  expect(popup.closed).toBeTruthy();
  expect(telemetry.reports).toContainEqual(
    expect.objectContaining({ type: "exception", error: fault }),
  );
});
test("After verification is known to be required, Reconnect opens no window until the dialog is used", async () => {
  const dialog = await verifiedGithubReconnect();
  click(await findEnabledButton("Cancel", dialog));
  expect(dialog).not.toBeInTheDocument();
  const later = context.mocks.browser.open(trackedAuthWindow().popup);
  click(await reconnectCard());
  const next = await screen.findByRole("dialog", {
    name: "Continue reconnecting GitHub",
  });
  expect(later.calls).toStrictEqual([]);
  click(await findEnabledButton("Open GitHub", next));
  expect(later.calls).toHaveLength(1);
});
test("Custom OAuth reconnect opens the provider from the dialog that follows identity verification", async () => {
  const connector = acmeOAuthConnector();
  const selected = workAcmeAccount(connector.id);
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  mockSavedConnectorAccounts(context, () => {
    return [selected];
  });
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, selected);
  });
  context.mocks.api(customConnectorOAuth2Contract.start, ({ respond }) => {
    return respond(200, {
      result: "authorization",
      oauthAttemptId: crypto.randomUUID(),
      authorizationUrl: acmeProvider,
    });
  });
  const challenge = requireIdentityVerification();
  await open(
    `${origin}/connectors/custom:${connector.id}/reconnect/${selected.id}?${new URLSearchParams({ callbackPrompt: "Continue the Acme export", threadId: RUN_THREAD_ID })}`,
  );
  await screen.findByText(/Work Acme/);
  const first = trackedAuthWindow();
  context.mocks.browser.open(first.popup);
  click(await findEnabledButton("Reconnect"));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  expect(first.popup.closed).toBeTruthy();
  challenge.resolve();
  const dialog = await screen.findByRole("dialog", {
    name: "Continue reconnecting Acme",
  });
  expect(within(dialog).getByText("Work Acme")).toBeInTheDocument();
  const provider = trackedAuthWindow();
  context.mocks.browser.open(provider.popup);
  click(await findEnabledButton("Open Acme", dialog));
  expect(dialog).not.toBeInTheDocument();
  expect(provider.destination.href).toBe(acmeProvider);
  expect(first.destination.href).toBe("about:blank");
});
test.each([
  { surface: "chat", receipt: "selected" },
  { surface: "chat", receipt: "sibling" },
  { surface: "active chat", receipt: "cancelled" },
  { surface: "chat", receipt: "not-ready" },
  { surface: "standalone", receipt: "selected" },
] as const)(
  "custom OAuth reconnect on $surface with a $receipt receipt",
  async ({ surface, receipt }) => {
    const provider = acmeProvider;
    const connector = acmeOAuthConnector();
    const selected = workAcmeAccount(connector.id);
    const sibling = customConnectorAccount(connector.id, {
      authMethod: "oauth",
      displayName: "Personal Acme",
    });
    context.mocks.api(customConnectorsContract.list, ({ respond }) => {
      return respond(200, { connectors: [connector] });
    });
    mockSavedConnectorAccounts(context, () => {
      return [sibling, selected];
    });
    context.mocks.api(
      connectorAccountsContract.connection,
      ({ params, query, respond }) => {
        expect(params.connectionId).toBe(selected.id);
        expect(query).toMatchObject(selected.target);
        return respond(200, selected);
      },
    );
    const attempt = crypto.randomUUID();
    const completions = mockOAuthCompletions(context);
    const popup = context.mocks.browser.authWindow();
    const destination = { href: "about:blank" };
    Object.defineProperty(popup, "location", { value: destination });
    const opens = context.mocks.browser.open(popup);
    context.mocks.api(
      customConnectorOAuth2Contract.start,
      ({ params, body, respond }) => {
        expect(params.id).toBe(connector.id);
        expect(body.account).toStrictEqual({
          intent: "reconnect",
          connectionId: selected.id,
        });
        return respond(200, {
          result: "authorization",
          oauthAttemptId: attempt,
          authorizationUrl: provider,
        });
      },
    );
    const prompt = "Continue the Acme export";
    const path = `/connectors/custom:${connector.id}/reconnect/${selected.id}?${new URLSearchParams({ callbackPrompt: prompt, threadId: RUN_THREAD_ID })}`;
    if (surface === "active chat") {
      const runId = crypto.randomUUID();
      createChatRunFixtures(context).installRunChat({
        threadId: RUN_THREAD_ID,
        activeRunIds: [runId],
        chatEvents: [
          assistantEvent({
            id: "custom-reconnect",
            runId,
            seqId: 1,
            text: `[Reconnect Acme](${origin + path})`,
          }),
        ],
      });
      await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
    } else if (surface === "chat") {
      await open(origin + path);
    } else {
      await setupPage({ context, path, host: "app.okou.ai" });
    }
    const deliveries: CallbackReceipt[] = [];
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      deliveries.push(body);
      return respond(201, { threadId: RUN_THREAD_ID });
    });
    await screen.findByText(/Work Acme/);
    expect(opens.calls).toHaveLength(0);
    click(await findEnabledButton("Reconnect"));
    await waitFor(() => {
      return expect(destination.href).toBe(provider);
    });
    expect(deliveries).toHaveLength(0);
    if (receipt !== "cancelled") {
      completions.set(
        attempt,
        receipt === "sibling" ? sibling.id : selected.id,
      );
    }
    if (receipt !== "not-ready") {
      selected.connectionStatus = "connected";
    }
    popup.close();
    await findEnabledButton("Reconnect");
    const expected =
      receipt === "selected" ? [{ prompt, threadId: RUN_THREAD_ID }] : [];
    expect(deliveries).toMatchObject(expected);
  },
);

test("Retrying a failed continuation completes only the selected card for a shared connector", async () => {
  const account = {
    ...workAccount(),
    isDefault: true,
    connectionStatus: "connected" as const,
    scopeMismatch: false,
  };
  mockSavedConnectorAccounts(context, () => {
    return [account];
  });
  const first = "Resume the release audit";
  const second = "Resume the issue search";
  installChat(
    [first, second]
      .map((callbackPrompt) => {
        return connectorActionUrl({ slug: "github", callbackPrompt });
      })
      .join("\n\n"),
  );
  const sends: CallbackReceipt[] = [];
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    if (sends.length === 1) {
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
      });
    }
    return respond(201, { threadId: RUN_THREAD_ID });
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const [audit, search] = await connectorCardPair("connector-action-card");
  click(await findEnabledButton("Continue", audit));
  await screen.findByText("Run dispatch busy");
  click(await findEnabledButton("Continue", audit));
  await waitFor(() => {
    expect(within(audit).getByText("Connected")).toBeInTheDocument();
  });
  click(await findEnabledButton("Continue", search));
  await waitFor(() => {
    expect(within(search).getByText("Connected")).toBeInTheDocument();
  });
  expect(sends).toMatchObject([
    { prompt: first, clientEventId: expect.any(String) },
    { prompt: first, clientEventId: sends[0]!.clientEventId },
    { prompt: second, clientEventId: expect.any(String) },
  ]);
  expect(sends[2]!.clientEventId).not.toBe(sends[0]!.clientEventId);
});

test("A rejected follow-up keeps the same connector card and skips reconnect", async () => {
  reconnectAccount();
  await open(origin + reconnectRequest(workId));
  const card = await screen.findByTestId("connector-action-card");
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "rejected",
      input: {
        eventId: params.eventId,
        seqId: 5,
        createdAt: new Date(0).toISOString(),
      },
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  click(await reconnectCard());
  await within(card).findByText("Follow-up rejected");
  expect(card).toBeInTheDocument();
  expect(card).toHaveTextContent("GitHub · Work GitHub");
  expect(queryAllByRoleFast("button", card)).toHaveLength(0);
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
});

test("chat-cards-025 an account removed after rendering cannot open a reconnect dialog", async () => {
  const service = reconnectAccount();
  await open(origin + reconnectRequest(workId));
  await reconnectCard();
  service.remove();
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await screen.findByTestId("unavailable-action-card");
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(window.location.pathname).toBe(RUN_PATH);
});
test("The workspace banking card identifies its purpose and read-only data scope", async () => {
  const reason = "Reconcile the October statements";
  const path =
    "/banking/access?" +
    new URLSearchParams({
      reason,
      threadId: RUN_THREAD_ID,
      callbackPrompt: "Resume reconciliation",
    }).toString();
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      return respond(200, {
        connection: null,
        session: null,
        grant: null,
      });
    },
  );
  await open(origin + path);
  const card = within(await screen.findByTestId("banking-action-card"));

  expect(card.getByText(reason)).toBeInTheDocument();
  expect(
    card.getByText(/accounts, balances, and transactions · read only/i),
  ).toBeInTheDocument();
  expect(targets(origin + path)).toStrictEqual([]);
});

test("A member can review standalone Slack access while a link for another chat is unavailable", async () => {
  const link = new URL("/connectors/permissions", origin);
  link.search = new URLSearchParams({
    orgId: "org_default",
    userId: "test-user-123",
    connectorSlug: "slack",
    permission: "files:read",
  }).toString();
  const elsewhere = new URL(link);
  elsewhere.searchParams.set("threadId", crypto.randomUUID());
  elsewhere.searchParams.set("callbackPrompt", "Resume the other conversation");
  await open(
    "[Review Slack access](" +
      link.href +
      ") then [Resume elsewhere](" +
      elsewhere.href +
      ").",
  );
  await permission();
  await expect(
    screen.findByTestId("unavailable-action-card"),
  ).resolves.toBeVisible();
});

function approvalPath(
  pathname: string,
  prompt: string,
  extra: Record<string, string> = {},
) {
  return (
    pathname +
    "?" +
    new URLSearchParams({
      threadId: RUN_THREAD_ID,
      callbackPrompt: prompt,
      ...extra,
    })
  );
}

test("A standalone workspace bank review names the requested purpose and its read-only scope", async () => {
  const reason = "Prepare the refund ledger";
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      return respond(200, {
        grant: null,
        connection: null,
        session: null,
      });
    },
  );
  const path = approvalPath("/banking/access", "Finish the refund review", {
    reason,
  });
  await setupPage({ context, host: "app.okou.ai", path });
  const card = await screen.findByTestId("banking-action-card");
  await expect(within(card).findByText(reason)).resolves.toBeVisible();
  expect(card).toHaveTextContent(reason);
  expect(card).toHaveTextContent(
    /accounts, balances, and transactions · read only/i,
  );
  expect(location.pathname).toBe("/banking/access");
  expect(
    screen.queryByRole("region", { name: "Chat thread" }),
  ).not.toBeInTheDocument();
});

function mockMemberApprovalReceipt(
  requestId: string,
  status: "queued" | "revoked" | "unavailable" = "unavailable",
) {
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    expect(params.threadId).toBe(RUN_THREAD_ID);
    expect(params.eventId).toBe(requestId);
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status,
      input:
        status !== "unavailable"
          ? {
              eventId: requestId,
              seqId: 3,
              createdAt: new Date(0).toISOString(),
            }
          : null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
}

test("granting one request for a day leaves another request for the same account unanswered", async () => {
  const account = { ...workAccount(), connectionStatus: "connected" as const };
  const requestId = crypto.randomUUID();
  const prompt = "Continue the release audit";
  const link = (id: string) => {
    return (
      origin +
      approvalPath(
        `/connectors/accounts/${account.id}/member-approval`,
        prompt,
        { kind: "builtin", connectorSlug: "github", requestId: id },
      )
    );
  };
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  const policy = {
    connectionId: account.id,
    allowed: false,
    enabled: false,
    expiresAt: null,
  };
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [policy]);
    },
  );
  const grants: {
    connectionId: string;
    target: ConnectorAccountConnection["target"];
    expiresIn?: string;
  }[] = [];
  context.mocks.api(
    chatConnectorAccessContract.approveAccount,
    ({ params, body, respond }) => {
      grants.push({ connectionId: params.connectionId, ...body });
      policy.allowed = true;
      policy.enabled = true;
      return respond(200, policy);
    },
  );
  const sends: CallbackReceipt[] = [];
  await open(
    [link(requestId), link(crypto.randomUUID())].join("\n\n"),
    (body) => {
      sends.push(body);
    },
  );
  const [first, second] = await connectorCardPair(
    "connector-account-action-card",
  );
  const user = userEvent.setup();
  await findEnabledButton("Allow for 1 hour", first);
  account.displayName = "Release team";
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await within(first).findByText("Allow Okou to use Release team?");
  await within(second).findByText("Allow Okou to use Release team?");
  expect(queryButton("Allow for 1 hour", second)).toBeEnabled();
  expect(grants).toStrictEqual([]);
  expect(sends).toStrictEqual([]);
  await user.click(await findEnabledButton("More options", first));
  expect(grants).toStrictEqual([]);
  await user.click(await screen.findByText("24 hours"));
  expect(grants).toStrictEqual([]);
  expect(sends).toStrictEqual([]);
  await user.click(await findEnabledButton("Allow for 24 hours", first));
  await within(first).findByText("Follow-up sent");
  context.mocks.ably.trigger("connectorAccountAccessChanged");
  await findEnabledButton("Continue", second);
  expect(within(first).getByText("Follow-up sent")).toBeInTheDocument();
  expect(grants).toStrictEqual([
    { connectionId: account.id, target: account.target, expiresIn: "24h" },
  ]);
  expect(sends).toMatchObject([
    {
      clientEventId: requestId,
      prompt: `Before using the approved connector account, run okou connector account switch builtin:github --connection-id ${account.id}. Then continue: ${prompt}`,
    },
  ]);
});

test.each([
  { entry: "conversation", initiallyAllowed: false },
  { entry: "standalone", initiallyAllowed: false },
  { entry: "standalone", initiallyAllowed: true },
] as const)(
  "Member approval continues from $entry with initial access $initiallyAllowed",
  async ({ entry, initiallyAllowed }) => {
    const account = {
      ...workAccount(),
      displayName: "Release team",
      connectionStatus: "connected" as const,
    };
    const callback = "Continue the release audit using the team account";
    const requestId = crypto.randomUUID();
    const path = approvalPath(
      "/connectors/accounts/" + account.id + "/member-approval",
      callback,
      {
        kind: "builtin",
        connectorSlug: "github",
        requestId,
      },
    );
    mockMemberApprovalReceipt(requestId);
    let allowed: boolean = initiallyAllowed;
    context.mocks.api(
      connectorAccountsContract.connection,
      ({ params, respond }) => {
        expect(params.connectionId).toBe(account.id);
        return respond(200, account);
      },
    );
    const policy = () => {
      return {
        connectionId: account.id,
        allowed,
        enabled: allowed,
        expiresAt: null,
      };
    };
    context.mocks.api(
      chatConnectorAccessContract.accountPolicies,
      ({ query, respond }) => {
        expect(query).toStrictEqual(account.target);
        return respond(200, [policy()]);
      },
    );
    const granted = context.mocks.deferred<void>();
    context.mocks.api(
      chatConnectorAccessContract.approveAccount,
      ({ params, body, respond }) => {
        expect(params.connectionId).toBe(account.id);
        expect(body).toStrictEqual({ target: account.target });
        allowed = true;
        granted.resolve();
        return respond(200, policy());
      },
    );
    const sent = context.mocks.deferred<CallbackReceipt>();
    const receipt = (body: CallbackReceipt) => {
      sent.resolve(body);
    };
    let conversation: Awaited<ReturnType<typeof open>> | undefined;
    if (entry === "conversation") {
      conversation = await open(origin + path, receipt);
    } else {
      mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
      await setupPage({ context, host: "app.okou.ai", path });
      context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
        receipt(body);
        return respond(201, { threadId: RUN_THREAD_ID });
      });
    }
    const card = await screen.findByTestId("connector-account-action-card");
    const chat = screen.queryByRole("region", { name: "Chat thread" });
    expect(chat !== null).toBe(entry === "conversation");
    await expect(
      within(card).findByText("Allow Okou to use Release team?"),
    ).resolves.toBeVisible();
    const githubIcon = 'img[src="https://icons.example.test/github.svg"]';
    await waitFor(() => {
      expect(card.querySelector(githubIcon)).toBeInTheDocument();
    });
    expect(
      within(card).getByText(initiallyAllowed ? "Allowed" : "All your chats"),
    ).toBeInTheDocument();
    click(
      await findEnabledButton(
        initiallyAllowed ? "Continue" : "Allow for 1 hour",
        card,
      ),
    );
    await expect(sent.promise).resolves.toMatchObject({
      threadId: RUN_THREAD_ID,
      clientEventId: requestId,
      prompt: `Before using the approved connector account, run okou connector account switch builtin:github --connection-id ${account.id}. Then continue: ${callback}`,
    });
    await expect(
      within(card).findByText("Follow-up sent"),
    ).resolves.toBeVisible();
    expect(granted.settled()).toBe(!initiallyAllowed);
    expect(card.querySelector(githubIcon)).toBeInTheDocument();
    if (!conversation) {
      return;
    }
    allowed = false;
    const fresh = new URL(path, origin);
    fresh.searchParams.set("requestId", crypto.randomUUID());
    conversation.completeRun("Renew the release approval\n\n" + fresh.href);
    const renewedCard = await waitFor(() => {
      const cards = screen.getAllByTestId("connector-account-action-card");
      expect(cards).toHaveLength(2);
      return cards[1]!;
    });
    await findEnabledButton("Allow for 1 hour", renewedCard);
  },
);

test.each([
  {
    scenario: "access was revoked after review",
    status: "unavailable" as const,
    button: "Continue",
    result: "Allow for 1 hour",
  },
  {
    scenario: "this request already sent a continuation",
    status: "queued" as const,
    button: "Allow for 1 hour",
    result: "Follow-up sent",
  },
  {
    scenario: "the recorded follow-up was revoked",
    status: "revoked" as const,
    button: "Allow for 1 hour",
    result: "Follow-up revoked",
  },
])("Member approval does not grant when $scenario", async (scenario) => {
  const account = workAccount();
  account.connectionStatus = "connected";
  const requestId = crypto.randomUUID();
  const path = approvalPath(
    `/connectors/accounts/${account.id}/member-approval`,
    "Continue the account-specific task",
    { kind: "builtin", connectorSlug: "github", requestId },
  );
  let allowed = scenario.status === "unavailable";
  mockMemberApprovalReceipt(requestId, scenario.status);
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: account.id,
          allowed,
          enabled: allowed,
          expiresAt: null,
        },
      ]);
    },
  );
  const writes: string[] = [];
  context.mocks.api(
    chatConnectorAccessContract.approveAccount,
    ({ respond }) => {
      writes.push("grant");
      return respond(200, {
        connectionId: account.id,
        allowed: true,
        enabled: true,
        expiresAt: null,
      });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ respond }) => {
    writes.push("continue");
    return respond(201, { threadId: RUN_THREAD_ID });
  });

  await setupPage({ context, host: "app.okou.ai", path });
  const card = await screen.findByTestId("connector-account-action-card");
  const confirm = await findEnabledButton(scenario.button, card);
  if (allowed) {
    allowed = false;
    context.mocks.ably.trigger("connectorAccountAccessChanged");
  } else {
    click(confirm);
  }
  await expect(within(card).findByText(scenario.result)).resolves.toBeVisible();
  expect(writes).toStrictEqual([]);
});

function mockMemberGithubCatalog() {
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, {
      connector: catalogConnector({
        slug: "github",
        label: "GitHub",
        method: browserAuthMethod(),
      }),
    });
  });
}

test("A late receipt resolves a failed member continuation and keeps the reconnect notice", async () => {
  mockMemberGithubCatalog();
  const account = workAccount();
  account.connectionStatus = "connected";
  const requestId = crypto.randomUUID();
  const path = approvalPath(
    `/connectors/accounts/${account.id}/member-approval`,
    "Continue the account-specific task",
    { kind: "builtin", connectorSlug: "github", requestId },
  );
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({ id: "review-copy", runId, seqId: 1, text: origin + path }),
    completedEvent({ id: "review-done", runId, seqId: 2 }),
  ];
  createChatRunFixtures(context).installRunChat({ chatEvents: events });
  mockMemberApprovalReceipt(requestId);
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: account.id,
          allowed: true,
          enabled: true,
          expiresAt: null,
        },
      ]);
    },
  );
  context.mocks.api(chatEventsContract.send, ({ respond }) => {
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
    });
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const card = await screen.findByTestId("connector-account-action-card");
  click(await findEnabledButton("Continue", card));
  await within(card).findByText(/Couldn't confirm account access/);
  account.connectionStatus = "reconnect-required";
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await findEnabledButton("Reconnect", card);
  events.push(revokedInputEvent(requestId, 4));
  publishRunUpdate();
  await within(card).findByText("Follow-up revoked");
  expect(
    within(card).queryByText(/Couldn't confirm account access/),
  ).toBeNull();
  expect(within(card).getByText(/Reconnect required/)).toBeInTheDocument();
  expect(queryButton("Continue", card)).toBeNull();
});

test("Approval and reconnect share the selected custom account and refresh together on rename", async () => {
  const connector = customConnector({ slug: "_acme", displayName: "Acme" });
  const selected = customConnectorAccount(connector.id, {
    displayName: "Work Acme",
    isDefault: false,
    connectionStatus: "reconnect-required",
  });
  const sibling = customConnectorAccount(connector.id, {
    displayName: "Personal Acme",
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return respond(
        200,
        params.connectionId === selected.id ? selected : sibling,
      );
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(
        200,
        [selected, sibling].map((account) => {
          const allowed = account.id === sibling.id;
          return {
            connectionId: account.id,
            enabled: allowed,
            allowed,
            expiresAt: null,
          };
        }),
      );
    },
  );
  const approval = (id: string) => {
    return (
      origin +
      approvalPath(
        `/connectors/accounts/${id}/member-approval`,
        "Resume export",
        {
          kind: "custom",
          customConnectorId: connector.id,
          requestId: crypto.randomUUID(),
        },
      )
    );
  };
  const reconnect =
    origin +
    approvalPath(
      `/connectors/custom:${connector.id}/reconnect/${selected.id.toUpperCase()}`,
      "Reconnect Acme",
    );
  await open(
    [approval(selected.id), reconnect, approval(sibling.id)].join("\n\n"),
  );
  await expect(
    screen.findByText("Allow Okou to use Work Acme?"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Allow Okou to use Personal Acme?"),
  ).resolves.toBeInTheDocument();
  const card = await screen.findByTestId("connector-action-card");
  await expect(
    within(card).findByText(/Work Acme/),
  ).resolves.toBeInTheDocument();

  selected.displayName = "Renamed Acme";
  context.mocks.ably.trigger("connector:changed", {
    customConnectorId: connector.id,
  });
  await expect(
    screen.findByText("Allow Okou to use Renamed Acme?"),
  ).resolves.toBeInTheDocument();
  await expect(
    within(card).findByText(/Renamed Acme/),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Allow Okou to use Personal Acme?"),
  ).resolves.toBeInTheDocument();
});

test("Member approval reflects transcript continuation on load and reloads on connectorAccountAccessChanged", async () => {
  const account = {
    ...workAccount(),
    displayName: "Release team",
    connectionStatus: "connected" as const,
  };
  const continuedRequestId = crypto.randomUUID();
  const pendingRequestId = crypto.randomUUID();
  const continuedPath = approvalPath(
    `/connectors/accounts/${account.id}/member-approval`,
    "Continue already sent task",
    { kind: "builtin", connectorSlug: "github", requestId: continuedRequestId },
  );
  const pendingPath = approvalPath(
    `/connectors/accounts/${account.id}/member-approval`,
    "Continue pending task",
    { kind: "builtin", connectorSlug: "github", requestId: pendingRequestId },
  );
  let allowed = false;
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: account.id,
          allowed,
          enabled: allowed,
          expiresAt: null,
        },
      ]);
    },
  );
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      {
        id: "user-1",
        role: "user",
        content: "Run the release audit",
        seqId: 1,
        createdAt: "2026-09-01T12:00:00Z",
      },
      {
        id: "assistant-1",
        role: "assistant",
        content: origin + continuedPath + "\n\n" + origin + pendingPath,
        runId: crypto.randomUUID(),
        seqId: 2,
        createdAt: "2026-09-01T12:01:00Z",
      },
      {
        id: continuedRequestId,
        role: "user",
        content: "Continue already sent task",
        seqId: 3,
        createdAt: "2026-09-01T12:02:00Z",
      },
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const cards = await screen.findAllByTestId("connector-account-action-card");
  expect(cards).toHaveLength(2);
  const [continuedCard, pendingCard] = cards;

  await expect(
    within(continuedCard!).findByText("Follow-up sent"),
  ).resolves.toBeVisible();
  expect(queryButton("Continue", continuedCard!)).toBeNull();
  expect(queryButton("Allow for 1 hour", continuedCard!)).toBeNull();

  await findEnabledButton("Allow for 1 hour", pendingCard!);
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("connectorAccountAccessChanged"),
    ).toBeTruthy();
  });

  allowed = true;
  context.mocks.ably.trigger("connectorAccountAccessChanged");
  await expect(
    within(pendingCard!).findByText("Allowed"),
  ).resolves.toBeVisible();
  await findEnabledButton("Continue", pendingCard!);
});

test("An old Chat-only approval cannot prompt for member-wide access", async () => {
  const path = approvalPath(
    "/connectors/accounts/" + workId + "/select",
    "Continue the release audit",
    { kind: "builtin", connectorSlug: "github" },
  );
  await open(origin + path);
  await expect(screen.findByText("Action unavailable")).resolves.toBeVisible();
});

test.each([
  ["banking", "/banking/access", { reason: "Review the renewal" }],
  [
    "member approval",
    "/connectors/accounts/" + workId + "/member-approval",
    { kind: "builtin", connectorSlug: "github", requestId: workId },
  ],
] as const)(
  "The standalone %s review shows the missing page for an inaccessible chat",
  async (_kind, pathname, options) => {
    mockAuthorizationCallbackThread(context, RUN_THREAD_ID, () => {
      return false;
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path: approvalPath(pathname, "Continue the renewal", options),
    });
    await expect(
      screen.findByRole("heading", { name: "That page isn't here." }),
    ).resolves.toBeVisible();
    expect(
      screen.queryByTestId("connector-account-action-card"),
    ).not.toBeInTheDocument();
    expect(screen.queryByTestId("banking-action-card")).not.toBeInTheDocument();
  },
);

async function submitManualReconnect(relative: boolean, other: boolean) {
  const work = { ...workAccount(), authMethod: "api-token" };
  const fallback = {
    ...work,
    id: crypto.randomUUID(),
    displayName: "Personal GitHub",
    isDefault: true,
  };
  const method: PublicConnectorCatalogAuthMethodDetail = {
    id: "api-token",
    label: "API Token",
    description: "Enter the API token.",
    grantKind: "manual",
    supportsRefresh: false,
    manualFields: [
      {
        id: "apiToken",
        label: "API Token",
        required: true,
        placeholder: null,
        inputType: "password",
      },
    ],
    startOptions: [],
  };
  const connector = catalogConnector({
    slug: "github",
    label: "GitHub",
    method,
    hasAccount: true,
    connectionId: fallback.id,
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector });
  });
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return respond(200, params.connectionId === work.id ? work : fallback);
    },
  );
  const received = context.mocks.deferred<void>();
  const receipt = context.mocks.deferred<void>();
  context.mocks.api(
    builtinConnectorManualGrantContract.connect,
    async ({ body, respond }) => {
      if (
        body.account.intent !== "reconnect" ||
        body.account.connectionId !== work.id ||
        body.values.apiToken !== "review-example"
      ) {
        return respond(400, {
          error: { code: "INVALID_INPUT", message: "Wrong account or value" },
        });
      }
      received.resolve();
      await receipt.promise;
      const completed = other ? fallback : work;
      completed.connectionStatus = "connected";
      return respond(200, { connectionId: completed.id });
    },
  );
  const prompt = "Continue the account-specific task";
  const query = new URLSearchParams({
    threadId: RUN_THREAD_ID,
    callbackPrompt: prompt,
  });
  const link =
    (relative ? "" : origin) +
    "/connectors/github/reconnect/" +
    work.id +
    "?" +
    query;
  await open(
    relative ? "Work account: " + link + "。 Proceed when ready." : link,
  );
  if (relative) {
    await screen.findByText(/Work account:/);
    await screen.findByText(/。 Proceed when ready\./);
  }
  click(await reconnectCard());
  const form = await screen.findByRole("dialog");
  expect(form).toHaveTextContent("Work GitHub");
  expect(location.pathname).toBe(RUN_PATH);
  await fill(within(form).getByDisplayValue(""), "review-example");
  const save = await findEnabledButton("Save", form);
  click(save);
  await received.promise;
  expect(save).toBeDisabled();
  expect(screen.queryByText(prompt)).not.toBeInTheDocument();
  receipt.resolve();
  return { form, prompt };
}

test.each([
  { id: "018", relative: false, link: "absolute" },
  { id: "023", relative: true, link: "punctuated relative" },
])(
  "chat-cards-$id the $link Work link resumes the chat after its receipt",
  async ({ relative }) => {
    const { prompt } = await submitManualReconnect(relative, false);
    await screen.findByText(prompt, { selector: '[data-role="user"] *' });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  },
);

test("chat-cards-019 a default-account receipt keeps the Work dialog open for retry", async () => {
  const { form, prompt } = await submitManualReconnect(false, true);
  await findEnabledButton("Save", form);
  expect(form).toHaveTextContent(
    "Connector account response identity mismatch.",
  );
  expect(screen.getByRole("dialog")).toBeInTheDocument();
  expect(screen.queryByText(prompt)).not.toBeInTheDocument();
});

test.each([
  { authMode: "oauth", reconnecting: false },
  { authMode: "automatic", reconnecting: false },
  { authMode: "oauth", reconnecting: true },
] as const)(
  "A custom $authMode chat card authorizes directly (reconnecting: $reconnecting) and resumes after approval",
  async ({ authMode, reconnecting }) => {
    const provider = "https://provider.example.test/consent";
    const connector =
      authMode === "automatic"
        ? mcpCustomConnector({ authMode, fields: [], headerInjections: [] })
        : customConnector({
            slug: "_acme-oauth",
            displayName: "Acme OAuth",
            fields: [],
            authMode,
            oauthConfig: {
              providerAdapter: "standard",
              clientId: "acme",
              authorizationUrl: provider,
              tokenUrl: "https://provider.example.test/token",
              tokenEndpointAuthMethod: "client_secret_basic",
              pkceMethod: "S256",
              scopes: [],
              authorizationParams: {},
            },
          });
    const account = customConnectorAccount(connector.id, {
      authMethod: "oauth",
      connectionStatus: reconnecting ? "reconnect-required" : "connected",
    });
    let accepted = false;
    context.mocks.api(customConnectorsContract.list, ({ respond }) => {
      return respond(200, { connectors: [connector] });
    });
    mockSavedConnectorAccounts(context, () => {
      return accepted || reconnecting ? [account] : [];
    });
    context.mocks.api(
      connectorAccountsContract.connection,
      ({ params, respond }) => {
        expect(params.connectionId).toBe(account.id);
        return respond(200, account);
      },
    );
    const attemptId = crypto.randomUUID();
    const completions = mockOAuthCompletions(context);
    const popup = context.mocks.browser.authWindow();
    const destination = { href: "about:blank" };
    Object.defineProperty(popup, "location", { value: destination });
    context.mocks.browser.open(popup);
    context.mocks.api(
      customConnectorOAuth2Contract.start,
      ({ body, respond }) => {
        expect(body.account).toStrictEqual(
          reconnecting
            ? { intent: "reconnect", connectionId: account.id }
            : { intent: "add" },
        );
        return respond(200, {
          result: "authorization",
          authorizationUrl: provider,
          oauthAttemptId: attemptId,
        });
      },
    );
    const prompt = "Continue with Acme";
    const sent = context.mocks.deferred<CallbackReceipt>();
    const query = new URLSearchParams({
      callbackPrompt: prompt,
      threadId: RUN_THREAD_ID,
    });
    await open(
      `${origin}/connectors/${connector.slug}/connect?${query}`,
      sent.resolve,
    );
    const card = await screen.findByTestId("connector-action-card");
    click(
      await findEnabledButton(reconnecting ? "Reconnect" : "Connect", card),
    );
    await waitFor(() => {
      return expect(destination.href).toBe(provider);
    });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    accepted = true;
    account.connectionStatus = "connected";
    completions.set(attemptId, account.id);
    popup.close();
    await expect(sent.promise).resolves.toMatchObject({
      prompt,
      threadId: RUN_THREAD_ID,
    });
    await within(card).findByText("Connected");
  },
);

test("a bare action URL directly after CJK text preserves balanced parentheses and trailing notes", async () => {
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      return respond(200, {
        connection: null,
        session: null,
        grant: null,
      });
    },
  );
  const url = `${origin}/banking/access?threadId=${RUN_THREAD_ID}&callbackPrompt=Resume&reason=Reconcile(Oct)`;
  await open(`请审批${url}（确认后继续）`);
  const card = await screen.findByTestId("banking-action-card");
  expect(within(card).getByText("Reconcile(Oct)")).toBeInTheDocument();
  expect(screen.getByText("请审批（确认后继续）")).toBeInTheDocument();
  expect(targets(url)).toStrictEqual([]);
});

test("a bare action URL directly after bold punctuation becomes a card while ASCII-embedded bold stays literal", async () => {
  context.mocks.api(
    bankingWorkspaceContract.accessRequestStatus,
    ({ respond }) => {
      return respond(200, {
        connection: null,
        session: null,
        grant: null,
      });
    },
  );
  const url = `${origin}/banking/access?threadId=${RUN_THREAD_ID}&callbackPrompt=Resume&reason=BoldLabel`;
  await open(`**请审批：**${url}（确认后继续）\n\n**word**${url}`);
  const cards = await screen.findAllByTestId("banking-action-card");
  expect(cards).toHaveLength(1);
  expect(within(cards[0]!).getByText("BoldLabel")).toBeInTheDocument();
  expect(
    screen.getByText("请审批：", { selector: "strong" }).closest("p")
      ?.textContent,
  ).toBe("请审批：（确认后继续）");
  expect(
    screen.getByText("word", { selector: "strong" }).closest("p")?.textContent,
  ).toBe(`word${url}`);
  expect(targets(url)).toStrictEqual([]);
});

test("An expired member account reconnects in place without approving or continuing", async () => {
  mockMemberGithubCatalog();
  const account = { ...workAccount(), scopeMismatch: false };
  account.reconnectReason = "credential_expired";
  const requestId = crypto.randomUUID();
  const path = approvalPath(
    "/connectors/accounts/" + account.id + "/member-approval",
    "Continue the account-specific task",
    { kind: "builtin", connectorSlug: "github", requestId },
  );
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({
      id: "test-request",
      runId,
      seqId: 1,
      text: origin + path,
    }),
    completedEvent({ id: "test-done", runId, seqId: 2 }),
  ];
  createChatRunFixtures(context).installRunChat({ chatEvents: events });
  mockMemberApprovalReceipt(requestId);
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, account);
  });
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ respond }) => {
      return respond(200, [
        {
          connectionId: account.id,
          allowed: false,
          enabled: false,
          expiresAt: null,
        },
      ]);
    },
  );
  const writes: string[] = [];
  context.mocks.api(
    chatConnectorAccessContract.approveAccount,
    ({ respond }) => {
      writes.push("grant");
      return respond(200, {
        connectionId: account.id,
        allowed: true,
        enabled: true,
        expiresAt: null,
      });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ respond }) => {
    writes.push("continue");
    return respond(201, { threadId: RUN_THREAD_ID });
  });
  const attempt = crypto.randomUUID();
  const completions = mockOAuthCompletions(context);
  const { popup, destination } = trackedAuthWindow();
  const opened = context.mocks.browser.open(popup);
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, respond }) => {
      expect(body.account).toStrictEqual({
        intent: "reconnect",
        connectionId: account.id,
      });
      return respond(200, {
        authorizationUrl: renewedGithub,
        oauthAttemptId: attempt,
      });
    },
  );
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const card = await screen.findByTestId("connector-account-action-card");
  const repair = await findEnabledButton("Reconnect", card);
  expect(queryButton("Continue", card)).toBeNull();
  click(repair);
  expect(opened.calls).toHaveLength(1);
  await waitFor(() => {
    expect(destination.href).toBe(renewedGithub);
  });
  account.connectionStatus = "connected";
  account.reconnectReason = null;
  completions.set(attempt, account.id);
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await findEnabledButton("Allow for 1 hour", card);
  expect(writes).toStrictEqual([]);
});

test("A chat card reviews the selected account's added and removed scopes before continuing", async () => {
  const account = {
    ...workAccount(),
    isDefault: true,
    connectionStatus: "connected" as const,
    scopeMismatch: true,
  };
  mockSavedConnectorAccounts(context, () => {
    return [account];
  });
  context.mocks.api(
    connectorAccountsContract.scopeDiff,
    ({ params, respond }) => {
      expect(params.connectionId).toBe(account.id);
      return respond(200, {
        addedScopes: ["read:org"],
        removedScopes: ["user:email"],
        currentScopes: ["read:org"],
        storedScopes: ["user:email"],
      });
    },
  );
  installChat(
    connectorActionUrl({ slug: "github", callbackPrompt: "Continue report" }),
  );
  const sent: string[] = [];
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.push(body.prompt ?? "");
    return respond(201, { threadId: RUN_THREAD_ID });
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const card = await screen.findByTestId("connector-action-card");
  click(await findEnabledButton("Review permissions", card));
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText("read:org");
  expect(within(dialog).getByText("user:email")).toBeInTheDocument();
  expect(queryButton("Continue", card)).toBeNull();
  click(await findEnabledButton("Close", dialog));
  expect(sent).toStrictEqual([]);
});
