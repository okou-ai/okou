import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import type { GmailAutomationEventConfig } from "@okouai/api-contracts/contracts/workflows";
import { command, computed, state, type State } from "ccstate";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import { gmailTriggerId } from "@okouai/api-contracts/validators/gmail-trigger";
import { accept } from "../../lib/accept.ts";
import { workflowAsSkills$ } from "../external/feature-switch.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authorizeGmail$,
  gmailOAuth$,
  type GmailSelection,
} from "../workflows-page/gmail-trigger.ts";
import {
  createCardReceipt,
  runChatActionCallback$,
  type CardInputReceipts,
} from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailTriggerDescriptor {
  readonly threadId: string;
  readonly sourceEventId: string;
  readonly originalUrl: string;
}

export interface GmailTriggerSummary {
  readonly workflowName: string;
  readonly workflowDescription?: string;
  readonly eventConfig: GmailAutomationEventConfig;
  readonly mailbox?: string;
}

function followupMessage(
  prompt: string,
  id: string,
  sourceEventId: string,
  asSkills: boolean,
): UserMessageInputDocument {
  return {
    version: 1,
    parts: [
      { type: "text", text: prompt },
      {
        type: "additional_info",
        text: `Gmail trigger ${id} was created for assistant message ${sourceEventId}. Verify with okou ${asSkills ? "skill" : "workflow"} automation show ${id}. Do not create another trigger.`,
      },
    ],
  };
}

interface RegisteredTrigger extends GmailTriggerDescriptor {
  readonly id: string;
  readonly initiallyComplete: boolean;
}

function createTriggerReview(
  card: RegisteredTrigger,
  sent$: State<boolean>,
  reload$: State<number>,
) {
  return computed(async (get) => {
    // A receipt in history needs no preview. A receipt arriving later must
    // retire the controls without invalidating an already visible proposal.
    if (card.initiallyComplete || get(sent$)) {
      return null;
    }
    get(reload$);
    const result = await accept(
      get(apiClient$)(workflowAutomationsContract).reviewGmailTrigger({
        params: { threadId: card.threadId, sourceEventId: card.sourceEventId },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 403, 404],
      undefined,
      { showErrorToast: false },
    );
    if (result.status !== 200 || result.body.sourceUrl !== card.originalUrl) {
      return null;
    }
    const { mailboxes, created } = result.body;
    const connect =
      !created &&
      (!mailboxes.length ||
        mailboxes.some((item) => {
          return item.action !== "use";
        }));
    return { ...result.body, oauth: connect ? await get(gmailOAuth$) : null };
  });
}

function createGmailTriggerSignals(
  card: RegisteredTrigger,
  receipts$: CardInputReceipts,
) {
  const { threadId, sourceEventId, originalUrl: sourceUrl, id } = card;
  const params = { threadId, sourceEventId };
  const receipt = createCardReceipt(threadId, id, receipts$);
  const busy$ = state(false);
  const selectedId$ = state<string | null>(null);
  const created$ = state<GmailTriggerSummary | null>(null);
  const sent$ = state(false);
  const reload$ = state(0);
  const review$ = createTriggerReview(card, sent$, reload$);
  // A callback can fail after the watch was installed. Retry just the input,
  // using the same receipt even across a reload or a second browser.
  const submit$ = command(
    async (
      { get, set },
      selection: GmailSelection | undefined,
      prompt: string,
      signal: AbortSignal,
    ) => {
      if (get(busy$) || get(sent$) || get(receipt.status$)) {
        return;
      }
      set(busy$, true);
      const submit = async () => {
        const review = await get(review$);
        signal.throwIfAborted();
        if (!review) {
          set(reload$, get(reload$) + 1);
          return;
        }
        const { workflowName, workflowDescription, eventConfig } = review;
        let mailbox = review.mailbox;
        if (!review.created && !get(created$)) {
          if (!selection) {
            return;
          }
          const choice = await set(authorizeGmail$, selection, signal);
          signal.throwIfAborted();
          if (!choice?.gmailConnectionId || get(receipt.status$)) {
            return;
          }
          const result = await accept(
            get(apiClient$)(workflowAutomationsContract).confirmGmailTrigger({
              params,
              body: {
                sourceUrl,
                gmailConnectionId: choice.gmailConnectionId,
                gmailSourceId: choice.gmailSourceId,
              },
              fetchOptions: { signal },
            }),
            [201, 400, 403, 404, 409],
            signal,
            { showErrorToast: false },
          );
          signal.throwIfAborted();
          if (result.status !== 201) {
            set(reload$, get(reload$) + 1);
            return result.body.error.code;
          }
          if (result.body.id !== id) {
            throw new Error("Unexpected Gmail trigger receipt");
          }
          // A concurrent confirmation may already have installed the watch.
          mailbox = result.body.mailbox ?? mailbox;
        }
        set(
          created$,
          get(created$) ?? {
            workflowName,
            workflowDescription,
            eventConfig,
            mailbox,
          },
        );
        if (get(receipt.status$)) {
          return;
        }
        await set(
          runChatActionCallback$,
          {
            threadId,
            callbackPrompt: prompt,
            callbackIds: { clientEventId: id, chatThreadSortEventId: id },
            userMessage: followupMessage(
              prompt,
              id,
              sourceEventId,
              get(workflowAsSkills$),
            ),
          },
          signal,
        );
        signal.throwIfAborted();
        set(sent$, true);
        return undefined;
      };
      return await submit().finally(() => {
        set(busy$, false);
      });
    },
  );
  const retry$ = command(({ get, set }) => {
    set(reload$, get(reload$) + 1);
  });
  return {
    initiallyComplete: card.initiallyComplete,
    review$,
    busy$: computed((get) => {
      return get(busy$);
    }),
    selectedId$: computed((get) => {
      return get(selectedId$);
    }),
    selectMailbox$: command(({ set }, id: string) => {
      set(selectedId$, id);
    }),
    created$: computed((get) => {
      return get(created$);
    }),
    sent$: computed((get) => {
      return get(sent$);
    }),
    receipt$: receipt.status$,
    submit$,
    retry$,
  };
}

export type GmailTriggerSignals = ReturnType<typeof createGmailTriggerSignals>;
export function createGmailTriggerRegistry(receipts$: CardInputReceipts) {
  const cards = createCardSignalsRegistry<
    RegisteredTrigger,
    GmailTriggerSignals
  >(
    (card) => {
      return card.sourceEventId + "/" + card.originalUrl;
    },
    (card) => {
      return createGmailTriggerSignals(card, receipts$);
    },
  );
  const register$ = command(({ get, set }, card: GmailTriggerDescriptor) => {
    const id = gmailTriggerId(card.threadId, card.sourceEventId);
    return set(cards.register$, {
      ...card,
      id,
      initiallyComplete: get(receipts$).has(id),
    });
  });
  return { register$ };
}
