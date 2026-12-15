import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { useTranslation } from "react-i18next";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  Input,
} from "@okouai/ui";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { groupFirewallMetadataPermissionsByCategory } from "@okouai/connectors/firewall-metadata/policy";
import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicies,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../../../../signals/connector-domain.ts";
import { ConnectorIcon } from "./connector-icons.tsx";
import {
  createPermissionDraftContext,
  explicitGrantStateKey,
  hasAnyPermissionDraftChange,
  hasPermissionDraftDefaultDifference,
  hasPermissionDraftResetPersistedEffect,
  isPermissionDraftPristine,
  permissionDraftInitialPolicyKey,
  permissionDraftMetadataKey,
  resolvePermissionDraftExpiration,
  resolvePermissionDraftGroupConfiguration,
  resolvePermissionDraftListPolicy,
  resolvePermissionDraftPolicy,
  resolvePermissionDraftUnknownPolicy,
  type PermissionDraftContext,
  type PermissionDraftIntent,
} from "../../../../signals/okou-page/settings/permission-draft-intent.ts";
import { permissionGrantExpiryText } from "../../../../signals/permission-allow/permission-grant-expiration.ts";
import {
  applyPermissionDrawer$,
  dismissPermissionDrawer$,
  permissionDrawerUiState$,
  permissionDrawerUiStateForKey,
  setPermissionDrawerScrolled$,
  setPermissionDrawerSearch$,
  showMorePermissionDrawerRows$,
  togglePermissionDrawerGroup$,
  editPermissionDrawerDraft$,
} from "../../../../signals/okou-page/settings/permissions-dialog.ts";
import type { PermissionDrawerSession } from "../../../../signals/okou-page/settings/permission-drawer-session.ts";
import { activeUserPermissionGrantSnapshot } from "../../../../signals/user-permission-grants.ts";
import type { PermissionPolicy } from "../../../../signals/okou-page/settings/permissions.ts";
import { ChevronRight, Clock, ChevronDown, Search, X } from "lucide-react";
import {
  PermissionPolicyMixedBadge,
  PermissionPolicyToggle,
} from "./permission-policy-toggle.tsx";
import { detach, Reason } from "../../../../signals/utils.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { i18n } from "../../../../i18n/index.ts";
import { IconTooltipButton } from "../../../components/icon-tooltip.tsx";

interface ConnectorPermission {
  name: string;
  description?: string;
}

interface PermissionsDrawerProps {
  finalFocus?: React.ComponentProps<typeof DialogContent>["finalFocus"];
  initialFocus?: React.ComponentProps<typeof DialogContent>["initialFocus"];
  dialogRef?: React.Ref<HTMLDivElement>;
  scopeKey: string;
  connectorSlug: ConnectorSlug;
  connectorLabel: string;
  /** Owns the grants the drawer edits, their save, and the drawer's close. */
  session: PermissionDrawerSession;
}

interface InitialPermissionDrawerState {
  readonly explicitGrants: Map<string, PlatformUserPermissionGrant>;
  readonly initialPolicyKey: string;
}

const PERMISSION_PAGE_SIZE = 100;
const ALLOW_DURATION_MENU_OPTIONS: readonly UserPermissionGrantExpiresIn[] = [
  "1h",
  "24h",
  "7d",
  "always",
];

function splitPermName(name: string): [string, string] {
  const idx = Math.max(name.lastIndexOf(":"), name.lastIndexOf("_"));
  return idx > 0 ? [name.slice(0, idx), name.slice(idx + 1)] : [name, ""];
}

function sortPermissions(
  perms: readonly ConnectorPermission[],
): ConnectorPermission[] {
  return [...perms].sort((a, b) => {
    const [aBase, aSuffix] = splitPermName(a.name);
    const [bBase, bSuffix] = splitPermName(b.name);
    const baseCmp = aBase.localeCompare(bBase);
    if (baseCmp !== 0) {
      return baseCmp;
    }
    if (aSuffix === "read" && bSuffix !== "read") {
      return -1;
    }
    if (bSuffix === "read" && aSuffix !== "read") {
      return 1;
    }
    return aSuffix.localeCompare(bSuffix);
  });
}

function buildSortedGroups(
  metadata: PlatformConnectorPermissionMetadata,
): { category: string; permissions: ConnectorPermission[] }[] | null {
  return (
    groupFirewallMetadataPermissionsByCategory(
      metadata.permissions,
      metadata,
    )?.map((group) => {
      return { ...group, permissions: sortPermissions(group.permissions) };
    }) ?? null
  );
}

