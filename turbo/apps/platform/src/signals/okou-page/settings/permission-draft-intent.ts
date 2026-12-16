import {
  permissionGrantTarget,
  supportsUnknownEndpoints,
} from "../../user-permission-grants.ts";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  createFirewallMetadataPolicyResolver,
  type FirewallMetadataPolicyOverlay,
  type FirewallMetadataPolicyResolver,
} from "@okouai/connectors/firewall-metadata/policy";
import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicy,
  type FirewallPolicies,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../../connector-domain.ts";

export interface PermissionDraftIntent {
  readonly connectorPolicy: FirewallPolicyValue | undefined;
  readonly groupPolicies: Readonly<Record<string, FirewallPolicyValue>>;
  readonly permissionPolicies: Readonly<Record<string, FirewallPolicyValue>>;
  readonly unknownPolicy: FirewallPolicyValue | undefined;
  readonly resetPending: boolean;
  readonly groupExpirations: Readonly<
    Record<string, UserPermissionGrantExpiresIn>
  >;
  readonly permissionExpirations: Readonly<
    Record<string, UserPermissionGrantExpiresIn>
  >;
  readonly clearedPermissionExpirations: Readonly<Record<string, true>>;
  readonly unknownExpiration: UserPermissionGrantExpiresIn | undefined;
}

export interface PermissionDraftContext {
  readonly supportsUnknownEndpoints: boolean;
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly defaultResolver: FirewallMetadataPolicyResolver;
  readonly initialResolver: FirewallMetadataPolicyResolver;
}

interface PermissionLike {
  readonly name: string;
}

interface PermissionResolutionParams {
  readonly context: PermissionDraftContext;
  readonly draft: PermissionDraftIntent;
  readonly permissionName: string;
}

type PermissionDraftGroupUniformAllowExpiration =
  | { readonly kind: "always" }
  | {
      readonly kind: "selected";
      readonly expiresIn: Exclude<UserPermissionGrantExpiresIn, "always">;
    }
  | { readonly kind: "persisted"; readonly expiresAt: string };

type PermissionDraftGroupAllowExpiration =
  PermissionDraftGroupUniformAllowExpiration | { readonly kind: "mixed" };

type PermissionDraftGroupConfiguration =
  | { readonly policy: "mixed" }
  | { readonly policy: Exclude<FirewallPolicyValue, "allow"> }
  | {
      readonly policy: "allow";
      readonly expiration: PermissionDraftGroupAllowExpiration;
    };

function firewallPolicyToOverlay(
  policy: FirewallPolicy | undefined,
): FirewallMetadataPolicyOverlay | undefined {
  if (!policy) {
    return undefined;
  }
  const { unknownPolicy } = policy;
  return {
    permissionOverrides: policy.policies,
    ...(unknownPolicy !== undefined ? { unknownPolicy } : {}),
  };
}

function omitKey<T>(
  record: Readonly<Record<string, T>>,
  key: string,
): Record<string, T> {
  if (!Object.prototype.hasOwnProperty.call(record, key)) {
    return { ...record };
  }
  const next = { ...record };
  delete next[key];
  return next;
}

function omitKeys<T>(
  record: Readonly<Record<string, T>>,
  keys: ReadonlySet<string>,
): Record<string, T> {
  const next: Record<string, T> = {};
  for (const [key, value] of Object.entries(record)) {
    if (!keys.has(key)) {
      next[key] = value;
    }
  }
  return next;
}

function permissionCategory(
  metadata: PlatformConnectorPermissionMetadata,
  permissionName: string,
): string | undefined {
  return metadata.categories?.categories[permissionName];
}

export function createEmptyPermissionDraftIntent(): PermissionDraftIntent {
  return {
    connectorPolicy: undefined,
    groupPolicies: {},
    permissionPolicies: {},
    unknownPolicy: undefined,
    resetPending: false,
    groupExpirations: {},
    permissionExpirations: {},
    clearedPermissionExpirations: {},
    unknownExpiration: undefined,
  };
}

