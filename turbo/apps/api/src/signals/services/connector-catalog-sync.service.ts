import type { CatalogPromotion } from "@okouai/api-contracts/contracts/cron";
import type {
  ConnectorCatalogSyncAttemptReport,
  ConnectorCatalogSyncFailureCode,
} from "@okouai/api-contracts/contracts/connector-catalog-sync";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { command } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import {
  CONNECTOR_CATALOG_ACTIVE_KEY,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import {
  CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
  connectorCatalogArtifactFailureCode,
  connectorCatalogArtifactRelationshipRule,
  validateConnectorCatalogCandidateBytes,
  parseConnectorCatalogActivePointer,
  type ConnectorCatalogActivePointer,
  type ValidatedConnectorCatalogCandidate,
} from "@okouai/connectors/connector-catalog/artifacts/loader";
import { CONNECTOR_CATALOG_MAX_RAW_BYTES } from "@okouai/connectors/connector-catalog/contracts";
import type { ConnectorCatalogRelationshipRule } from "@okouai/connectors/connector-catalog/artifacts/relationship-error";

import { networkFirewall } from "@okouai/connectors/connector-catalog/artifacts/relationships";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import {
  downloadS3BufferWithMaxBytes$,
  S3ObjectSizeLimitError,
} from "../external/s3";
import { settle } from "../utils";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { acceptedConnectorCatalogRelease$ } from "./connector-catalog-release.service";
import { connectorCatalogSkillFailure } from "./connector-catalog-skill-error";
import {
  connectorCatalogSource,
  type ConnectorCatalogSource,
} from "./connector-catalog-source";
import { materializeConnectorRuntimeSnapshot } from "./connector-catalog-runtime.service";
import { loadConnectorCatalogSnapshotByHash$ } from "./connector-catalog-external-reader.service";
import { publishCatalogRuntimeWakeups$ } from "./connector-catalog-runtime-wakeup.service";

const log = logger("connector-catalog:sync");

class ConnectorCatalogPersistenceError extends Error {
  constructor() {
    super("Connector catalog snapshot persistence failed");
    this.name = "ConnectorCatalogPersistenceError";
  }
}

function classifySyncFailure(error: unknown): ConnectorCatalogSyncFailureCode {
  const artifactFailureCode = connectorCatalogArtifactFailureCode(error);
  if (artifactFailureCode) {
    return artifactFailureCode;
  }
  if (error instanceof S3ObjectSizeLimitError) {
    return "object-too-large";
  }
  return "source-unavailable";
}

function rejectedAttempt(args: {
  readonly source: ConnectorCatalogSource;
  readonly failureCode: ConnectorCatalogSyncFailureCode;
  readonly pointer?: ConnectorCatalogActivePointer;
  readonly relationshipRule?: ConnectorCatalogRelationshipRule;
  readonly servingHash: string | null;
}): ConnectorCatalogSyncAttemptReport {
  // Nothing is persisted for a rejection. Each scheduled attempt revalidates
  // the publication and this log line is the operational record.
  log.warn("Connector catalog candidate rejected", {
    sourceId: args.source.sourceId,
    schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
    failureCode: args.failureCode,
    initialServingHash: args.servingHash,
    ...(args.pointer
      ? {
          catalogVersion: args.pointer.catalogVersion,
          catalogDigest: args.pointer.catalogDigest,
        }
      : {}),
    ...(args.relationshipRule === undefined
      ? {}
      : { relationshipRule: args.relationshipRule }),
  });
  return { outcome: "rejected", failureCode: args.failureCode };
}

const loadPointerForSync$ = command(
  async ({ set }, source: ConnectorCatalogSource, signal: AbortSignal) => {
    const bytes = await set(
      downloadS3BufferWithMaxBytes$,
      {
        bucket: source.bucket,
        key: CONNECTOR_CATALOG_ACTIVE_KEY,
        maxBytes: CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
      },
      signal,
    );
    signal.throwIfAborted();
    return parseConnectorCatalogActivePointer(bytes);
  },
);

const loadCandidateForSync$ = command(
  async (
    { set },
    source: ConnectorCatalogSource,
    pointer: ConnectorCatalogActivePointer,
    signal: AbortSignal,
  ) => {
    const rawBytes = await set(
      downloadS3BufferWithMaxBytes$,
      {
        bucket: source.bucket,
        key: pointer.catalogKey,
        maxBytes: CONNECTOR_CATALOG_MAX_RAW_BYTES,
      },
      signal,
    );
    signal.throwIfAborted();
    return validateConnectorCatalogCandidateBytes({ pointer, rawBytes });
  },
);

// Prepare the release selected at the start of this sync. A later sync
// picks up any publication or rollback that happens during preparation.
const publishCandidate$ = command(
  async (
    { set },
    {
      baseline,
      candidate,
    }: {
      readonly baseline: string | null;
      readonly candidate: ValidatedConnectorCatalogCandidate;
    },
    signal: AbortSignal,
  ) => {
    const { entries, pointer } = candidate;
    const hash = pointer.catalogDigest;
    await set(prepareImmutableCatalogEntries$, { entries, hash }, signal);
    signal.throwIfAborted();
    await set(prepareConnectorCatalogSkillBundles$, hash, signal);
    signal.throwIfAborted();

    // Only the writer that observed the still-serving release can replace it.
    const db = set(writeDb$);
    const release = {
      hash,
      pinnedHash: hash,
      catalogVersion: pointer.catalogVersion,
    };
    const changed =
      baseline === null
        ? await db
            .insert(connectorCatalog)
            .values({
              ...release,
              schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
            })
            .onConflictDoNothing()
        : await db
            .update(connectorCatalog)
            .set(release)
            .where(
              and(currentCatalogSchema, eq(connectorCatalog.hash, baseline)),
            );
    return changed.rowCount === 1;
  },
);

const prepareUnchangedCatalog$ = command(
  async (
    { set },
    args: {
      readonly source: ConnectorCatalogSource;
      readonly pointer: ConnectorCatalogActivePointer;
    },
    signal: AbortSignal,
  ): Promise<ConnectorCatalogSyncAttemptReport> => {
    const { source, pointer } = args;
    const prepared = await settle(
      set(prepareConnectorCatalogSkillBundles$, pointer.catalogDigest, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!prepared.ok) {
      const failure = connectorCatalogSkillFailure(prepared.error);
      if (!failure) {
        throw prepared.error;
      }
      return rejectedAttempt({
        source,
        failureCode: failure.code,
        pointer,
        servingHash: pointer.catalogDigest,
      });
    }
    log.debug("Connector catalog unchanged", {
      sourceId: source.sourceId,
      catalogDigest: pointer.catalogDigest,
    });
    return { outcome: "unchanged", failureCode: null };
  },
);

const loadPreviousRuntime$ = command(
  async (
    { set },
    previousRelease: { readonly schemaVersion: number; readonly hash: string },
  ) => {
    const previous = await settle(
      (async () => {
        return materializeConnectorRuntimeSnapshot(
          await set(loadConnectorCatalogSnapshotByHash$, previousRelease),
        );
      })(),
    );
    if (previous.ok) {
      return previous.value;
    }
    log.warn("Failed to load previous connector runtime snapshot", {
      error: previous.error,
    });
    return undefined;
  },
);

const hasActiveWakeupTargetRun$ = command(async ({ get }) => {
  const [active] = await get(db$)
    .select({ runId: activeAgentRuns.runId })
    .from(activeAgentRuns)
    .where(
      and(
        eq(activeAgentRuns.status, "running"),
        isNotNull(activeAgentRuns.runnerGroup),
      ),
    )
    .limit(1);
  return active !== undefined;
});

// Finish wakeup lookup and notification attempts for the committed switch
// before the sync caller observes cancellation, matching publishCatalogRuntimeWakeups$.
const notifySwitchedCatalogRuntimeWakeups$ = command(
  async (
    { set },
    args: {
      readonly previousRelease:
        { readonly schemaVersion: number; readonly hash: string } | undefined;
      readonly candidate: ValidatedConnectorCatalogCandidate;
    },
  ) => {
    const activeWakeupResult = await settle(set(hasActiveWakeupTargetRun$));
    if (activeWakeupResult.ok && !activeWakeupResult.value) {
      return;
    }
    const previousSnapshot = args.previousRelease
      ? await set(loadPreviousRuntime$, args.previousRelease)
      : undefined;
    await set(publishCatalogRuntimeWakeups$, {
      currentArtifact: {
        connectors: args.candidate.entries.map(
          ({ slug, label, mcp, authMethods, firewall }) => {
            return {
              slug,
              label,
              mcp,
              authMethods,
              firewall: networkFirewall(firewall),
            };
          },
        ),
      },
      previousSnapshot,
    });
  },
);

/** The manual trigger pins both sides of the same publication as cron. */
export const syncConnectorCatalog$ = command(
  async (
    { get, set },
    trigger: CatalogPromotion | "preview" | "sync",
    signal: AbortSignal,
  ): Promise<ConnectorCatalogSyncAttemptReport> => {
    const promotion = typeof trigger === "string" ? undefined : trigger;
    const source = connectorCatalogSource();
    const servingCatalog = await get(acceptedConnectorCatalogRelease$);
    signal.throwIfAborted();
    const servingHash = servingCatalog?.hash ?? null;
    if (
      promotion &&
      (promotion.baselineHash !== servingHash ||
        promotion.catalogHash === servingHash)
    ) {
      return rejectedAttempt({
        source,
        failureCode: "invalid-reference",
        servingHash,
      });
    }
    const pointerResult = await settle(
      set(loadPointerForSync$, source, signal),
      signal,
    );
    if (!pointerResult.ok) {
      return rejectedAttempt({
        source,
        failureCode: classifySyncFailure(pointerResult.error),
        servingHash,
      });
    }
    const pointer = pointerResult.value;
    if (promotion && pointer.catalogDigest !== promotion.catalogHash) {
      return rejectedAttempt({
        source,
        pointer,
        failureCode: "invalid-reference",
        servingHash,
      });
    }
    if (
      pointer.catalogDigest === servingHash &&
      pointer.catalogVersion === servingCatalog?.catalogVersion
    ) {
      return await set(prepareUnchangedCatalog$, { source, pointer }, signal);
    }

    const candidateResult = await settle(
      set(loadCandidateForSync$, source, pointer, signal),
      signal,
    );
    if (!candidateResult.ok) {
      return rejectedAttempt({
        source,
        failureCode: classifySyncFailure(candidateResult.error),
        pointer,
        relationshipRule: connectorCatalogArtifactRelationshipRule(
          candidateResult.error,
        ),
        servingHash,
      });
    }
    const candidate = candidateResult.value;

    const published = await settle(
      set(publishCandidate$, { baseline: servingHash, candidate }, signal),
    );
    signal.throwIfAborted();
    if (!published.ok) {
      const failure = connectorCatalogSkillFailure(published.error);
      if (!failure) {
        log.error("Connector catalog publication failed", {
          sourceId: source.sourceId,
          catalogDigest: pointer.catalogDigest,
          error: published.error,
        });
        throw new ConnectorCatalogPersistenceError();
      }
      return rejectedAttempt({
        source,
        failureCode: failure.code,
        pointer,
        servingHash,
      });
    }
    if (!published.value) {
      return rejectedAttempt({
        source,
        failureCode: "invalid-reference",
        pointer,
        servingHash,
      });
    }
    // A preview seed only initializes its own database. It must never publish
    // workspace notifications or a Run snapshot to a shared bucket.
    if (trigger === "preview") {
      return { outcome: "accepted", failureCode: null };
    }
    log.debug("Connector catalog published", {
      sourceId: source.sourceId,
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogVersion: candidate.pointer.catalogVersion,
      catalogDigest: candidate.pointer.catalogDigest,
      previousHash: servingHash,
      rawBytes: candidate.byteLength,
    });
    await set(notifySwitchedCatalogRuntimeWakeups$, {
      previousRelease: servingCatalog
        ? {
            schemaVersion: servingCatalog.schemaVersion,
            hash: servingCatalog.hash,
          }
        : undefined,
      candidate,
    });
    signal.throwIfAborted();
    return { outcome: "accepted", failureCode: null };
  },
);
