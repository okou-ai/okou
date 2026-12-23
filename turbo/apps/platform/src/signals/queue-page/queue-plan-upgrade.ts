import { command, computed, state } from "ccstate";

import { pageSignal$ } from "../page-signal.ts";
import { currentUserInfo$ } from "../auth.ts";
import { recordBillingEntry$ } from "../billing-attribution.ts";
import {
  orgMembers$,
  orgPendingInvitations$,
  refreshOrgMembers$,
} from "../external/org-members.ts";
import {
  billingStatusAsync$,
  closeUsagePackSubscriptionChangePreview$,
  confirmUsagePackSubscriptionChange$,
  previewUsagePackSubscriptionChange$,
  reloadBillingStatus$,
  reloadUsagePackManagement$,
  startUsagePackCheckout$,
  usagePackManagementAsync$,
} from "../okou-page/billing.ts";
import { openSettingsBillingPlansDialog$ } from "../okou-page/settings/settings-dialog.ts";
import { usagePackSubscriptionChangePreview$ } from "../okou-page/settings/usage-pack-pricing-state.ts";
import { closeQueuePanel$ } from "./queue-panel-state.ts";

const internalReviewOpen$ = state(false);

export const queuePlanUpgradePreview$ = computed((get) => {
  return get(internalReviewOpen$)
    ? get(usagePackSubscriptionChangePreview$)
    : null;
});

export const closeQueuePlanUpgradeReview$ = command(({ set }) => {
  set(internalReviewOpen$, false);
  set(closeUsagePackSubscriptionChangePreview$);
});

export const confirmQueuePlanUpgrade$ = command(
  async ({ set }, signal: AbortSignal) => {
    await set(confirmUsagePackSubscriptionChange$, signal);
    signal.throwIfAborted();
    set(internalReviewOpen$, false);
  },
);

export const startQueuePlanUpgrade$ = command(
  async ({ get, set }, newTab: boolean, signal: AbortSignal) => {
    set(reloadBillingStatus$);
    const billing = await get(billingStatusAsync$);
    signal.throwIfAborted();

    if (billing.tier === "limited-free-1") {
      set(refreshOrgMembers$);
      const [user, members, invitations] = await Promise.all([
        get(currentUserInfo$),
        get(orgMembers$),
        get(orgPendingInvitations$),
      ]);
      signal.throwIfAborted();
      if (
        !user ||
        !members.some((member) => {
          return member.userId === user.id;
        })
      ) {
        throw new Error(
          "Organization members changed; refresh billing and try again",
        );
      }
      set(recordBillingEntry$, "queue_upgrade");
      await set(
        startUsagePackCheckout$,
        {
          tier: "pro",
          memberUsagePacks: [
            ...members.map((member) => {
              return {
                memberId: member.userId,
                usagePackUsd:
                  member.userId === user.id ? (20 as const) : (0 as const),
              };
            }),
            ...invitations.map((invitation) => {
              return {
                memberId: invitation.id,
                usagePackUsd: 0 as const,
              };
            }),
          ],
        },
        newTab,
        signal,
      );
      signal.throwIfAborted();
      set(closeQueuePanel$);
      return;
    }

    if (billing.tier !== "pro") {
      throw new Error(
        "Workspace billing changed; refresh billing and try again",
      );
    }
    set(reloadUsagePackManagement$);
    const management = await get(usagePackManagementAsync$);
    signal.throwIfAborted();
    if (!management) {
      // Legacy subscriptions require an explicit conversion, never a default package.
      set(closeQueuePanel$);
      // Settings belongs to the underlying page after Queue closes.
      return set(
        openSettingsBillingPlansDialog$,
        "queue_upgrade",
        get(pageSignal$),
      );
    }
    if (management.tier !== "pro") {
      throw new Error(
        "Workspace billing changed; refresh billing and try again",
      );
    }
    set(recordBillingEntry$, "queue_upgrade");
    const preview = await set(
      previewUsagePackSubscriptionChange$,
      {
        targetTier: "team",
        memberUsagePacks: management.allocations.map((allocation) => {
          return {
            memberId: allocation.memberId,
            usagePackUsd: allocation.usagePackUsd,
          };
        }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (preview) {
      set(internalReviewOpen$, true);
      set(closeQueuePanel$);
    }
  },
);
