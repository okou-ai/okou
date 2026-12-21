import { createThreadConnectorSignals } from "./chat-page/thread-connector-signals.ts";
import { parseTrustedPlatformLink } from "./chat-page/trusted-platform-url.ts";
import { chatThreadMetadataContract } from "@okouai/api-contracts/client/chat-threads";
import { command } from "ccstate";
import { createElement, type ReactNode } from "react";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { NotFoundPage } from "../views/not-found-page.tsx";
import { BankingActionCard } from "../views/okou-page/banking-action-card.tsx";
import { ConnectorAccountActionCard } from "../views/okou-page/connector-account-action-card.tsx";
import { ElicitationActionCard } from "../views/okou-page/elicitation-action-card.tsx";
import { apiClient$ } from "./api-client.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import {
  createBankingSignals,
  parseBankingActionUrl,
} from "./chat-page/banking-action-block.ts";
import {
  createConnectorAccountActionSignals,
  parseConnectorAccountActionUrl,
} from "./chat-page/connector-account-action-block.ts";
import {
  createElicitationActionSignals,
  parseElicitationActionUrl,
} from "./chat-page/elicitation-action-block.ts";
import { updatePage$ } from "./react-router.ts";
import { pathname$, searchParams$ } from "./route.ts";

const loadApprovalCard$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<ReactNode> => {
    const path = get(pathname$);
    const params = get(searchParams$);
    const threadId = uuid().safeParse(params.get("threadId"));
    if (!threadId.success || params.getAll("threadId").length !== 1) {
      return null;
    }
    const thread = await accept(
      get(apiClient$)(chatThreadMetadataContract).get({
        params: { id: threadId.data },
        fetchOptions: { signal },
      }),
      [200, 404],
      signal,
    );
    if (thread.status === 404 || thread.body.hidden) {
      return null;
    }

    const link = parseTrustedPlatformLink(`${path}?${params.toString()}`);
    if (!link) {
      return null;
    }
    const context = { threadId: thread.body.id };
    const banking = parseBankingActionUrl(link, context);
    if (banking.status === "valid") {
      const signals = createBankingSignals(banking.descriptor);
      set(signals.subscribe$, signal);
      return createElement(BankingActionCard, { signals });
    }
    const elicitation = parseElicitationActionUrl(link, context);
    if (elicitation.status === "valid") {
      const signals = createElicitationActionSignals(elicitation.descriptor);
      const form = await get(signals.form$);
      signal.throwIfAborted();
      if (!form) {
        return null;
      }
      return createElement(ElicitationActionCard, {
        signals,
        variant: "standalone",
      });
    }
    const account = parseConnectorAccountActionUrl(link, context);
    if (account.status === "valid") {
      const shared = createThreadConnectorSignals();
      const signals = createConnectorAccountActionSignals(
        account.descriptor,
        shared,
      );
      set(shared.subscribe$, signal);
      set(shared.subscribeAccess$, signal);
      return createElement(ConnectorAccountActionCard, { signals });
    }
    return null;
  },
);

export const setupStandaloneChatApprovalPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    const card = await set(loadApprovalCard$, signal);
    signal.throwIfAborted();
    const page = card
      ? createElement(
          "main",
          {
            className:
              "mx-auto min-h-0 w-full max-w-xl overflow-y-auto p-6 pt-safe-offset-8",
          },
          card,
        )
      : createElement(NotFoundPage);
    set(updatePage$, page, "standalone");
    await set(hideAppSkeleton$, signal);
  },
);
