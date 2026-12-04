import { command } from "ccstate";
import {
  vercelLegacyTokenNeedsReconnect,
  verifyVercelLegacyInstallation,
} from "@okouai/connectors/auth-providers/vercel";
import { isProviderHttpError } from "@okouai/connectors/auth-providers/provider-error";
import { connectors } from "@okouai/db/runtime/connector";
import { secrets } from "@okouai/db/schema/secret";
import { variables } from "@okouai/db/schema/variable";
import { and, asc, count, eq, exists, gt, sql } from "drizzle-orm";

import { pgTextDecoder } from "../../lib/db-structured-result";
import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settleIncludingAbort } from "../utils";
import { getConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";

const batchSize = 10;
const cronIntervalMs = 10 * 60_000;
const log = logger("api:vercel-installation-backfill");
const accessTokenName = "VERCEL_ACCESS_TOKEN";
const installationIdName = "VERCEL_INSTALLATION_ID";
const candidateColumns = Object.freeze({
  id: connectors.id,
  revision: sql`${connectors.updatedAt}::text`.mapWith(pgTextDecoder),
  secretId: secrets.id,
  encryptedValue: secrets.encryptedValue,
});

interface VercelBackfillResult {
  readonly status: "catalog-not-ready" | "processed";
  readonly migrated: number;
  readonly verified: number;
  readonly changed: number;
  readonly retryable: number;
  readonly unresolved: number;
  readonly nextCursor: string | null;
}

const backfillConnection$ = command(
  async (
    { get, set },
    args: {
      readonly candidate: {
        readonly id: string;
        readonly revision: string;
        readonly secretId: string;
        readonly encryptedValue: string;
      };
      readonly clientId: string;
      readonly clientSecret: string;
      readonly verifyOnly: boolean;
    },
    signal: AbortSignal,
  ) => {
    const { candidate, clientId, clientSecret } = args;
    const legacyAccessToken = await decryptStoredSecretValue(
      candidate.encryptedValue,
    );
    signal.throwIfAborted();
    const issuedAt = nowDate();
    const providerSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(15_000),
    ]);
    const verification = await settleIncludingAbort(
      verifyVercelLegacyInstallation(
        { clientId, clientSecret, legacyAccessToken },
        providerSignal,
      ),
    );
    signal.throwIfAborted();
    const unchangedConnection = and(
      eq(connectors.id, candidate.id),
      eq(connectors.connectorSlug, "vercel"),
      eq(connectors.authMethod, "oauth"),
      eq(connectors.storageVersion, 1),
      eq(connectors.needsReconnect, false),
      eq(sql`${connectors.updatedAt}::text`, candidate.revision),
      exists(
        get(db$)
          .select({ id: secrets.id })
          .from(secrets)
          .where(
            and(
              eq(secrets.id, candidate.secretId),
              eq(secrets.connectorId, candidate.id),
              eq(secrets.encryptedValue, candidate.encryptedValue),
            ),
          ),
      ),
    );
    if (!verification.ok) {
      const error = verification.error;
      if (
        args.verifyOnly ||
        !isProviderHttpError(error) ||
        (error.status !== 401 && error.status !== 403)
      ) {
        throw error;
      }
      const tokenInvalid =
        error.status === 401 &&
        (await vercelLegacyTokenNeedsReconnect(
          legacyAccessToken,
          providerSignal,
        ));
      signal.throwIfAborted();
      // A Vercel permission denial requires reauthorization to move this
      // connection to v2, even when its legacy token can still authenticate.
      if (error.status !== 403 && !tokenInvalid) {
        throw error;
      }
      const [marked] = await set(writeDb$)
        .update(connectors)
        .set({
          needsReconnect: true,
          reconnectReason: tokenInvalid
            ? "authorization_expired_or_revoked"
            : null,
          updatedAt: sql`clock_timestamp()`,
        })
        .where(unchangedConnection)
        .returning({ id: connectors.id });
      signal.throwIfAborted();
      return marked ? ("unresolved" as const) : ("changed" as const);
    }
    if (args.verifyOnly) {
      return "verified" as const;
    }

    const { accessToken, installationId, expiresIn } = verification.value;
    const expiresAt = new Date(issuedAt.getTime() + expiresIn * 1000);
    const encrypted = await encryptStoredSecretValue(accessToken, {}, signal);
    signal.throwIfAborted();

    const { rowCount } = await set(writeDb$).execute(sql`
      WITH migrated AS (
        UPDATE ${connectors}
        SET storage_version = 2, token_expires_at = ${expiresAt.toISOString()}::timestamp,
            updated_at = ${nowDate().toISOString()}::timestamp
        WHERE ${unchangedConnection}
        RETURNING id, org_id, user_id
      ), token_write AS (
        UPDATE ${secrets} SET encrypted_value = ${encrypted},
          updated_at = ${nowDate().toISOString()}::timestamp
        FROM migrated WHERE ${secrets.id} = ${candidate.secretId}
          AND ${secrets.connectorId} = migrated.id
        RETURNING migrated.id, migrated.org_id, migrated.user_id
      )
      INSERT INTO ${variables} (connector_id, org_id, user_id, type, name, value)
      SELECT id, org_id, user_id, 'connector', ${installationIdName}, ${installationId}
      FROM token_write
    `);
    signal.throwIfAborted();
    return rowCount === 1 ? ("migrated" as const) : ("changed" as const);
  },
);

