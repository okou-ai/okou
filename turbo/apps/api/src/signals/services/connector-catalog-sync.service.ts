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
import { writeDb$ } from "../external/db";
import {
  downloadS3BufferWithMaxBytes$,
  S3ObjectSizeLimitError,
} from "../external/s3";
import { settle, settleIncludingAbort } from "../utils";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { acceptedConnectorCatalogRelease$ } from "./connector-catalog-release.service";
import { connectorCatalogSkillFailure } from "./connector-catalog-skill-error";
import {
  connectorCatalogSource,
  type ConnectorCatalogSource,
} from "./connector-catalog-source";
import { materializeConnectorRuntimeSnapshot } from "./connector-catalog-runtime.service";
import { loadConnectorCatalogSnapshotByIdentity$ } from "./connector-catalog-external-reader.service";
import { publishCatalogRuntimeWakeups$ } from "./connector-catalog-runtime-wakeup.service";
import { publishRunCatalogSnapshot$ } from "./connector-catalog-run-snapshot.service";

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

type PublishResult =
  | { readonly kind: "published" }
  | {
      readonly kind: "rejected";
      readonly failureCode: ConnectorCatalogSyncFailureCode;
    };

// Only the writer that observed the still-serving release can replace it.
const publishCatalogPointer$ = command(
  async (
    { set },
    {
      baseline,
      pointer,
    }: {
      readonly baseline: string | null;
      readonly pointer: ConnectorCatalogActivePointer;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const release = {
      hash: pointer.catalogDigest,
      pinnedHash: pointer.catalogDigest,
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

// Entries first, pointer second. Failed or interrupted preparation leaves the
// previous generation serving and at most an unreferenced partial generation
// that the next attempt reuses.
const publishCandidate$ = command(
  async (
    { set },
    args: {
      readonly source: ConnectorCatalogSource;
      readonly candidate: ValidatedConnectorCatalogCandidate;
      readonly baseline: string | null;
    },
    signal: AbortSignal,
  ): Promise<PublishResult> => {
    const hash = args.candidate.pointer.catalogDigest;
    const result = await settle(
      (async () => {
        await set(
          prepareImmutableCatalogEntries$,
          { entries: args.candidate.entries, hash },
          signal,
        );
        signal.throwIfAborted();
        await set(prepareConnectorCatalogSkillBundles$, hash, signal);
        // Preparing entries and Skills can take minutes. Check the publication
        // again before committing a release that may have been withdrawn.
        const latest = await settle(
          set(loadPointerForSync$, args.source, signal),
          signal,
        );
        if (!latest.ok) {
          return classifySyncFailure(latest.error);
        }
        if (
          latest.value.catalogDigest !== hash ||
          latest.value.catalogVersion !== args.candidate.pointer.catalogVersion
        ) {
          return "invalid-reference";
        }
        const switched = await set(
          publishCatalogPointer$,
          {
            baseline: args.baseline,
            pointer: latest.value,
          },
          signal,
        );
        return switched ? null : "invalid-reference";
      })(),
    );
    signal.throwIfAborted();
    if (result.ok) {
      return result.value === null
        ? { kind: "published" }
        : { kind: "rejected", failureCode: result.value };
    }
    const failure = connectorCatalogSkillFailure(result.error);
    if (failure) {
      return { kind: "rejected", failureCode: failure.code };
    }
    log.error("Connector catalog publication failed", {
      sourceId: args.source.sourceId,
      catalogDigest: hash,
      error: result.error,
    });
    throw new ConnectorCatalogPersistenceError();
  },
);

const tryPublishRunCatalogSnapshot$ = command(
  async ({ set }, hash: string, signal: AbortSignal) => {
    const result = await settleIncludingAbort(() => {
      return set(
        publishRunCatalogSnapshot$,
        { schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION, hash },
        AbortSignal.any([signal, AbortSignal.timeout(15_000)]),
      );
    });
    signal.throwIfAborted();
    if (!result.ok) {
      log.warn("Failed to publish Run catalog snapshot", {
        hash,
        error: result.error,
      });
    }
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
    await set(tryPublishRunCatalogSnapshot$, pointer.catalogDigest, signal);
    return { outcome: "unchanged", failureCode: null };
  },
);

const notifySwitchedCatalogRuntimeWakeups$ = command(
  async (
    { set },
    args: {
      readonly currentEntries: ValidatedConnectorCatalogCandidate["entries"];
      readonly servingCatalog: {
        readonly schemaVersion: number;
        readonly hash: string;
      } | null;
    },
    signal: AbortSignal,
  ) => {
    const activeRunResult = await settle(
      set(writeDb$)
        .select({ runId: activeAgentRuns.runId })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.status, "running"),
            isNotNull(activeAgentRuns.runnerGroup),
          ),
        )
        .limit(1),
      signal,
    );
    signal.throwIfAborted();
    if (!activeRunResult.ok) {
      log.warn("Failed to check active runs for connector catalog wakeups", {
        error: activeRunResult.error,
      });
      return;
    }
    if (activeRunResult.value.length === 0) {
      return;
    }
    // Load the retired generation by its immutable hash only when active runs
    // exist to compare permission bundles and publish wakeups.
    const { servingCatalog } = args;
    const previousSnapshotResult =
      servingCatalog === null
        ? undefined
        : await settle(
            (async () => {
              return materializeConnectorRuntimeSnapshot(
                await set(loadConnectorCatalogSnapshotByIdentity$, {
                  schemaVersion: servingCatalog.schemaVersion,
                  catalogDigest: servingCatalog.hash,
                }),
              );
            })(),
            signal,
          );
    signal.throwIfAborted();
    if (previousSnapshotResult && !previousSnapshotResult.ok) {
      log.warn("Failed to load previous connector runtime snapshot", {
        error: previousSnapshotResult.error,
      });
    }
    await set(publishCatalogRuntimeWakeups$, {
      currentArtifact: {
        connectors: args.currentEntries.map(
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
      previousSnapshot: previousSnapshotResult?.ok
        ? previousSnapshotResult.value
        : undefined,
    });
    signal.throwIfAborted();
  },
);

/** The manual trigger pins both sides of the same publication as cron. */
export const syncConnectorCatalog$ = command(
  async (
    { get, set },
    trigger: CatalogPromotion | "preview" | "sync",
    signal: AbortSignal,
  ): Promise<ConnectorCatalogSyncAttemptReport> => {
    const preview = trigger === "preview";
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
      !preview &&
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

    // A preview seed only initializes its own database. It must never publish
    // workspace notifications or a Run snapshot to a shared bucket.

    const published = await set(
      publishCandidate$,
      { source, candidate, baseline: servingHash },
      signal,
    );
    if (published.kind === "rejected") {
      return rejectedAttempt({
        source,
        failureCode: published.failureCode,
        pointer,
        servingHash,
      });
    }
    if (preview) {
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
    await set(
      notifySwitchedCatalogRuntimeWakeups$,
      {
        currentEntries: candidate.entries,
        servingCatalog,
      },
      signal,
    );
    await set(
      tryPublishRunCatalogSnapshot$,
      candidate.pointer.catalogDigest,
      signal,
    );
    signal.throwIfAborted();
    return { outcome: "accepted", failureCode: null };
  },
);
