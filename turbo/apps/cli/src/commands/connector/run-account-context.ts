import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { open } from "node:fs/promises";

import {
  CONNECTOR_ACCOUNT_INSPECTION_MAX_SELECTIONS,
  connectorAccountTargetKey,
  type ConnectorAccountInspectionResult,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  array,
  discriminatedUnion,
  literal,
  object,
  uuid,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import {
  inspectConnectorAccounts,
  listConnectorCatalog,
  listCustomConnectors,
  type ConnectorCatalogItem,
} from "../../lib/api/domains/connectors";
import {
  getAllowedChatConnectorTargetKeys,
  handleUnavailableRunChatAccess,
  listRunConnectorAccounts,
} from "../../lib/api/domains/run-connector-accounts";
import {
  getOkouChatThreadId,
  getOkouConnectorAccountContextFile,
} from "../../lib/okou-env";
import { connectorAccountCliLabel } from "./account-label";
import { connectorInspectionType } from "./inspection";

export const RUN_CONNECTOR_ACCOUNT_CONTEXT_MAX_BYTES = 1024 * 1024;

const runConnectorAccountTargetSchema = discriminatedUnion("kind", [
  object({
    kind: literal("builtin"),
    connectorSlug: connectorSlugSchema,
    connectionId: uuid().nullable(),
  }).strict(),
  object({
    kind: literal("custom"),
    customConnectorId: uuid(),
    connectionId: uuid().nullable(),
  }).strict(),
]);

const runConnectorAccountContextSchema = object({
  schemaVersion: literal(1),
  targets: array(runConnectorAccountTargetSchema),
}).strict();

type RunConnectorAccountTarget = zInfer<typeof runConnectorAccountTargetSchema>;

type RunConnectorAccountContextUnavailableReason =
  | "legacy-or-missing"
  | "unreadable"
  | "malformed"
  | "unsupported-version"
  | "oversized"
  | "duplicate-target";

type RunConnectorAccountMetadata = Extract<
  ConnectorAccountInspectionResult,
  { kind: "available" }
>;

export type RunConnectorAccountState =
  | {
      readonly state: "available";
      readonly connectionId: string;
      readonly label: string;
      readonly metadata: RunConnectorAccountMetadata;
    }
  | {
      readonly state: "metadata-unavailable";
      readonly connectionId: string;
    }
  | {
      readonly state: "not-admitted";
      readonly connectionId: null;
      readonly chatReconnectAccount?: RunConnectorAccountMetadata;
    };

export type RunConnectorAccountLookup =
  | RunConnectorAccountState
  | {
      readonly state: "context-unavailable";
      readonly reason: RunConnectorAccountContextUnavailableReason;
    };

export interface RunConnectorAccountEntry {
  readonly target: ConnectorAccountTarget;
  readonly connectorType: ReturnType<typeof connectorInspectionType>;
  readonly definitionAvailable: boolean;
  readonly slug: string;
  readonly connectorLabel: string;
  readonly account: RunConnectorAccountState;
}

type RunConnectorAccountView =
  | {
      readonly context: "run";
      readonly state: "unavailable";
      readonly reason: RunConnectorAccountContextUnavailableReason;
      readonly connectors: readonly [];
    }
  | {
      readonly context: "run";
      readonly state: "available";
      readonly connectors: readonly RunConnectorAccountEntry[];
    };

type ProjectionReadResult =
  | {
      readonly state: "available";
      readonly targets: readonly RunConnectorAccountTarget[];
    }
  | {
      readonly state: "unavailable";
      readonly reason: RunConnectorAccountContextUnavailableReason;
    };

type BoundedFileReadResult =
  | { readonly state: "available"; readonly contents: string }
  | {
      readonly state: "unavailable";
      readonly reason: "unreadable" | "oversized";
    };

function projectionTarget(
  target: RunConnectorAccountTarget,
): ConnectorAccountTarget {
  return target.kind === "builtin"
    ? { kind: "builtin", connectorSlug: target.connectorSlug }
    : { kind: "custom", customConnectorId: target.customConnectorId };
}

async function readBoundedFile(path: string): Promise<BoundedFileReadResult> {
  try {
    const handle = await open(path, "r");
    try {
      const stats = await handle.stat();
      if (!stats.isFile()) {
        return { state: "unavailable", reason: "unreadable" };
      }
      if (stats.size > RUN_CONNECTOR_ACCOUNT_CONTEXT_MAX_BYTES) {
        return { state: "unavailable", reason: "oversized" };
      }
      const buffer = Buffer.alloc(RUN_CONNECTOR_ACCOUNT_CONTEXT_MAX_BYTES + 1);
      let totalBytesRead = 0;
      while (totalBytesRead < buffer.length) {
        const { bytesRead } = await handle.read(
          buffer,
          totalBytesRead,
          buffer.length - totalBytesRead,
          totalBytesRead,
        );
        if (bytesRead === 0) break;
        totalBytesRead += bytesRead;
      }
      if (totalBytesRead > RUN_CONNECTOR_ACCOUNT_CONTEXT_MAX_BYTES) {
        return { state: "unavailable", reason: "oversized" };
      }
      return {
        state: "available",
        contents: buffer.toString("utf8", 0, totalBytesRead),
      };
    } finally {
      await handle.close();
    }
  } catch {
    return { state: "unavailable", reason: "unreadable" };
  }
}

async function readProjection(): Promise<ProjectionReadResult> {
  const path = getOkouConnectorAccountContextFile();
  if (!path) {
    return { state: "unavailable", reason: "legacy-or-missing" };
  }
  const file = await readBoundedFile(path);
  if (file.state === "unavailable") {
    return file;
  }
  let raw: unknown;
  try {
    raw = JSON.parse(file.contents);
  } catch {
    return { state: "unavailable", reason: "malformed" };
  }
  const version = object({ schemaVersion: zUnknown() })
    .passthrough()
    .safeParse(raw);
  if (version.success && version.data.schemaVersion !== 1) {
    return { state: "unavailable", reason: "unsupported-version" };
  }
  const parsed = runConnectorAccountContextSchema.safeParse(raw);
  if (!parsed.success) {
    return { state: "unavailable", reason: "malformed" };
  }
  const targetKeys = new Set<string>();
  for (const target of parsed.data.targets) {
    const key = connectorAccountTargetKey(projectionTarget(target));
    if (targetKeys.has(key)) {
      return { state: "unavailable", reason: "duplicate-target" };
    }
    targetKeys.add(key);
  }
  return { state: "available", targets: parsed.data.targets };
}

function metadataKey(
  target: ConnectorAccountTarget,
  connectionId: string,
): string {
  return `${connectorAccountTargetKey(target)}:${connectionId}`;
}

function accountState(
  projected: RunConnectorAccountTarget | undefined,
  metadata: ReadonlyMap<string, RunConnectorAccountMetadata>,
): RunConnectorAccountState {
  if (!projected?.connectionId) {
    return { state: "not-admitted", connectionId: null };
  }
  const target = projectionTarget(projected);
  const current = metadata.get(metadataKey(target, projected.connectionId));
  return current
    ? {
        state: "available",
        connectionId: projected.connectionId,
        label: connectorAccountCliLabel(current),
        metadata: current,
      }
    : {
        state: "metadata-unavailable",
        connectionId: projected.connectionId,
      };
}

async function enrichTargets(
  targets: readonly RunConnectorAccountTarget[],
  known?: RunConnectorAccountMetadata,
): Promise<ReadonlyMap<string, RunConnectorAccountMetadata>> {
  const metadata = new Map<string, RunConnectorAccountMetadata>();
  if (known) metadata.set(metadataKey(known.target, known.connectionId), known);
  const selections = targets.flatMap((target) => {
    const projected = projectionTarget(target);
    if (
      !target.connectionId ||
      metadata.has(metadataKey(projected, target.connectionId))
    ) {
      return [];
    }
    return [{ target: projected, connectionId: target.connectionId }];
  });
  for (
    let offset = 0;
    offset < selections.length;
    offset += CONNECTOR_ACCOUNT_INSPECTION_MAX_SELECTIONS
  ) {
    const chunk = selections.slice(
      offset,
      offset + CONNECTOR_ACCOUNT_INSPECTION_MAX_SELECTIONS,
    );
    const results = await inspectConnectorAccounts(chunk);
    for (const result of results) {
      if (result.kind === "available") {
        metadata.set(metadataKey(result.target, result.connectionId), result);
      }
    }
  }
  return metadata;
}

function connectorIdentity(
  target: ConnectorAccountTarget,
  catalog: readonly ConnectorCatalogItem[],
  custom: CustomConnectorResponse | undefined,
): {
  readonly slug: string;
  readonly label: string;
  readonly connectorType: ReturnType<typeof connectorInspectionType>;
  readonly definitionAvailable: boolean;
} {
  if (target.kind === "builtin") {
    const definition = catalog.find((connector) => {
      return connector.slug === target.connectorSlug;
    });
    return {
      slug: target.connectorSlug,
      label: definition?.label ?? target.connectorSlug,
      connectorType: "builtin",
      definitionAvailable: definition !== undefined,
    };
  }
  return {
    slug: custom?.slug ?? `custom:${target.customConnectorId}`,
    label: custom?.displayName ?? target.customConnectorId,
    connectorType: connectorInspectionType(target, custom ?? null),
    definitionAvailable: custom !== undefined,
  };
}

export function isRunBoundConnectorContext(): boolean {
  return (
    getOkouConnectorAccountContextFile() !== undefined ||
    decodeSandboxTokenPayload() !== undefined
  );
}

export async function resolveRunConnectorAccountLookups(
  targets: readonly ConnectorAccountTarget[],
  known?: RunConnectorAccountMetadata,
): Promise<readonly RunConnectorAccountLookup[]> {
  const projection = await readProjection();
  if (projection.state === "unavailable") {
    return targets.map(() => {
      return {
        state: "context-unavailable" as const,
        reason: projection.reason,
      };
    });
  }
  const projectedByTarget = new Map(
    projection.targets.map((projected) => {
      return [
        connectorAccountTargetKey(projectionTarget(projected)),
        projected,
      ] as const;
    }),
  );
  const projectedTargets = targets.flatMap((target) => {
    const projected = projectedByTarget.get(connectorAccountTargetKey(target));
    return projected ? [projected] : [];
  });
  const metadata = await enrichTargets(projectedTargets, known);
  return targets.map((target) => {
    const projected = projectedByTarget.get(connectorAccountTargetKey(target));
    return accountState(projected, metadata);
  });
}

/** The current Chat selection proves access, but only an exact ID can describe the Run account. */
export async function runCheckAccount(
  target: ConnectorAccountTarget,
  outcome: "resolved" | "target-unavailable",
  selected?: RunConnectorAccountMetadata,
) {
  const key = connectorAccountTargetKey(target);
  if (selected && connectorAccountTargetKey(selected.target) === key) {
    const [account] = await resolveRunConnectorAccountLookups(
      [target],
      selected,
    );
    if (!account) throw new Error("Missing run account lookup for connector");
    return { account, allowedInChat: true };
  }

  const inventory = listRunConnectorAccounts();
  const access = getAllowedChatConnectorTargetKeys(inventory);
  const [[account], allowed] = await Promise.all([
    resolveRunConnectorActionLookups([target], inventory),
    outcome === "target-unavailable"
      ? access.catch(handleUnavailableRunChatAccess)
      : access,
  ]);
  if (!account) throw new Error("Missing run account lookup for connector");
  return { account, allowedInChat: allowed?.has(key) ?? null };
}

/** A Chat selection can need reauthorization before it is ever admitted into a Run. */
export async function resolveRunConnectorActionLookups(
  targets: readonly ConnectorAccountTarget[],
  inventory?: ReturnType<typeof listRunConnectorAccounts>,
): Promise<readonly RunConnectorAccountLookup[]> {
  const lookups = await resolveRunConnectorAccountLookups(targets);
  const threadId = getOkouChatThreadId();
  const missing = new Set(
    targets.flatMap((target, index) => {
      return target.kind === "custom" &&
        lookups[index]?.state === "not-admitted"
        ? [target.customConnectorId]
        : [];
    }),
  );
  if (!threadId || missing.size === 0) return lookups;

  const chat = await (inventory ?? listRunConnectorAccounts()).catch(
    handleUnavailableRunChatAccess,
  );
  if (chat?.chatThreadId.toLowerCase() !== threadId.toLowerCase())
    return lookups;
  const selections = chat.accounts.flatMap(
    ({ target, connectionId, enabled, isCurrent }) => {
      return target.kind === "custom" &&
        missing.has(target.customConnectorId) &&
        enabled &&
        isCurrent
        ? [{ ...target, connectionId }]
        : [];
    },
  );
  const inspected = await enrichTargets(selections);
  const recoverable = new Map<string, RunConnectorAccountMetadata>();
  for (const selected of selections) {
    const metadata = inspected.get(
      metadataKey(selected, selected.connectionId),
    );
    if (
      metadata?.supportsReconnectCard &&
      metadata.connectionStatus === "reconnect-required"
    ) {
      recoverable.set(connectorAccountTargetKey(selected), metadata);
    }
  }
  return lookups.map((lookup, index) => {
    const selected = recoverable.get(
      connectorAccountTargetKey(targets[index]!),
    );
    return lookup.state === "not-admitted" && selected
      ? { ...lookup, chatReconnectAccount: selected }
      : lookup;
  });
}

export async function resolveRunConnectorAccountView(
  includeCustom?: (connector: CustomConnectorResponse) => boolean,
): Promise<RunConnectorAccountView> {
  const projection = await readProjection();
  if (projection.state === "unavailable") {
    return {
      context: "run",
      state: "unavailable",
      reason: projection.reason,
      connectors: [],
    };
  }
  const [{ connectors: catalog }, customConnectors, metadata] =
    await Promise.all([
      listConnectorCatalog({
        connectorSlugs: projection.targets.flatMap((projected) => {
          const target = projectionTarget(projected);
          return target.kind === "builtin" ? [target.connectorSlug] : [];
        }),
      }),
      listCustomConnectors(),
      enrichTargets(projection.targets),
    ]);
  const customById = new Map(
    customConnectors.map((connector) => {
      return [connector.id, connector] as const;
    }),
  );
  return {
    context: "run",
    state: "available",
    connectors: projection.targets.flatMap((projected) => {
      const target = projectionTarget(projected);
      const custom =
        target.kind === "custom"
          ? customById.get(target.customConnectorId)
          : undefined;
      if (custom && includeCustom && !includeCustom(custom)) return [];
      const identity = connectorIdentity(target, catalog, custom);
      return [
        {
          target,
          connectorType: identity.connectorType,
          definitionAvailable: identity.definitionAvailable,
          slug: identity.slug,
          connectorLabel: identity.label,
          account: accountState(projected, metadata),
        },
      ];
    }),
  };
}

export function runConnectorAccountUnavailableMessage(
  reason: RunConnectorAccountContextUnavailableReason,
): string {
  const detail =
    reason === "legacy-or-missing"
      ? "this run was started without connector account context"
      : `the connector account context is ${reason.replaceAll("-", " ")}`;
  return `Account used by this run is unavailable because ${detail}. Reconnect or change the thread selection, then start a new run.`;
}
