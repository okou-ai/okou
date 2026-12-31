import { chatActionChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  builtinConnectorOauthStartContract,
  builtinConnectorsMainContract,
} from "@okouai/api-contracts/contracts/connectors";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  customConnector,
  mockOAuthCompletions,
} from "./connector-page-test-helpers.ts";
import {
  browserAuthMethod,
  catalogConnector,
  connectedConnectorResponse,
} from "./chat-capability-connector-test-helpers.ts";
import { eventBodyPlan } from "../../../signals/chat-page/parse-body-blocks.ts";
import {
  chatActionsContract,
  type ChatActionView,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  setupPage,
  click,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-capability-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const id = "f0000000-0000-4000-a000-000000000801";
const path = "/actions/" + id;
const url = "https://app.okou.ai" + path;
function request(): ChatActionView {
  return {
    actionId: id,
    schemaVersion: 1,
    threadId: RUN_THREAD_ID,
    request: {
      actionType: "connector.permission",
      arguments: { items: [{ connectorSlug: "gmail", permission: "search" }] },
    },
    status: "pending",
    continued: false,
    expiresAt: "2031-02-01T12:00:00.000Z",
    dialog: {
      title: "Review access",
      description: "Read messages",
      reviewRequired: false,
      details: ["gmail · search"],
      actions: [{ id: "approve", durations: ["1h", "24h"] }, { id: "deny" }],
    },
  };
}
async function chat(text: string) {
  installCapabilityChat({
    events: completedConversation("Check these links.\n\n" + text),
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  await screen.findByText("Check these links.");
}
test("a duration selection changes only the label and the primary button submits it once", async () => {
  const user = userEvent.setup();
  const view = request();
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    return respond(200, {
      ...view,
      status: "approved",
      continued: true,
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chat("[Review](" + url + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  await card.findByText("Review access");
  await user.click(card.getByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  expect(writes).toHaveLength(0);
  await user.click(card.getByText(/24 hours/i));
  await waitFor(() => {
    return expect(writes).toStrictEqual([
      { choice: "approve", duration: "24h" },
    ]);
  });
  await card.findByText(/Task queued/);
});
test.each([409, 403] as const)(
  "a %i re-reads the decision and preserves a denial without resubmitting",
  async (status) => {
    const user = userEvent.setup();
    const view = request();
    let writes = 0;
    context.mocks.api(chatActionsContract.get, ({ respond }) => {
      return respond(
        200,
        writes === 0
          ? view
          : {
              ...view,
              status: "denied",
              continued: true,
              dialog: { ...view.dialog, actions: [] },
            },
      );
    });
    context.mocks.api(chatActionsContract.decide, ({ respond }) => {
      writes++;
      return status === 409
        ? respond(409, {
            error: { code: "CONFLICT", message: "Already decided" },
          })
        : respond(403, {
            error: { code: "FORBIDDEN", message: "Access changed" },
          });
    });
    await chat(url);
    const card = within(await screen.findByTestId("chat-action-card"));
    await user.click(await card.findByText(/Allow for 1 hour/i));
    await card.findByText("Denied · Task queued");
    await user.click(card.getByText("Details"));
    const dialog = within(await screen.findByRole("dialog"));
    expect(dialog.getByText("Denied")).toBeInTheDocument();
    expect(dialog.getByText("Task queued")).toBeInTheDocument();
    expect(dialog.queryByText(/Allow|options changed|unconfirmed/i)).toBeNull();
    expect(writes).toBe(1);
  },
);
test("a single permission keeps the original request alongside the catalog description", async () => {
  const view = request();
  view.request = {
    actionType: "connector.permission",
    arguments: {
      items: [{ connectorSlug: "slack", permission: "files:read" }],
    },
  };
  view.dialog.title = "Allow slack · files:read?";
  view.dialog.reviewRequired = true;
  view.dialog.details = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(url);
  const review = await screen.findByText("Review");
  click(review);
  const dialog = within(await screen.findByRole("dialog"));
  await dialog.findByText("Read shared files.");
  expect(dialog.getByRole("heading", { name: "Slack" })).toBeInTheDocument();
  expect(dialog.getByText(view.dialog.title)).toBeInTheDocument();
  expect(dialog.getByText(view.dialog.description)).toBeInTheDocument();
  expect(dialog.getByText("Deny")).toBeInTheDocument();
});

test("a receipt explains known permissions, keeps unknown keys and leaves task context intact", async () => {
  const view = request();
  view.request = {
    actionType: "connector.permission",
    arguments: {
      items: [
        { connectorSlug: "slack", permission: "files:read" },
        { connectorSlug: "slack", permission: "other:read" },
      ],
    },
  };
  view.status = "approved";
  view.dialog.actions = [];
  view.dialog.groups = [
    {
      type: "group",
      icon: "connector",
      title: "slack",
      previewCount: 4,
      items: [{ label: "files:read" }, { label: "other:read" }],
    },
    {
      type: "group",
      title: "Agent · Task context",
      previewCount: 4,
      items: [{ label: "Review the March invoice" }],
    },
  ];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(url);
  const details = await screen.findByText("Details");
  click(details);
  const dialog = within(await screen.findByRole("dialog"));
  await dialog.findByText("Read shared files.");
  expect(dialog.getByText("files:read")).toBeInTheDocument();
  expect(dialog.getByText("other:read")).toBeInTheDocument();
  expect(dialog.getByText("Review the March invoice")).toBeInTheDocument();
  expect(dialog.getByText("Approved")).toBeInTheDocument();
  expect(dialog.queryByText("Task queued")).toBeNull();
});

test("a retry from another copy of the approval replaces the failure on both cards", async () => {
  const view = request();
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  let unavailable = true;
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    if (unavailable) {
      return respond(500, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Unavailable" },
      });
    }
    return respond(200, {
      ...view,
      status: "approved",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chat("[Review](" + url + ")\n\nReview again\n\n[Review](" + url + ")");
  const cards = await screen.findAllByTestId("chat-action-card");
  expect(cards).toHaveLength(2);
  await userEvent.click(await within(cards[0]).findByText("Allow for 1 hour"));
  await within(cards[0]).findByText(
    "Decision unconfirmed. Check the request status.",
  );
  unavailable = false;
  await userEvent.click(within(cards[1]).getByText("Review"));
  const dialog = within(await screen.findByRole("dialog"));
  await userEvent.click(dialog.getByText("Allow for 1 hour"));
  await within(cards[1]).findByText("Approved");
  expect(within(cards[0]).getByText("Approved")).toBeInTheDocument();
});
test("a single-duration batch requires opening details on the standalone page", async () => {
  const user = userEvent.setup();
  const view = request();
  view.dialog.reviewRequired = true;
  view.dialog.actions = [{ id: "approve", durations: ["1h"] }, { id: "deny" }];
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    return respond(200, {
      ...view,
      status: "denied",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await setupPage({ context, path, host: "app.okou.ai" });
  const card = within(await screen.findByTestId("chat-action-card"));
  const back = screen.getByText("Back to chat", { selector: "a" });
  expect(back).toHaveAttribute("href", "/chats/" + RUN_THREAD_ID);
  expect(back).toHaveAttribute("target", "_blank");
  expect(back).toHaveAttribute("rel", "noopener noreferrer");
  expect(card.queryByLabelText(/more/i)).toBeNull();
  await user.click(await card.findByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  expect(modal.getByText("gmail · search")).toBeInTheDocument();
  expect(writes).toHaveLength(0);
  await user.click(modal.getByText("Deny"));
  await card.findByText("Denied");
  expect(writes).toStrictEqual([{ choice: "deny" }]);
});
test("historical, modified and foreign URLs stay ordinary links without action reads", async () => {
  let reads = 0;
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    reads++;
    return respond(200, request());
  });
  const member = btoa(
    JSON.stringify({ v: 1, confirmation: "member" }),
  ).replaceAll("=", "");
  const links = [
    "https://app.okou.ai/mail/drafts/batch?ids=" + id,
    "https://app.okou.ai/elicitation/" +
      id +
      "?payload=" +
      member +
      "&threadId=" +
      RUN_THREAD_ID,
    "https://app.okou.ai/browser/authorize/" + id,
    "https://app.okou.ai/connectors/gmail/connect",
    "https://app.okou.ai/settings/slack?threadId=" +
      RUN_THREAD_ID +
      "&callbackPrompt=old",
    "https://app.okou.ai/banking/access",
    "https://app.okou.ai/chats/" + RUN_THREAD_ID + "#gmail-trigger?trigger=old",
    "https://checkout.stripe.com/c/pay/" + id,
    "https://link.com/pay/" + id,
    "https://app.okou.ai/chats/" +
      RUN_THREAD_ID +
      "?remoteConnectionApproval=" +
      id,
    "https://app.okou.ai/chats/" +
      RUN_THREAD_ID +
      "#gmail-attachment?file=invoice.pdf",
    "https://app.okou.ai/remote/permissions/batch?items=old",
    "https://app.okou.ai.attacker.example" + path,
    "https://other@app.okou.ai" + path,
    "https://app.okou.ai:9000" + path,
    "https://other-app.vm7.ai" + path,
    "https://api.okou.ai" + path,
    url + "?duration=always",
    url + "#approve",
    "https://app.okou.ai/connectors/oauth/confirm?attemptId=" + id,
    "." + path,
    url + ".",
    "https://app.okou.ai/actions/" + id.toUpperCase(),
    "https://app.okou.ai/actions/00000000-0000-0000-0000-000000000000",
  ];
  await chat(
    links
      .map((link, i) => {
        return "[Original " + i + "](" + link + ")";
      })
      .join("\n\n"),
  );
  await screen.findByText("Original " + (links.length - 1));
  for (const [index, href] of links.entries()) {
    const anchor = screen.getByText("Original " + index).closest("a");
    const target = anchor?.getAttribute("href");
    expect(target).toBeTruthy();
    expect(new URL(target ?? "", "https://app.okou.ai").href).toBe(
      new URL(href, "https://app.okou.ai").href,
    );
  }
  expect(screen.queryByTestId("chat-action-card")).toBeNull();
  expect(reads).toBe(0);
});

test("a narrowed policy forces a new review before a second submission", async () => {
  const user = userEvent.setup();
  const view = request();
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    if (writes.length === 1) {
      view.dialog.actions = [
        { id: "approve", durations: ["1h"] },
        { id: "deny" },
      ];
      view.dialog.details = ["A one-hour limit now applies"];
      view.dialog.reviewRequired = true;
      return respond(409, {
        error: { message: "Policy changed", code: "CONFLICT" },
      });
    }
    return respond(200, {
      ...view,
      status: "approved",
      dialog: { ...view.dialog, actions: [] },
    });
  });
  await chat("[Review](" + url + ")");
  const card = within(await screen.findByTestId("chat-action-card"));
  await user.click(await card.findByLabelText(/more/i));
  await user.click(await screen.findByText(/24 hours/i));
  await user.click(card.getByText(/24 hours/i));
  const modal = within(await screen.findByRole("dialog"));
  await modal.findByText("A one-hour limit now applies");
  expect(writes).toStrictEqual([{ choice: "approve", duration: "24h" }]);
  expect(modal.queryByLabelText(/more/i)).toBeNull();
  await user.click(modal.getByText(/1 hour/i));
  await card.findByText("Approved");
  expect(writes[1]).toStrictEqual({ choice: "approve", duration: "1h" });
});

function authorization(): ChatActionView {
  const view = request();
  return {
    ...view,
    request: {
      actionType: "connector.authorize",
      arguments: { attemptId: crypto.randomUUID() },
    },
    dialog: {
      ...view.dialog,
      actions: [{ id: "open" }],
      details: [],
      reviewRequired: true,
      connectorTarget: { kind: "builtin", connectorSlug: "github" },
    },
  };
}
test("a standalone account hint survives with formatting and cannot choose the provider or complete an attempt", async () => {
  const view = authorization();
  context.mocks.api(builtinConnectorsMainContract.list, ({ respond }) => {
    return respond(200, {
      connectors: [
        connectedConnectorResponse({ slug: "github", authMethod: "oauth" }),
      ],
    });
  });
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(`[Choose **Drive** account second@example.test](${url})`);
  const card = await screen.findByTestId("chat-action-card");
  const label = screen.getByText("Drive", { selector: "strong" });
  expect(label.closest("p")).toHaveTextContent(
    "Choose Drive account second@example.test",
  );
  expect(label.closest("a")).toBeNull();
  expect(
    label.compareDocumentPosition(card) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  const connect = await within(card).findByText("Connect", { selector: "a" });
  expect(connect).toHaveAttribute("href", url);
  expect(connect).toHaveAttribute("target", "_blank");
  expect(card).toHaveTextContent("Connect account");
  await waitFor(() => {
    expect(card.querySelector("img")).toHaveAttribute(
      "src",
      "https://api.okou.ai/api/connector-catalog/github/icon",
    );
  });
  expect(card.querySelector("button")).toBeNull();
});
test("a bare action opens the verified custom connector and does not repeat its address", async () => {
  const custom = customConnector();
  const view = authorization();
  view.dialog.connectorTarget = {
    kind: "custom",
    customConnectorId: custom.id,
  };
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [custom] });
  });
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(path + ".");
  const card = within(await screen.findByTestId("chat-action-card"));
  await expect(
    card.findByLabelText(custom.displayName),
  ).resolves.toBeInTheDocument();
  expect(card.getByText("Connect", { selector: "a" })).toHaveAttribute(
    "href",
    path,
  );
  expect(screen.queryByText(path)).toBeNull();
});
test("missing branding uses a link glyph and never chooses a default connection", async () => {
  const view = authorization();
  view.dialog.connectorTarget = {
    kind: "custom",
    customConnectorId: crypto.randomUUID(),
  };
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [customConnector()] });
  });
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(url);
  const card = await screen.findByTestId("chat-action-card");
  await within(card).findByText("Connect account");
  await waitFor(() => {
    expect(card.querySelector("svg")).toBeInTheDocument();
  });
  expect(card.querySelector("img")).toBeNull();
  expect(within(card).getByText("Connect", { selector: "a" })).toHaveAttribute(
    "href",
    url,
  );
});
test("an expired request offers no path to confirmation", async () => {
  const view = authorization();
  view.status = "expired";
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  await chat(url);
  const card = within(await screen.findByTestId("chat-action-card"));
  await card.findByText("Expired");
  expect(card.queryByText("Connect", { selector: "a" })).toBeNull();
});
test("streaming action links require an unambiguous closing boundary", () => {
  function plan(text: string) {
    return eventBodyPlan(text, {
      chatActionContext: { threadId: RUN_THREAD_ID, streaming: true },
      requireUrlTerminator: true,
    }).descriptors;
  }
  for (const text of [
    url,
    path,
    url + ".",
    "[Connect](" + url,
    url + "?attemptId=" + id + " ",
  ]) {
    expect(plan(text)).toHaveLength(0);
  }
  expect(plan("[请使用第二个 Google 账号](" + path + ")")).toHaveLength(1);
  expect(plan(path + " next")).toHaveLength(1);
});

