import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import {
  gmailAttachmentInputId,
  type GmailAttachmentRequest,
} from "@okouai/api-contracts/validators/gmail-attachments";
import { command, computed, state } from "ccstate";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import type { CardInputReceipts } from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";

export interface GmailAttachmentDescriptor extends GmailAttachmentRequest {
  readonly threadId: string;
  readonly sourceEventId: string;
}

type Status = "ready" | "submitted" | "closed";

function createGmailAttachmentRequest(
  { threadId, sourceEventId, originalUrl }: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  const id = gmailAttachmentInputId(threadId, sourceEventId);
  const receipt$ = computed((get) => {
    return get(receipts$).get(id);
  });
  const params = { threadId, sourceEventId };
  const gmail = connectors.target({ kind: "builtin", connectorSlug: "gmail" });
  const mcp = connectors.target({
    kind: "builtin",
    connectorSlug: "google-gmail-mcp",
  });
  const reload$ = state(0);
  const refreshAccess$ = command(({ set }) => {
    set(reload$, (version) => {
      return version + 1;
    });
  });
  // Check account metadata only. Transfers require a click.
  const access$ = computed(async (get) => {
    if (get(receipt$)) {
      return { kind: "submitted" } as const;
    }
    get(reload$);
    get(gmail.reload$);
    get(mcp.reload$);
    const response = await accept(
      get(apiClient$)(webFilesContract).gmailAttachmentAccess({
        params,
        fetchOptions: { cache: "no-store" },
      }),
      [200, 404, 409],
      undefined,
      { showErrorToast: false },
    );
    if (
      response.status !== 200 ||
      (response.body.kind !== "ready" && response.body.kind !== "submitted")
    ) {
      return { kind: "unavailable" } as const;
    }
    return response.body;
  });

  const submit$ = command(({ get }, signal: AbortSignal) => {
    signal.throwIfAborted();
    return accept(
      get(apiClient$)(webFilesContract).continueWithGmailAttachments({
        params,
        body: {
          decision: "allow_once",
          sourceUrl: originalUrl,
        },
        fetchOptions: { signal },
      }),
      [201, 404, 409],
      signal,
      { showErrorToast: false },
    );
  });

  return {
    receipt$,
    access$,
    submit$,
    refreshAccess$,
  };
}

function createGmailAttachmentSignals(
  descriptor: GmailAttachmentDescriptor,
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  const { sender, filenames } = descriptor;
  const { receipt$, access$, submit$, refreshAccess$ } =
    createGmailAttachmentRequest(descriptor, receipts$, connectors);
  const localStatus$ = state<Status>("ready");
  const status$ = computed((get): Status => {
    const receipt = get(receipt$);
    if (receipt) {
      return receipt === "sent" ? "submitted" : "closed";
    }
    return get(localStatus$);
  });

  const cancel$ = command(({ get, set }) => {
    if (get(status$) === "ready") {
      set(localStatus$, "closed");
    }
  });

  const continue$ = command(
    async ({ get, set }, retryCheck: boolean, signal: AbortSignal) => {
      if (retryCheck) {
        set(refreshAccess$);
      }
      const check = get(access$);
      const access = await check;
      signal.throwIfAborted();
      if (check !== get(access$)) {
        return "cancelled";
      }
      if (access.kind === "submitted" || get(receipt$)) {
        return "submitted";
      }
      if (access.kind === "unavailable") {
        return "unavailable";
      }
      const result = await set(submit$, signal);
      signal.throwIfAborted();
      return result.status === 201 ? "submitted" : "unavailable";
    },
  );

  const approve$ = command(
    async ({ get, set }, retryCheck: boolean, signal: AbortSignal) => {
      if (get(status$) !== "ready") {
        return;
      }
      signal.throwIfAborted();
      const outcome = await set(continue$, retryCheck, signal);
      signal.throwIfAborted();
      if (outcome === "submitted") {
        set(localStatus$, "submitted");
      } else {
        set(refreshAccess$);
      }
      return outcome;
    },
  );
  return {
    sender,
    filenames,
    status$,
    access$,
    cancel$,
    approve$,
  };
}

export type GmailAttachmentSignals = ReturnType<
  typeof createGmailAttachmentSignals
>;

export function createGmailAttachmentRegistry(
  receipts$: CardInputReceipts,
  connectors: ThreadConnectorSignals,
) {
  return createCardSignalsRegistry<
    GmailAttachmentDescriptor,
    GmailAttachmentSignals
  >(
    (descriptor) => {
      return descriptor.sourceEventId + "/" + descriptor.originalUrl;
    },
    (descriptor) => {
      return createGmailAttachmentSignals(descriptor, receipts$, connectors);
    },
  );
}
