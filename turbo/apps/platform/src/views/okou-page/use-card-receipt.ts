import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  noCardReceipt$,
  type ChatActionCallback,
} from "../../signals/chat-page/action-callback.ts";

export function useCardReceipt(callback: ChatActionCallback) {
  const { t } = useTranslation();
  const status = useGet(callback.receipt?.status$ ?? noCardReceipt$);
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
