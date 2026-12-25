import {
  attributeBillingReturnUrl,
  billingCheckoutAttribution$,
  recordBillingEntry$,
  type BillingUpgradeEntry,
  type BillingCheckoutAttribution,
} from "../../billing-attribution.ts";
import { captureBillingFunnelEvent } from "../../../lib/posthog.ts";
import {
  beginBillingUpgrade$,
  finishBillingUpgrade$,
  markBillingCheckoutStarted$,
  markBillingPurchaseCompleted$,
} from "../../billing-feedback-flow.ts";
import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { onRef, resetSignal } from "../../utils.ts";
import { readImageDimensions } from "../../../lib/read-image-dimensions.ts";
import {
  orgContract,
  orgDeleteContract,
  orgLeaveContract,
} from "@okouai/api-contracts/client/org-routes";
import { orgLogoContract } from "@okouai/api-contracts/client/org-logo";
import {
  orgInviteContract,
  orgMembersContract,
  orgMembershipRequestsContract,
} from "@okouai/api-contracts/client/org-member-routes";
import type {
  OrgInvitationPurchasePreviewResponse,
  OrgRole,
} from "@okouai/api-contracts/contracts/org-members";
import type { UsagePackMigrationConfiguration } from "@okouai/api-contracts/contracts/billing";
import {
  setMemberUsageSelections$,
  type MemberUsageSelection,
} from "./usage-pack-pricing-state.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { isOrgAdmin$, org$, refreshOrg$ } from "../../org.ts";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { invalidateRemoteDeviceDirectory$ } from "../../remote-devices.ts";
import { reverify$ } from "../../reverification.ts";
import { orgPlanCapabilities$ } from "../org-plan-capabilities.ts";
import { apiClient$ } from "../../api-client.ts";
import { readClerkToken } from "../../clerk-token.ts";
import { clerk$, resolveAppAuthUrl } from "../../auth.ts";
import { refreshOrgMembers$ } from "../../external/org-members.ts";
import { accept } from "../../../lib/accept.ts";
import { i18n } from "../../../i18n/index.ts";
import {
  paymentActionRedirectUrl,
  reloadBillingStatus$,
  reloadUsagePackManagement$,
  memberUsagePackOptionsAsync$,
  usagePackManagementAsync$,
} from "../billing.ts";

const internalBillingScrollTarget$ = state<"buy-credits" | null>(null);

export const requestBuyCreditsScroll$ = command(({ set }) => {
  set(internalBillingScrollTarget$, "buy-credits");
});

export const clearBillingScrollTarget$ = command(({ set }) => {
  set(internalBillingScrollTarget$, null);
});

const scrollToBuyCreditsIfRequested$ = command(
  ({ get, set }, element: HTMLDivElement) => {
    if (get(internalBillingScrollTarget$) !== "buy-credits") {
      return;
    }
    element.scrollIntoView({ block: "start", behavior: "smooth" });
    set(clearBillingScrollTarget$);
  },
);

