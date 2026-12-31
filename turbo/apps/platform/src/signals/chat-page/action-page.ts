import { ConnectorRecoveryPage } from "../../views/okou-page/connector-authorization-page.tsx";
import type {
  ChatAction,
  ChatActionView,
} from "@okouai/api-contracts/validators/chat-actions";
import { setupConnectorAuthorizationPage$ } from "../connectors-page/connector-authorization-page-setup.ts";
import { createThreadConnectorSignals } from "./thread-connector-signals.ts";
import { createGmailAttachmentSignals } from "./gmail-attachment.ts";
import { createGmailTriggerSignals } from "./gmail-trigger.ts";
import { createElicitationActionSignals } from "./elicitation-action-block.ts";
import { ElicitationActionCard } from "../../views/okou-page/elicitation-action-card.tsx";
import { GmailAttachmentCard } from "../../views/okou-page/gmail-attachment-card.tsx";
import { GmailTriggerCard } from "../../views/okou-page/gmail-trigger-card.tsx";
import { command } from "ccstate";
import { createElement, type ReactNode } from "react";
import { isChatActionLocation } from "../integration-continuation.ts";
import { i18n } from "../../i18n/index.ts";
import { ApprovalGroups } from "../../views/okou-page/approval-groups.tsx";
import { ApprovalCard } from "../../views/okou-page/approval-card.tsx";
import {
  ConnectorRequestPage,
  InvalidActionPage,
} from "../../views/okou-page/connector-request-page.tsx";
import { MailDraftPage } from "../../views/mail-draft/mail-draft-page.tsx";
import { MailDraftBatchPage } from "../../views/mail-draft/mail-draft-batch-page.tsx";
import { BankingActionCard } from "../../views/okou-page/banking-action-card.tsx";
import { createBankingSignals } from "./banking-action-block.ts";
import { createChatActionSignals } from "./chat-action.ts";
import {
  createMailDraftSignals,
  createMailDraftCardSignalsRegistry,
} from "./mail-draft.ts";
import { createMailDraftBatchSignals } from "./mail-draft-batch.ts";
import { pathname$, searchParams$, hash$ } from "../route.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updatePage$ } from "../react-router.ts";
import { setupDirectedConnectPage$ } from "../connectors-page/directed-connect-page-setup.ts";
import { bindDirectedAction$ } from "../connectors-page/directed-connect-slug.ts";

function reviewContext(view: ChatActionView, request: ChatAction | undefined) {
  // The attachment review already lists the verified files.
  const contextGroups = view.dialog.groups?.filter((group) => {
    return group.icon !== "file";
  });
  const dedicated =
    request &&
    [
      "bank.access",
      "mcp.elicitation",
      "gmail.trigger",
      "gmail.attachment",
    ].includes(request.actionType);
  return dedicated && contextGroups?.length
    ? createElement(ApprovalGroups, { groups: contextGroups })
    : null;
}

