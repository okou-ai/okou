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

// Avoid probing historical chat cards. The API enforces the actual schedule.
const CHECK_WINDOW_MS = 24 * 60 * 60 * 1000;
function pendingSentMessage(draft: MailDraft | null) {
  if (
    draft?.provider !== "gmail" ||
    draft.status !== "sent" ||
    draft.bounces?.length ||
    draft.accessStatus === "reconnect"
  ) {
    return null;
  }
  if (!draft.sentAt || Date.parse(draft.sentAt) + CHECK_WINDOW_MS <= now()) {
    return null;
  }
  return draft.sentGmailMessageId;
}

const gmail$ = connectorCatalogItemBySlug("gmail");

// The card and panel share this optional grant check. Sending, draft loading
// and the background checks do not depend on this request or its outcome.
export function createGmailBounceAccess(
  mailDraftId: string,
  draft$: Computed<Promise<MailDraft | null>>,
  limitReads: LimitFunction,
) {
  const params = { mailDraftId };
  const dismissed$ = state(false);
  const offer$ = computed(async (get) => {
    if (get(dismissed$)) {
      return null;
    }
    const sentMessageId = pendingSentMessage(await get(draft$));
    if (!sentMessageId) {
      return null;
    }
    if (
      !(await get(featureSwitches$))[FeatureSwitchKey.GoogleOAuthRemediation]
    ) {
      return null;
    }
    const client = get(apiClient$)(mailContract);
    const response = await limitReads(async () => {
      return await accept(
        client.gmailBounceAccess({
          params,
          body: { sentMessageId },
          fetchOptions: { cache: "no-store" },
        }),
        [200, 404],
        undefined,
        { showErrorToast: false },
      );
    });
    if (response.status !== 200 || response.body.kind !== "connect") {
      return null;
    }
    const gmail = await get(gmail$);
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
  const confirm$ = command(
    async (
      { get },
      sentMessageId: string,
      authorizedConnectionId: string,
      signal: AbortSignal,
    ) => {
      return await accept(
        get(apiClient$)(mailContract).gmailBounceAccess({
          params,
          body: { sentMessageId, authorizedConnectionId },
          fetchOptions: { signal, cache: "no-store" },
        }),
        [200, 404],
        signal,
      );
    },
  );
  const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
    const current = get(offer$);
    const offer = await current;
    signal.throwIfAborted();
    if (!offer || get(offer$) !== current) {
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
    const verified = await set(
      confirm$,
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
    set(dismissed$, true);
    toast.success(
      i18n.t(($) => {
        return $.chat.mail.bounceAccess.enabled;
      }),
    );
  });
  const dismiss$ = command(({ set }) => {
    set(dismissed$, true);
  });
  return { offer$, connect$, dismiss$ };
}
