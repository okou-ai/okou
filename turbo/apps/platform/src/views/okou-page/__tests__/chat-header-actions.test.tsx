import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { browserContract } from "@okouai/api-contracts/contracts/browser";
import {
  chatThreadMetadataContract,
  chatThreadsContract,
  chatThreadArchiveContract,
  chatThreadMuteContract,
  chatThreadPinContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within, act } from "@testing-library/react";
import { test, expect } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  mockChatThreadSnapshotResponse,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  findLink,
  findButton,
  queryButton,
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  publishRunUpdate,
  RUN_PATH,
  RUN_THREAD_ID,
  promptEvent,
} from "./chat-run-test-fixtures.ts";
import { findNamedMenuItem } from "./chat-attachment-test-helpers.ts";
import macPopupStyles from "./mac-popup-fixture.css?inline";

const context = testContext();

const nextTitle = "Customs worksheet",
  firstTitle = "Dispatch brief";
function mailbox(desktop = true, cached = true) {
  const id = crypto.randomUUID();
  context.mocks.browser.matchMedia((q) => {
    return desktop && q.startsWith("(min-width:");
  });
  const runId = crypto.randomUUID();
  const service = createChatRunFixtures(context).installRunChat({
    threadTitle: firstTitle,
    chatEvents: [
      {
        id: crypto.randomUUID(),
        runId,
        role: "assistant",
        seqId: 1,
        content:
          "[Continue to worksheet](https://app.okou.ai/chats/" + id + ")",
        createdAt: "2026-10-01T09:00:00Z",
      },
    ],
  });
  service.setThreadList(
    [
      { id: RUN_THREAD_ID, title: firstTitle },
      ...(cached ? [{ id, title: nextTitle }] : []),
    ].map((t) => {
      return {
        ...t,

        createdAt: "2026-10-01T09:00:00Z",
        updatedAt: "2026-10-02T09:00:00Z",
      };
    }),
  );
  return id;
}
async function enter() {
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
}
async function choose(name: string, scope?: HTMLElement) {
  const trigger = scope
    ? queryButton("More actions", scope)
    : await findButton("More actions");
  click(trigger!);
  const menu = await screen.findByRole("menu");
  const item = [
    ...queryAllByRoleFast("menuitem", menu),
    ...queryAllByRoleFast("menuitemradio", menu),
  ].find((el) => {
    return el.textContent?.trim() === name;
  });
  expect(item).toBeDefined();
  click(item!);
}
function header(title: string) {
  return waitFor(() => {
    const el = screen
      .getAllByTestId("chat-thread-header-title")
      .find((n) => {
        return n.textContent === title;
      })
      ?.closest("header");
    expect(el).toBeVisible();
    return el!;
  });
}

test("More actions still shows its tooltip when the reply finishes during hover", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.startsWith("(min-width:");
  });
  const runId = crypto.randomUUID();
  const activeRunIds = [runId];
  const chatEvents = [
    promptEvent({ id: crypto.randomUUID(), runId, seqId: 1, text: "Status?" }),
    assistantEvent({
      id: crypto.randomUUID(),
      runId,
      seqId: 2,
      text: "Ready.",
    }),
  ];
  createChatRunFixtures(context).installRunChat({ chatEvents, activeRunIds });
  await enter();
  await findButton("Stop");
  const more = await findButton("More actions");
  await userEvent.setup({ delay: null }).hover(more);

  chatEvents.push(completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }));
  activeRunIds.splice(0);
  publishRunUpdate();

  await findButton("Send");
  await waitFor(() => {
    const tooltip = document.querySelector('[data-slot="tooltip-content"]');
    expect(tooltip).toBeVisible();
    expect(tooltip).toHaveTextContent("More actions");
  });
  expect(more).toHaveAttribute("aria-expanded", "false");
});

test.each(["More actions", "Artifacts and chats"])(
  "The Mac title bar accepts outside presses while %s is open",
  async (label) => {
    mailbox();
    await enter();
    const bar = await header(firstTitle);
    const styles = document.createElement("style");
    styles.textContent = macPopupStyles;
    document.head.append(styles);
    document.documentElement.dataset.macTitlebar = "";
    context.signal.addEventListener("abort", () => {
      delete document.documentElement.dataset.macTitlebar;
      styles.remove();
    });
    const user = userEvent.setup();
    const trigger = await findButton(label);
    expect(getComputedStyle(bar).getPropertyValue("app-region")).toBe("drag");
    await user.click(trigger);
    expect(trigger).toHaveAttribute("aria-expanded", "true");

    // DOM clicks skip Electron's hit test, so check the regions it receives too.
    const backdrop = document.querySelector(
      '[data-slot="popup-drag-backdrop"][data-open]',
    );
    expect.assert(backdrop);
    expect(backdrop).toBeVisible();
    expect(backdrop).toAppearAfter(bar);
    const style = getComputedStyle(backdrop);
    expect(style.getPropertyValue("app-region")).toBe("no-drag");
    expect(style.position).toBe("fixed");
    expect(style.inset).toBe("0px");
    expect(style.pointerEvents).toBe("none");

    await user.click(bar);
    await waitFor(() => {
      expect(trigger).toHaveAttribute("aria-expanded", "false");
      expect(backdrop).not.toBeVisible();
    });
  },
);

