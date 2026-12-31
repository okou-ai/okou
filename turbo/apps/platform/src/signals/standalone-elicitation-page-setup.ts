import { parseTrustedPlatformLink } from "./chat-page/trusted-platform-url.ts";
import { chatThreadMetadataContract } from "@okouai/api-contracts/client/chat-threads";
import { command } from "ccstate";
import { createElement, type ReactNode } from "react";
import { parseElicitationActionUrlParts } from "@okouai/api-contracts/validators/mcp-elicitation";
import { accept } from "../lib/accept.ts";
import { NotFoundPage } from "../views/not-found-page.tsx";
import { ElicitationActionCard } from "../views/okou-page/elicitation-action-card.tsx";
import { apiClient$ } from "./api-client.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { createElicitationActionSignals } from "./chat-page/elicitation-action-block.ts";
import { updatePage$ } from "./react-router.ts";
import { pathname$, searchParams$ } from "./route.ts";

const loadElicitationCard$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<ReactNode> => {
    const path = get(pathname$);
    const params = get(searchParams$);
    const link = parseTrustedPlatformLink(`${path}?${params.toString()}`);
    if (!link) {
      return null;
    }
    const elicitation = parseElicitationActionUrlParts(link.url, link.value);
    if (!elicitation) {
      return null;
    }
    const thread = await accept(
      get(apiClient$)(chatThreadMetadataContract).get({
        params: { id: elicitation.threadId },
        fetchOptions: { signal },
      }),
      [200, 404],
      signal,
    );
    if (
      thread.status === 404 ||
      thread.body.hidden ||
      thread.body.id !== elicitation.threadId
    ) {
      return null;
    }

    const signals = createElicitationActionSignals({
      ...elicitation,
      originalUrl: link.value,
    });
    set(signals.load$, signal);
    return createElement(ElicitationActionCard, {
      signals,
      variant: "standalone",
    });
  },
);

export const setupStandaloneElicitationPage$ = command(
  async ({ set }, signal: AbortSignal) => {
    const card = await set(loadElicitationCard$, signal);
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