export function createPermissionDraftContext({
  metadata,
  initialPolicies,
}: {
  readonly metadata: PlatformConnectorPermissionMetadata;
  readonly initialPolicies: FirewallPolicies;
}): PermissionDraftContext {
  return {
    metadata,
    supportsUnknownEndpoints: supportsUnknownEndpoints(metadata),
    defaultResolver: createFirewallMetadataPolicyResolver(metadata),
    initialResolver: createFirewallMetadataPolicyResolver(
      metadata,
      firewallPolicyToOverlay(initialPolicies[metadata.connectorSlug]),
    ),
  };
}

export function permissionDraftMetadataKey(
  metadata: PlatformConnectorPermissionMetadata,
): string {
  return JSON.stringify({
    ...permissionGrantTarget(metadata),
    permissions: metadata.permissions.map((permission) => {
      return permission.name;
    }),
    permissionCount: metadata.permissionCount,
    defaultPolicy: metadata.defaultPolicy,
    categories: metadata.categories,
  });
}

export function permissionDraftInitialPolicyKey(
  context: PermissionDraftContext,
): string {
  return JSON.stringify({
    unknownPolicy: context.initialResolver.unknown(),
    permissions: context.metadata.permissions.map((permission) => {
      return [
        permission.name,
        context.initialResolver.permission(permission.name),
      ] as const;
    }),
  });
}

export function explicitGrantStateKey(
  grants: Map<string, PlatformUserPermissionGrant>,
): string {
  return JSON.stringify(
    [...grants.entries()]
      .map(([permission, grant]) => {
        return [permission, grant.action, grant.expiresAt] as const;
      })
      .sort((a, b) => {
        return a[0].localeCompare(b[0]);
      }),
  );
}

export function resolvePermissionDraftPolicy({
  context,
  draft,
  permissionName,
}: PermissionResolutionParams): FirewallPolicyValue {
  const explicit = draft.permissionPolicies[permissionName];
  if (explicit !== undefined) {
    return explicit;
  }
  const category = permissionCategory(context.metadata, permissionName);
  const groupPolicy = category ? draft.groupPolicies[category] : undefined;
  if (groupPolicy !== undefined) {
    return groupPolicy;
  }
  if (draft.connectorPolicy !== undefined) {
    return draft.connectorPolicy;
  }
  const resolver = draft.resetPending
    ? context.defaultResolver
    : context.initialResolver;
  return resolver.permission(permissionName);
}

export function resolvePermissionDraftUnknownPolicy({
  context,
  draft,
}: {
  readonly context: PermissionDraftContext;
  readonly draft: PermissionDraftIntent;
}): FirewallPolicyValue {
  if (draft.unknownPolicy !== undefined) {
    return draft.unknownPolicy;
  }
  return draft.resetPending
    ? context.defaultResolver.unknown()
    : context.initialResolver.unknown();
}

export function resolvePermissionDraftListPolicy({
  context,
  draft,
  permissions,
}: {
  readonly context: PermissionDraftContext;
  readonly draft: PermissionDraftIntent;
  readonly permissions: readonly PermissionLike[];
}): FirewallPolicyValue | "mixed" {
  let first: FirewallPolicyValue | null = null;
  for (const permission of permissions) {
    const current = resolvePermissionDraftPolicy({
      context,
      draft,
      permissionName: permission.name,
    });
    if (first === null) {
      first = current;
    } else if (current !== first) {
      return "mixed";
    }
  }
  return first ?? "allow";
}

export function resolvePermissionDraftExpiration({
  context,
  draft,
  permissionName,
}: PermissionResolutionParams): UserPermissionGrantExpiresIn | undefined {
  const explicit = draft.permissionExpirations[permissionName];
  if (explicit !== undefined) {
    return explicit;
  }
  if (draft.clearedPermissionExpirations[permissionName]) {
    return undefined;
  }
  const category = permissionCategory(context.metadata, permissionName);
  return category ? draft.groupExpirations[category] : undefined;
}

function resolvePermissionDraftGroupAllowExpiration(
  params: PermissionResolutionParams & {
    readonly grant: PlatformUserPermissionGrant | undefined;
  },
): PermissionDraftGroupUniformAllowExpiration {
  const selected = resolvePermissionDraftExpiration(params);
  if (selected === "always") {
    return { kind: "always" };
  }
  if (selected !== undefined) {
    return { kind: "selected", expiresIn: selected };
  }
  if (params.grant?.action === "allow" && params.grant.expiresAt) {
    return { kind: "persisted", expiresAt: params.grant.expiresAt };
  }
  return { kind: "always" };
}