test("a side chat over Artifacts allows sharing and closing without a primary chat", async () => {
  mailbox();
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  await setupPage({
    context,
    path: "/artifacts?pnl_type=chat&pnl_threadId=" + RUN_THREAD_ID,
  });
  const side = await header(firstTitle);
  expect(queryButton("Share messages", side)).not.toHaveAttribute(
    "aria-disabled",
    "true",
  );
  click(queryButton("Close", side)!);
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/artifacts");
  });
});

test.each([
  ["browser", "Cloud browser", "Browser not live"],
  ["mails", "Emails", "No emails yet"],
  ["automations", "Automations", "No automations yet"],
])(
  "a %s link loads the requested thread over the artifact library without a chat",
  async (panel, name, empty) => {
    const id = crypto.randomUUID();
    context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
      return respond(200, { artifacts: [], nextCursor: null });
    });
    context.mocks.api(browserContract.get, ({ params, respond }) => {
      expect(params.threadId).toBe(id);
      return respond(404, {
        error: { code: "BROWSER_NOT_FOUND", message: "Not live" },
      });
    });
    context.mocks.api(mailContract.listThreadMail, ({ params, respond }) => {
      expect(params.threadId).toBe(id);
      return respond(200, { mails: [] });
    });
    context.mocks.api(
      workflowAutomationsContract.listForChatThread,
      ({ respond }) => {
        return respond(200, []);
      },
    );
    await setupPage({
      context,
      path: "/artifacts?pnl_type=" + panel + "&pnl_threadId=" + id,
    });
    const region = await screen.findByRole("complementary", { name });
    await within(region).findByText(empty);
    expect(location.pathname).toBe("/artifacts");
  },
);