function filterPermissionsForSearch(
  permissions: ConnectorPermission[],
  normalizedSearch: string,
): ConnectorPermission[] {
  if (normalizedSearch.length === 0) {
    return permissions;
  }
  return permissions.filter((permission) => {
    return (
      permission.name.toLowerCase().includes(normalizedSearch) ||
      (permission.description?.toLowerCase().includes(normalizedSearch) ??
        false)
    );
  });
}

function buildInitialPermissionDrawerState(args: {
  readonly scopeKey: string;
  readonly connectorSlug: ConnectorSlug;
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly initialPolicies: FirewallPolicies;
  readonly initialGrants: readonly PlatformUserPermissionGrant[];
}): InitialPermissionDrawerState {
  const explicitGrants = new Map<string, PlatformUserPermissionGrant>();
  for (const grant of args.initialGrants) {
    if (grant.connectorSlug === args.connectorSlug) {
      explicitGrants.set(grant.permission, grant);
    }
  }
  const context = createPermissionDraftContext(args);
  return {
    explicitGrants,
    initialPolicyKey: `${args.scopeKey}\u0000${args.connectorSlug}\u0000${permissionDraftMetadataKey(args.metadata)}\u0000${permissionDraftInitialPolicyKey(context)}\u0000${explicitGrantStateKey(explicitGrants)}`,
  };
}

function hasDraftExpirationSelections(
  context: PermissionDraftContext,
  draft: PermissionDraftIntent,
  permissions: readonly ConnectorPermission[],
): boolean {
  if (draft.unknownExpiration !== undefined) {
    return true;
  }
  return permissions.some((permission) => {
    return (
      resolvePermissionDraftExpiration({
        context,
        draft,
        permissionName: permission.name,
      }) !== undefined
    );
  });
}

function compactGrantExpirationText(expiresAt: string | null): string | null {
  const text = permissionGrantExpiryText(expiresAt);
  if (
    text ===
    i18n.t(($) => {
      return $.authorization.permission.expiration.lessThanHour;
    })
  ) {
    return i18n.t(($) => {
      return $.authorization.permission.expiration.lessThanHourShort;
    });
  }
  return (
    text?.replace(
      i18n.t(($) => {
        return $.authorization.permission.expiration.prefix;
      }),
      "",
    ) ?? null
  );
}

export function permissionDurationLabel({
  expiresAt,
  selected,
}: {
  expiresAt: string | null;
  selected: UserPermissionGrantExpiresIn | undefined;
}): string {
  const selectedLabel =
    selected === "always"
      ? i18n.t(($) => {
          return $.connectors.permissions.always;
        })
      : (selected ?? null);
  return (
    selectedLabel ??
    compactGrantExpirationText(expiresAt) ??
    i18n.t(($) => {
      return $.connectors.permissions.always;
    })
  );
}

export function allowDurationMenuLabel(
  option: UserPermissionGrantExpiresIn,
): string {
  switch (option) {
    case "1h": {
      return i18n.t(($) => {
        return $.connectors.permissions.allowDuration.oneHour;
      });
    }
    case "24h": {
      return i18n.t(($) => {
        return $.connectors.permissions.allowDuration.twentyFourHours;
      });
    }
    case "7d": {
      return i18n.t(($) => {
        return $.connectors.permissions.allowDuration.sevenDays;
      });
    }
    case "always": {
      return i18n.t(($) => {
        return $.connectors.permissions.allowDuration.always;
      });
    }
  }
}

function menuOptionExpiresIn(
  value: UserPermissionGrantExpiresIn,
  allowGrant: PlatformUserPermissionGrant | undefined,
): UserPermissionGrantExpiresIn | null {
  return value === "always" && !allowGrant?.expiresAt ? null : value;
}

function hasAllowAlwaysPolicy(
  grant: PlatformUserPermissionGrant | undefined,
  policy: FirewallPolicyValue,
): boolean {
  return policy === "allow" && !(grant?.action === "allow" && grant.expiresAt);
}

