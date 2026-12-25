import { chatEventRowSchema } from "@okouai/api-contracts/contracts/chat-event-rows";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  composerDraftContract,
  type ComposerDraftResponse,
} from "@okouai/api-contracts/contracts/composer-draft";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { paidToolsContract } from "@okouai/api-contracts/contracts/paid-tools";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { voiceIoTranscribeContract } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { readStoredDraftMessage } from "@okouai/api-contracts/validators/chat-threads";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { mockClerkSessionTransitioning } from "../../../__tests__/mock-auth.ts";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import frFRCommon from "../../../i18n/locales/fr-FR/common.json";
import jaJPCommon from "../../../i18n/locales/ja-JP/common.json";
import zhHansCommon from "../../../i18n/locales/zh-Hans/common.json";
import { buildMockV2ModelsResponse } from "../../../mocks/handlers/api-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../sidebar-breakpoint.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import {
  composerModelTrigger,
  findComposerEditor,
  queryComposerModelTrigger,
} from "./chat-composer-test-helpers.ts";
import {
  continuityEventRow,
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findComposer,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  findModelOption,
  openModelPanel,
  queryModelOption,
} from "./chat-model-panel-test-helpers.ts";
import {
  findEnabledButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function openComputersSidebar(mobile = false) {
  context.mocks.browser.matchMedia((query) => {
    return !mobile && query.startsWith("(min-width:");
  });
  createMessageExperienceHelpers(context).installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: crypto.randomUUID(),
          displayName: "Home",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services: [{ service: "exec", action: "ask", expiresAt: null }],
        },
        {
          id: "b2000000-0000-4000-8000-000000000002",
          displayName: "Lab",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
        {
          id: "b2000000-0000-4000-8000-000000000001",
          displayName: "Office Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: "b2000000-0000-4000-8000-000000000001",
              kind: "desktop",
              displayName: "Office Mac",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
  await setupPage({
    context,
    path: `/chats/${context.resourceId}`,
    host: "app.okou.ai",
  });
  const editor = await findComposer();
  await fill(editor, "Keep this draft");
  const name = "Remote devices";
  if (mobile) {
    click(await findFastControl("button", "More actions"));
    const menu = await screen.findByRole("menu");
    click(await within(menu).findByText(name));
  } else {
    click(await findFastControl("button", name));
  }
  const panel = await screen.findByRole("complementary", {
    name,
  });
  return { editor, panel };
}

test("Find a computer in a chat and inspect the scope of device access without losing the draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const sidebar = within(panel);
  await expect(
    findFastControl("button", /Office Mac/, panel),
  ).resolves.toBeInTheDocument();
  await fill(sidebar.getByRole("searchbox"), "Office");
  expect(queryFastControl("button", /Home/, panel)).toBeNull();
  await fill(sidebar.getByRole("searchbox"), "Lab");
  click(await findFastControl("button", "Lab", panel));
  await expect(findFastControl("link", "Lab", panel)).resolves.toHaveAttribute(
    "href",
    expect.stringContaining(
      "remoteDevice=b2000000-0000-4000-8000-000000000002",
    ),
  );
  expect(
    sidebar.getByText(
      "Revocation blocks new access across chats. Existing connections may stay open.",
    ),
  ).toBeInTheDocument();
  click(await findFastControl("button", "Close remote devices", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Manage device permissions from a collapsed sidebar row without losing the search or draft", async () => {
  const { editor, panel } = await openComputersSidebar();
  const search = within(panel).getByRole("searchbox");
  await fill(search, "Home");
  const row = await findFastControl("button", "Home", panel);
  const permissions = await findFastControl(
    "button",
    "Home permissions",
    panel,
  );
  await userEvent.click(permissions);
  await findFastControl("menuitem", "Allow for 1 hour");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(permissions).toHaveFocus();
  });
  expect(row).toHaveAttribute("aria-expanded", "false");
  expect(search).toHaveValue("Home");
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Computers in the chat sidebar keeps the draft and separates owned and shared devices", async () => {
  const { editor, panel } = await openComputersSidebar(true);
  const sidebar = within(panel);
  await sidebar.findByText("My devices");
  await sidebar.findByText("Devices shared with me");
  expect(sidebar.queryByText("Okou Computers")).toBeNull();
  expect(sidebar.queryByText(/active in workspace/)).toBeNull();
  await sidebar.findByText("Office Mac");
  expect(editor).toHaveTextContent("Keep this draft");
});

test.each(["/", RUN_PATH])(
  "Signing out during a pending identity read on %s clears the model without reporting an audio storage failure",
  async (path) => {
    const clerk = context.mocks.clerk();
    accountModels(context, ["claude-opus-5"], "claude-opus-5");
    mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      selectedModel: "claude-opus-5",
    });
    context.mocks.browser.voiceInput({ rms: 0.2 });
    await setupPage({ context, path });
    await composerModelTrigger("Claude Opus 5");
    await findEnabledButton("Voice input");

    act(() => {
      mockClerkSessionTransitioning(true);
      clerk.user(null, null);
      clerk.organization({ activeOrg: null });
      mockClerkSessionTransitioning(false);
    });

    await waitFor(() => {
      expect(queryComposerModelTrigger("Claude Opus 5")).toBeNull();
    });
    expect(screen.queryByText(/Audio could not be saved/)).toBeNull();
  },
);