async function workspaceReview(scenario: "ready" | "add", standalone = false) {
  const user = userEvent.setup();
  const restId = "30000000-1234-4234-a000-000000000456";
  const view: ChatActionView = {
    ...request(),
    request: {
      actionType: "mcp.elicitation",
      arguments: {
        elicitationId: id,
        payload: { v: 1, confirmation: "member" },
      },
    },
    dialog: {
      title: "Restore a file from Drive trash",
      description: "test@example.com",
      details: ['File ID · "example-file"'],
      reviewRequired: true,
      connectorTarget: { kind: "builtin", connectorSlug: "google-drive" },
      actions: [{ id: "deny" }],
    },
  };
  context.mocks.api(chatActionsContract.workspaceAccess, ({ respond }) => {
    return respond(200, {
      connectorSlug: "google-drive",
      accountBinding: "30000000-1234-4234-a000-000000000458",
      ...(scenario === "ready"
        ? { intent: "ready", connectionId: restId }
        : { intent: "add" }),
    });
  });
  const attempt = crypto.randomUUID();
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  const opened = context.mocks.browser.open(popup);
  const completions = mockOAuthCompletions(context);
  const authorizationUrl = "https://accounts.example.org/drive-oauth";
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, {
      connector: catalogConnector({
        slug: "google-drive",
        label: "Google Drive",
        method: browserAuthMethod(),
      }),
    });
  });
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ params, body, respond }) => {
      expect(params.connectorSlug).toBe("google-drive");
      expect(body.account).toStrictEqual({ intent: "add" });
      return respond(200, { authorizationUrl, oauthAttemptId: attempt });
    },
  );
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(
      200,
      connectorAccountFixture(
        { kind: "builtin", connectorSlug: "google-drive" },
        { id: restId },
      ),
    );
  });
  const decisions: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.get, ({ respond }) => {
    return respond(200, view);
  });
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    decisions.push(body);
    return respond(200, {
      ...view,
      status: "approved",
      continued: true,
      dialog: { ...view.dialog, actions: [] },
    });
  });
  if (standalone) {
    await setupPage({ context, path, host: "app.okou.ai" });
  } else {
    await chat(url);
  }
  const card = within(await screen.findByTestId("chat-action-card"));
  await user.click(await card.findByText("Review"));
  const modal = within(await screen.findByRole("dialog"));
  expect(modal.getByText('File ID · "example-file"')).toBeInTheDocument();
  expect(decisions).toStrictEqual([]);
  return {
    user,
    modal,
    opened,
    decisions,
    restId,
    popup,
    authorizationUrl,
    completions,
    attempt,
  };
}