function allowExpirationsEqual(
  first: PermissionDraftGroupUniformAllowExpiration,
  second: PermissionDraftGroupUniformAllowExpiration,
): boolean {
  if (first.kind !== second.kind) {
    return false;
  }
  if (first.kind === "always") {
    return true;
  }
  if (first.kind === "selected") {
    return second.kind === "selected" && first.expiresIn === second.expiresIn;
  }
  return second.kind === "persisted" && first.expiresAt === second.expiresAt;
}

export function resolvePermissionDraftGroupConfiguration({
  context,
  draft,
  permissions,
  explicitGrants,
}: {
  readonly context: PermissionDraftContext;
  readonly draft: PermissionDraftIntent;
  readonly permissions: readonly PermissionLike[];
  readonly explicitGrants: ReadonlyMap<string, PlatformUserPermissionGrant>;
}): PermissionDraftGroupConfiguration {
  if (permissions.length === 0) {
    return { policy: "allow", expiration: { kind: "always" } };
  }
  let uniformPolicy: FirewallPolicyValue | null = null;
  let uniformExpiration: PermissionDraftGroupUniformAllowExpiration | null =
    null;
  let expirationMixed = false;

  for (const permission of permissions) {
    const policy = resolvePermissionDraftPolicy({
      context,
      draft,
      permissionName: permission.name,
    });
    if (uniformPolicy === null) {
      uniformPolicy = policy;
    } else if (policy !== uniformPolicy) {
      return { policy: "mixed" };
    }
    if (policy === "allow" && !expirationMixed) {
      const expiration = resolvePermissionDraftGroupAllowExpiration({
        context,
        draft,
        permissionName: permission.name,
        grant: explicitGrants.get(permission.name),
      });
      if (uniformExpiration === null) {
        uniformExpiration = expiration;
      } else if (!allowExpirationsEqual(uniformExpiration, expiration)) {
        expirationMixed = true;
      }
    }
  }
  if (uniformPolicy !== "allow") {
    return { policy: uniformPolicy ?? "deny" };
  }
  return {
    policy: "allow",
    expiration: expirationMixed
      ? { kind: "mixed" }
      : (uniformExpiration ?? { kind: "always" }),
  };
}

export function setPermissionDraftPolicy({
  draft,
  permissionName,
  policy,
}: {
  readonly draft: PermissionDraftIntent;
  readonly permissionName: string;
  readonly policy: FirewallPolicyValue;
}): PermissionDraftIntent {
  return {
    ...draft,
    permissionPolicies: {
      ...draft.permissionPolicies,
      [permissionName]: policy,
    },
  };
}

export function setPermissionDraftConnectorPolicy({
  draft,
  policy,
  includeUnknown,
}: {
  readonly draft: PermissionDraftIntent;
  readonly policy: FirewallPolicyValue;
  readonly includeUnknown: boolean;
}): PermissionDraftIntent {
  return {
    ...draft,
    connectorPolicy: policy,
    groupPolicies: {},
    permissionPolicies: {},
    ...(includeUnknown ? { unknownPolicy: policy } : {}),
    ...(policy === "deny"
      ? {
          groupExpirations: {},
          permissionExpirations: {},
          clearedPermissionExpirations: {},
          unknownExpiration: undefined,
        }
      : {}),
  };
}

export function setPermissionDraftGroupPolicy({
  draft,
  category,
  permissions,
  policy,
}: {
  readonly draft: PermissionDraftIntent;
  readonly category: string;
  readonly permissions: readonly PermissionLike[];
  readonly policy: FirewallPolicyValue;
}): PermissionDraftIntent {
  const permissionNames = new Set(
    permissions.map((permission) => {
      return permission.name;
    }),
  );
  return {
    ...draft,
    groupPolicies: { ...draft.groupPolicies, [category]: policy },
    permissionPolicies: omitKeys(draft.permissionPolicies, permissionNames),
    groupExpirations:
      policy === "deny"
        ? omitKey(draft.groupExpirations, category)
        : draft.groupExpirations,
    permissionExpirations:
      policy === "deny"
        ? omitKeys(draft.permissionExpirations, permissionNames)
        : draft.permissionExpirations,
    clearedPermissionExpirations:
      policy === "deny"
        ? omitKeys(draft.clearedPermissionExpirations, permissionNames)
        : draft.clearedPermissionExpirations,
  };
}