export const buyCreditsScrollRef$ = onRef(
  command(({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
    if (get(internalBillingScrollTarget$) !== "buy-credits") {
      return;
    }
    animationFrame(
      () => {
        set(scrollToBuyCreditsIfRequested$, element);
      },
      { signal },
    );
  }),
);

// ---------------------------------------------------------------------------
// Workspace profile
// ---------------------------------------------------------------------------

const internalProfileName$ = state("");

export const profileName$ = computed((get) => {
  return get(internalProfileName$);
});

export const setProfileName$ = command(({ set }, value: string) => {
  set(internalProfileName$, value);
});

const internalPendingLogoFile$ = state<File | null>(null);

export const pendingLogoFile$ = computed((get) => {
  return get(internalPendingLogoFile$);
});

const internalPendingLogoPreview$ = state<string | null>(null);

export const pendingLogoPreview$ = computed((get) => {
  return get(internalPendingLogoPreview$);
});

const MIN_LOGO_DIMENSION = 100;
const MAX_LOGO_DIMENSION = 4096;
function validateLogoDimensions(
  dimensions: { width: number; height: number } | null,
): string | null {
  if (!dimensions) {
    return i18n.t(($) => {
      return $.settings.workspace.validation.imageUnreadable;
    });
  }
  const { width, height } = dimensions;
  if (width < MIN_LOGO_DIMENSION || height < MIN_LOGO_DIMENSION) {
    return i18n.t(
      ($) => {
        return $.settings.workspace.validation.logoTooSmall;
      },
      { width, height, minimum: MIN_LOGO_DIMENSION },
    );
  }
  if (width > MAX_LOGO_DIMENSION || height > MAX_LOGO_DIMENSION) {
    return i18n.t(
      ($) => {
        return $.settings.workspace.validation.logoTooLarge;
      },
      { width, height, maximum: MAX_LOGO_DIMENSION },
    );
  }
  return null;
}

// Leave the current valid preview visible while a replacement decodes.
const resetLogoSelection$ = resetSignal();
const resetLogoPreview$ = resetSignal();
export const selectPendingOrgLogo$ = command(
  async ({ set }, file: File, parent: AbortSignal) => {
    const signal = set(resetLogoSelection$, parent);
    const dimensions = await readImageDimensions(file, signal);
    signal.throwIfAborted();
    const error = validateLogoDimensions(dimensions);
    if (error) {
      toast.error(error);
      return;
    }
    const preview = URL.createObjectURL(file);
    const lifetime = set(resetLogoPreview$, parent);
    lifetime.addEventListener(
      "abort",
      () => {
        URL.revokeObjectURL(preview);
      },
      { once: true },
    );
    set(internalPendingLogoFile$, file);
    set(internalPendingLogoPreview$, preview);
  },
);

const releaseLogoPreview$ = command(({ set }) => {
  set(resetLogoPreview$);
  set(internalPendingLogoFile$, null);
  set(internalPendingLogoPreview$, null);
});
export const clearPendingLogo$ = command(({ set }) => {
  set(resetLogoSelection$);
  set(releaseLogoPreview$);
});

export const discardProfileChanges$ = command(({ set }, orgName: string) => {
  set(internalProfileName$, orgName);
  set(clearPendingLogo$);
});

export const initProfileName$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const org = await get(org$);
    signal.throwIfAborted();
    set(internalProfileName$, org?.name ?? "");
    set(clearPendingLogo$);
  },
);

// ---------------------------------------------------------------------------
// Workspace danger zone
// ---------------------------------------------------------------------------

/**
 * Literal the user must type to confirm workspace deletion. It is deliberately
 * untranslated so the same token works in every locale.
 */
export const WORKSPACE_DELETE_CONFIRMATION = "confirm";

const internalDeleteConfirm$ = state("");

export const deleteConfirm$ = computed((get) => {
  return get(internalDeleteConfirm$);
});

export const setDeleteConfirm$ = command(({ set }, value: string) => {
  set(internalDeleteConfirm$, value);
});

export const resetDeleteConfirm$ = command(({ set }) => {
  set(internalDeleteConfirm$, "");
});

// ---------------------------------------------------------------------------
// Billing sub-page
// ---------------------------------------------------------------------------

type BillingSubPage = "plans" | "migration-pro" | "migration-team" | null;

const internalBillingSubPage$ = state<BillingSubPage>(null);

export const billingSubPage$ = computed((get) => {
  return get(internalBillingSubPage$) !== null;
});

export const billingMigrationSubPage$ = computed((get) => {
  return get(internalBillingSubPage$)?.startsWith("migration-") ?? false;
});

export const billingMigrationTargetTier$ = computed((get) => {
  const subPage = get(internalBillingSubPage$);
  return subPage === "migration-pro"
    ? "pro"
    : subPage === "migration-team"
      ? "team"
      : null;
});

/**
 * True while the plans sub-page is a standalone upgrade flow launched from
 * outside Settings: the sidebar upgrade card, a chat upgrade action, or a
 * `?billingView=plans` deep link. Such a flow owns the whole Settings surface,
 * so dismissing it returns to the screen that launched it instead of leaving
 * the billing tab open underneath.
 */
const internalBillingPlansStandalone$ = state(false);

export const billingPlansStandalone$ = computed((get) => {
  return get(internalBillingPlansStandalone$);
});

export const setBillingPlansStandalone$ = command(({ set }, value: boolean) => {
  set(internalBillingPlansStandalone$, value);
});

export const setBillingSubPage$ = command(
  ({ set }, value: boolean, entry?: BillingUpgradeEntry) => {
    if (value) {
      if (!entry) {
        throw new Error("Billing plans have no entry attribution");
      }
      set(beginBillingUpgrade$, entry);
    } else {
      set(finishBillingUpgrade$);
    }
    set(internalBillingSubPage$, value ? "plans" : null);
    if (!value) {
      // Leaving the plans sub-page ends the standalone upgrade flow it belonged to.
      set(internalBillingPlansStandalone$, false);
    }
  },
);

