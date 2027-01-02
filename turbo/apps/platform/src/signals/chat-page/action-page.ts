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
import { delay } from "signal-timers";
import { isChatActionLocation } from "../integration-continuation.ts";
import { i18n } from "../../i18n/index.ts";
import { ApprovalGroups } from "../../views/okou-page/approval-groups.tsx";
import { ApprovalCard } from "../../views/okou-page/approval-card.tsx";
import { DesktopApprovalPopupShell } from "../../views/okou-page/desktop-approval-popup-shell.tsx";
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
import { detach, Reason } from "../utils.ts";

const DESKTOP_POPUP_SETTLE_DELAY_MS = import.meta.env.VITEST ? 0 : 900;

function scheduleDesktopApprovalSettled(
  bridge: NonNullable<Window["okouDesktopApproval"]>,
  actionId: string,
  signal: AbortSignal,
) {
  detach(
    (async () => {
      await delay(DESKTOP_POPUP_SETTLE_DELAY_MS, { signal });
      signal.throwIfAborted();
      bridge.settled(actionId);
    })(),
    Reason.Deferred,
  );
}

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

function backToChat(threadId: string) {
  return createElement(
    "a",
    {
      href: "/chats/" + threadId,
      target: "_blank",
      rel: "noopener noreferrer",
      className: "inline-block text-sm underline",
    },
    i18n.t(($) => {
      return $.chat.approval.backToChat;
    }),
  );
}

function renderActionSurface({
  desktopApproval,
  mailReview,
  threadId,
  context,
  content,
}: {
  readonly desktopApproval: Window["okouDesktopApproval"];
  readonly mailReview: boolean;
  readonly threadId: string | null;
  readonly context: ReactNode;
  readonly content: ReactNode;
}) {
  if (desktopApproval) {
    return createElement(
      DesktopApprovalPopupShell,
      {
        threadId,
        onOpenThread: (targetThreadId) => {
          desktopApproval.openThread(targetThreadId);
        },
        onDismiss: () => {
          desktopApproval.dismiss();
        },
      },
      context,
      content,
    );
  }
  if (mailReview) {
    return content;
  }
  return createElement(
    "main",
    { className: "mx-auto w-full max-w-3xl space-y-4 px-4 py-8" },
    context,
    content,
    threadId ? backToChat(threadId) : null,
  );
}

const mailReviewContent$ = command(
  async (
    { set },
    request: Extract<ChatAction, { actionType: "email.review" }>,
    signal: AbortSignal,
  ): Promise<ReactNode> => {
    const args = request.arguments;
    if ("batchId" in args) {
      const batch = createMailDraftBatchSignals(
        args.batchId,
        undefined,
        createMailDraftCardSignalsRegistry(undefined),
      );
      const stored = await set(batch.preparePanel$, true, signal);
      signal.throwIfAborted();
      return createElement(MailDraftBatchPage, {
        key: batch.batchId,
        signals: batch,
        available: stored !== null,
      });
    }
    const draft = createMailDraftSignals({
      mailDraftId: args.draftId,
    });
    set(draft.subscribeChanges$, signal);
    set(draft.openDetails$, signal);
    return createElement(MailDraftPage, {
      key: draft.mailDraftId,
      signals: draft,
    });
  },
);

const setupConnectorActionPage$ = command(
  async (
    { set },
    {
      id,
      view,
      request,
    }: {
      readonly id: string;
      readonly view: ChatActionView;
      readonly request: ChatAction | undefined;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (request?.actionType === "connector.authorize") {
      await set(
        setupConnectorAuthorizationPage$,
        id,
        request.arguments.attemptId,
        view.threadId,
        signal,
      );
      return true;
    }
    if (request?.actionType === "connector.connect") {
      set(
        bindDirectedAction$,
        { ...request.arguments, threadId: view.threadId },
        signal,
      );
      await set(setupDirectedConnectPage$, signal);
      return true;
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
      return true;
    }
    return false;
  },
);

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
    const desktopApproval = window.okouDesktopApproval;
    const notifySettled = (settledId: string) => {
      if (desktopApproval) {
        scheduleDesktopApprovalSettled(desktopApproval, settledId, signal);
      }
    };
    const signals = createChatActionSignals({
      actionId: id,
      originalUrl,
      onSettled: desktopApproval ? notifySettled : undefined,
    });
    const view = await get(signals.view$);
    signal.throwIfAborted();

    if (!view) {
      notifySettled(id);
      set(
        updatePage$,
        renderActionSurface({
          desktopApproval,
          mailReview: true,
          threadId: null,
          context: null,
          content: createElement(ConnectorRecoveryPage, { approval: true }),
        }),
        "standalone",
      );
      await set(hideAppSkeleton$, signal);
      return;
    }
    if (view.status !== "pending") {
      notifySettled(id);
    }
    const request =
      view.status === "pending" && !view.workspace ? view.request : undefined;
    if (await set(setupConnectorActionPage$, { id, view, request }, signal)) {
      return;
    }
    let content: ReactNode = createElement(ApprovalCard, { signals });
    if (request?.actionType === "email.review") {
      content = await set(mailReviewContent$, request, signal);
    } else if (request && view.dialog.driveUpload) {
      set(signals.subscribeDrive$, signal);
    } else if (request && view.threadId) {
      content =
        set(
          threadReview$,
          request,
          { id, originalUrl, threadId: view.threadId },
          signal,
        ) ?? content;
    }
    set(
      updatePage$,
      renderActionSurface({
        desktopApproval,
        mailReview: request?.actionType === "email.review",
        threadId: view.threadId,
        context: reviewContext(view, request),
        content,
      }),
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
