import { command, computed, state } from "ccstate";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type { ClientInferResponses } from "@okouai/api-contracts/client/types";
import type {
  GmailApproval,
  MailDraft,
  ReviewedSend,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { createDeferredPromise, waitLoopUntil } from "../utils.ts";

type ReviewedSendResult = Extract<
  ClientInferResponses<typeof mailContract.sendReviewedDraft>,
  { status: 200 | 204 }
>;

export interface GmailReview {
  readonly approval: GmailApproval;
  readonly draft: MailDraft;
  readonly choose: (choice: string) => void;
}

export function createReviewedSend(mailDraftId: string) {
  const pending$ = state<GmailReview | null>(null);
  const send$ = command(
    async ({ get, set }, draft: MailDraft | null, signal: AbortSignal) => {
      const params = { mailDraftId };
      const client = get(apiClient$)(mailContract);
      if (
        draft?.provider !== "gmail" ||
        !(await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation]
      ) {
        return await accept(
          client.sendDraft({ params, fetchOptions: { signal } }),
          [200],
          signal,
        );
      }
      let answer: ReviewedSend["answer"];
      let result: ReviewedSendResult | undefined;
      await waitLoopUntil(
        async (loopSignal) => {
          const response = await accept(
            client.sendReviewedDraft({
              params,
              body: { messageId: draft.gmailMessageId, answer },
              fetchOptions: { signal: loopSignal },
            }),
            [200, 202, 204],
            loopSignal,
          );
          loopSignal.throwIfAborted();
          if (response.status !== 202) {
            result = response;
            return true;
          }
          const approval = response.body;
          const wait = createDeferredPromise<string>(
            { rejection: "owner" },
            loopSignal,
          );
          set(pending$, {
            approval,
            draft,
            choose(choice) {
              if (!wait.settled()) {
                wait.resolve(choice);
              }
            },
          });
          const choice = await wait.promise.finally(() => {
            set(pending$, null);
          });
          loopSignal.throwIfAborted();
          answer = { requestId: approval.requestId, choice };
          return false;
        },
        0,
        signal,
      );
      signal.throwIfAborted();
      if (!result) {
        throw new Error("Gmail review ended without a send result");
      }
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