export const chooseMigrationPlan$ = command(
  (
    { set },
    targetTier: "pro" | "team",
    configuration: UsagePackMigrationConfiguration | null,
  ) => {
    set(
      setMemberUsageSelections$,
      Object.fromEntries(
        (configuration?.memberUsagePacks ?? []).map(
          ({ memberId, usagePackUsd }) => {
            return [memberId, usagePackUsd] as const;
          },
        ),
      ),
    );
    set(internalBillingSubPage$, `migration-${targetTier}`);
  },
);

// ---------------------------------------------------------------------------
// Workspace members
// ---------------------------------------------------------------------------

const internalMemberSearch$ = state("");

export const memberSearch$ = computed((get) => {
  return get(internalMemberSearch$);
});

export const setMemberSearch$ = command(({ set }, value: string) => {
  set(internalMemberSearch$, value);
});

const internalInviteEmail$ = state("");

export const inviteEmail$ = computed((get) => {
  return get(internalInviteEmail$);
});

export const setInviteEmail$ = command(({ set }, value: string) => {
  set(internalInviteEmail$, value);
  set(internalInviteTouched$, false);
});

const internalInviteTouched$ = state(false);

export const inviteTouched$ = computed((get) => {
  return get(internalInviteTouched$);
});

export const setInviteTouched$ = command(({ set }, value: boolean) => {
  set(internalInviteTouched$, value);
});

// ---------------------------------------------------------------------------
// Workspace member invitation
// ---------------------------------------------------------------------------

const internalInviteDialogOpen$ = state(false);

export const inviteDialogOpen$ = computed((get) => {
  return get(internalInviteDialogOpen$);
});

const internalInviteRole$ = state<OrgRole>("member");

export const inviteRole$ = computed((get) => {
  return get(internalInviteRole$);
});

export const setInviteRole$ = command(({ set }, value: OrgRole) => {
  set(internalInviteRole$, value);
});

const internalInviteUsagePackUsd$ = state<MemberUsageSelection | null>(null);

export const inviteUsagePackUsd$ = computed((get) => {
  return get(internalInviteUsagePackUsd$);
});

export const setInviteUsagePackUsd$ = command(
  ({ set }, value: MemberUsageSelection) => {
    set(internalInviteUsagePackUsd$, value);
  },
);

const resetInviteForm$ = command(({ set }) => {
  set(internalInviteEmail$, "");
  set(internalInviteTouched$, false);
  set(internalInviteRole$, "member");
  set(internalInviteUsagePackUsd$, null);
});

export const setInviteDialogOpen$ = command(({ set }, open: boolean) => {
  if (open) {
    set(resetInviteForm$);
  }
  set(internalInviteDialogOpen$, open);
});

interface InvitePurchasePreview {
  readonly attribution: BillingCheckoutAttribution;
  readonly email: string;
  readonly role: OrgRole;
  readonly payment: OrgInvitationPurchasePreviewResponse;
}

const internalInvitePurchasePreview$ = state<InvitePurchasePreview | null>(
  null,
);

export const invitePurchasePreview$ = computed((get) => {
  return get(internalInvitePurchasePreview$);
});

export const closeInvitePurchasePreview$ = command(({ set }) => {
  set(internalInvitePurchasePreview$, null);
});

export const showMemberUsagePack$ = computed(async (get) => {
  const [isAdmin, capabilities] = await Promise.all([
    get(isOrgAdmin$),
    get(orgPlanCapabilities$),
  ]);
  return isAdmin && capabilities.showUsagePack;
});

export const memberUsagePackManagement$ = computed((get) => {
  return (async () => {
    if (!(await get(showMemberUsagePack$))) {
      return null;
    }
    return await get(usagePackManagementAsync$);
  })();
});

export const invitationUsagePackConfiguration$ = computed((get) => {
  if (!get(internalInviteDialogOpen$)) {
    return null;
  }
  return (async () => {
    if (!(await get(showMemberUsagePack$))) {
      return null;
    }
    const [options, management] = await Promise.all([
      get(memberUsagePackOptionsAsync$),
      get(usagePackManagementAsync$),
    ]);
    return { options, hasSubscription: management !== null };
  })();
});

