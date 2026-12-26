import { now } from "../../lib/time.ts";
import { command, computed, state, type Computed } from "ccstate";
import type { LimitFunction } from "p-limit";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { mailContract } from "@okouai/api-contracts/client/mail";
import type { MailDraft } from "@okouai/api-contracts/contracts/mail";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";

export function everyRecipientBounced(draft: MailDraft): boolean {
  if (!draft.bounces?.length) {
    return false;
  }
  const bounced = new Set(
    draft.bounces.map((bounce) => {
      return bounce.recipient.toLowerCase();
    }),
  );
  return [...draft.to, ...draft.cc, ...draft.bcc].every((recipient) => {
    return bounced.has(recipient.toLowerCase());
  });
}

// Avoid probing historical chat cards. The API enforces the actual schedule.
const CHECK_WINDOW_MS = 24 * 60 * 60 * 1000;
function pendingSentMessage(draft: MailDraft | null) {
  if (
    draft?.provider !== "gmail" ||
    draft.status !== "sent" ||
    draft.accessStatus === "reconnect"
  ) {
    return null;
  }
  if (!draft.sentAt || Date.parse(draft.sentAt) + CHECK_WINDOW_MS <= now()) {
    return null;
  }
  // A preview awaiting read approval has no recipient list. Let the API
  // decide from the pending check without requesting access to the message.
  if (draft.detailAvailable && everyRecipientBounced(draft)) {
    return null;
  }
  return draft.sentGmailMessageId;
}

const gmail$ = connectorCatalogItemBySlug("gmail");

const confirmBounceAccess$ = command(
  async (
    { get },
    mailDraftId: string,
    sentMessageId: string,
    authorizedConnectionId: string,
    signal: AbortSignal,
  ) => {
    return await accept(
      get(apiClient$)(mailContract).gmailBounceAccess({
        params: { mailDraftId },
        body: { sentMessageId, authorizedConnectionId },
        fetchOptions: { signal, cache: "no-store" },
      }),
      [200, 404],
      signal,
    );
  },
);

export function createGmailBounceAccess(
  mailDraftId: string,
  draft$: Computed<Promise<MailDraft | null>>,
  reloadVersion$: Computed<number>,
  limitReads: LimitFunction,
) {
  // A later mailbox change can revoke a grant during the check window.
  const confirmedVersion$ = state<number | null>(null);
  const checkAccess$ = command(async ({ get }, signal: AbortSignal) => {
    const sentMessageId = pendingSentMessage(await get(draft$));
    signal.throwIfAborted();
    if (!sentMessageId) {
      return null;
    }
    if (
      !(await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation]
    ) {
      return null;
    }
    const client = get(apiClient$)(mailContract);
    const response = await limitReads(() => {
      signal.throwIfAborted();
      return accept(
        client.gmailBounceAccess({
          params: { mailDraftId },
          body: { sentMessageId },
          fetchOptions: { cache: "no-store", signal },
        }),
        [200, 404],
        signal,
        { showErrorToast: false },
      );
    });
    signal.throwIfAborted();
    if (response.status !== 200 || response.body.kind !== "connect") {
      return null;
    }
    const gmail = await get(gmail$);
    signal.throwIfAborted();
    const method =
      gmail &&
      getOnlyAvailableBuiltinConnectorStatusBrowserAuthMethodDetail(gmail);
    if (!method || method.id !== "oauth" || method.grantKind !== "auth-code") {
      return null;
    }
    return {
      sentMessageId,
      email: response.body.email,
      method,
      options: {
        connectorIcon: gmail.icon,
        connectorLabel: gmail.label,
        account: response.body.account,
      },
    };
  });
  const currentOffer$ =
    state<Awaited<ReturnType<typeof checkAccess$.write>>>(null);
  const offer$ = computed((get) => {
    return get(confirmedVersion$) === get(reloadVersion$)
      ? null
      : get(currentOffer$);
  });
  const load$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(confirmedVersion$) === get(reloadVersion$)) {
      return;
    }
    const result = await set(checkAccess$, signal);
    signal.throwIfAborted();
    set(currentOffer$, result);
  });
  const clear$ = command(({ set }) => {
    set(currentOffer$, null);
  });
  const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
    const offer = get(offer$);
    signal.throwIfAborted();
    if (!offer) {
      return;
    }
    const result = await set(
      connectBuiltinConnectorOAuthAuthCode$,
      {
        connectorSlug: "gmail",
        method: offer.method,
        options: offer.options,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result) {
      return;
    }
    const { connectionId, attemptSignal } = result;
    attemptSignal.throwIfAborted();
    // A connector notification can arrive before OAuth completes. Only the
    // server can confirm this grant belongs to the original sending account.
    const version = get(reloadVersion$);
    const verified = await set(
      confirmBounceAccess$,
      mailDraftId,
      offer.sentMessageId,
      connectionId,
      attemptSignal,
    );
    signal.throwIfAborted();
    attemptSignal.throwIfAborted();
    if (verified.status !== 200 || verified.body.kind !== "ready") {
      toast.error(
        i18n.t(
          ($) => {
            return $.chat.mail.bounceAccess.unconfirmed;
          },
          {
            email: offer.email,
          },
        ),
      );
      return;
    }
    set(confirmedVersion$, version);
    toast.success(
      i18n.t(($) => {
        return $.chat.mail.bounceAccess.enabled;
      }),
    );
  });
  return { offer$, connect$, load$, clear$ };
}
