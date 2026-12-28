import { managedByDesktop } from "../../lib/desktop-chat.ts";
import { command } from "ccstate";
import { clerk$, prepareCreatedOrgOnboarding$ } from "../auth.ts";
import { refreshCreatedOrganizationsCount$ } from "../org.ts";
import { refreshUserInvitations$ } from "../user-invitations.ts";

export interface WorkspaceInvitation {
  readonly id: string;
  readonly publicOrganizationData: {
    readonly id: string;
    readonly name: string;
    readonly imageUrl: string;
    readonly hasImage: boolean;
  };
  readonly accept: () => Promise<unknown>;
}

export const joinWorkspace$ = command(
  async (
    { get, set },
    invitation: WorkspaceInvitation,
    pageSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    if (managedByDesktop()) {
      return;
    }
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    pageSignal.throwIfAborted();
    await invitation.accept();
    signal.throwIfAborted();
    // Acceptance changes the user's invitations even if this page has closed.
    set(refreshUserInvitations$);
    pageSignal.throwIfAborted();
    const orgId = invitation.publicOrganizationData.id;
    if (orgId) {
      await clerk.setActive({ organization: orgId });
    }
  },
);

export const createWorkspace$ = command(
  async ({ get, set }, pageSignal: AbortSignal, signal: AbortSignal) => {
    if (managedByDesktop()) {
      return;
    }
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    pageSignal.throwIfAborted();
    const slug = `workspace-${crypto.randomUUID().slice(0, 8)}`;
    const org = await clerk.createOrganization({ name: slug, slug });
    signal.throwIfAborted();
    set(refreshCreatedOrganizationsCount$);
    pageSignal.throwIfAborted();
    set(prepareCreatedOrgOnboarding$, org.id);
    await clerk.setActive({ organization: org.id });
  },
);