// ---------------------------------------------------------------------------
// org-members-tab: SelfDemoteAction dialog
// ---------------------------------------------------------------------------

const internalSelfDemoteDialogOpen$ = state(false);

export const selfDemoteDialogOpen$ = computed((get) => {
  return get(internalSelfDemoteDialogOpen$);
});

export const setSelfDemoteDialogOpen$ = command(({ set }, open: boolean) => {
  set(internalSelfDemoteDialogOpen$, open);
});

// ---------------------------------------------------------------------------
// org-members-tab: MemberActions remove dialog (keyed by email)
// ---------------------------------------------------------------------------

const internalRemoveMemberDialogTarget$ = state<string | null>(null);

export const removeMemberDialogTarget$ = computed((get) => {
  return get(internalRemoveMemberDialogTarget$);
});

export const setRemoveMemberDialogTarget$ = command(
  ({ set }, target: string | null) => {
    set(internalRemoveMemberDialogTarget$, target);
  },
);

// ---------------------------------------------------------------------------
// org-members-tab: PendingInvitationRow revoke dialog (keyed by id)
// ---------------------------------------------------------------------------

const internalRevokeInvitationDialogTarget$ = state<string | null>(null);

export const revokeInvitationDialogTarget$ = computed((get) => {
  return get(internalRevokeInvitationDialogTarget$);
});

export const setRevokeInvitationDialogTarget$ = command(
  ({ set }, target: string | null) => {
    set(internalRevokeInvitationDialogTarget$, target);
  },
);

// ---------------------------------------------------------------------------
// org-billing-tab: DowngradeConfirmDialog selectedTarget
// ---------------------------------------------------------------------------

export type BillingDowngradeTargetTier = "limited-free-1" | "pro";

const internalSelectedTarget$ =
  state<BillingDowngradeTargetTier>("limited-free-1");
const internalLockedTarget$ = state<BillingDowngradeTargetTier | null>(null);

export const selectedTarget$ = computed((get) => {
  return get(internalSelectedTarget$);
});

export const lockedTarget$ = computed((get) => {
  return get(internalLockedTarget$);
});

export const setSelectedTarget$ = command(
  ({ set }, value: BillingDowngradeTargetTier) => {
    set(internalSelectedTarget$, value);
  },
);

export const setLockedTarget$ = command(
  ({ set }, value: BillingDowngradeTargetTier | null) => {
    set(internalLockedTarget$, value);
    if (value) {
      set(internalSelectedTarget$, value);
    }
  },
);

// ---------------------------------------------------------------------------
// org-general-tab: async commands
// ---------------------------------------------------------------------------

interface SaveOrgProfileInput {
  readonly name: string;
  readonly logoFile: File | null;
}

const uploadOrgLogo$ = command(
  async ({ get }, file: File, signal: AbortSignal): Promise<void> => {
    const formData = new FormData();
    formData.append("file", file);
    const client = get(apiClient$)(orgLogoContract);
    await accept(
      client.post({
        body: formData,
        fetchOptions: { signal },
      }),
      [200],
      signal,
      {
        expectedErrors: {
          400: [
            "WORKSPACE_LOGO_DECODE_FAILED",
            "WORKSPACE_LOGO_UNSUPPORTED_TYPE",
            "WORKSPACE_LOGO_REJECTED",
          ],
        },
      },
    );
    signal.throwIfAborted();
  },
);