test.each([true, false])(
  "Workspace review submits the linked OAuth account after confirmation (standalone %s)",
  async (standalone) => {
    const { user, modal, opened, decisions, restId } = await workspaceReview(
      "ready",
      standalone,
    );
    await user.click(modal.getByText("Allow"));
    expect(opened.calls).toHaveLength(0);
    await waitFor(() => {
      expect(decisions).toStrictEqual([
        { choice: "workspace", authorizedConnectionId: restId },
      ]);
    });
  },
);

async function startWorkspaceOAuth() {
  const review = await workspaceReview("add");
  const { modal, user, popup, authorizationUrl, opened, decisions } = review;
  const connect = modal.getByText("Connect and allow");
  await user.click(connect);
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(opened.calls).toHaveLength(1);
  expect(decisions).toStrictEqual([]);
  return { ...review, connect };
}

test("Workspace review waits for a successful Google connection", async () => {
  const { completions, attempt, restId, decisions } =
    await startWorkspaceOAuth();
  completions.set(attempt, restId);
  context.mocks.ably.trigger("connector:changed", {
    connectorSlug: "google-drive",
  });
  await waitFor(() => {
    expect(decisions).toStrictEqual([
      { choice: "workspace", authorizedConnectionId: restId },
    ]);
  });
});

