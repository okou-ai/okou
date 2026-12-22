import { command, computed, state, type Command, type State } from "ccstate";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type { ClientInferResponses } from "@okouai/api-contracts/client/types";
import type {
  GmailApproval,
  MailDraft,
  ReviewedSend,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mailDraftChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { accept } from "../../lib/accept.ts";
import {
  createWorkspaceApproval,
  type WorkspaceApproval,
} from "./workspace-approval.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { setAblyLoop$ } from "../realtime.ts";
import {
  createDeferredPromise,
  resetSignal,
  type DeferredPromise,
} from "../utils.ts";

type ReviewedSendResult = Extract<
  ClientInferResponses<typeof mailContract.sendReviewedDraft>,
  { status: 200 | 204 }
>;

export interface GmailReview {
  readonly approval: GmailApproval;
  readonly workspaceApproval: WorkspaceApproval | undefined;
  readonly draft: MailDraft;
  readonly choose: (choice: string) => Promise<void>;
}

interface SendOperation {
  readonly draft: Extract<MailDraft, { provider: "gmail" }>;
  readonly completion: DeferredPromise<ReviewedSendResult>;
}

function createReviewedSendEvents(
  mailDraftId: string,
  pending$: State<GmailReview | null>,
  active$: State<SendOperation | null>,
) {
  const submit$: Command<
    Promise<void>,
    [SendOperation, ReviewedSend["answer"], AbortSignal]
  > = command(
    async (
      { get, set },
      operation: SendOperation,
      answer: ReviewedSend["answer"],
      signal: AbortSignal,
    ): Promise<void> => {
      if (
        signal.aborted ||
        get(active$) !== operation ||
        operation.completion.settled()
      ) {
        return;
      }
      if (answer) {
        if (get(pending$)?.approval.requestId !== answer.requestId) {
          return;
        }
        // Consume the displayed challenge before dispatching, including double clicks.
        set(pending$, null);
      }
      const [response] = await Promise.allSettled([
        accept(
          get(apiClient$)(mailContract).sendReviewedDraft({
            params: { mailDraftId },
            body: { messageId: operation.draft.gmailMessageId, answer },
            fetchOptions: { signal },
          }),
          [200, 202, 204],
          signal,
        ),
      ]);
      signal.throwIfAborted();
      if (operation.completion.settled()) {
        return;
      }
      if (response.status === "rejected") {
        // The awaiting send owns the failure. Never replay an uncertain write.
        operation.completion.reject(response.reason);
        return;
      }
      if (response.value.status !== 202) {
        operation.completion.resolve(response.value);
        return;
      }
      const approval = response.value.body;
      set(pending$, {
        approval,
        // A follow-up may address a different recipient, even for the same draft.
        workspaceApproval: createWorkspaceApproval(approval.payload),
        draft: operation.draft,
        choose(choice) {
          return set(
            submit$,
            operation,
            { requestId: approval.requestId, choice },
            signal,
          );
        },
      });
    },
  );

  const reconcileSent$ = command(
    async ({ get }, signal: AbortSignal): Promise<boolean> => {
      const operation = get(active$);
      if (!operation || operation.completion.settled()) {
        return true;
      }
      const response = await accept(
        get(apiClient$)(mailContract).getDraft({
          params: { mailDraftId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      signal.throwIfAborted();
      if (operation.completion.settled()) {
        return true;
      }
      if (
        response.status === 200 &&
        response.body.mailDraft.status === "sent"
      ) {
        operation.completion.resolve(response);
        return true;
      }
      return false;
    },
  );

  return { submit$, reconcileSent$ };
}

export function createReviewedSend(mailDraftId: string) {
  const pending$ = state<GmailReview | null>(null);
  const active$ = state<SendOperation | null>(null);
  const resetOperation$ = resetSignal();
  const { submit$, reconcileSent$ } = createReviewedSendEvents(
    mailDraftId,
    pending$,
    active$,
  );

  const send$ = command(
    async ({ get, set }, draft: MailDraft | null, ownerSignal: AbortSignal) => {
      const params = { mailDraftId };
      const client = get(apiClient$)(mailContract);
      if (
        draft?.provider !== "gmail" ||
        !(await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation]
      ) {
        return await accept(
          client.sendDraft({ params, fetchOptions: { signal: ownerSignal } }),
          [200],
          ownerSignal,
        );
      }
      const signal = set(resetOperation$, ownerSignal);
      signal.throwIfAborted();
      const operation: SendOperation = {
        draft,
        completion: createDeferredPromise<ReviewedSendResult>(
          { rejection: "owner" },
          signal,
        ),
      };
      set(active$, operation);
      set(
        setAblyLoop$,
        {
          scope: "credential",
          topic: mailDraftChangedEvent(mailDraftId),
          loopCommand$: reconcileSent$,
        },
        signal,
      );
      const [, result] = await Promise.all([
        set(submit$, operation, undefined, signal),
        operation.completion.promise,
      ]).finally(() => {
        if (get(active$) === operation) {
          set(pending$, null);
          set(active$, null);
          set(resetOperation$);
        }
      });
      ownerSignal.throwIfAborted();
      if (result.status === 204) {
        return result;
      }
      return {
        ...result,
        body: {
          ...result.body,
          mailDraft: {
            ...result.body.mailDraft,
            attachments: draft.attachments,
            inlineImages: draft.inlineImages,
          },
        },
      };
    },
  );
  return {
    send$,
    approval$: computed((get) => {
      return get(pending$);
    }),
  };
}
