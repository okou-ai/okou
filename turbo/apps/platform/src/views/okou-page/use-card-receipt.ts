import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  noCardReceipt$,
  type CardReceipt,
  type ChatActionCallback,
} from "../../signals/chat-page/action-callback.ts";

export function useCardReceipt(
  callback: ChatActionCallback,
  hasSuccessLabel = false,
) {
  const status = useGet(callback.receipt?.status$ ?? noCardReceipt$);
  return useCardReceiptLabel(
    hasSuccessLabel && status === "sent" ? null : status,
  );
}

export function useCardReceiptLabel(status: CardReceipt | null) {
  const { t } = useTranslation();
  switch (status) {
    case "rejected": {
      return t(($) => {
        return $.chat.actions.followupRejected;
      });
    }
    case "revoked": {
      return t(($) => {
        return $.chat.actions.followupRevoked;
      });
    }
    case "sent": {
      return t(($) => {
        return $.chat.actions.followupSent;
      });
    }
    case null: {
      return null;
    }
  }
}
