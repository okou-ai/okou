import {
  customConnectorsContract,
  customConnectorOAuth2Contract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  customConnector,
  customConnectorAccount,
  mockOAuthCompletions,
  mockSavedConnectorAccounts,
} from "./connector-page-test-helpers.ts";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findEnabledButton,
  findLink,
  queryButton,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockReview, reviewId } from "./chat-action-fixture.ts";
import {
  approval,
  chatWithActions,
  installApproval,
} from "./approval-story.ts";

const context = testContext();
const permit = "/actions/" + reviewId;
const githubId = "a0000000-0000-4000-8000-000000000147";
const github = "/actions/" + githubId;
const origin = "https://app.okou.ai";
const ref = "https://handbook.example/references";
const ticks = String.fromCharCode(96);
async function open(text: string) {
  installApproval(
    context,
    approval(
      {
        actionType: "connector.permission",
        arguments: {
          items: [{ connectorSlug: "slack", permission: "files:read" }],
        },
      },
      {
        title: "Allow slack · files:read?",
        description: "Shared files",
        reviewRequired: false,
        actions: [{ id: "approve", durations: ["1h"] }, { id: "deny" }],
      },
    ),
  );
  mockReview(
    context,
    { actionType: "connector.connect", arguments: { connectorSlug: "github" } },
    githubId,
    {
      threadId: RUN_THREAD_ID,
      dialog: {
        title: "GitHub",
        description: "Review connection",
        details: [],
        actions: [],
        reviewRequired: true,
      },
    },
  );
  await chatWithActions(context, text);
}
function cardFor(label: string) {
  return screen
    .getByText(label)
    .closest<HTMLElement>('[data-testid="chat-action-card"]')!;
}
async function permission() {
  await screen.findByText("Allow slack · files:read?");
  return cardFor("Allow slack · files:read?");
}
async function githubCard() {
  await screen.findByText("GitHub");
  return cardFor("GitHub");
}
function follows(earlier: Element, later: Element) {
  expect(earlier.compareDocumentPosition(later)).toBe(
    Node.DOCUMENT_POSITION_FOLLOWING,
  );
}
function targets(url: string) {
  return queryAllByRoleFast("link").filter((link) => {
    return link.getAttribute("href") === url;
  });
}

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
    expect(screen.getAllByText("GitHub")).toHaveLength(2);
  });
  const [first, , last] = screen.getAllByTestId("chat-action-card");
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
    screen.queryByText("Allow slack · files:read?"),
  ).not.toBeInTheDocument();
});
test("chat-cards-010 a bare GitHub action leaves the Chinese continuation in the transcript", async () => {
  await open(origin + github + "，完成后继续核对。");
  await githubCard();
  expect(screen.getByText(/，完成后继续核对。/)).toBeInTheDocument();
});
test("Escaped and heading-like labels remain literal across valid and mismatched thread actions", async () => {
  const mismatch = github.replace(
    githubId,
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
    expect(screen.getAllByText("Unable to load this request.")).toHaveLength(2);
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
  expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
  expect(
    screen.queryByText("Allow slack · files:read?"),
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
  const code = screen.getByText(/\/actions\//, { selector: "code" });
  expect(code).toHaveTextContent(origin + github + " " + ref);
  expect(screen.queryByText("GitHub")).not.toBeInTheDocument();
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
  expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
  expect(
    screen.queryByText("Allow slack · files:read?"),
  ).not.toBeInTheDocument();
});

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
test.each(["selected", "sibling", "cancelled", "not-ready"])(
  "the standalone reconnect for a custom account receives a %s receipt",
  async (receipt) => {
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
      ({ params, body, request, respond }) => {
        expect(request.headers.get("X-Okou-Chat-Action")).toBe(reviewId);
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
    const path = mockReview(
      context,
      {
        actionType: "connector.connect",
        arguments: {
          connectorSlug: "custom:" + connector.id,
          connectionId: selected.id,
        },
      },
      reviewId,
      { threadId: RUN_THREAD_ID },
    );
    await setupPage({ context, path, host: "app.okou.ai" });
    const deliveries: unknown[] = [];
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

    expect(deliveries).toStrictEqual([]);
  },
);
test.each(["请审批", "**请审批：**"])(
  "a bare action following %s preserves the rest of the sentence and leaves ASCII embeddings literal",
  async (label) => {
    const url = origin + github;
    await open(label + url + "（确认后继续）\n\n**word**" + url);
    await githubCard();
    expect(screen.getAllByTestId("chat-action-card")).toHaveLength(1);
    expect(
      screen.getByText("word", { selector: "strong" }).closest("p")
        ?.textContent,
    ).toBe("word" + url);
    expect(screen.getByText(/确认后继续/u)).toBeInTheDocument();
    expect(
      targets(url).filter((link) => {
        return link.textContent !== "Review";
      }),
    ).toStrictEqual([]);
  },
);
