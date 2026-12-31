import { waitFor, screen, within } from "@testing-library/react";
import { draftSyncFor } from "../../../mocks/handlers/api-chat-threads.ts";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import userEvent from "@testing-library/user-event";
import { billingInvoicesContract } from "@okouai/api-contracts/contracts/billing";
import { chatThreadDraftContract } from "@okouai/api-contracts/contracts/chat-threads";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

test.each([
  { id: "001", cookie: "v1.fr-FR", languages: ["ja-JP"], lang: "fr-FR" },
  {
    id: "002",
    cookie: "v1.unknown",
    languages: ["sv-SE", "de-AT", "ja-JP"],
    lang: "de-DE",
  },
])(
  "initial-locale-$id opens sign-in in $lang",
  async ({ cookie, languages, lang }) => {
    context.mocks.browser.languages(languages);
    context.mocks.browser.cookie(`__Secure-okou-locale=${cookie}`);
    await setupPage({ context, path: "/sign-in", auth: null });
    await waitFor(() => {
      expect(document.documentElement).toHaveAttribute("lang", lang);
    });
  },
);

test("French uses local number formatting", async () => {
  const user = userEvent.setup({ delay: null });
  context.mocks.data.org({ id: "org_invoices", name: "Acme", role: "admin" });
  context.mocks.api(billingInvoicesContract.get, ({ respond }) => {
    return respond(200, {
      invoices: [
        {
          id: "in_march_2026",
          number: "OKOU-0326",
          date: Date.parse("2026-03-15T12:00:00.000Z") / 1000,
          amount: 4950,
          status: "paid",
          hostedInvoiceUrl: null,
        },
      ],
    });
  });

  await setupPage({
    context,
    path: "/?settings=invoices",
  });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await expect(
    within(settings).findByText("$49.50"),
  ).resolves.toBeInTheDocument();

  const preferenceTab = queryAllByRoleFast("button", settings).find(
    (button) => {
      return button.textContent?.trim() === "Preference";
    },
  );
  if (!preferenceTab) {
    throw new Error("Expected Preference tab button");
  }
  click(preferenceTab);

  await user.click(
    await within(settings).findByRole("combobox", { name: "Language" }),
  );
  await user.click(await screen.findByRole("option", { name: "Français" }));
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute("lang", "fr-FR");
  });

  const invoicesTab = queryAllByRoleFast("button", settings).find((button) => {
    return button.textContent?.trim() === "Invoices";
  });
  if (!invoicesTab) {
    throw new Error("Expected Invoices tab button");
  }
  click(invoicesTab);

  const expectedFrenchAmount = new Intl.NumberFormat("fr-FR", {
    style: "currency",
    currency: "USD",
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(49.5);
  await expect(
    within(settings).findByText(expectedFrenchAmount, {
      normalizer: (text) => {
        return text;
      },
    }),
  ).resolves.toBeInTheDocument();
});

const THREAD_ID = "b0000000-0000-4000-a000-000000000d91";
const TITLE = "Planejamento semanal";
const DRAFT = "Rascunho ainda não enviado.";

test("Closing translated Settings preserves the conversation and unsent draft", async () => {
  mockChatLifecycle(context, {
    threadId: THREAD_ID,
    threadTitle: TITLE,
    chatEvents: [],
  });
  // The draft was written earlier and has not been sent.
  context.mocks.api(chatThreadDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: {
        version: 1 as const,
        parts: [{ type: "text" as const, text: DRAFT }],
      },
      draftAttachments: [],
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}?settings=preference`,
    locale: "pt-BR",
  });
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  expect(document.documentElement).toHaveAttribute("lang", "pt-BR");
  await expect(findComposerEditor()).resolves.toHaveTextContent(DRAFT);
  const user = userEvent.setup({ delay: null });

  await user.click(
    within(settings).getByRole("combobox", { name: "Language" }),
  );
  await user.click(await screen.findByRole("option", { name: "English" }));
  await waitFor(() => {
    expect(document.documentElement).toHaveAttribute("lang", "en-US");
  });
  await user.keyboard("{Escape}");

  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  expect(window.location.pathname).toBe(`/chats/${THREAD_ID}`);
  // The conversation header still names the same conversation.
  expect(
    screen.getAllByText(TITLE).some((title) => {
      return title.closest("header") !== null;
    }),
  ).toBeTruthy();
  await expect(findComposerEditor()).resolves.toHaveTextContent(DRAFT);
});