test("A workspace switch hides the saved recording and ignores the previous workspace's late model list", async () => {
  const clerk = context.mocks.clerk();
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const replied = context.mocks.deferred<void>();
  let switched = false;
  accountModels(context, ["claude-opus-5"], null);
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: "claude-opus-5",
  });
  context.mocks.api(modelsV2Contract.list, async ({ respond }) => {
    const models = buildMockV2ModelsResponse();
    if (!switched) {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
      if (!replied.settled()) {
        replied.resolve();
      }
    }
    return respond(200, models);
  });
  context.mocks.browser.voiceInput({ rms: 0.25 });
  const unavailable = "Transcription unavailable. Your recording is kept.";
  context.mocks.api(voiceIoTranscribeContract.segment, ({ respond }) => {
    return respond(503, {
      error: { code: "PROVIDER_UNAVAILABLE", message: unavailable },
    });
  });
  await setupPage({ context, path: RUN_PATH });
  await started.promise;
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
  await screen.findByText(unavailable);

  switched = true;
  accountModels(context, ["claude-sonnet-5"], null);
  act(() => {
    clerk.organization({
      activeOrg: { id: "org_new", name: "New workspace" },
      memberships: [{ id: "org_new" }],
    });
    clerk.stateChanged();
  });
  await findEnabledButton("Voice input");
  await composerModelTrigger("Okou");
  release.resolve();
  await replied.promise;

  const panel = await openModelPanel("Okou");
  await findModelOption("Claude Sonnet 5", panel);
  expect(queryModelOption("Claude Opus 5", panel)).toBeNull();
  expect(screen.queryByText(unavailable)).toBeNull();
});

