import { SIDEBAR_IDENTITY_CLASS } from "./sidebar-surface.ts";
import { managedByDesktop } from "../../lib/desktop-chat.ts";
import { useGet, useLastLoadable, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { Check, ChevronDown, ChevronRight, Plus, Mail } from "lucide-react";
import { clerk$, currentOrgInfo$ } from "../../signals/auth.ts";
import { createdOrganizationsCount$ } from "../../signals/org.ts";
import { detach, onDomEventFn, Reason } from "../../signals/utils.ts";
import { userInvitations$ } from "../../signals/user-invitations.ts";
import {
  createWorkspace$,
  joinWorkspace$,
  type WorkspaceInvitation,
} from "../../signals/select-org/workspace-actions.ts";
import { ThumbnailPlaceholder, WorkspaceLogo } from "../components/avatar.tsx";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";

function InvitationRow({ invitation }: { invitation: WorkspaceInvitation }) {
  const [acceptance, joinWorkspace] = useLoadableSet(joinWorkspace$);
  const pageSignal = useGet(pageSignal$);
  const rootSignal = useGet(rootSignal$);
  const isAccepting = acceptance.state === "loading";
  const { t } = useTranslation();

  const handleAccept = onDomEventFn(async () => {
    await joinWorkspace(invitation, pageSignal, rootSignal);
  });

  return (
    <div className="flex min-w-0 items-center gap-3 overflow-hidden px-3 py-2.5">
      <WorkspaceLogo
        id={invitation.publicOrganizationData.id}
        name={invitation.publicOrganizationData.name}
        imageUrl={invitation.publicOrganizationData.imageUrl}
        hasImage={invitation.publicOrganizationData.hasImage}
      />
      <span className="min-w-0 flex-1 text-sm truncate">
        {invitation.publicOrganizationData.name}
      </span>
      <Button
        type="button"
        disabled={isAccepting}
        onClick={handleAccept}
        variant="quiet"
        size="xs"
        className="shrink-0 gap-1 px-2 text-xs border border-border disabled:opacity-50"
      >
        <Mail size={13} />
        {isAccepting
          ? t(($) => {
              return $.appShell.sidebar.workspaceSwitcher.joining;
            })
          : t(($) => {
              return $.appShell.sidebar.workspaceSwitcher.join;
            })}
      </Button>
    </div>
  );
}

function CreateWorkspaceMenuItem() {
  const [creation, createWorkspace] = useLoadableSet(createWorkspace$);
  const creatingOrg = creation.state === "loading";
  const pageSignal = useGet(pageSignal$);
  const rootSignal = useGet(rootSignal$);
  const { t } = useTranslation();

  const handleCreateOrg = onDomEventFn(async () => {
    await createWorkspace(pageSignal, rootSignal);
  });

  return (
    <div className="shrink-0">
      <DropdownMenuSeparator />
      <DropdownMenuItem
        onClick={handleCreateOrg}
        disabled={creatingOrg}
        className="min-w-0 gap-3 px-3"
      >
        <Plus size={18} className="shrink-0" />
        <span>
          {creatingOrg
            ? t(($) => {
                return $.appShell.sidebar.workspaceSwitcher.creating;
              })
            : t(($) => {
                return $.appShell.sidebar.workspaceSwitcher.create;
              })}
        </span>
      </DropdownMenuItem>
    </div>
  );
}

function LimitedCreateWorkspaceItem({ limit }: { limit: number }) {
  const createdCountLoadable = useLastLoadable(createdOrganizationsCount$);
  if (
    createdCountLoadable.state !== "hasData" ||
    createdCountLoadable.data >= limit
  ) {
    return null;
  }

  return <CreateWorkspaceMenuItem />;
}

function CreateWorkspaceItem() {
  const clerkLoadable = useLastLoadable(clerk$);
  const clerk = clerkLoadable.state === "hasData" ? clerkLoadable.data : null;
  const user = clerk?.user;
  if (!clerk || user?.createOrganizationEnabled !== true) {
    return null;
  }

  const limit = user.createOrganizationsLimit;
  if (limit === null) {
    return <CreateWorkspaceMenuItem />;
  }

  return <LimitedCreateWorkspaceItem limit={limit} />;
}

export function useOtherMemberships() {
  const clerk = useLastResolved(clerk$);
  return (clerk?.user?.organizationMemberships ?? []).filter((membership) => {
    return (
      membership.organization &&
      membership.organization.id !== clerk?.organization?.id
    );
  });
}

export function WorkspaceMenuItems({
  memberships,
  onSwitch,
}: {
  readonly memberships: ReturnType<typeof useOtherMemberships>;
  readonly onSwitch: (orgId: string) => void;
}) {
  return (
    <>
      {memberships.map((membership) => {
        return (
          <DropdownMenuItem
            key={membership.organization.id}
            data-mac-account={membership.organization.id}
            onClick={() => {
              const id = membership.organization.id;
              if (!managedByDesktop("switchWorkspace", id)) {
                onSwitch(id);
              }
            }}
            className="min-w-0 gap-3 px-3"
          >
            <WorkspaceLogo
              id={membership.organization.id}
              name={membership.organization.name}
              imageUrl={membership.organization.imageUrl}
              hasImage={membership.organization.hasImage}
            />
            <span className="min-w-0 flex-1 truncate">
              {membership.organization.name}
            </span>
          </DropdownMenuItem>
        );
      })}
    </>
  );
}

function OrgDropdownContent({ submenu = false }: { submenu?: boolean }) {
  const Content = submenu ? DropdownMenuSubContent : DropdownMenuContent;
  return (
    <Content
      align="start"
      className="flex max-h-[min(420px,var(--available-height))] w-72 flex-col overflow-hidden"
    >
      <OrgDropdownBody submenu={submenu} />
    </Content>
  );
}

function OrgDropdownBody({ submenu }: { submenu: boolean }) {
  const clerkLoadable = useLastLoadable(clerk$);
  const pendingInvitations = useLastResolved(userInvitations$);
  const currentOrg = useLastResolved(currentOrgInfo$);
  const { t } = useTranslation();

  const clerk = clerkLoadable.state === "hasData" ? clerkLoadable.data : null;
  const orgName =
    currentOrg?.name ??
    t(($) => {
      return $.appShell.sidebar.workspaceSwitcher.organizationFallback;
    });
  const memberships = useOtherMemberships();

  const hasPendingInvitations =
    pendingInvitations !== undefined && pendingInvitations.length > 0;
  const hasOrgOptions = memberships.length > 0 || hasPendingInvitations;

  return (
    <>
      <div className="flex min-w-0 shrink-0 items-center gap-3 px-2 py-1.5">
        {currentOrg ? (
          <WorkspaceLogo
            id={currentOrg.id}
            name={orgName}
            imageUrl={currentOrg.imageUrl}
            hasImage={currentOrg.hasImage}
            size={submenu ? "md" : "lg"}
          />
        ) : (
          <ThumbnailPlaceholder size={submenu ? "md" : "lg"} />
        )}
        <div className="min-w-0 flex-1">
          <p className="text-sm font-semibold leading-tight truncate text-foreground">
            {orgName}
          </p>
        </div>
        {submenu && <Check size={16} className="shrink-0" />}
      </div>

      {hasOrgOptions && (
        <div
          data-testid="org-switcher-options-scroll"
          className="min-h-0 max-h-72 flex-1 overflow-x-hidden overflow-y-auto [scrollbar-gutter:stable]"
        >
          {memberships.length > 0 && (
            <>
              <DropdownMenuSeparator />
              <WorkspaceMenuItems
                memberships={memberships}
                onSwitch={(organization) => {
                  detach(
                    clerk?.setActive({ organization }),
                    Reason.DomCallback,
                  );
                }}
              />
            </>
          )}

          {/* Pending invitations */}
          {hasPendingInvitations && (
            <>
              <DropdownMenuSeparator />
              {pendingInvitations.map((invitation) => {
                return (
                  <InvitationRow key={invitation.id} invitation={invitation} />
                );
              })}
            </>
          )}
        </div>
      )}

      <CreateWorkspaceItem />
    </>
  );
}

export function PendingInvitationsBadge() {
  const pendingInvitations = useLastResolved(userInvitations$);
  const hasPendingInvitations =
    pendingInvitations !== undefined && pendingInvitations.length > 0;
  if (!hasPendingInvitations) {
    return null;
  }
  return (
    <span
      data-testid="pending-invitations-badge"
      className="absolute -top-0.5 -right-0.5 h-2.5 w-2.5 rounded-full bg-destructive ring-2 ring-sidebar"
    />
  );
}

export function OrgSwitcherCompact() {
  const currentOrg = useLastResolved(currentOrgInfo$);
  const { t } = useTranslation();
  const orgName =
    currentOrg?.name ??
    t(($) => {
      return $.appShell.sidebar.workspaceSwitcher.organizationFallback;
    });

  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            showTooltip
            type="button"
            aria-label={t(($) => {
              return $.appShell.sidebar.workspaceSwitcher.switch;
            })}
            variant="quiet"
            size="icon"
            className="relative"
          />
        }
      >
        {currentOrg ? (
          <WorkspaceLogo
            id={currentOrg.id}
            name={orgName}
            imageUrl={currentOrg.imageUrl}
            hasImage={currentOrg.hasImage}
            size="md+"
          />
        ) : (
          <ThumbnailPlaceholder size="md+" />
        )}
        <PendingInvitationsBadge />
      </DropdownMenuTrigger>
      <OrgDropdownContent />
    </DropdownMenu>
  );
}