test("chat-header-loading-002 empty mail and automation panels explain what will appear", async () => {
  mailbox();
  context.mocks.api(mailContract.listThreadMail, ({ respond }) => {
    return respond(200, { mails: [] });
  });
  context.mocks.api(
    workflowAutomationsContract.listForChatThread,
    ({ respond }) => {
      return respond(200, []);
    },
  );
  await enter();
  const origin = await header(firstTitle);
  await choose("Manage emails", origin);
  const mail = await screen.findByRole("complementary", { name: "Emails" });
  const view = within(mail);
  await expect(
    view.findByRole("heading", { name: "Emails 0" }),
  ).resolves.toBeVisible();
  await expect(view.findByText("No emails yet")).resolves.toBeInTheDocument();
  expect(
    view.getByText(
      "Email drafts and sent emails from this chat will show up here.",
    ),
  ).toBeVisible();
  expect(view.queryByPlaceholderText("Search by subject or sender")).toBeNull();
  click(queryButton("Close emails", mail)!);
  await choose("Automations", origin);
  const panel = await screen.findByRole("complementary", {
    name: "Automations",
  });
  await expect(
    within(panel).findByText("No automations yet"),
  ).resolves.toBeInTheDocument();
  expect(
    within(panel).getByRole("heading", { name: "Automations" }),
  ).toBeVisible();
  expect(
    within(panel).getByText(
      "Automations that run in this chat will show up here.",
    ),
  ).toBeVisible();
});
test("chat-header-loading-005 the previous header keeps all actions focusable while the next chat is pending", async () => {
  const next = mailbox(true, false),
    gate = context.mocks.deferred<void>();
  await enter();
  const old = await header(firstTitle);
  const opened = await findLink("Continue to worksheet");
  const details = {
    id: next,

    title: nextTitle,
    archived: false,
    muted: false,
    modelSettings: {},
    serviceTier: null,
    selectedModel: null,
    workspace: null,
    computerUseHostId: null,
    cloudBrowserEnabled: false,
    pinnedAt: null,
  };
  context.mocks.api(
    chatThreadMetadataContract.get,
    async ({ params, respond }) => {
      if (params.id !== next) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown chat" },
        });
      }
      await gate.promise;
      return respond(200, details);
    },
  );
  context.mocks.api(chatThreadsContract.events, async ({ respond }) => {
    await gate.promise;
    return respond(200, { events: [], hasMore: false });
  });
  context.mocks.api(chatThreadsContract.snapshot, async ({ respond }) => {
    await gate.promise;
    return respond(
      200,
      mockChatThreadSnapshotResponse(context, {
        chatThreads: [
          {
            ...details,
            createdAt: "2026-10-02T09:00:00Z",
            updatedAt: "2026-10-02T09:00:00Z",
            sortAt: "2026-10-02T09:00:00Z",
          },
        ],
        latestEventId: null,
        latestSeqId: null,
      }),
    );
  });
  const actions = queryAllByRoleFast("button", old).filter((el) => {
    return el.hasAttribute("aria-busy");
  });
  expect(
    actions
      .map((el) => {
        return el.getAttribute("aria-label");
      })
      .sort(),
  ).toStrictEqual([
    "Artifacts and chats",
    "More actions",
    "Remote devices",
    "Share messages",
  ]);
  for (const action of actions) {
    expect(action).toHaveAttribute("aria-busy", "false");
  }
  click(opened);
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next);
    for (const action of actions) {
      expect(action).toHaveAttribute("aria-busy", "true");
      expect(action).toHaveAttribute("aria-disabled", "true");
      expect(action).not.toHaveAttribute("disabled");
      expect(action).toBeEnabled();
    }
    expect(within(old).getByText(firstTitle)).toBeVisible();
  });
  for (const action of actions) {
    action.focus();
    expect(action).toHaveFocus();
  }
  gate.resolve();
  await header(nextTitle);
});
test("chat-header-loading-007 the mobile destination opens its own cloud browser pane", async () => {
  const next = mailbox(false);
  const lookup = context.mocks.deferred<void>();
  context.mocks.api(browserContract.get, async ({ params, respond }) => {
    if (params.threadId === next) {
      await lookup.promise;
    }
    return respond(404, {
      error: {
        code: "BROWSER_NOT_FOUND",
        message: "Managed browser not found",
      },
    });
  });
  await enter();
  const mobileLink = await findLink("Continue to worksheet");
  click(mobileLink);
  await waitFor(() => {
    return expect(location.pathname).toBe("/chats/" + next);
  });
  await choose("Open browser");
  const panel = await screen.findByRole("complementary", {
    name: "Cloud browser",
  });
  lookup.resolve();
  await within(panel).findByText("Browser not live");
  const link = await waitFor(() => {
    const a = queryAllByRoleFast("link", panel).find((el) => {
      return el.getAttribute("aria-label") === "Open in a new window";
    });
    expect(a).toHaveAttribute("href", "/browsers/" + next);
    return a!;
  });
  expect(link).toBeVisible();
});
test("chat-header-loading-008 each open chat pane opens the mail for its own thread", async () => {
  const next = mailbox();
  context.mocks.api(mailContract.listThreadMail, ({ params, respond }) => {
    return respond(200, {
      mails:
        params.threadId === next
          ? [
              {
                mailDraftId: crypto.randomUUID(),
                status: "sent",
                subject: "Customs declaration receipt",
                from: "broker@example.com",
                createdAt: "2026-10-01T09:00:00Z",
              },
            ]
          : [],
    });
  });
  await enter();
  const first = await header(firstTitle);
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Alt>}");
  await user.click(await findLink(nextTitle));
  await user.keyboard("{/Alt}");
  const second = await header(nextTitle);
  expect(first).toBeVisible();
  expect(second).toBeVisible();
  await choose("Manage emails", first);
  const empty = await screen.findByRole("complementary", { name: "Emails" });
  await expect(
    within(empty).findByText("No emails yet"),
  ).resolves.toBeInTheDocument();
  click(queryButton("Close emails", empty)!);
  expect(second).not.toBeInTheDocument();
  await user.keyboard("{Alt>}");
  await user.click(await findLink(nextTitle));
  await user.keyboard("{/Alt}");
  await choose("Manage emails", await header(nextTitle));
  const inbox = await screen.findByRole("complementary", { name: "Emails" });
  await expect(
    within(inbox).findByText("Customs declaration receipt"),
  ).resolves.toBeInTheDocument();
});

const subject = "Check the revised shipping date";

async function openMobile() {
  const viewport = context.mocks.browser.matchMedia(false);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadTitle: "Cargo review",
    chatEvents: [promptEvent({ id: runId, runId, seqId: 1, text: subject })],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await screen.findByText(subject);
  return viewport;
}

async function action(name: string) {
  click(await findButton("More actions"));
  const menu = await screen.findByRole("menu");
  return findNamedMenuItem(name, menu);
}

