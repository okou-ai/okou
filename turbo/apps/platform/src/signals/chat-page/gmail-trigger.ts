import type { GmailAutomationEventConfig } from "@okouai/api-contracts/contracts/workflows";
import { command, computed, state, type State } from "ccstate";
import { workflowAutomationsContract } from "@okouai/api-contracts/client/workflows";
import { gmailTriggerId } from "@okouai/api-contracts/validators/gmail-trigger";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authorizeGmail$,
  gmailOAuth$,
  type GmailSelection,
} from "../workflows-page/gmail-trigger.ts";
interface GmailTriggerDescriptor {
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

function createTriggerReview(
  card: GmailTriggerDescriptor,
  sent$: State<boolean>,
  reload$: State<number>,
) {
  return computed(async (get) => {
    if (get(sent$)) {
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

export function createGmailTriggerSignals(card: GmailTriggerDescriptor) {
  const { threadId, sourceEventId, originalUrl: sourceUrl } = card;
  const params = { threadId, sourceEventId };
  const id = gmailTriggerId(threadId, sourceEventId);
  const busy$ = state(false);
  const selectedId$ = state<string | null>(null);
  const created$ = state<GmailTriggerSummary | null>(null);
  const sent$ = state(false);
  const reload$ = state(0);
  const review$ = createTriggerReview(card, sent$, reload$);
  const submit$ = command(
    async (
      { get, set },
      selection: GmailSelection | undefined,
      signal: AbortSignal,
    ) => {
      if (get(busy$) || get(sent$)) {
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
          if (!choice?.gmailConnectionId) {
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
        // Only the API commits the continuation with the verified watch receipt.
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
    submit$,
    retry$,
  };
}

export type GmailTriggerSignals = ReturnType<typeof createGmailTriggerSignals>;