export const setComputerAccessLimit$ = command(
  async ({ get, set }, limit: ComputerAccessDuration, signal: AbortSignal) => {
    if (!(await set(reverify$, signal))) {
      return;
    }
    signal.throwIfAborted();
    await accept(
      get(apiClient$)(orgContract).setComputerAccessLimit({
        body: { limit },
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(refreshOrg$);
    set(invalidateRemoteDeviceDirectory$);
  },
);

export const setOrgReverification$ = command(
  async ({ get, set }, enabled: boolean, signal: AbortSignal) => {
    if (!enabled && !(await set(reverify$, signal))) {
      return;
    }
    signal.throwIfAborted();
    await accept(
      get(apiClient$)(orgContract).setReverification({
        body: { enabled },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(refreshOrg$);
  },
);

export const saveOrgProfile$ = command(
  async (
    { get, set },
    input: SaveOrgProfileInput,
    signal: AbortSignal,
  ): Promise<void> => {
    const org = await get(org$);
    signal.throwIfAborted();
    if (!org) {
      throw new Error("Organization is required to update its profile");
    }

    const hasNameChange = input.name !== (org.name ?? "");

    if (input.logoFile) {
      await set(uploadOrgLogo$, input.logoFile, signal);
      signal.throwIfAborted();
    }

    if (hasNameChange) {
      const client = get(apiClient$)(orgContract);
      await accept(
        client.update({
          body: { name: input.name },
          fetchOptions: { signal },
        }),
        [200],
      );
    }

    signal.throwIfAborted();
    if (input.logoFile && get(internalPendingLogoFile$) === input.logoFile) {
      set(releaseLogoPreview$);
    }
    set(refreshOrg$);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    await clerk?.organization?.reload();
    signal.throwIfAborted();
    toast.success(
      i18n.t(($) => {
        return $.settings.workspace.toasts.updated;
      }),
    );
  },
);

const finishWorkspaceExit$ = command(
  async ({ get }, toastMessage: string, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    await clerk?.setActive({ organization: null });
    signal.throwIfAborted();
    toast.success(toastMessage);
    window.location.href = resolveAppAuthUrl(
      "/sign-in/tasks/choose-organization",
    );
  },
);

export const leaveOrg$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    await accept(
      get(apiClient$)(orgLeaveContract).leave({
        body: {},
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    await set(
      finishWorkspaceExit$,
      i18n.t(($) => {
        return $.settings.workspace.toasts.left;
      }),
      signal,
    );
  },
);

export const deleteOrg$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    await accept(
      get(apiClient$)(orgDeleteContract).delete({
        body: { confirm: WORKSPACE_DELETE_CONFIRMATION },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    await set(
      finishWorkspaceExit$,
      i18n.t(($) => {
        return $.settings.workspace.toasts.deleted;
      }),
      signal,
    );
  },
);

// ---------------------------------------------------------------------------
// org-members-tab: async commands
// ---------------------------------------------------------------------------

export const inviteMember$ = command(
  async (
    { get, set },
    email: string,
    role: OrgRole,
    usagePackUsd: MemberUsageSelection | null,
    signal: AbortSignal,
  ) => {
    const createClient = get(apiClient$);
    const client = createClient(orgInviteContract);
    if (usagePackUsd !== null && usagePackUsd !== 0) {
      set(recordBillingEntry$, "member_invitation");
      const attribution = set(billingCheckoutAttribution$, "member_invitation");
      const result = await accept(
        client.previewPurchase({
          body: {
            email,
            role,
            usagePackUsd,
            supportsInAppPreview: true,
            returnUrl: attributeBillingReturnUrl(
              new URL(window.location.href),
              attribution,
            ).toString(),
          },
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      captureBillingFunnelEvent("billing_checkout_created", { ...attribution });
      if (result.body.checkoutUrl) {
        set(markBillingCheckoutStarted$, "member_invitation", attribution);
        window.location.href = result.body.checkoutUrl;
        return;
      }
      set(internalInvitePurchasePreview$, {
        attribution,
        email,
        role,
        payment: result.body,
      });
      set(internalInviteDialogOpen$, false);
      return;
    }
    await accept(
      client.invite({
        body: { email, role },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      {
        expectedErrors: {
          403: ["INVITATION_LIMIT_REACHED"],
          409: ["INVITEE_ALREADY_MEMBER"],
          429: ["INVITATION_SEND_RATE_LIMITED"],
        },
      },
    );
    signal.throwIfAborted();
    toast.success(
      i18n.t(
        ($) => {
          return $.settings.workspace.toasts.invitationSent;
        },
        { email },
      ),
    );
    set(refreshOrgMembers$);
    set(internalInviteDialogOpen$, false);
  },
);

export const confirmInvitePurchase$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const preview = get(internalInvitePurchasePreview$);
    if (!preview) {
      throw new Error("Invitation purchase preview is not open");
    }
    set(markBillingCheckoutStarted$, "member_invitation", preview.attribution);
    const createClient = get(apiClient$);
    const client = createClient(orgInviteContract);
    const result = await accept(
      client.confirmPurchase({
        params: { purchaseId: preview.payment.purchaseId },
        body: preview.payment.paymentMethodPreviewToken
          ? {
              paymentMethodPreviewToken:
                preview.payment.paymentMethodPreviewToken,
            }
          : {},
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    if (
      "status" in result.body &&
      (result.body.status === "pending_payment" ||
        result.body.status === "checkout_required")
    ) {
      window.location.href = paymentActionRedirectUrl(result.body);
      return;
    }
    set(
      markBillingPurchaseCompleted$,
      "member_invitation",
      preview.attribution,
    );
    toast.success(
      i18n.t(
        ($) => {
          return $.settings.workspace.toasts.invitationSent;
        },
        { email: preview.email },
      ),
    );
    set(internalInvitePurchasePreview$, null);
    set(resetInviteForm$);
    set(refreshOrgMembers$);
    set(reloadUsagePackManagement$);
    set(reloadBillingStatus$);
  },
);

export const changeRole$ = command(
  async ({ get, set }, email: string, role: OrgRole, signal: AbortSignal) => {
    const createClient = get(apiClient$);
    const client = createClient(orgMembersContract);
    await accept(
      client.updateRole({
        body: { email, role },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    toast.success(
      i18n.t(
        ($) => {
          return $.settings.workspace.toasts.roleUpdated;
        },
        { email },
      ),
    );
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    await readClerkToken(clerk, signal, { skipCache: true });
    signal.throwIfAborted();
    set(refreshOrgMembers$);
    set(refreshOrg$);
  },
);

export const selfDemote$ = command(
  async ({ set }, email: string, signal: AbortSignal) => {
    await set(changeRole$, email, "member", signal);
    set(internalSelfDemoteDialogOpen$, false);
  },
);

export const removeMember$ = command(
  async ({ get, set }, email: string, signal: AbortSignal) => {
    const createClient = get(apiClient$);
    const client = createClient(orgMembersContract);
    await accept(
      client.removeMember({
        body: { email },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    toast.success(
      i18n.t(
        ($) => {
          return $.settings.workspace.toasts.memberRemoved;
        },
        { email },
      ),
    );
    set(refreshOrgMembers$);
    set(reloadBillingStatus$);
    set(reloadUsagePackManagement$);
    set(internalRemoveMemberDialogTarget$, null);
  },
);

export const revokeInvitation$ = command(
  async ({ get, set }, invitationId: string, signal: AbortSignal) => {
    const createClient = get(apiClient$);
    const client = createClient(orgInviteContract);
    const result = await accept(
      client.revoke({
        body: { invitationId },
        fetchOptions: { signal },
      }),
      [200, 409],
      signal,
      { expectedErrors: { 429: ["INVITATION_REVOKE_RATE_LIMITED"] } },
    );
    signal.throwIfAborted();
    if (result.status === 200) {
      toast.success(
        i18n.t(($) => {
          return $.settings.workspace.toasts.invitationRevoked;
        }),
      );
    } else if (result.body.error.code === "INVITATION_ALREADY_ACCEPTED") {
      toast.info(
        i18n.t(($) => {
          return $.settings.workspace.toasts.invitationAlreadyAccepted;
        }),
      );
    } else if (result.body.error.code === "INVITATION_UNAVAILABLE") {
      toast.info(
        i18n.t(($) => {
          return $.settings.workspace.toasts.invitationUnavailable;
        }),
      );
    } else {
      return await accept(Promise.resolve(result), [200], signal);
    }
    set(refreshOrgMembers$);
    set(internalRevokeInvitationDialogTarget$, null);
  },
);

const handleMembershipRequest$ = command(
  async (
    { get, set },
    action: "accept" | "reject",
    requestId: string,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(orgMembershipRequestsContract);
    await accept(
      client[action]({ body: { requestId }, fetchOptions: { signal } }),
      [200],
    );
    signal.throwIfAborted();
    toast.success(
      action === "accept"
        ? i18n.t(($) => {
            return $.settings.workspace.toasts.membershipRequestAccepted;
          })
        : i18n.t(($) => {
            return $.settings.workspace.toasts.membershipRequestRejected;
          }),
    );
    set(refreshOrgMembers$);
  },
);

export const acceptRequest$ = command(
  async ({ set }, requestId: string, signal: AbortSignal) => {
    await set(handleMembershipRequest$, "accept", requestId, signal);
  },
);

export const rejectRequest$ = command(
  async ({ set }, requestId: string, signal: AbortSignal) => {
    await set(handleMembershipRequest$, "reject", requestId, signal);
  },
);