test("chat-thread-header-actions-006 undoing archive returns to the original mobile conversation", async () => {
  context.mocks.api(chatThreadArchiveContract.archive, ({ respond }) => {
    return respond(204);
  });
  context.mocks.api(chatThreadArchiveContract.unarchive, ({ respond }) => {
    return respond(204);
  });
  await openMobile();
  click(await action("Archive"));
  const undo = await findButton("Undo");
  expect(location.pathname).toBe("/");
  click(undo);
  await screen.findByText(subject);
  expect(location.pathname).toBe(RUN_PATH);
  await expect(action("Archive")).resolves.not.toHaveAttribute(
    "aria-disabled",
    "true",
  );
});

test("chat-thread-header-actions-007 unmuting from the desktop header clears the mobile mute", async () => {
  context.mocks.api(chatThreadMuteContract.mute, ({ respond }) => {
    return respond(204);
  });
  context.mocks.api(chatThreadMuteContract.unmute, ({ respond }) => {
    return respond(204);
  });
  const viewport = await openMobile();
  click(await action("Mute"));
  await screen.findByText(/Chat muted\./);
  expect(location.pathname).toBe(RUN_PATH);
  const unmute = await action("Unmute");
  expect(unmute).toBeInTheDocument();
  act(() => {
    viewport.setMatches((query) => {
      return query.startsWith("(min-width:");
    });
  });
  const button = await findButton("Unmute");
  expect(button.closest("header")).toHaveTextContent("Cargo review");
  click(button);
  await screen.findByText("Chat unmuted");
  expect(queryButton("Unmute")).toBeNull();
});

test("chat-thread-header-actions-014 the mobile pin action is available again after a rejected save", async () => {
  const save = context.mocks.deferred<void>();
  context.mocks.api(chatThreadPinContract.pin, async ({ respond }) => {
    await save.promise;
    return respond(400, {
      error: { code: "BAD_REQUEST", message: "Pin rejected for cargo review" },
    });
  });
  await openMobile();
  click(await action("Pin"));
  const pending = await action("Unpin");
  expect(pending).toHaveAttribute("aria-disabled", "true");
  save.resolve();
  await screen.findByText(/Pin rejected for cargo review/);
  const menu = await screen.findByRole("menu");
  await expect(findNamedMenuItem("Pin", menu)).resolves.not.toHaveAttribute(
    "aria-disabled",
    "true",
  );
});

test("The same chat offers Rename on mobile and mail management in the desktop More menu", async () => {
  const viewport = await openMobile();
  const mobileRename = await action("Rename");
  click(mobileRename);
  const editor = await screen.findByDisplayValue("Cargo review");
  expect(editor).toBeVisible();
  click(await findButton("Cancel"));
  act(() => {
    return viewport.setMatches((query) => {
      return query.startsWith("(min-width:");
    });
  });
  const desktopMenu = await action("Manage emails");
  const menu = desktopMenu.closest<HTMLElement>('[role="menu"]')!;
  expect(menu).toHaveTextContent("Automations");
  expect(menu).toHaveTextContent("Open browser");
  expect(menu).not.toHaveTextContent(/Pin|Rename/);
  expect(screen.getByText(subject)).toBeInTheDocument();
});

test.each(["mobile", "desktop"] as const)(
  "Mail entry, focus return and automation access in the %s chat header",
  async (layout) => {
    const media = await openMobile();
    if (layout === "desktop") {
      act(() => {
        media.setMatches((query) => {
          return query.startsWith("(min-width:");
        });
      });
    }
    const user = userEvent.setup();
    const more = await findButton("More actions");
    await expect(findButton("Share messages")).resolves.toBeEnabled();
    await expect(findButton("Artifacts and chats")).resolves.toBeEnabled();
    await user.click(more);
    const menu = await screen.findByRole("menu");
    const labels = Array.from(
      menu.querySelectorAll<HTMLElement>(
        '[role="menuitem"], [role="menuitemradio"]',
      ),
    ).map((item) => {
      return item.textContent;
    });
    expect(labels).toStrictEqual(
      layout === "desktop"
        ? ["Automations", "Manage emails", "Open browser"]
        : [
            "Pin",
            "Rename",
            "Mute",
            "Archive",
            "Automations",
            "Open browser",
            "Remote devices",
          ],
    );
    let origin = more;
    if (layout === "desktop") {
      await user.click(within(menu).getByText("Manage emails"));
    } else {
      await user.keyboard("{Escape}");
      origin = await findButton("Manage emails");
      await user.click(origin);
    }
    const emails = await screen.findByRole("complementary", { name: "Emails" });
    expect(screen.queryByRole("menu")).toBeNull();
    await user.click(queryButton("Close emails", emails)!);
    await waitFor(() => {
      return expect(origin).toHaveFocus();
    });
    await user.click(more);
    await user.click(
      await findNamedMenuItem("Automations", await screen.findByRole("menu")),
    );
    await expect(
      screen.findByRole("complementary", { name: "Automations" }),
    ).resolves.toBeVisible();
  },
);
