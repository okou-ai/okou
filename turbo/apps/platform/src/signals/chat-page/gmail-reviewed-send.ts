import { command, computed, state, type State } from "ccstate";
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
  { status: 200 | 204 | 400 | 401 | 403 | 404 | 409 }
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
  // The original command owns every round, including the HTTP request made
  // after a choice. A click only consumes its own outstanding challenge.
  const submit$ = command(
    async (
      { get, set },
      operation: ReviewOperation,
      signal: AbortSignal,
    ): Promise<ReviewResult> => {
      const client = get(apiClient$)(mailContract);
      const submit =
        operation.action === "read"
          ? client.readReviewedDraft
          : operation.action === "trash"
            ? client.trashReviewedDraft
            : client.sendReviewedDraft;
      let answer: ReviewedSend["answer"];
      while (true) {
        signal.throwIfAborted();
        const response = await accept(
          submit({
            params: { mailDraftId },
            body: { messageId: operation.draft.gmailMessageId, answer },
            fetchOptions: { signal },
          }),
          [200, 202, 204, 400, 401, 403, 404, 409, 429],
          signal,
        );
        signal.throwIfAborted();
        if (
          response.status === 200 &&
          (response.body.mailDraftId !== mailDraftId ||
            response.body.mailDraft.provider !== "gmail" ||
            (operation.action === "read" &&
              (response.body.mailDraft.gmailReview !== "ready" ||
                !response.body.mailDraft.detailAvailable)) ||
            (operation.action === "trash" &&
              response.body.mailDraft.gmailReview !== "trashed"))
        ) {
          throw new Error("Unconfirmed Gmail operation");
        }
        if (response.status !== 202) {
          return response;
        }
        const approval = response.body;
        const choice = createDeferredPromise<string>(signal);
        set(pending$, {
          approval,
          workspaceApproval: createWorkspaceApproval(approval.payload),
          draft: operation.draft,
          choose(value) {
            if (
              get(active$) === operation &&
              get(pending$)?.approval.requestId === approval.requestId &&
              !choice.settled()
            ) {
              set(pending$, null);
              choice.resolve(value);
            }
            return Promise.resolve();
          },
        });
        answer = {
          requestId: approval.requestId,
          choice: await choice.promise,
        };
      }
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
      // A confirmed provider update can finish a pending challenge. Retire
      // its listener and the losing request together, without replaying it.
      const result = await Promise.race([
        set(submit$, operation, signal),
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
        result.status !== 200 ||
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
        // Only Trash exposes a stale-review code. Match the complete rejection
        // here so other BAD_REQUESTs (including verification failures) propagate.
        if (
          action === "send" &&
          result.status === 400 &&
          result.body.error.code === "BAD_REQUEST" &&
          result.body.error.message ===
            "This review expired or the message changed. Refresh it before continuing."
        ) {
          return { status: "stale" as const };
        }
        return result.status === 204 ? { status: "declined" as const } : result;
      }
      signal.throwIfAborted();
      return action === "send"
        ? await accept(
            client.sendDraft({ params, fetchOptions: { signal } }),
            [200, 400, 401, 403, 404, 409, 429],
            signal,
          )
        : await accept(
            client.deleteDraft({ params, fetchOptions: { signal } }),
            [204, 401, 403, 404, 409],
            signal,
          );
    },
  );
  return {
    write$,
    review$,
    approval$: computed((get) => {
      return get(pending$);
    }),
  };
}
