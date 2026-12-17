import type {
  ConnectorCatalogSyncAttemptReport,
  ConnectorCatalogSyncFailureCode,
} from "@okouai/api-contracts/contracts/connector-catalog-sync";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { command } from "ccstate";
import { and, eq, ne } from "drizzle-orm";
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

import { logger } from "../../lib/log";
import { writeDb$ } from "../external/db";
import {
  downloadS3BufferWithMaxBytes,
  S3ObjectSizeLimitError,
} from "../external/s3";
import { safeSync, settle, settleIncludingAbort } from "../utils";
import { prepareImmutableCatalogEntries$ } from "./connector-catalog-immutable.service";
import { prepareConnectorCatalogSkillBundles$ } from "./connector-catalog-skill-bundles.service";
import { acceptedConnectorCatalogRelease$ } from "./connector-catalog-release.service";
import {
  connectorCatalogSkillFailure,
  type ConnectorCatalogSkillFailure,
} from "./connector-catalog-skill-error";
import {
  connectorCatalogSource,
  type ConnectorCatalogSource,
} from "./connector-catalog-source";
import { materializeConnectorRuntimeSnapshot } from "./connector-catalog-runtime.service";
import {
  ExternalConnectorCatalogUnavailableError,
  loadAcceptedConnectorCatalogSnapshot$,
} from "./connector-catalog-external-reader.service";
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
    retainedServingHash: args.servingHash,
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

type PointerLoadResult =
  | {
      readonly kind: "loaded";
      readonly pointer: ConnectorCatalogActivePointer;
    }
  | { readonly kind: "rejected"; readonly error: unknown };