test("cancelling Google sign-in leaves the reviewed operation pending", async () => {
  const { popup, connect, decisions } = await startWorkspaceOAuth();
  popup.close();
  await waitFor(() => {
    expect(connect).toBeEnabled();
  });
  expect(decisions).toStrictEqual([]);
});

function driveButton(container: HTMLElement, label = "Upload to Google Drive") {
  const submit = queryAllByRoleFast("button", container).find((button) => {
    return button.textContent?.trim() === label;
  });
  if (!submit) {
    throw new Error("Expected Drive action " + label);
  }
  return submit;
}

function driveUploadRequest({
  ready,
  folderId = "team-folder",
  folderName,
}: { ready?: Promise<void>; folderId?: string; folderName?: string } = {}) {
  const small = crypto.randomUUID();
  const large = crypto.randomUUID();
  const memberConnectionId = crypto.randomUUID();
  const view: ChatActionView = {
    ...request(),
    request: {
      actionType: "mcp.elicitation",
      arguments: {
        elicitationId: id,
        payload: { v: 1, confirmation: "member" },
      },
    },
    dialog: {
      title: "Upload to Google Drive",
      description: "owner@example.com",
      details: [],
      actions: [{ id: "respond" }, { id: "deny" }],
      reviewRequired: true,
      driveUpload: {
        folderId,
        folderName,
        email: "owner@example.com",
        account: "google",
        memberConnectionId,
        files: [
          {
            id: small,
            name: "plan.csv",
            size: 4096,
            revision: "a",
            resumable: false,
          },
          {
            id: large,
            name: "Final cut.mp4",
            size: 45 * 1024 * 1024,
            revision: "b",
            resumable: true,
          },
        ],
      },
    },
  };
  context.mocks.api(chatActionsContract.get, async ({ respond }) => {
    await ready;
    return respond(200, view);
  });
  return { view, small, large, memberConnectionId };
}