export function PermissionAllowDurationDropdown({
  permission,
  label,
  selected,
  allowAlwaysActive,
  saving,
  onSelect,
}: {
  permission: string;
  label: string;
  selected: UserPermissionGrantExpiresIn | undefined;
  allowAlwaysActive: boolean;
  saving: boolean;
  onSelect: (expiresIn: UserPermissionGrantExpiresIn) => void;
}) {
  const { t } = useTranslation();
  const menuLabel = t(
    ($) => {
      return $.connectors.permissions.allowOptions;
    },
    { permission },
  );
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        disabled={saving}
        render={
          <button
            type="button"
            aria-label={menuLabel}
            className={`inline-flex h-7 shrink-0 items-center gap-1 rounded-md border px-2 text-[11px] font-medium border-surface-border transition-colors ${
              saving
                ? "cursor-default text-muted-foreground/50"
                : "text-muted-foreground hover:bg-state-hover hover:text-foreground"
            }`}
          />
        }
      >
        <Clock size={12} className="shrink-0" />
        <span className="max-w-[90px] truncate">{label}</span>
        <ChevronDown size={12} className="shrink-0" />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="w-40" finalFocus={false}>
        <DropdownMenuRadioGroup
          value={selected ?? (allowAlwaysActive ? "always" : null)}
          onValueChange={onSelect}
          disabled={saving}
          aria-label={menuLabel}
        >
          {ALLOW_DURATION_MENU_OPTIONS.map((option) => {
            return (
              <DropdownMenuRadioItem
                key={option}
                value={option}
                closeOnClick
                className="gap-4"
              >
                {allowDurationMenuLabel(option)}
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function PermissionAllowDurationStatic({ label }: { label: string }) {
  return (
    <span className="inline-flex h-6 max-w-[150px] shrink-0 items-center gap-1.5 rounded-md border border-surface-border bg-muted/40 px-2 text-[11px] font-medium text-muted-foreground">
      <Clock size={12} className="shrink-0" />
      <span className="truncate">{label}</span>
    </span>
  );
}

function PermissionGrantPolicyControl({
  permission,
  policy,
  grant,
  selected,
  allowAlwaysActive,
  allowDurationMixed = false,
  expirationStatusExpiresAt,
  readOnly,
  saving,
  showCurrentExpirationStatus = true,
  onClearExpiration,
  onAllowDurationChange,
  onPolicyChange,
}: {
  permission: string;
  policy: FirewallPolicyValue | "mixed";
  grant: PlatformUserPermissionGrant | undefined;
  selected: UserPermissionGrantExpiresIn | undefined;
  allowAlwaysActive: boolean;
  allowDurationMixed?: boolean;
  expirationStatusExpiresAt?: string | null;
  readOnly?: boolean;
  saving: boolean;
  showCurrentExpirationStatus?: boolean;
  onClearExpiration?: () => void;
  onAllowDurationChange: (expiresIn: UserPermissionGrantExpiresIn) => void;
  onPolicyChange: (policy: PermissionPolicy) => void;
}) {
  const allowGrant = grant?.action === "allow" ? grant : undefined;
  const durationLabel = allowDurationMixed
    ? "Mixed"
    : permissionDurationLabel({
        expiresAt: expirationStatusExpiresAt ?? allowGrant?.expiresAt ?? null,
        selected,
      });

  return (
    <div className="flex shrink-0 items-center gap-2">
      {policy === "allow" &&
        (readOnly ? (
          showCurrentExpirationStatus && (
            <PermissionAllowDurationStatic label={durationLabel} />
          )
        ) : allowDurationMixed ? (
          <PermissionAllowDurationStatic label={durationLabel} />
        ) : (
          <PermissionAllowDurationDropdown
            permission={permission}
            label={durationLabel}
            selected={selected}
            allowAlwaysActive={allowAlwaysActive}
            saving={saving}
            onSelect={onAllowDurationChange}
          />
        ))}
      {!readOnly && policy === "mixed" && <PermissionPolicyMixedBadge />}
      <PermissionPolicyToggle
        policy={policy}
        disabled={readOnly || saving}
        onAllow={() => {
          onPolicyChange("allow");
        }}
        onDeny={() => {
          onPolicyChange("deny");
          if (!readOnly) {
            onClearExpiration?.();
          }
        }}
      />
    </div>
  );
}

function PermissionGroupHeader({
  stateKey,
  context,
  draft,
  category,
  permissions,
  explicitGrants,
  expanded,
  readOnly,
  saving,
}: {
  stateKey: string;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  category: string;
  permissions: ConnectorPermission[];
  explicitGrants: ReadonlyMap<string, PlatformUserPermissionGrant>;
  expanded: boolean;
  readOnly?: boolean;
  saving: boolean;
}) {
  const editDraft = useSet(editPermissionDrawerDraft$);
  const toggleGroup = useSet(togglePermissionDrawerGroup$);
  const configuration = resolvePermissionDraftGroupConfiguration({
    context,
    draft,
    permissions,
    explicitGrants,
  });
  const expiration =
    configuration.policy === "allow" ? configuration.expiration : undefined;

  return (
    <div className="flex items-center gap-2 px-3 py-2">
      <button
        type="button"
        onClick={() => {
          toggleGroup(stateKey, category);
        }}
        className="flex items-center gap-1.5 text-xs font-medium text-foreground hover:text-foreground/80 transition-colors"
      >
        <ChevronRight
          size={14}
          className={`transition-transform ${expanded ? "rotate-90" : ""}`}
        />
        {category} ({permissions.length})
      </button>
      {!readOnly && (
        <div className="ml-auto">
          <PermissionGrantPolicyControl
            permission={category}
            policy={configuration.policy}
            grant={undefined}
            selected={
              expiration?.kind === "selected" ? expiration.expiresIn : undefined
            }
            allowAlwaysActive={expiration?.kind === "always"}
            allowDurationMixed={expiration?.kind === "mixed"}
            expirationStatusExpiresAt={
              expiration?.kind === "persisted"
                ? expiration.expiresAt
                : undefined
            }
            showCurrentExpirationStatus={false}
            saving={saving}
            onAllowDurationChange={(expiresIn) => {
              editDraft(stateKey, {
                kind: "group-allow-expiration",
                category,
                permissions,
                explicitGrants,
                expiresIn,
              });
            }}
            onPolicyChange={(policy) => {
              editDraft(stateKey, {
                kind: "group-policy",
                category,
                permissions,
                policy,
              });
            }}
          />
        </div>
      )}
    </div>
  );
}

function PermissionRow({
  stateKey,
  context,
  draft,
  permission,
  showSeparator,
  indent,
  explicitGrants,
  readOnly,
  saving,
}: {
  stateKey: string;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  permission: ConnectorPermission;
  showSeparator: boolean;
  indent?: boolean;
  explicitGrants: Map<string, PlatformUserPermissionGrant>;
  readOnly?: boolean;
  saving: boolean;
}) {
  const editDraft = useSet(editPermissionDrawerDraft$);
  const policy = resolvePermissionDraftPolicy({
    context,
    draft,
    permissionName: permission.name,
  });
  const grant = explicitGrants.get(permission.name);
  const selected = resolvePermissionDraftExpiration({
    context,
    draft,
    permissionName: permission.name,
  });
  const category = context.metadata.categories?.categories[permission.name];
  const hasGroupExpiration =
    category !== undefined && draft.groupExpirations[category] !== undefined;
  const allowGrant = grant?.action === "allow" ? grant : undefined;

  const clearExpiration = () => {
    editDraft(
      stateKey,
      hasGroupExpiration
        ? {
            kind: "clear-inherited-expiration",
            permissionName: permission.name,
          }
        : {
            kind: "permission-expiration",
            permissionName: permission.name,
            expiresIn: null,
          },
    );
  };

  return (
    <div>
      {showSeparator && <div className="mx-3 border-t border-border/40" />}
      <div
        role="group"
        aria-label={permission.name}
        className={`flex flex-col items-stretch gap-2.5 px-3 py-2.5 rounded-md hover:bg-state-hover transition-colors sm:flex-row sm:items-center ${indent ? "pl-8" : ""}`}
      >
        <div className="min-w-0 flex-1">
          <code className="block whitespace-normal break-words text-xs font-medium text-foreground [overflow-wrap:anywhere]">
            {permission.name}
          </code>
          {permission.description && (
            <p className="mt-0.5 text-xs text-muted-foreground leading-relaxed">
              {permission.description}
            </p>
          )}
        </div>
        <PermissionGrantPolicyControl
          permission={permission.name}
          policy={policy}
          grant={grant}
          selected={selected}
          allowAlwaysActive={hasAllowAlwaysPolicy(grant, policy)}
          readOnly={readOnly}
          saving={saving}
          onClearExpiration={clearExpiration}
          onAllowDurationChange={(expiresIn) => {
            const nextExpiresIn = menuOptionExpiresIn(expiresIn, allowGrant);
            if (
              expiresIn === "always" &&
              nextExpiresIn === null &&
              hasGroupExpiration
            ) {
              clearExpiration();
              return;
            }
            editDraft(stateKey, {
              kind: "permission-expiration",
              permissionName: permission.name,
              expiresIn: nextExpiresIn,
            });
          }}
          onPolicyChange={(nextPolicy) => {
            editDraft(stateKey, {
              kind: "permission-policy",
              permissionName: permission.name,
              policy: nextPolicy,
            });
          }}
        />
      </div>
    </div>
  );
}

function PermissionRowSlice({
  stateKey,
  listKey,
  context,
  draft,
  permissions,
  visibleCounts,
  explicitGrants,
  readOnly,
  saving,
  indent,
}: {
  stateKey: string;
  listKey: string;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  permissions: ConnectorPermission[];
  visibleCounts: Readonly<Record<string, number>>;
  explicitGrants: Map<string, PlatformUserPermissionGrant>;
  readOnly?: boolean;
  saving: boolean;
  indent?: boolean;
}) {
  const { t } = useTranslation();
  const showMore = useSet(showMorePermissionDrawerRows$);
  const visiblePermissions = permissions.slice(
    0,
    visibleCounts[listKey] ?? PERMISSION_PAGE_SIZE,
  );
  const remaining = permissions.length - visiblePermissions.length;
  return (
    <>
      {visiblePermissions.map((perm, idx) => {
        return (
          <PermissionRow
            key={perm.name}
            stateKey={stateKey}
            context={context}
            draft={draft}
            permission={perm}
            showSeparator={idx > 0}
            indent={indent}
            explicitGrants={explicitGrants}
            readOnly={readOnly}
            saving={saving}
          />
        );
      })}
      {remaining > 0 && (
        <div className="px-3 py-2">
          <Button
            type="button"
            variant="outline"
            className="h-8"
            onClick={() => {
              showMore(stateKey, listKey, PERMISSION_PAGE_SIZE);
            }}
          >
            {t(
              ($) => {
                return $.connectors.permissions.showMore;
              },
              { count: remaining },
            )}
          </Button>
        </div>
      )}
    </>
  );
}

function PermissionsDrawerHeader({
  icon,
  connectorLabel,
}: Pick<PermissionsDrawerProps, "connectorLabel"> & {
  readonly icon: PublicConnectorCatalogIcon | undefined;
}) {
  const { t } = useTranslation();
  return (
    <DialogHeader className="min-w-0 pr-8 text-left">
      <div className="flex items-center gap-3">
        <ConnectorIcon icon={icon} size={24} />
        <DialogTitle className="min-w-0 break-words text-base leading-snug">
          {t(
            ($) => {
              return $.connectors.permissions.title;
            },
            { connector: connectorLabel },
          )}
        </DialogTitle>
      </div>
      <DialogDescription>
        {t(($) => {
          return $.connectorChatAccess.permissionsDescription;
        })}
      </DialogDescription>
    </DialogHeader>
  );
}

function PermissionsSearchBar({
  stateKey,
  search,
  scrolled,
  showSelectAll,
  readOnly,
  saving,
  context,
  draft,
  permissions,
}: {
  stateKey: string;
  search: string;
  scrolled: boolean;
  showSelectAll: boolean;
  readOnly: boolean;
  saving: boolean;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  permissions: ConnectorPermission[];
}) {
  const { t } = useTranslation();
  const editDraft = useSet(editPermissionDrawerDraft$);
  const setSearch = useSet(setPermissionDrawerSearch$);
  const setAll = (policy: PermissionPolicy) => {
    editDraft(stateKey, {
      kind: "connector-policy",
      policy,
      includeUnknown: context.metadata.permissionType !== "tool",
    });
  };
  return (
    <div
      className={`flex flex-col gap-2 pb-3 -mx-6 px-6 transition-shadow ${scrolled ? "shadow-[0_4px_8px_-4px_rgba(0,0,0,0.08)]" : ""}`}
    >
      <div className="relative w-full">
        <Search
          size={15}
          className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2"
        />
        <Input
          value={search}
          onChange={(event) => {
            setSearch(stateKey, event.currentTarget.value);
          }}
          aria-label={t(($) => {
            return $.connectors.permissions.find;
          })}
          placeholder={t(($) => {
            return $.connectors.permissions.findPlaceholder;
          })}
          className="pl-9 pr-9"
        />
        {search && (
          <IconTooltipButton
            type="button"
            onClick={() => {
              setSearch(stateKey, "");
            }}
            className="absolute right-1.5 top-1/2 flex h-5 w-5 -translate-y-1/2 items-center justify-center rounded text-muted-foreground hover:bg-state-hover hover:text-foreground"
            aria-label={t(($) => {
              return $.connectors.permissions.clearSearch;
            })}
          >
            <X size={13} />
          </IconTooltipButton>
        )}
      </div>
      {showSelectAll && (
        <div className="flex items-center justify-between gap-2 overflow-y-auto [scrollbar-gutter:stable]">
          <span className="text-xs font-medium text-foreground">
            {readOnly
              ? t(($) => {
                  return $.connectors.permissions.permissions;
                })
              : t(($) => {
                  return $.connectors.permissions.selectAll;
                })}{" "}
            ({permissions.length})
          </span>
          {!readOnly && (
            <PermissionPolicyToggle
              policy={resolvePermissionDraftListPolicy({
                context,
                draft,
                permissions,
              })}
              disabled={saving}
              onAllow={() => {
                setAll("allow");
              }}
              onDeny={() => {
                setAll("deny");
              }}
            />
          )}
        </div>
      )}
    </div>
  );
}

function UnknownEndpointsToggle({
  stateKey,
  context,
  draft,
  explicitGrants,
  readOnly,
  saving,
}: {
  stateKey: string;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  explicitGrants: Map<string, PlatformUserPermissionGrant>;
  readOnly: boolean;
  saving: boolean;
}) {
  const { t } = useTranslation();
  const editDraft = useSet(editPermissionDrawerDraft$);
  const unknownPolicy = resolvePermissionDraftUnknownPolicy({ context, draft });
  const unknownGrant = explicitGrants.get(UNKNOWN_PERMISSION_GRANT);
  return (
    <div className="border-t border-border/40 -mx-6 px-3 pt-3 pb-1">
      <div className="flex flex-col items-stretch gap-2.5 px-3 sm:flex-row sm:items-center sm:justify-between">
        <div className="min-w-0 flex-1">
          <span className="text-xs font-medium text-foreground">
            {t(($) => {
              return $.connectors.permissions.otherEndpoints;
            })}
          </span>
          <p className="mt-0.5 text-xs text-muted-foreground leading-relaxed">
            {t(($) => {
              return $.connectors.permissions.otherEndpointsDescription;
            })}
          </p>
        </div>
        <div className="flex shrink-0 items-center gap-2">
          <PermissionGrantPolicyControl
            permission={UNKNOWN_PERMISSION_GRANT}
            policy={unknownPolicy}
            grant={unknownGrant}
            selected={draft.unknownExpiration}
            allowAlwaysActive={hasAllowAlwaysPolicy(
              unknownGrant,
              unknownPolicy,
            )}
            readOnly={readOnly}
            saving={saving}
            onClearExpiration={() => {
              editDraft(stateKey, {
                kind: "unknown-expiration",
                expiresIn: null,
              });
            }}
            onAllowDurationChange={(expiresIn) => {
              editDraft(stateKey, {
                kind: "unknown-expiration",
                expiresIn: menuOptionExpiresIn(
                  expiresIn,
                  unknownGrant?.action === "allow" ? unknownGrant : undefined,
                ),
              });
            }}
            onPolicyChange={(policy) => {
              editDraft(stateKey, { kind: "unknown-policy", policy });
            }}
          />
        </div>
      </div>
    </div>
  );
}

function PermissionsDrawerFooter({
  readOnly,
  resetAvailable,
  saving,
  canApply,
  onReset,
  onClose,
  onApply,
}: {
  readonly readOnly?: boolean;
  readonly resetAvailable: boolean;
  readonly saving: boolean;
  readonly canApply: boolean;
  readonly onReset: () => void;
  readonly onClose: () => void;
  readonly onApply: () => void;
}) {
  const { t } = useTranslation();
  if (readOnly) {
    return (
      <DialogFooter>
        <Button variant="outline" onClick={onClose}>
          {t(($) => {
            return $.connectors.actions.close;
          })}
        </Button>
      </DialogFooter>
    );
  }
  return (
    <DialogFooter className="gap-2 sm:justify-between sm:space-x-0">
      <div>
        <Button
          variant="outline"
          onClick={onReset}
          disabled={saving || !resetAvailable}
        >
          {t(($) => {
            return $.connectors.permissions.restore;
          })}
        </Button>
      </div>
      <div className="flex flex-col-reverse gap-2 sm:flex-row sm:justify-end">
        <Button variant="outline" onClick={onClose}>
          {t(($) => {
            return $.connectors.actions.cancel;
          })}
        </Button>
        <Button onClick={onApply} disabled={!canApply}>
          {saving
            ? t(($) => {
                return $.connectors.actions.saving;
              })
            : t(($) => {
                return $.connectors.actions.apply;
              })}
        </Button>
      </div>
    </DialogFooter>
  );
}

function PermissionsScrollList({
  stateKey,
  context,
  draft,
  displayedGroups,
  displayedPermissions,
  expandedGroups,
  visibleCounts,
  explicitGrants,
  readOnly,
  saving,
  search,
}: {
  stateKey: string;
  context: PermissionDraftContext;
  draft: PermissionDraftIntent;
  displayedGroups:
    { category: string; permissions: ConnectorPermission[] }[] | null;
  displayedPermissions: ConnectorPermission[];
  expandedGroups: ReadonlySet<string>;
  visibleCounts: Readonly<Record<string, number>>;
  explicitGrants: Map<string, PlatformUserPermissionGrant>;
  readOnly: boolean;
  saving: boolean;
  search: string;
}) {
  const { t } = useTranslation();
  const setScrolled = useSet(setPermissionDrawerScrolled$);
  const trimmedSearch = search.trim();
  return (
    <div
      className={`flex-1 overflow-y-auto -mx-6 px-3 [scrollbar-gutter:stable] ${displayedGroups ? "pt-1" : ""}`}
      onScroll={(e) => {
        setScrolled(stateKey, e.currentTarget.scrollTop > 0);
      }}
    >
      {trimmedSearch.length > 0 && displayedPermissions.length === 0 ? (
        <p className="px-3 py-4 text-sm text-muted-foreground">
          {t(
            ($) => {
              return $.connectors.permissions.noResults;
            },
            { search: trimmedSearch },
          )}
        </p>
      ) : displayedGroups ? (
        displayedGroups.map((group, groupIdx) => {
          const expanded = expandedGroups.has(group.category);
          return (
            <div key={group.category}>
              {groupIdx > 0 && (
                <div className="mx-3 border-t border-border/40 my-1" />
              )}
              <PermissionGroupHeader
                stateKey={stateKey}
                context={context}
                draft={draft}
                category={group.category}
                permissions={group.permissions}
                explicitGrants={explicitGrants}
                expanded={expanded}
                readOnly={readOnly}
                saving={saving}
              />
              {expanded && (
                <PermissionRowSlice
                  stateKey={stateKey}
                  listKey={`group:${group.category}`}
                  context={context}
                  draft={draft}
                  permissions={group.permissions}
                  visibleCounts={visibleCounts}
                  explicitGrants={explicitGrants}
                  readOnly={readOnly}
                  saving={saving}
                  indent
                />
              )}
            </div>
          );
        })
      ) : (
        <PermissionRowSlice
          stateKey={stateKey}
          listKey="permissions"
          context={context}
          draft={draft}
          permissions={displayedPermissions}
          visibleCounts={visibleCounts}
          explicitGrants={explicitGrants}
          readOnly={readOnly}
          saving={saving}
        />
      )}
    </div>
  );
}

function LoadedPermissionsDrawerContent({
  session,
  initialPolicies,
  readOnly,
  metadata,
  initialState,
}: {
  readonly session: PermissionDrawerSession;
  readonly initialPolicies: FirewallPolicies;
  readonly readOnly: boolean;
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly initialState: InitialPermissionDrawerState;
}) {
  const { explicitGrants, initialPolicyKey: stateKey } = initialState;
  const uiState = permissionDrawerUiStateForKey(
    useGet(permissionDrawerUiState$),
    stateKey,
  );
  const editDraft = useSet(editPermissionDrawerDraft$);
  const dismissDrawer = useSet(dismissPermissionDrawer$);
  const [applyLoadable, applyDrawer] = useLoadableSet(applyPermissionDrawer$);
  const pageSignal = useGet(pageSignal$);
  const context = createPermissionDraftContext({ metadata, initialPolicies });
  const { draft, scrolled, expandedGroups, visibleCounts, search } = uiState;
  const saving = applyLoadable.state === "loading";

  const effectiveExplicitGrants = draft.resetPending
    ? new Map<string, PlatformUserPermissionGrant>()
    : explicitGrants;
  const permissions = sortPermissions(metadata.permissions);
  const groups = buildSortedGroups(metadata);
  const normalizedSearch = search.trim().toLowerCase();
  const searchActive = normalizedSearch.length > 0;
  const displayedPermissions = filterPermissionsForSearch(
    permissions,
    normalizedSearch,
  );
  const draftPristine = isPermissionDraftPristine(draft);
  const comparison = { context, draft, permissions, explicitGrants };
  const resetAvailable =
    explicitGrants.size > 0 ||
    (!draftPristine && hasPermissionDraftDefaultDifference(comparison)) ||
    hasDraftExpirationSelections(context, draft, permissions);
  const hasPermissionChanges =
    hasPermissionDraftResetPersistedEffect(comparison) ||
    (!draftPristine && hasAnyPermissionDraftChange(comparison));

  return (
    <>
      <div className="flex flex-1 flex-col min-h-0">
        <PermissionsSearchBar
          stateKey={stateKey}
          search={search}
          scrolled={scrolled}
          showSelectAll={!groups && !searchActive}
          readOnly={readOnly}
          saving={saving}
          context={context}
          draft={draft}
          permissions={permissions}
        />
        <PermissionsScrollList
          stateKey={stateKey}
          context={context}
          draft={draft}
          displayedGroups={searchActive ? null : groups}
          displayedPermissions={displayedPermissions}
          expandedGroups={expandedGroups}
          visibleCounts={visibleCounts}
          explicitGrants={effectiveExplicitGrants}
          readOnly={readOnly}
          saving={saving}
          search={search}
        />
        {metadata.permissionType !== "tool" && (
          <UnknownEndpointsToggle
            stateKey={stateKey}
            context={context}
            draft={draft}
            explicitGrants={effectiveExplicitGrants}
            readOnly={readOnly}
            saving={saving}
          />
        )}
      </div>

      <PermissionsDrawerFooter
        readOnly={readOnly}
        resetAvailable={resetAvailable}
        saving={saving}
        canApply={
          metadata.permissionCount > 0 && !saving && hasPermissionChanges
        }
        onReset={() => {
          editDraft(stateKey, { kind: "restore-connector" });
        }}
        onClose={() => {
          dismissDrawer(session);
        }}
        onApply={() => {
          if (!saving) {
            detach(
              applyDrawer(session, stateKey, pageSignal),
              Reason.DomCallback,
            );
          }
        }}
      />
    </>
  );
}

function PermissionsContent({
  props,
  onClose,
}: {
  readonly props: PermissionsDrawerProps;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const metadataLoadable = useLoadable(props.session.metadata$);
  // The drawer edits the grants it shows, so it opens only on loaded ones.
  const grantsLoadable = useLoadable(props.session.grants$);
  const loadedMetadata =
    metadataLoadable.state === "hasData" ? metadataLoadable.data : null;
  const loadedGrants =
    grantsLoadable.state === "hasData" ? grantsLoadable.data : undefined;
  // `null` grants: the owner has nothing to edit, so the rules are read-only.
  const snapshot =
    loadedGrants === undefined
      ? null
      : activeUserPermissionGrantSnapshot(loadedGrants ?? []);
  const readOnly = loadedGrants === null;
  const initialPolicies = snapshot?.policies ?? {};
  const loadedInitialState =
    loadedMetadata && snapshot
      ? buildInitialPermissionDrawerState({
          scopeKey: props.scopeKey,
          connectorSlug: props.connectorSlug,
          metadata: loadedMetadata,
          initialPolicies,
          initialGrants: snapshot.grants,
        })
      : null;
  const loading =
    metadataLoadable.state === "loading" || grantsLoadable.state === "loading";
  const message =
    metadataLoadable.state === "hasError" || grantsLoadable.state === "hasError"
      ? t(($) => {
          return $.connectors.permissions.loadError;
        })
      : t(
          ($) => {
            return $.connectors.permissions.metadataMissing;
          },
          { connector: props.connectorSlug },
        );

  return (
    <>
      <PermissionsDrawerHeader
        icon={loadedMetadata?.icon}
        connectorLabel={props.connectorLabel}
      />

      {loadedMetadata && loadedInitialState ? (
        <LoadedPermissionsDrawerContent
          key={loadedInitialState.initialPolicyKey}
          session={props.session}
          initialPolicies={initialPolicies}
          readOnly={readOnly}
          metadata={loadedMetadata}
          initialState={loadedInitialState}
        />
      ) : (
        <>
          <div className="flex flex-1 items-center justify-center">
            {loading ? (
              <LoadingSkeleton
                label={t(($) => {
                  return $.connectors.permissions.loading;
                })}
                variant="rows"
              />
            ) : (
              <p className="text-sm text-destructive">{message}</p>
            )}
          </div>

          <DialogFooter>
            <Button variant="outline" onClick={onClose}>
              {readOnly
                ? t(($) => {
                    return $.connectors.actions.close;
                  })
                : t(($) => {
                    return $.connectors.actions.cancel;
                  })}
            </Button>
          </DialogFooter>
        </>
      )}
    </>
  );
}

export function PermissionsDialog(props: PermissionsDrawerProps) {
  const dismissDrawer = useSet(dismissPermissionDrawer$);
  const handleClose = () => {
    dismissDrawer(props.session);
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        return !open && handleClose();
      }}
    >
      <DialogContent
        ref={props.dialogRef}
        initialFocus={props.initialFocus}
        finalFocus={props.finalFocus}
        maxWidth={760}
        height={720}
        contentClassName="flex flex-col overflow-hidden"
      >
        <PermissionsContent props={props} onClose={handleClose} />
      </DialogContent>
    </Dialog>
  );
}