const loadPointerForSync$ = command(
  async (
    { get },
    source: ConnectorCatalogSource,
    signal: AbortSignal,
  ): Promise<PointerLoadResult> => {
    const downloaded = await settle(
      get(
        downloadS3BufferWithMaxBytes(
          source.bucket,
          CONNECTOR_CATALOG_ACTIVE_KEY,
          CONNECTOR_CATALOG_ACTIVE_MAX_BYTES,
          signal,
        ),
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!downloaded.ok) {
      return { kind: "rejected", error: downloaded.error };
    }
    const parsed = safeSync(() => {
      return parseConnectorCatalogActivePointer(downloaded.value);
    });
    return "ok" in parsed
      ? { kind: "loaded", pointer: parsed.ok }
      : { kind: "rejected", error: parsed.error };
  },
);

type CandidateLoadResult =
  | {
      readonly kind: "loaded";
      readonly candidate: ValidatedConnectorCatalogCandidate;
    }
  | { readonly kind: "rejected"; readonly error: unknown };

const loadCandidateForSync$ = command(
  async (
    { get },
    source: ConnectorCatalogSource,
    pointer: ConnectorCatalogActivePointer,
    signal: AbortSignal,
  ): Promise<CandidateLoadResult> => {
    const downloaded = await settle(
      get(
        downloadS3BufferWithMaxBytes(
          source.bucket,
          pointer.catalogKey,
          CONNECTOR_CATALOG_MAX_RAW_BYTES,
          signal,
        ),
      ),
      signal,
    );
    signal.throwIfAborted();
    const result = downloaded.ok
      ? safeSync(() => {
          return validateConnectorCatalogCandidateBytes({
            pointer,
            rawBytes: downloaded.value,
          });
        })
      : { error: downloaded.error };
    return "ok" in result
      ? { kind: "loaded", candidate: result.ok }
      : { kind: "rejected", error: result.error };
  },
);

type PublishResult =
  | { readonly kind: "published"; readonly switched: boolean }
  | {
      readonly kind: "rejected";
      readonly failure: ConnectorCatalogSkillFailure;
    };

// The caller has completed every entry at `hash`. Last writer wins; the
// conditional upsert returns a row only when it inserts or changes the pointer.
const publishCatalogPointer$ = command(
  async (
    { set },
    args: {
      readonly schemaVersion: number;
      readonly hash: string;
      readonly catalogVersion: string;
    },
    signal: AbortSignal,
  ): Promise<{ readonly switched: boolean }> => {
    signal.throwIfAborted();
    const changed = await set(writeDb$)
      .insert(connectorCatalog)
      .values({ ...args, pinnedHash: args.hash })
      .onConflictDoUpdate({
        target: connectorCatalog.schemaVersion,
        set: {
          pinnedHash: args.hash,
          hash: args.hash,
          catalogVersion: args.catalogVersion,
        },
        setWhere: ne(connectorCatalog.hash, args.hash),
      });
    // Cancellation after this atomic statement commits cannot undo publication.
    signal.throwIfAborted();
    return { switched: (changed.rowCount ?? 0) === 1 };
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
    },
    signal: AbortSignal,
  ): Promise<PublishResult> => {
    const hash = args.candidate.identity.catalogDigest;
    const result = await settle(
      (async () => {
        await set(
          prepareImmutableCatalogEntries$,
          { artifact: args.candidate.artifact, hash },
          signal,
        );
        signal.throwIfAborted();
        await set(prepareConnectorCatalogSkillBundles$, hash, signal);
        const { switched } = await set(
          publishCatalogPointer$,
          {
            schemaVersion: args.candidate.artifact.artifactSchemaVersion,
            hash,
            catalogVersion: args.candidate.identity.catalogVersion,
          },
          signal,
        );
        return switched;
      })(),
    );
    signal.throwIfAborted();
    if (result.ok) {
      return { kind: "published", switched: result.value };
    }
    const failure = connectorCatalogSkillFailure(result.error);
    if (failure) {
      return { kind: "rejected", failure };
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
      readonly fillCatalogVersion: boolean;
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
    if (args.fillCatalogVersion) {
      // The caller validated the original artifact. Do not attach its version
      // to a concurrently switched generation.
      await set(writeDb$)
        .update(connectorCatalog)
        .set({ catalogVersion: pointer.catalogVersion })
        .where(
          and(
            eq(
              connectorCatalog.schemaVersion,
              SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
            ),
            eq(connectorCatalog.hash, pointer.catalogDigest),
          ),
        );
      signal.throwIfAborted();
    }
    log.debug("Connector catalog unchanged", {
      sourceId: source.sourceId,
      catalogDigest: pointer.catalogDigest,
    });
    await set(tryPublishRunCatalogSnapshot$, pointer.catalogDigest, signal);
    return { outcome: "unchanged", failureCode: null };
  },
);

/**
 * Validate the official publication, prepare its complete immutable entries,
 * then move the pointer. One scheduled cron is the production writer and the
 * last writer wins; there is no compare-and-swap, sync state or rejection
 * cache. A rejected candidate leaves the current pointer serving.
 */
export const syncConnectorCatalog$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<ConnectorCatalogSyncAttemptReport> => {
    const source = connectorCatalogSource();
    const servingCatalog = await get(acceptedConnectorCatalogRelease$);
    signal.throwIfAborted();
    // Publication and promotion are independent until retirement (#56599).
    if (servingCatalog?.schemaVersion === 5) {
      return { outcome: "unchanged", failureCode: null };
    }
    const servingHash = servingCatalog?.catalogDigest ?? null;
    const pointerResult = await set(loadPointerForSync$, source, signal);
    if (pointerResult.kind === "rejected") {
      return rejectedAttempt({
        source,
        failureCode: classifySyncFailure(pointerResult.error),
        servingHash,
      });
    }
    const { pointer } = pointerResult;
    // Published generations are already validated. Download only when the
    // generation changes or its stored release version needs to be filled.
    const unchanged = pointer.catalogDigest === servingHash;
    if (
      unchanged &&
      servingCatalog?.catalogVersion === pointer.catalogVersion
    ) {
      return await set(
        prepareUnchangedCatalog$,
        { source, pointer, fillCatalogVersion: false },
        signal,
      );
    }

    const candidateResult = await set(
      loadCandidateForSync$,
      source,
      pointer,
      signal,
    );
    if (candidateResult.kind === "rejected") {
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
    const { candidate } = candidateResult;

    if (unchanged) {
      // Older catalog pointers have no version. Validate the original artifact
      // before filling it, and never attach it to a concurrently switched hash.
      return await set(
        prepareUnchangedCatalog$,
        { source, pointer, fillCatalogVersion: true },
        signal,
      );
    }

    // Compare permission bundles against the generation serving before the
    // switch. A cold catalog has no previous runtime snapshot.
    set(writeDb$);
    const previousSnapshotResult = await settle(
      (async () => {
        return materializeConnectorRuntimeSnapshot(
          await set(loadAcceptedConnectorCatalogSnapshot$),
        );
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (
      !previousSnapshotResult.ok &&
      !(
        previousSnapshotResult.error instanceof
          ExternalConnectorCatalogUnavailableError &&
        previousSnapshotResult.error.reason === "missing_current_identity"
      )
    ) {
      log.warn("Failed to load previous connector runtime snapshot", {
        error: previousSnapshotResult.error,
      });
    }

    const published = await set(
      publishCandidate$,
      { source, candidate },
      signal,
    );
    if (published.kind === "rejected") {
      return rejectedAttempt({
        source,
        failureCode: published.failure.code,
        pointer,
        servingHash,
      });
    }
    log.debug("Connector catalog published", {
      sourceId: source.sourceId,
      schemaVersion: SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
      catalogVersion: candidate.identity.catalogVersion,
      catalogDigest: candidate.identity.catalogDigest,
      previousHash: servingHash,
      rawBytes: candidate.rawBytes.byteLength,
      switched: published.switched,
    });
    if (published.switched) {
      await set(publishCatalogRuntimeWakeups$, {
        currentArtifact: { connectors: candidate.entries },
        previousSnapshot: previousSnapshotResult.ok
          ? previousSnapshotResult.value
          : undefined,
      });
    }
    await set(
      tryPublishRunCatalogSnapshot$,
      candidate.identity.catalogDigest,
      signal,
    );
    signal.throwIfAborted();
    return { outcome: "accepted", failureCode: null };
  },
);