test("two Drive cards preserve their frames and share one decision and server progress", async () => {
  const user = userEvent.setup();
  const ready = createDeferredPromise<void>(context.signal);
  const { view, small, large } = driveUploadRequest({
    ready: ready.promise,
    folderName: "Project files",
  });
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    view.dialog.actions = [];
    view.dialog.driveProgress = {
      revision: 3,
      files: { [large]: "uploaded", [small]: "uploading" },
    };
    return respond(200, view);
  });
  await chat("[Review](" + url + ")\n\nReview again\n\n[Review](" + url + ")");
  const [card, copy] = await screen.findAllByTestId("chat-action-card");
  ready.resolve();
  click(await within(card).findByText("Review"));
  const dialog = await screen.findByRole("dialog");
  const review = within(dialog);
  expect(review.getByText("Final cut.mp4")).toBeInTheDocument();
  expect(review.getByText("plan.csv")).toBeInTheDocument();
  expect(review.getByText("owner@example.com")).toBeInTheDocument();
  expect(review.getByText("Upload to")).toBeInTheDocument();
  const folder = review.getByText("Project files").closest("a");
  expect(folder).toHaveTextContent(/^Project files$/u);
  expect(folder).toHaveAttribute("target", "_blank");
  expect(folder).toHaveAttribute(
    "href",
    "https://drive.google.com/drive/folders/team-folder?authuser=owner%40example.com",
  );
  expect(writes).toStrictEqual([]);
  click(driveButton(dialog));
  await within(card).findByText(/Uploaded 1 of 2/u);
  await within(copy).findByText(/Uploaded 1 of 2/u);
  const details = driveButton(copy, "Details");
  details.focus();
  await user.keyboard("{Enter}");
  const progress = await screen.findByRole("dialog");
  expect(within(progress).getByText("Uploading")).toBeInTheDocument();
  expect(within(progress).queryByText("Cancel")).toBeNull();
  view.status = "completed";
  view.dialog.driveProgress = {
    revision: 4,
    files: { [large]: "uploaded", [small]: "uploaded" },
  };
  context.mocks.ably.trigger(chatActionChangedEvent(id), {});
  await within(progress).findByText(/Synced 2 files to Google Drive/u);
  expect(details).toHaveAttribute("aria-expanded", "true");
  await user.keyboard("{Escape}");
  await within(card).findByText(/Synced 2 files to Google Drive/u);
  await within(copy).findByText(/Synced 2 files to Google Drive/u);
  await waitFor(() => {
    expect(details).toHaveFocus();
  });
  expect(details).toHaveAttribute("aria-expanded", "false");
  expect(writes).toStrictEqual([
    {
      choice: "respond",
      answer: { action: "accept", content: { revision: 0 } },
    },
  ]);
});

