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

type ReviewResult = Extract<
  ClientInferResponses<typeof mailContract.sendReviewedDraft>,
  { status: 200 | 204 }
>;

export interface GmailReview {
  readonly approval: GmailApproval;
  readonly workspaceApproval: WorkspaceApproval | undefined;
  readonly draft: MailDraft;
  readonly choose: (choice: string) => Promise<void>;
}

type Action = "read" | "send" | "trash";

interface ReviewOperation {
  readonly action: Action;
  readonly draft: Extract<MailDraft, { provider: "gmail" }>;
  readonly completion: DeferredPromise<ReviewResult>;
}

function createReviewEvents(
  mailDraftId: string,
  pending$: State<GmailReview | null>,
  active$: State<ReviewOperation | null>,
) {
  const submit$: Command<
    Promise<void>,
    [ReviewOperation, ReviewedSend["answer"], AbortSignal]
  > = command(
    async (
      { get, set },
      operation: ReviewOperation,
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
      const client = get(apiClient$)(mailContract);
      const submit =
        operation.action === "read"
          ? client.readReviewedDraft
          : operation.action === "trash"
            ? client.trashReviewedDraft
            : client.sendReviewedDraft;
      const [response] = await Promise.allSettled([
        accept(
          submit({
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
        // The caller owns the failure. Never replay an uncertain write.
        operation.completion.reject(response.reason);
        return;
      }
      if (
        response.value.status === 200 &&
        (response.value.body.mailDraftId !== mailDraftId ||
          response.value.body.mailDraft.provider !== "gmail" ||
          (operation.action === "read" &&
            (response.value.body.mailDraft.gmailReview !== "ready" ||
              !response.value.body.mailDraft.detailAvailable)) ||
          (operation.action === "trash" &&
            response.value.body.mailDraft.gmailReview !== "trashed"))
      ) {
        operation.completion.reject(new Error("Unconfirmed Gmail operation"));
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

  const reconcileReview$ = command(
    async ({ get }, signal: AbortSignal): Promise<boolean> => {
      const operation = get(active$);
      if (
        !operation ||
        operation.action === "read" ||
        operation.completion.settled()
      ) {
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
        (operation.action === "send"
          ? response.body.mailDraft.status === "sent"
          : response.body.mailDraft.gmailReview === "trashed")
      ) {
        operation.completion.resolve(response);
        return true;
      }
      return false;
    },
  );

  return { submit$, reconcileReview$ };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.approval$.result.workspaceApproval.selection$
export function createGmailReview(mailDraftId: string) {
  const pending$ = state<GmailReview | null>(null);
  const active$ = state<ReviewOperation | null>(null);
  const resetOperation$ = resetSignal();
  const { submit$, reconcileReview$ } = createReviewEvents(
    mailDraftId,
    pending$,
    active$,
  );

  const review$ = command(
    async (
      { get, set },
      action: Action,
      draft: ReviewOperation["draft"],
      ownerSignal: AbortSignal,
    ) => {
      const signal = set(resetOperation$, ownerSignal);
      signal.throwIfAborted();
      const operation: ReviewOperation = {
        draft,
        action,
        completion: createDeferredPromise<ReviewResult>(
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
          loopCommand$: reconcileReview$,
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
      if (
        result.status === 204 ||
        action !== "send" ||
        result.body.mailDraft.gmailReview
      ) {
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
  const write$ = command(
    async (
      { get, set },
      action: "send" | "delete",
      draft: MailDraft,
      signal: AbortSignal,
    ) => {
      const client = get(apiClient$)(mailContract);
      const params = { mailDraftId };
      if (
        draft.provider === "gmail" &&
        (draft.gmailReview ||
          draft.connectorSlug === "google-gmail-mcp" ||
          (await get(featureSwitches$))[
            FeatureSwitchKey.GoogleOAuthRemediation
          ])
      ) {
        signal.throwIfAborted();
        const result = await set(
          review$,
          action === "send" ? "send" : "trash",
          draft,
          signal,
        );
        return result.status === 204 ? { status: "declined" as const } : result;
      }
      signal.throwIfAborted();
      return action === "send"
        ? await accept(
            client.sendDraft({ params, fetchOptions: { signal } }),
            [200],
            signal,
          )
        : await accept(
            client.deleteDraft({ params, fetchOptions: { signal } }),
            [204],
            signal,
          );
    },
  );
  return {
    write$,
    review$,
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.workspaceApproval.selection$
    approval$: computed((get) => {
      return get(pending$);
    }),
  };
}
