import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import {
  connectorCatalogContract,
  type PublicConnectorCatalogAuthMethodDetail,
} from "@okouai/api-contracts/contracts/connector-catalog";
import { HttpResponse } from "msw";
import zhHans from "../../../i18n/locales/zh-Hans/common.json";
import zhHansUrl from "../../../i18n/locales/zh-Hans/common.json?url";
import zhHant from "../../../i18n/locales/zh-Hant/common.json";
import zhHantUrl from "../../../i18n/locales/zh-Hant/common.json?url";
import type { SupportedLocale } from "../../../i18n/resources.ts";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { builtinConnector } from "./chat-composer-connectors-test-helpers.ts";
import {
  composerWorkflow,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";

const context = testContext();

const NO_AUTH = {
  id: "none",
  grantKind: "none",
  label: "Public access",
  description: null,
  supportsRefresh: false,
  manualFields: [],
  startOptions: [],
} as const satisfies PublicConnectorCatalogAuthMethodDetail;

async function quickActionsPage(
  connected: "none" | "gmail" | "drive",
  authMethods?: readonly PublicConnectorCatalogAuthMethodDetail[],
  locale?: SupportedLocale,
) {
  const gmail = builtinConnector({
    slug: "gmail",
    label: "Gmail",
    ...(authMethods ? { authMethods } : {}),
  });
  const drive = builtinConnector({
    slug: "google-drive",
    label: "Google Drive",
    ...(authMethods ? { authMethods } : {}),
  });
  const meet = builtinConnector({ slug: "google-meet", label: "Google Meet" });
  context.mocks.api(connectorCatalogContract.status, ({ respond }) => {
    return respond(200, { connectors: [gmail, drive, meet] });
  });
  context.mocks.api(connectedConnectorsContract.list, ({ respond }) => {
    const saved =
      connected === "gmail" ? [gmail] : connected === "drive" ? [drive] : [];
    return respond(200, {
      builtinConnectors: saved.map(({ slug, label, icon }) => {
        return {
          slug,
          label,
          icon,
          hasPermissions: true,
        };
      }),
      customConnectors: [],
    });
  });
  context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, [composerWorkflow("meeting-summary", null)]);
  });
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  await setupPage({
    context,
    path: RUN_PATH,
    ...(locale ? { locale } : {}),
    featureSwitches: {
      [FeatureSwitchKey.ComposerQuickActions]: true,
      [FeatureSwitchKey.SlashActions]: true,
    },
  });
  return await findComposerEditor();
}

test("quick actions open on a connected tool and add an editable draft from a chip", async () => {
  const editor = await quickActionsPage("drive");
  await fill(editor, "/");
  click(
    await within(await screen.findByTestId("slash-workflow-menu")).findByText(
      "Quick actions",
    ),
  );
  const toolbar = await screen.findByRole("group", { name: "Tools" });
  const drive = await findFastControl("button", "Drive", toolbar);
  expect(drive).toHaveAttribute("aria-pressed", "true");
  click(await findFastControl("button", "Find a file"));
  expect(editor).toHaveTextContent("Find [describe the file");
  expect(
    queryAllByRoleFast("tab").find((tab) => {
      return tab.textContent === "Quick actions";
    }),
  ).toHaveAttribute("aria-selected", "true");
});

test("quick action search puts workflows first and opens a tool without inserting a prompt", async () => {
  const editor = await quickActionsPage("none");
  await fill(editor, "/meeting");
  const menu = await screen.findByTestId("slash-workflow-menu");
  const workflow = await findFastControl("button", /meeting.*summary/u, menu);
  const tool = await within(menu).findByText("View actions");
  expect(
    workflow.compareDocumentPosition(tool) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  click(tool);
  const toolbar = await screen.findByRole("group", { name: "Tools" });
  expect(
    queryAllByRoleFast("button", toolbar).find((button) => {
      return button.getAttribute("aria-label") === "Meet";
    }),
  ).toHaveAttribute("aria-pressed", "true");
  expect(editor).not.toHaveTextContent("/meeting");
  const connect = await findFastControl("button", "Connect");
  expect(connect).toBeVisible();
});

test("keyboard selection replaces the slash token with the action prompt", async () => {
  const editor = await quickActionsPage("gmail");
  await fill(editor, "Context /unread");
  const menu = within(await screen.findByTestId("slash-workflow-menu"));
  await menu.findByText("Summarize unread mail");
  await userEvent.keyboard("{Enter}");
  expect(editor).toHaveTextContent("Context Summarize my unread emails");
  expect(screen.queryByTestId("slash-workflow-menu")).not.toBeInTheDocument();
});

test("an unconnected action opens the existing connector dialog before inserting anything", async () => {
  const editor = await quickActionsPage("none");
  await fill(editor, "/unread");
  const menu = within(await screen.findByTestId("slash-workflow-menu"));
  click(await menu.findByText("Summarize unread mail"));
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("Gmail");
  expect(editor).not.toHaveTextContent("Summarize my unread emails");
});

test("a cross-tool action waits for both connector completions before adding the prompt", async () => {
  const editor = await quickActionsPage("none", [NO_AUTH]);
  await fill(editor, "/space");
  const menu = within(await screen.findByTestId("slash-workflow-menu"));
  click(await menu.findByText("Free up inbox space"));
  const gmail = await screen.findByRole("dialog", { name: "Gmail" });
  expect(editor).not.toHaveTextContent("inbox storage");
  click(await findFastControl("button", "Enable Gmail", gmail));
  const drive = await screen.findByRole("dialog", { name: "Google Drive" });
  expect(editor).not.toHaveTextContent("inbox storage");
  click(await findFastControl("button", "Enable Google Drive", drive));
  await expect(
    within(editor).findByText(/Find what’s using my inbox storage/u),
  ).resolves.toBeInTheDocument();
});

test.each([
  {
    locale: "zh-Hans",
    query: "/未读",
    title: "总结未读邮件",
    prompt: "总结我过去 24 小时的未读邮件",
  },
  {
    locale: "zh-Hant",
    query: "/未讀",
    title: "總結未讀郵件",
    prompt: "總結我過去 24 小時的未讀郵件",
  },
] as const)(
  "search and prompt use the $locale catalog",
  async ({ locale, query, title, prompt }) => {
    const [url, resource] =
      locale === "zh-Hans" ? [zhHansUrl, zhHans] : [zhHantUrl, zhHant];
    context.mocks.http.get(url, () => {
      return HttpResponse.json(resource);
    });
    const editor = await quickActionsPage("gmail", undefined, locale);
    await fill(editor, query);
    const menu = within(await screen.findByTestId("slash-workflow-menu"));
    click(await menu.findByText(title, { exact: true }));
    expect(editor).toHaveTextContent(prompt);
    await fill(editor, "/gmail");
    const toolMenu = within(await screen.findByTestId("slash-workflow-menu"));
    click(await toolMenu.findByText(/查看用法/u));
    const action = await findFastControl("button", title);
    expect(action).toBeVisible();
  },
);