test("a standalone Drive review can cancel the entire selection without starting an upload", async () => {
  const { view } = driveUploadRequest({ folderId: "root" });
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    return respond(200, { ...view, status: "denied" });
  });
  await setupPage({ context, path, host: "app.okou.ai" });
  click(await screen.findByText("Review"));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText("My Drive").closest("a")).toHaveAttribute(
    "href",
    "https://drive.google.com/drive/my-drive?authuser=owner%40example.com",
  );
  click(within(dialog).getByText("Cancel"));
  await screen.findByText(/Denied/u);
  expect(writes).toStrictEqual([{ choice: "deny" }]);
});

test("cancelling in another tab removes the upload decision from an open standalone review", async () => {
  const { view } = driveUploadRequest();
  await setupPage({ context, path, host: "app.okou.ai" });
  click(await screen.findByText("Review"));
  const dialog = await screen.findByRole("dialog");
  expect(driveButton(dialog)).toBeEnabled();
  view.status = "denied";
  view.dialog.actions = [];
  context.mocks.ably.trigger(chatActionChangedEvent(id), {});
  await within(dialog).findByText(/Denied/u);
  expect(within(dialog).queryByText("Cancel")).toBeNull();
  expect(
    queryAllByRoleFast("button", dialog).some((button) => {
      return button.textContent?.trim() === "Upload to Google Drive";
    }),
  ).toBeFalsy();
});

