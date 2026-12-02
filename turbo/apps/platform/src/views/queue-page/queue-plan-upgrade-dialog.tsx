import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import {
  closeQueuePlanUpgradeReview$,
  confirmQueuePlanUpgrade$,
  queuePlanUpgradePreview$,
} from "../../signals/queue-page/queue-plan-upgrade.ts";
import { PurchaseConfirmDialogShell } from "../okou-page/components/org-manage/purchase-confirm-dialog-shell.tsx";
import { SubscriptionPurchaseSummary } from "../okou-page/components/org-manage/subscription-purchase-confirm-dialog.tsx";

export function QueuePlanUpgradeDialog() {
  const { t } = useTranslation();
  const preview = useGet(queuePlanUpgradePreview$);
  if (!preview) {
    return null;
  }
  const planName = t(($) => {
    return $.billing.plans.team.name;
  });
  const title = t(
    ($) => {
      return $.billing.plans.upgradeTo;
    },
    { plan: planName },
  );
  return (
    <PurchaseConfirmDialogShell
      close$={closeQueuePlanUpgradeReview$}
      confirm$={confirmQueuePlanUpgrade$}
      title={title}
      description={t(($) => {
        return $.queue.upgrade.features.keepUsagePacks;
      })}
      errorMessage={t(($) => {
        return $.billing.plans.usagePacks.planChangeError;
      })}
      confirmLabel={title}
    >
      <SubscriptionPurchaseSummary preview={preview} planName={planName} />
    </PurchaseConfirmDialogShell>
  );
}