export const setupActionPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const originalUrl = get(pathname$);
    const id = originalUrl.slice("/actions/".length);
    if (
      !isChatActionLocation({
        pathname: originalUrl,
        search: get(searchParams$).toString(),
        hash: get(hash$),
      })
    ) {
      set(updatePage$, createElement(InvalidActionPage), "standalone");
      await set(hideAppSkeleton$, signal);
      return;
    }
    const signals = createChatActionSignals({ actionId: id, originalUrl });
    const view = await get(signals.view$);
    signal.throwIfAborted();

    if (!view) {
      set(
        updatePage$,
        createElement(ConnectorRecoveryPage, { approval: true }),
        "standalone",
      );
      await set(hideAppSkeleton$, signal);
      return;
    }
    const request =
      view.status === "pending" && !view.workspace ? view.request : undefined;
    let content: ReactNode = createElement(ApprovalCard, { signals });
    if (request?.actionType === "connector.authorize") {
      await set(
        setupConnectorAuthorizationPage$,
        request.arguments.attemptId,
        view.threadId,
        signal,
      );
      return;
    }
    if (request?.actionType === "connector.connect") {
      set(
        bindDirectedAction$,
        { ...request.arguments, threadId: view.threadId },
        signal,
      );
      await set(setupDirectedConnectPage$, signal);
      return;
    }
    if (
      view.request.actionType === "connector.connect" ||
      view.request.actionType === "connector.authorize"
    ) {
      set(
        updatePage$,
        createElement(ConnectorRequestPage, { view }),
        "standalone",
      );
      await set(hideAppSkeleton$, signal);
      return;
    }
    if (request) {
      if (view.dialog.driveUpload) {
        set(signals.subscribeDrive$, signal);
      } else if (view.threadId) {
        content =
          set(
            threadReview$,
            request,
            { id, originalUrl, threadId: view.threadId },
            signal,
          ) ?? content;
      }
    }
    const mailReview = request?.actionType === "email.review";
    if (mailReview) {
      const args = request.arguments;
      if ("batchId" in args) {
        const batch = createMailDraftBatchSignals(
          args.batchId,
          undefined,
          createMailDraftCardSignalsRegistry(undefined),
        );
        const stored = await set(batch.preparePanel$, true, signal);
        signal.throwIfAborted();
        content = createElement(MailDraftBatchPage, {
          key: batch.batchId,
          signals: batch,
          available: stored !== null,
        });
      } else {
        const draft = createMailDraftSignals({
          mailDraftId: args.draftId,
        });
        set(draft.subscribeChanges$, signal);
        set(draft.openDetails$, signal);
        content = createElement(MailDraftPage, {
          key: draft.mailDraftId,
          signals: draft,
        });
      }
    }
    const context = reviewContext(view, request);
    set(
      updatePage$,
      mailReview
        ? content
        : createElement(
            "main",
            { className: "mx-auto w-full max-w-3xl space-y-4 px-4 py-8" },
            context,
            content,
            view.threadId
              ? createElement(
                  "a",
                  {
                    href: "/chats/" + view.threadId,
                    className: "inline-block text-sm underline",
                  },
                  i18n.t(($) => {
                    return $.chat.approval.backToChat;
                  }),
                )
              : null,
          ),
      "standalone",
    );
    await set(hideAppSkeleton$, signal);
  },
);

const gmailReview$ = command(
  (
    { set },
    request: Extract<
      ChatAction,
      { actionType: "gmail.attachment" | "gmail.trigger" }
    >,
    { id, originalUrl, threadId }: ThreadAction,
    signal: AbortSignal,
  ) => {
    const source = {
      originalUrl: new URL(originalUrl, location.origin).href,
      threadId: threadId,
      sourceEventId: id,
    };
    if (request.actionType === "gmail.trigger") {
      const trigger = createGmailTriggerSignals(source);
      return createElement(GmailTriggerCard, { signals: trigger });
    }
    const shared = createThreadConnectorSignals();
    const attachment = createGmailAttachmentSignals(
      { ...source, ...request.arguments },
      shared,
    );
    set(shared.subscribe$, signal);
    return createElement(GmailAttachmentCard, { signals: attachment });
  },
);
interface ThreadAction {
  readonly id: string;
  readonly originalUrl: string;
  readonly threadId: string;
}
const threadReview$ = command(
  (
    { set },
    request: ChatAction,
    { id, originalUrl, threadId }: ThreadAction,
    signal: AbortSignal,
  ) => {
    if (request.actionType === "bank.access") {
      const bank = createBankingSignals({
        originalUrl,
        reason: request.arguments.reason,
        threadId,
        actionId: id,
      });
      set(bank.subscribe$, signal);
      return createElement(BankingActionCard, { signals: bank });
    }
    if (request.actionType === "mcp.elicitation") {
      const form = createElicitationActionSignals({
        actionId: id,
        originalUrl,
        threadId: threadId,
        requestId: request.arguments.elicitationId,
        payload: request.arguments.payload,
        encodedPayload: "",
      });
      set(form.load$, signal);
      return createElement(ElicitationActionCard, {
        signals: form,
        variant: "standalone",
      });
    }
    if (
      request.actionType === "gmail.attachment" ||
      request.actionType === "gmail.trigger"
    ) {
      return set(gmailReview$, request, { id, originalUrl, threadId }, signal);
    }
    return undefined;
  },
);