interface BackfillSelection {
  readonly cursor?: string;
  readonly verifyConnectionId?: string;
}

const readBackfillCandidates$ = command(
  async ({ get }, args: BackfillSelection) => {
    const db = get(db$);
    const credentials = and(
      eq(secrets.connectorId, connectors.id),
      eq(secrets.name, accessTokenName),
      eq(secrets.type, "connector"),
    );
    const eligibility = and(
      eq(connectors.connectorSlug, "vercel"),
      eq(connectors.authMethod, "oauth"),
      eq(connectors.storageVersion, 1),
      eq(connectors.needsReconnect, false),
      args.verifyConnectionId
        ? eq(connectors.id, args.verifyConnectionId)
        : args.cursor
          ? gt(connectors.id, args.cursor)
          : undefined,
    );
    let offset = 0;
    if (!args.cursor && !args.verifyConnectionId) {
      const [population] = await db
        .select({ count: count() })
        .from(connectors)
        .innerJoin(secrets, credentials)
        .where(eligibility);
      // Rotate the scheduled window so unresolved rows cannot hold up later connections.
      const windows = Math.max(
        1,
        Math.ceil((population?.count ?? 0) / batchSize),
      );
      offset =
        (Math.floor(nowDate().getTime() / cronIntervalMs) % windows) *
        batchSize;
    }
    return await db
      .select(candidateColumns)
      .from(connectors)
      .innerJoin(secrets, credentials)
      .where(eligibility)
      .orderBy(asc(connectors.id))
      .limit(batchSize)
      .offset(offset);
  },
);

export const backfillVercelInstallations$ = command(
  async (
    { set },
    args: BackfillSelection,
    signal: AbortSignal,
  ): Promise<VercelBackfillResult> => {
    const results = {
      migrated: 0,
      verified: 0,
      changed: 0,
      retryable: 0,
      unresolved: 0,
    };
    if (!args.verifyConnectionId) {
      const snapshot = await set(
        readConnectorRuntimeAuthSelection$,
        { connectorSlugs: ["vercel"] },
        signal,
      );
      const runtime = getConnectorRuntimeMethod({
        snapshot,
        connectorSlug: "vercel",
        authMethodId: "oauth",
      });
      if (
        runtime?.executable !== true ||
        runtime.method.storage.version !== 2 ||
        runtime.method.access.kind !== "refresh-token" ||
        runtime.method.access.inputs.installationId !==
          "$vars.VERCEL_INSTALLATION_ID" ||
        runtime.method.access.outputs.accessToken !==
          "$secrets.VERCEL_ACCESS_TOKEN"
      ) {
        return { ...results, status: "catalog-not-ready", nextCursor: null };
      }
    }

    const clientId = optionalEnv("VERCEL_OAUTH_CLIENT_ID");
    const clientSecret = optionalEnv("VERCEL_OAUTH_CLIENT_SECRET");
    if (!clientId || !clientSecret) {
      throw new Error(
        "Vercel integration OAuth credentials are not configured",
      );
    }

    const candidates = await set(readBackfillCandidates$, args);

    signal.throwIfAborted();
    for (const candidate of candidates) {
      const attempt = await settleIncludingAbort(
        set(
          backfillConnection$,
          {
            candidate,
            clientId,
            clientSecret,
            verifyOnly: args.verifyConnectionId !== undefined,
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (attempt.ok) {
        results[attempt.value] += 1;
        continue;
      }
      const error = attempt.error;
      const status = isProviderHttpError(error) ? error.status : null;
      log.warn("Vercel installation backfill attempt failed", {
        connectionId: candidate.id,
        providerStatus: status,
      });
      if (status !== null && status < 500 && status !== 429) {
        results.unresolved += 1;
      } else {
        results.retryable += 1;
      }
    }

    log.debug("Vercel installation backfill batch completed", results);
    return {
      ...results,
      status: "processed",
      nextCursor: candidates[batchSize - 1]?.id ?? null,
    };
  },
);

export const readVercelInstallationMigrationProgress$ = command(
  async ({ get }, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select({
        total: count(),
        migrated: count(
          sql`CASE WHEN ${connectors.storageVersion} = 2 THEN 1 END`,
        ),
        needsReconnect: count(
          sql`CASE WHEN ${connectors.storageVersion} = 1 AND ${connectors.needsReconnect} THEN 1 END`,
        ),
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.connectorSlug, "vercel"),
          eq(connectors.authMethod, "oauth"),
        ),
      );
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Missing Vercel installation migration counts");
    }
    return { ...row, remaining: row.total - row.migrated };
  },
);