export function setPermissionDraftUnknownPolicy({
  draft,
  policy,
}: {
  readonly draft: PermissionDraftIntent;
  readonly policy: FirewallPolicyValue;
}): PermissionDraftIntent {
  return {
    ...draft,
    unknownPolicy: policy,
    ...(policy === "deny" ? { unknownExpiration: undefined } : {}),
  };
}

export function stagePermissionDraftConnectorRestore(): PermissionDraftIntent {
  return { ...createEmptyPermissionDraftIntent(), resetPending: true };
}

export function setPermissionDraftExpiration({
  draft,
  permissionName,
  expiresIn,
}: {
  readonly draft: PermissionDraftIntent;
  readonly permissionName: string;
  readonly expiresIn: UserPermissionGrantExpiresIn | null;
}): PermissionDraftIntent {
  return {
    ...draft,
    permissionExpirations:
      expiresIn === null
        ? omitKey(draft.permissionExpirations, permissionName)
        : { ...draft.permissionExpirations, [permissionName]: expiresIn },
    clearedPermissionExpirations: omitKey(
      draft.clearedPermissionExpirations,
      permissionName,
    ),
  };
}

export function clearPermissionDraftInheritedExpiration({
  draft,
  permissionName,
}: {
  readonly draft: PermissionDraftIntent;
  readonly permissionName: string;
}): PermissionDraftIntent {
  return {
    ...draft,
    permissionExpirations: omitKey(draft.permissionExpirations, permissionName),
    clearedPermissionExpirations: {
      ...draft.clearedPermissionExpirations,
      [permissionName]: true,
    },
  };
}

function setPermissionDraftGroupExpiration({
  draft,
  category,
  permissions,
  expiresIn,
}: {
  readonly draft: PermissionDraftIntent;
  readonly category: string;
  readonly permissions: readonly PermissionLike[];
  readonly expiresIn: UserPermissionGrantExpiresIn | null;
}): PermissionDraftIntent {
  const permissionNames = new Set(
    permissions.map((permission) => {
      return permission.name;
    }),
  );
  return {
    ...draft,
    groupExpirations:
      expiresIn === null
        ? omitKey(draft.groupExpirations, category)
        : { ...draft.groupExpirations, [category]: expiresIn },
    permissionExpirations: omitKeys(
      draft.permissionExpirations,
      permissionNames,
    ),
    clearedPermissionExpirations: omitKeys(
      draft.clearedPermissionExpirations,
      permissionNames,
    ),
  };
}

export function setPermissionDraftGroupAllowExpiration({
  draft,
  category,
  permissions,
  explicitGrants,
  expiresIn,
}: {
  readonly draft: PermissionDraftIntent;
  readonly category: string;
  readonly permissions: readonly PermissionLike[];
  readonly explicitGrants: ReadonlyMap<string, PlatformUserPermissionGrant>;
  readonly expiresIn: UserPermissionGrantExpiresIn | null;
}): PermissionDraftIntent {
  if (expiresIn !== "always") {
    return setPermissionDraftGroupExpiration({
      draft,
      category,
      permissions,
      expiresIn,
    });
  }
  let next = setPermissionDraftGroupExpiration({
    draft,
    category,
    permissions,
    expiresIn: null,
  });
  for (const permission of permissions) {
    const grant = explicitGrants.get(permission.name);
    if (grant?.action === "allow" && grant.expiresAt) {
      next = setPermissionDraftExpiration({
        draft: next,
        permissionName: permission.name,
        expiresIn: "always",
      });
    }
  }
  return next;
}

export function setPermissionDraftUnknownExpiration({
  draft,
  expiresIn,
}: {
  readonly draft: PermissionDraftIntent;
  readonly expiresIn: UserPermissionGrantExpiresIn | null;
}): PermissionDraftIntent {
  return { ...draft, unknownExpiration: expiresIn ?? undefined };
}