export function OrgSwitcher({
  submenu = false,
  sidebar = false,
}: {
  submenu?: boolean;
  sidebar?: boolean;
}) {
  const currentOrg = useLastResolved(currentOrgInfo$);
  const { t } = useTranslation();
  const orgName =
    currentOrg?.name ??
    t(($) => {
      return $.appShell.sidebar.workspaceSwitcher.organizationFallback;
    });

  const switchLabel = t(($) => {
    return $.appShell.sidebar.workspaceSwitcher.switch;
  });
  const identity = (
    <>
      {/* Until the workspace loads its mark and name stay empty rather
          than showing the generic "Organization" and its initial. */}
      <span className="relative shrink-0">
        {currentOrg ? (
          <WorkspaceLogo
            id={currentOrg.id}
            name={orgName}
            imageUrl={currentOrg.imageUrl}
            hasImage={currentOrg.hasImage}
          />
        ) : (
          <ThumbnailPlaceholder />
        )}
        <PendingInvitationsBadge />
      </span>
      <span className="min-w-0 flex-1 text-left text-sm font-semibold leading-tight truncate">
        {currentOrg === undefined ? null : orgName}
      </span>
    </>
  );

  if (submenu) {
    return (
      <DropdownMenuSub>
        <DropdownMenuSubTrigger
          aria-label={switchLabel}
          className="min-w-0 gap-2 px-2"
        >
          {identity}
          <ChevronRight className="ml-auto" />
        </DropdownMenuSubTrigger>
        <OrgDropdownContent submenu />
      </DropdownMenuSub>
    );
  }

  return (
    <div>
      <DropdownMenu>
        <DropdownMenuTrigger
          render={
            <button
              type="button"
              aria-label={switchLabel}
              className={cn(
                "w-full flex items-center py-2 rounded-lg hover:bg-state-hover text-sidebar-foreground transition-colors",
                sidebar ? SIDEBAR_IDENTITY_CLASS : "gap-2.5 px-2",
              )}
            />
          }
        >
          {identity}
          <ChevronDown size={16} className="ml-auto shrink-0" />
        </DropdownMenuTrigger>
        <OrgDropdownContent />
      </DropdownMenu>
    </div>
  );
}