test("Opening Side Chat preserves the main composer and its send lock until the pending request settles", async () => {
  const main = continuityThread(984, 1, "Main conversation");
  const side = continuityThread(984, 2, "Reference conversation");
  const workspace = installContinuityWorkspace(context, {
    caseId: 984,
    threads: [main, side],
  });
  const pending = context.mocks.deferred<void>();
  const received = context.mocks.deferred<void>();
  const firstPrompt = "Keep this send running across navigation";
  const nextPrompt = "Send from the original composer";
  context.mocks.api(
    chatEventsContract.send,
    async ({ body, respond, withSignal }) => {
      const first = body.prompt === firstPrompt;
      if (first) {
        received.resolve();
        await withSignal(pending.promise);
      }
      return respond(400, {
        error: {
          code: "BAD_REQUEST",
          message: first
            ? "Original send finished after navigation"
            : "Follow-up send reached the server",
        },
      });
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}`,
  });
  try {
    await fill(await findComposerEditor(), firstPrompt);
    await waitFor(() => {
      return expect(getAction("button", "Send")).toBeEnabled();
    });
    click(getAction("button", "Send"));
    await received.promise;

    fireEvent.click(continuitySidebarLink(side.id), { altKey: true });
    await screen.findByText("Reference conversation", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    expect(location.pathname).toBe(`/chats/${main.id}`);
    expect(new URLSearchParams(location.search).get("pnl_threadId")).toBe(
      side.id,
    );

    const editor = await findComposerEditor();
    const composer = editor.closest('[data-slot="chat-composer-card"]')!;
    await fill(editor, nextPrompt);
    expect(getAction("button", "Send", composer)).toBeDisabled();
    pending.resolve();
    await screen.findByText("Original send finished after navigation");
    await fill(editor, nextPrompt);
    await waitFor(() => {
      expect(getAction("button", "Send", composer)).toBeEnabled();
    });
    click(getAction("button", "Send", composer));
    await screen.findByText("Follow-up send reached the server");
  } finally {
    if (!pending.settled()) {
      pending.resolve();
    }
  }
});

test("Navigating away does not abort an in-flight error-recovery retry", async () => {
  const main = continuityThread(986, 1, "Failed conversation");
  const side = continuityThread(986, 2, "Next conversation");
  const runId = "98600000-0000-4000-8000-000000000001";
  const workspace = installContinuityWorkspace(context, {
    caseId: 986,
    threads: [main, side],
    chatEventRows: [
      continuityEventRow(986, 1, main.id, "input.prompt", {
        runId,
        payload: {
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "Run the report" }],
          },
        },
      }),
      continuityEventRow(986, 2, main.id, "output.error", {
        runId,
        payload: {
          error: "This model is busy right now",
        },
      }),
      chatEventRowSchema.parse({
        ...continuityEventRow(986, 3, main.id, "run.failed", {
          runId,
          payload: {
            error: "This model is busy right now",
          },
        }),
        failureReason: "provider_overloaded",
      }),
    ],
  });
  const received = context.mocks.deferred<void>();
  const pending = context.mocks.deferred<void>();
  let retryCompleted = false;
  context.mocks.api(
    chatEventsContract.send,
    async ({ respond, withSignal }) => {
      received.resolve();
      await withSignal(pending.promise);
      retryCompleted = true;
      return respond(201, {
        threadId: main.id,
      });
    },
  );
  await setupPage({
    context,
    ...workspace.pageOptions,
    path: `/chats/${main.id}`,
  });
  try {
    const retryButton = await findAction("button", "Try again");
    await waitFor(() => {
      return expect(retryButton).toBeEnabled();
    });
    click(retryButton);
    await received.promise;

    click(continuitySidebarLink(side.id));
    await waitFor(() => {
      expect(location.pathname).toBe(`/chats/${side.id}`);
      expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
        "Next conversation",
      );
    });

    pending.resolve();
    await waitFor(() => {
      expect(retryCompleted).toBeTruthy();
    });
  } finally {
    if (!pending.settled()) {
      pending.resolve();
    }
  }
});

async function startResearch() {
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await clickComposerAddMenuItem("Research");
}

async function panel() {
  click(await findFastControl("button", "Tools"));
  return await screen.findByRole("dialog", { name: "Built-in tools" });
}

function setting(toolsPanel: HTMLElement, name: string) {
  return within(toolsPanel).findByRole("switch", { name });
}

async function toggle(control: HTMLElement, enabled: boolean) {
  click(control);
  await waitFor(() => {
    expect(control).not.toHaveAttribute("aria-disabled", "true");
    expect(control).toHaveAttribute("aria-checked", String(enabled));
  });
}

test("composer-tools-001 settings and the composer reflect confirmed independent changes to two tool preferences", async () => {
  await startResearch();
  const tools = await panel();
  const web = await setting(tools, "Web search"),
    finance = await setting(tools, "Financial data");
  expect(web).toBeChecked();
  expect(finance).toBeChecked();
  await toggle(web, false);
  await toggle(finance, false);
  await userEvent.keyboard("{Escape}");
  click(await screen.findByLabelText("Test User"));
  const menu = await screen.findByRole("menu");
  click(await within(menu).findByText("Settings"));
  const settings = await screen.findByRole("dialog");
  click(await within(settings).findByText("Tools", { exact: true }));
  const settingsWeb = await setting(settings, "Web search");
  expect(settingsWeb).not.toBeChecked();
  await expect(setting(settings, "Financial data")).resolves.not.toBeChecked();
  await toggle(settingsWeb, true);
  await userEvent.keyboard("{Escape}");
  const reopened = await panel();
  await expect(setting(reopened, "Web search")).resolves.toBeChecked();
  await expect(setting(reopened, "Financial data")).resolves.not.toBeChecked();
});

test("composer-tools-002 the pending switch survives reopening, reports its own failure and permits retry", async () => {
  const delivery = context.mocks.deferred<void>(),
    requested = context.mocks.deferred<void>();
  let fail = true;
  const disabled = new Set<string>();
  context.mocks.api(paidToolsContract.get, ({ respond }) => {
    return respond(200, { disabledTools: [...disabled] });
  });
  context.mocks.api(
    paidToolsContract.update,
    async ({ params, body, respond }) => {
      if (fail) {
        requested.resolve();
        await delivery.promise;
        return respond(500, {
          error: { code: "UNAVAILABLE", message: "Try later" },
        });
      }
      if (body.disabled) {
        disabled.add(params.toolId);
      }
      return respond(200, { toolId: params.toolId, disabled: body.disabled });
    },
  );
  await startResearch();
  const first = await panel();
  click(await setting(first, "Web search"));
  await requested.promise;
  click(await findFastControl("button", "Tools"));
  await waitFor(() => {
    expect(first).not.toBeInTheDocument();
  });
  const next = await panel();
  const web = await setting(next, "Web search");
  expect(web).toHaveAttribute("aria-disabled", "true");
  const finance = await setting(next, "Financial data");
  expect(finance).not.toHaveAttribute("aria-disabled", "true");
  expect(finance).toBeChecked();
  delivery.resolve();
  await within(next).findByText("Your change was not saved.");
  expect(web).not.toHaveAttribute("aria-disabled", "true");
  expect(web).toBeChecked();
  fail = false;
  await toggle(web, false);
});

test("composer-tools-005 web preferences survive a catalog failure and reopening discovers the new research family", async () => {
  let restored = false;
  const family = {
    id: "new-research",
    title: { "en-US": "New research" },
    description: { "en-US": "Find local research" },
    summary: "Find local research",
  };
  for (const url of [
    "https://data.okou.ai/mcp",
    "https://okou-data-router-staging.vm0.workers.dev/mcp",
  ]) {
    context.mocks.http.post(url, async ({ request }) => {
      const msg = (await request.json()) as { id: number };
      return restored
        ? HttpResponse.json({
            jsonrpc: "2.0",
            id: msg.id,
            result: {
              tools: [
                {
                  name: "research_lookup",
                  inputSchema: { type: "object", properties: {} },
                  _meta: { "ai.okou/data": { family: family.id } },
                },
              ],
              _meta: { "ai.okou/data": { families: [family] } },
            },
          })
        : new HttpResponse(null, { status: 503 });
    });
  }
  await startResearch();
  const first = await panel();
  await within(first).findByText("Your tool settings could not be loaded.");
  await toggle(await setting(first, "Web search"), false);
  restored = true;
  click(await findFastControl("button", "Tools"));
  await waitFor(() => {
    expect(first).not.toBeInTheDocument();
  });
  const next = await panel();
  await expect(setting(next, "New research")).resolves.toBeChecked();
  await expect(setting(next, "Web search")).resolves.not.toBeChecked();
});

test("home-route-003 Home consumes the prompt handoff into its own composer", async () => {
  await setupPage({ context, path: "/?prompt=Draft%20a%20launch%20plan" });
  const draft = await screen.findByText("Draft a launch plan", {
    selector: "[contenteditable=true] p",
  });
  expect(draft).toBeVisible();
  await waitFor(() => {
    expect(location.pathname + location.search + location.hash).toBe("/");
  });
});

async function openDraft(titleSnapshot: string) {
  const reference = {
    type: "chat_thread" as const,
    threadId: crypto.randomUUID(),
    titleSnapshot,
  };
  let saved: ComposerDraftResponse = {
    draftUserMessage: {
      version: 1,
      parts: [
        { type: "text", text: "Review " },
        reference,
        { type: "text", text: " before planning." },
      ],
    },
    draftAttachments: null,
  };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, saved);
  });
  context.mocks.api(composerDraftContract.patch, ({ body, respond }) => {
    saved = {
      draftUserMessage: readStoredDraftMessage(body.draftUserMessage),
      draftAttachments: body.draftAttachments ?? null,
    };
    return respond(204);
  });
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  const chip = await within(editor).findByText(titleSnapshot);
  return {
    reference,
    editor,
    chip,
    saved: () => {
      return saved.draftUserMessage?.parts;
    },
  };
}

test("The member Home draft displays Weekly sync as a separate chip between its surrounding words", async () => {
  const { editor, chip, reference } = await openDraft("Weekly sync");
  expect(chip.closest("[data-chat-thread-mention]")).toHaveAttribute(
    "data-chat-thread-mention",
    reference.threadId,
  );
  expect(chip.closest('[contenteditable="false"]')).toBeInTheDocument();
  expect(editor.textContent).toBe("Review Weekly sync before planning.");
});

test("chat-mentions-003 revised Home draft retains the selected conversation after returning from Workflows", async () => {
  const title = String.raw`Release [QA] \ notes`;
  const { editor, reference, saved } = await openDraft(title);
  const user = userEvent.setup();
  await user.click(editor);
  const selection = window.getSelection();
  selection?.selectAllChildren(editor);
  selection?.collapseToEnd();
  await user.paste(" Approved.");
  await waitFor(() => {
    expect(saved()).toContainEqual(reference);
    expect(saved()).toContainEqual({
      type: "text",
      text: " before planning. Approved.",
    });
  });
  await user.click(
    within(screen.getByTestId("labeled-nav-rail")).getByLabelText("Workflows"),
  );
  await screen.findByRole("heading", { name: "Workflows" });
  history.back();
  const restored = await findComposerEditor();
  const chip = await within(restored).findByText(title);
  expect(chip.closest("[data-chat-thread-mention]")).toHaveAttribute(
    "data-chat-thread-mention",
    reference.threadId,
  );
  expect(restored.textContent).toBe(
    "Review " + title + " before planning. Approved.",
  );
  expect(location.pathname).toBe("/");
});

test("The greeting shows its complete sentence, one box per word, and collapses to plain text after settling", async () => {
  // A desktop window whose user asks for reduced motion.
  context.mocks.browser.matchMedia((query) => {
    return [
      SIDEBAR_DESKTOP_MEDIA_QUERY,
      "(min-width: 1280px)",
      "(prefers-reduced-motion: reduce)",
    ].includes(query);
  });

  await setupPage({ context, path: "/" });

  const greeting = await screen.findByTestId("chat-greeting");
  const heading = within(greeting).getByRole("heading");
  const sentence = heading.getAttribute("aria-label") ?? "";
  expect(sentence.trim()).not.toBe("");
  const boxElements = [
    ...heading.querySelectorAll<HTMLElement>('[data-slot="chat-tagline-word"]'),
  ];
  const boxes = boxElements.map((box) => {
    return box.textContent ?? "";
  });
  expect(boxes).toStrictEqual(sentence.split(" "));
  expect(heading.textContent).toBe(sentence);
  expect(heading).toHaveAccessibleName(sentence);

  const lastBox = boxElements.at(-1);
  if (!lastBox) {
    throw new Error("Expected at least one greeting word box");
  }
  fireEvent.animationEnd(lastBox);
  expect(
    heading.querySelectorAll('[data-slot="chat-tagline-word"]'),
  ).toHaveLength(0);
  expect(heading.textContent).toBe(sentence);
});

test.each([
  {
    locale: "zh-Hans",
    resource: zhHansCommon,
    expectedPattern: /[\u4E00-\u9FFF]/u,
    forbiddenBoxes: ["？", "。"],
    forbiddenSubstrings: [],
  },
  {
    locale: "ja-JP",
    resource: jaJPCommon,
    expectedPattern: /[\u3040-\u30FF]/u,
    forbiddenBoxes: ["？", "。"],
    forbiddenSubstrings: ["?", " さん", " が"],
  },
  {
    locale: "fr-FR",
    resource: frFRCommon,
    expectedPattern:
      /Bon retour|Quel est|Content de|À quoi|Une autre|Prêt à|a rejoint|J'ai gardé|Faisons|Le café|Je savais|Qu'est-ce|De nouvelles|Juste à|Sur quoi|Comme d'habitude/u,
    forbiddenBoxes: ["?"],
    forbiddenSubstrings: [" ?"],
  },
] as const)(
  "Multilingual greeting in $locale segments without orphan punctuation or synthetic spaces",
  async ({
    locale,
    resource,
    expectedPattern,
    forbiddenBoxes,
    forbiddenSubstrings,
  }) => {
    context.mocks.http.get(`*/locales/${locale}/common.json`, () => {
      return HttpResponse.json(resource);
    });
    context.mocks.browser.cookie(`__Secure-okou-locale=v1.${locale}`);
    await setupPage({
      context,
      path: "/",
      locale,
      auth: {
        user: { id: "user_mia", fullName: "Mia Chen", firstName: "Mia" },
      },
    });
    await waitFor(() => {
      expect(document.documentElement).toHaveAttribute("lang", locale);
    });

    const greeting = await screen.findByTestId("chat-greeting");
    const heading = within(greeting).getByRole("heading");
    const sentence = heading.getAttribute("aria-label") ?? "";
    expect(sentence.trim()).not.toBe("");
    expect(sentence).toContain("Mia");
    expect(sentence).toMatch(expectedPattern);
    expect(heading.textContent).toBe(sentence);
    expect(heading).toHaveAccessibleName(sentence);

    const boxes = [
      ...heading.querySelectorAll<HTMLElement>(
        '[data-slot="chat-tagline-word"]',
      ),
    ].map((box) => {
      return box.textContent ?? "";
    });
    expect(boxes.length).toBeGreaterThanOrEqual(2);
    const forbiddenBoxSet = new Set<string>(forbiddenBoxes);
    expect(
      boxes.filter((box) => {
        return forbiddenBoxSet.has(box);
      }),
    ).toStrictEqual([]);
    expect(
      forbiddenSubstrings.filter((substring) => {
        return sentence.includes(substring);
      }),
    ).toStrictEqual([]);
    expect(sentence.replaceAll("\u00A0?", "")).not.toContain("?");
  },
);
