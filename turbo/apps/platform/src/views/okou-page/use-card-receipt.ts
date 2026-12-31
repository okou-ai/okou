import { useTranslation } from "react-i18next";
import type { CardReceipt } from "../../signals/chat-page/action-callback.ts";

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
