import { command, computed, state } from "ccstate";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type {
  GmailApproval,
  MailDraft,
  ReviewedSend,
} from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { createDeferredPromise } from "../utils.ts";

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
      while (true) {
        signal.throwIfAborted();
        const response = await accept(
          client.sendReviewedDraft({
            params,
            body: { messageId: draft.gmailMessageId, answer },
            fetchOptions: { signal },
          }),
          [200, 202, 204],
          signal,
        );
        if (response.status === 204) {
          return response;
        }
        if (response.status === 200) {
          return {
            ...response,
            body: {
              ...response.body,
              mailDraft: {
                ...response.body.mailDraft,
                attachments: draft.attachments,
                inlineImages: draft.inlineImages,
              },
            },
          };
        }
        const approval = response.body;
        const wait = createDeferredPromise<string>(
          { rejection: "owner" },
          signal,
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
        signal.throwIfAborted();
        answer = { requestId: approval.requestId, choice };
      }
    },
  );
  return {
    send$,
    approval$: computed((get) => {
      return get(pending$);
    }),
  };
}