export function isPermissionDraftPristine(
  draft: PermissionDraftIntent,
): boolean {
  return (
    draft.connectorPolicy === undefined &&
    draft.unknownPolicy === undefined &&
    !draft.resetPending &&
    draft.unknownExpiration === undefined &&
    Object.keys(draft.groupPolicies).length === 0 &&
    Object.keys(draft.permissionPolicies).length === 0 &&
    Object.keys(draft.groupExpirations).length === 0 &&
    Object.keys(draft.permissionExpirations).length === 0 &&
    Object.keys(draft.clearedPermissionExpirations).length === 0
  );
}

interface PermissionDraftEntriesArgs {
  readonly context: PermissionDraftContext;
  readonly draft: PermissionDraftIntent;
  readonly permissions: readonly PermissionLike[];
}

interface PermissionDraftComparison extends PermissionDraftEntriesArgs {
  readonly explicitGrants: ReadonlyMap<string, PlatformUserPermissionGrant>;
}

function* draftPermissions(
  { context, draft, permissions }: PermissionDraftEntriesArgs,
  baseline: FirewallMetadataPolicyResolver,
) {
  for (const { name: permissionName } of permissions) {
    const params = { context, draft, permissionName };
    yield {
      permission: permissionName,
      policy: resolvePermissionDraftPolicy(params),
      before: baseline.permission(permissionName),
      selected: resolvePermissionDraftExpiration(params),
    };
  }
  yield {
    permission: UNKNOWN_PERMISSION_GRANT,
    policy: resolvePermissionDraftUnknownPolicy({ context, draft }),
    before: baseline.unknown(),
    selected: draft.unknownExpiration,
  };
}

export function hasAnyPermissionDraftChange(
  args: PermissionDraftComparison,
): boolean {
  for (const { permission, policy, before, selected } of draftPermissions(
    args,
    args.context.initialResolver,
  )) {
    if (policy !== before) {
      return true;
    }
    if (policy === "allow" && selected !== undefined) {
      const grant = args.explicitGrants.get(permission);
      if (
        selected !== "always" ||
        (grant?.action === "allow" && grant.expiresAt)
      ) {
        return true;
      }
    }
  }
  return false;
}

export function hasPermissionDraftDefaultDifference(
  args: PermissionDraftEntriesArgs,
): boolean {
  for (const { policy, before } of draftPermissions(
    args,
    args.context.defaultResolver,
  )) {
    if (policy !== before) {
      return true;
    }
  }
  return false;
}

type PermissionOverride = Pick<
  PlatformUserPermissionGrant,
  "permission" | "action"
>;

function isGrantAction(
  policy: FirewallPolicyValue,
): policy is PermissionOverride["action"] {
  return policy === "allow" || policy === "deny";
}

function comparePermissionOverrides(
  a: PermissionOverride,
  b: PermissionOverride,
): number {
  const byName = a.permission.localeCompare(b.permission);
  return byName !== 0 ? byName : a.action.localeCompare(b.action);
}

export function hasPermissionDraftResetPersistedEffect(
  args: PermissionDraftComparison,
): boolean {
  if (!args.draft.resetPending) {
    return false;
  }

  // Restore clears saved expiries. Selecting a duration requests a new grant,
  // even when the member selects the original duration again.
  const saved: PermissionOverride[] = [];
  for (const [permission, grant] of args.explicitGrants) {
    if (grant.action === "allow" && grant.expiresAt) {
      return true;
    }
    saved.push({ permission, action: grant.action });
  }

  const overrides: PermissionOverride[] = [];
  for (const { permission, policy, before, selected } of draftPermissions(
    args,
    args.context.defaultResolver,
  )) {
    if (!isGrantAction(policy) || !isGrantAction(before)) {
      continue;
    }
    if (policy === "allow" && selected !== undefined && selected !== "always") {
      return true;
    }
    if (policy !== before) {
      overrides.push({ permission, action: policy });
    }
  }

  if (saved.length !== overrides.length) {
    return true;
  }
  saved.sort(comparePermissionOverrides);
  overrides.sort(comparePermissionOverrides);
  return saved.some(({ permission, action }, index) => {
    return (
      permission !== overrides[index].permission ||
      action !== overrides[index].action
    );
  });
}