test("a Drive review shows the uncertain file without submitting remaining items or offering a replay", async () => {
  const { view, large } = driveUploadRequest();
  const writes: ChatActionDecision[] = [];
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    view.dialog.actions = [];
    view.dialog.driveProgress = {
      revision: 1,
      files: { [large]: "unconfirmed" },
    };
    return respond(200, view);
  });
  await chat(url);
  const card = within(await screen.findByTestId("chat-action-card"));
  click(await card.findByText("Review"));
  const dialog = await screen.findByRole("dialog");
  click(driveButton(dialog));
  await card.findByText(/Upload stopped/u);
  click(await card.findByText("Details"));
  const result = await screen.findByRole("dialog");
  expect(within(result).getByText("Check Drive")).toBeInTheDocument();
  const folder = within(result).getByText("Open in Google Drive").closest("a");
  expect(folder).toHaveTextContent(/^Open in Google Drive$/u);
  expect(folder).toHaveAttribute(
    "href",
    "https://drive.google.com/drive/folders/team-folder?authuser=owner%40example.com",
  );
  expect(
    queryAllByRoleFast("button", result).some((button) => {
      return button.textContent === "Upload to Google Drive";
    }),
  ).toBeFalsy();
  expect(writes).toHaveLength(1);
});

test("reopening a paused standalone Drive action waits for the member to confirm the exact account", async () => {
  const { view, large, memberConnectionId } = driveUploadRequest();
  const writes: ChatActionDecision[] = [];
  view.dialog.actions = [{ id: "respond" }];
  view.dialog.driveProgress = {
    revision: 7,
    files: { [large]: "review" },
    review: {
      fileId: large,
      oauth: {
        action: "confirm",
        email: "owner@example.com",
        connectionId: memberConnectionId,
      },
    },
  };
  context.mocks.api(chatActionsContract.decide, ({ respond, body }) => {
    writes.push(body);
    view.dialog.actions = [];
    view.dialog.driveProgress = { revision: 8, files: { [large]: "queued" } };
    return respond(200, view);
  });
  await setupPage({ context, path, host: "app.okou.ai" });
  await screen.findByText(/Google needs your approval/u);
  click(await screen.findByText("Review"));
  click(within(await screen.findByRole("dialog")).getByText("Continue"));
  await screen.findByText(
    /This file needs a separate Google Drive connection/u,
  );
  const google = screen.getByRole("dialog");
  expect(writes).toStrictEqual([]);
  expect(within(google).getByText(/Final cut.mp4/u)).toBeInTheDocument();
  click(driveButton(google));
  await screen.findByText("Details");
  expect(writes).toStrictEqual([
    {
      choice: "respond",
      answer: {
        action: "accept",
        content: { revision: 7, authorizedConnectionId: memberConnectionId },
      },
    },
  ]);
});
