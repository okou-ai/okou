import { command } from "ccstate";
import { sql } from "drizzle-orm";
import {
  boolean,
  number,
  object,
  string,
  uuid,
  type infer as Infer,
} from "zod";
import type {
  SyncFrontierResponse,
  SyncFrontierStream,
} from "@okouai/api-contracts/contracts/sync-frontier";
import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { rawSqlReadDb$ } from "../external/db";
import { generatePresignedGetUrl } from "../external/s3";
import { isOwnedArtifactSnapshotObjectKey } from "./artifact-sync.service";
import { isOwnedChatThreadSnapshotObjectKey } from "./chat-thread-snapshot-object";
import {
  isOwnedProjectSnapshotObjectKey,
  publishProjectSnapshot$,
} from "./project-snapshot.service";

export interface SyncFrontierScope {
  readonly userId: string;
  readonly orgId: string;
}

export interface SyncFrontierQuery {
  readonly chatThreads?: number;
  readonly projects?: number;
  readonly artifacts?: number;
  readonly artifactFavorites?: number;
  readonly connectorAccounts?: number;
  readonly connectorPermissions?: number;
  readonly devices?: number;
}

const position = number().int().nonnegative();
const nullablePosition = position.nullable();

const frontierRowSchema = object({
  ctHead: position,
  ctSnapKey: string().nullable(),
  ctSnapEventId: uuid().nullable(),
  ctSnapSeq: nullablePosition,
  ctCursorValid: boolean(),
  pHead: position,
  pOldest: nullablePosition,
  pSnapKey: string().nullable(),
  pSnapEventId: uuid().nullable(),
  pSnapSeq: nullablePosition,
  pHasRows: boolean(),
  aHead: position,
  aOldest: nullablePosition,
  aSnapKey: string().nullable(),
  aSnapSeq: nullablePosition,
  fHead: position,
  fOldest: nullablePosition,
  fSnapSeq: nullablePosition,
  caHead: position,
  caCheckpoint: position,
  cpHead: position,
  cpCheckpoint: position,
  dHead: position,
  dOldest: nullablePosition,
  dSnapSeq: nullablePosition,
});

type FrontierRow = Infer<typeof frontierRowSchema>;

function contiguousStreamDecision(
  since: number | undefined,
  headSeq: number,
  oldestSeq: number | null,
  snapSeq: number | null,
): SyncFrontierStream {
  if (
    since === undefined ||
    since > headSeq ||
    (since < headSeq && (oldestSeq === null || oldestSeq > since + 1))
  ) {
    return {
      action: "snapshot",
      headSeq,
      url: null,
      throughSeq: snapSeq ?? 0,
      hasTail: true,
    };
  }
  if (since === headSeq) {
    return { action: "upToDate", headSeq };
  }
  return { action: "delta", headSeq };
}

function connectorStreamDecision(
  since: number | undefined,
  headSeq: number,
  checkpoint: number,
): SyncFrontierStream {
  if (since === undefined || since < checkpoint || since > headSeq) {
    return {
      action: "snapshot",
      headSeq,
      url: null,
      throughSeq: checkpoint,
      hasTail: true,
    };
  }
  if (since === headSeq) {
    return { action: "upToDate", headSeq };
  }
  return { action: "delta", headSeq };
}

function ctCursorCheckSql(ctSince: number) {
  if (ctSince === 0) {
    return sql`COALESCE(cts.latest_event_seq_id, 0) = 0`;
  }
  return sql`(
    COALESCE(cts.latest_event_seq_id = ${ctSince}, false)
    OR EXISTS(SELECT 1 FROM chat_thread_events WHERE user_id=s.u AND org_id=s.o AND seq_id=${ctSince})
  )`;
}

function frontierSql(scope: SyncFrontierScope, ctSince: number | undefined) {
  const { userId, orgId } = scope;
  const ctCursorCheck =
    ctSince === undefined ? sql`false` : ctCursorCheckSql(ctSince);
  return sql`
    SELECT
      GREATEST(
        COALESCE((SELECT seq_id FROM chat_thread_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id DESC LIMIT 1), 0),
        COALESCE(cts.latest_event_seq_id, 0)
      )::float8 AS "ctHead",
      cts.object_key AS "ctSnapKey",
      cts.latest_event_id AS "ctSnapEventId",
      cts.latest_event_seq_id::float8 AS "ctSnapSeq",
      ${ctCursorCheck} AS "ctCursorValid",

      GREATEST(
        COALESCE((SELECT seq_id FROM project_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id DESC LIMIT 1), 0),
        COALESCE(ps.latest_event_seq_id, 0)
      )::float8 AS "pHead",
      (SELECT seq_id FROM project_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id ASC LIMIT 1)::float8 AS "pOldest",
      ps.object_key AS "pSnapKey",
      ps.latest_event_id AS "pSnapEventId",
      ps.latest_event_seq_id::float8 AS "pSnapSeq",
      (ps.object_key IS NULL AND EXISTS(SELECT 1 FROM projects WHERE user_id=s.u AND org_id=s.o)) AS "pHasRows",

      COALESCE(aes.last_seq_id, 0)::float8 AS "aHead",
      (SELECT seq_id FROM artifact_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id ASC LIMIT 1)::float8 AS "aOldest",
      asn.object_key AS "aSnapKey",
      asn.through_seq::float8 AS "aSnapSeq",

      COALESCE(uaes.last_seq_id, 0)::float8 AS "fHead",
      (SELECT seq_id FROM user_artifact_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id ASC LIMIT 1)::float8 AS "fOldest",
      uas.through_seq::float8 AS "fSnapSeq",

      COALESCE(ces.last_seq_id, 0)::float8 AS "caHead",
      COALESCE(cs.through_seq, 0)::float8 AS "caCheckpoint",

      COALESCE(cpes.last_seq_id, 0)::float8 AS "cpHead",
      COALESCE(cps.through_seq, 0)::float8 AS "cpCheckpoint",

      COALESCE(rdes.last_seq_id, 0)::float8 AS "dHead",
      (SELECT seq_id FROM remote_device_events WHERE user_id=s.u AND org_id=s.o ORDER BY seq_id ASC LIMIT 1)::float8 AS "dOldest",
      rds.through_seq::float8 AS "dSnapSeq"
    FROM (VALUES (${userId}::text, ${orgId}::text)) AS s(u, o)
    LEFT JOIN chat_thread_snapshots cts ON cts.user_id = s.u AND cts.org_id = s.o
    LEFT JOIN project_snapshots ps ON ps.user_id = s.u AND ps.org_id = s.o
    LEFT JOIN artifact_event_sequences aes ON aes.user_id = s.u AND aes.org_id = s.o
    LEFT JOIN artifact_snapshots asn ON asn.user_id = s.u AND asn.org_id = s.o
    LEFT JOIN user_artifact_event_sequences uaes ON uaes.user_id = s.u AND uaes.org_id = s.o
    LEFT JOIN user_artifact_snapshots uas ON uas.user_id = s.u AND uas.org_id = s.o
    LEFT JOIN connector_event_sequences ces ON ces.user_id = s.u AND ces.org_id = s.o
    LEFT JOIN connector_snapshots cs ON cs.user_id = s.u AND cs.org_id = s.o
    LEFT JOIN connector_permission_event_sequences cpes ON cpes.user_id = s.u AND cpes.org_id = s.o
    LEFT JOIN connector_permission_snapshots cps ON cps.user_id = s.u AND cps.org_id = s.o
    LEFT JOIN remote_device_event_sequences rdes ON rdes.user_id = s.u AND rdes.org_id = s.o
    LEFT JOIN remote_device_snapshots rds ON rds.user_id = s.u AND rds.org_id = s.o
  `;
}

const resolveChatThreads$ = command(
  async (
    { get },
    scope: SyncFrontierScope,
    row: FrontierRow,
    since: number | undefined,
    bucket: string,
  ): Promise<SyncFrontierStream> => {
    if (since !== undefined && row.ctCursorValid && since <= row.ctHead) {
      return since === row.ctHead
        ? { action: "upToDate", headSeq: row.ctHead }
        : { action: "delta", headSeq: row.ctHead };
    }
    if (!row.ctSnapKey) {
      return {
        action: "snapshot",
        headSeq: row.ctHead,
        url: null,
        throughSeq: 0,
        latestEventId: null,
        hasTail: row.ctHead > 0,
      };
    }
    if (
      !isOwnedChatThreadSnapshotObjectKey(
        row.ctSnapKey,
        scope.userId,
        scope.orgId,
      )
    ) {
      throw new Error("Invalid chat thread snapshot object key");
    }
    const url = await get(generatePresignedGetUrl(bucket, row.ctSnapKey));
    const throughSeq = row.ctSnapSeq ?? 0;
    return {
      action: "snapshot",
      headSeq: row.ctHead,
      url,
      throughSeq,
      latestEventId: row.ctSnapEventId,
      hasTail: row.ctHead > throughSeq,
    };
  },
);

const resolveProjects$ = command(
  async (
    { get, set },
    args: {
      readonly scope: SyncFrontierScope;
      readonly row: FrontierRow;
      readonly since: number | undefined;
      readonly bucket: string;
    },
    signal: AbortSignal,
  ): Promise<SyncFrontierStream> => {
    const { scope, row, since, bucket } = args;
    const expired =
      since !== undefined &&
      row.pSnapSeq !== null &&
      since < row.pSnapSeq &&
      (row.pOldest === null || since < row.pOldest - 1);
    if (since !== undefined && !expired && since <= row.pHead) {
      return since === row.pHead
        ? { action: "upToDate", headSeq: row.pHead }
        : { action: "delta", headSeq: row.pHead };
    }
    if (row.pSnapKey) {
      if (!isOwnedProjectSnapshotObjectKey(scope, row.pSnapKey)) {
        throw new Error("Invalid project snapshot object key");
      }
      const url = await get(generatePresignedGetUrl(bucket, row.pSnapKey));
      signal.throwIfAborted();
      const throughSeq = row.pSnapSeq ?? 0;
      return {
        action: "snapshot",
        headSeq: row.pHead,
        url,
        throughSeq,
        latestEventId: row.pSnapEventId,
        hasTail: row.pHead > throughSeq,
      };
    }
    if (!row.pHasRows && row.pHead === 0) {
      return {
        action: "snapshot",
        headSeq: 0,
        url: null,
        throughSeq: 0,
        latestEventId: null,
        hasTail: false,
      };
    }
    const published = await set(publishProjectSnapshot$, scope, signal);
    signal.throwIfAborted();
    const headSeq = Math.max(row.pHead, published.latestSeqId);
    return {
      action: "snapshot",
      headSeq,
      url: "url" in published ? published.url : null,
      throughSeq: published.latestSeqId,
      latestEventId: published.latestEventId,
      hasTail: headSeq > published.latestSeqId,
    };
  },
);

const resolveArtifacts$ = command(
  async (
    { get },
    scope: SyncFrontierScope,
    row: FrontierRow,
    since: number | undefined,
    bucket: string,
  ): Promise<SyncFrontierStream> => {
    const base = contiguousStreamDecision(
      since,
      row.aHead,
      row.aOldest,
      row.aSnapSeq,
    );
    if (base.action !== "snapshot" || !row.aSnapKey || row.aSnapSeq === null) {
      return base;
    }
    if (!isOwnedArtifactSnapshotObjectKey(scope, row.aSnapKey)) {
      throw new Error("Invalid artifact snapshot path");
    }
    const tailContiguous =
      row.aSnapSeq === row.aHead ||
      (row.aOldest !== null && row.aOldest <= row.aSnapSeq + 1);
    if (!tailContiguous) {
      return base;
    }
    const url = await get(generatePresignedGetUrl(bucket, row.aSnapKey));
    return {
      action: "snapshot",
      headSeq: row.aHead,
      url,
      throughSeq: row.aSnapSeq,
      hasTail: row.aHead > row.aSnapSeq,
    };
  },
);

export const readSyncFrontier$ = command(
  async (
    { get, set },
    scope: SyncFrontierScope,
    query: SyncFrontierQuery,
    signal: AbortSignal,
  ): Promise<SyncFrontierResponse> => {
    // One MVCC snapshot across all seven member-scoped event streams.
    const [row]: FrontierRow[] = parseRawRows(
      frontierRowSchema,
      await get(rawSqlReadDb$).execute(frontierSql(scope, query.chatThreads)),
    );
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Missing sync frontier row");
    }
    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const [chatThreads, projects, artifacts] = await Promise.all([
      set(resolveChatThreads$, scope, row, query.chatThreads, bucket),
      set(
        resolveProjects$,
        { scope, row, since: query.projects, bucket },
        signal,
      ),
      set(resolveArtifacts$, scope, row, query.artifacts, bucket),
    ]);
    signal.throwIfAborted();

    return {
      userId: scope.userId,
      orgId: scope.orgId,
      chatThreads,
      projects,
      artifacts,
      artifactFavorites: contiguousStreamDecision(
        query.artifactFavorites,
        row.fHead,
        row.fOldest,
        row.fSnapSeq,
      ),
      connectorAccounts: connectorStreamDecision(
        query.connectorAccounts,
        row.caHead,
        row.caCheckpoint,
      ),
      connectorPermissions: connectorStreamDecision(
        query.connectorPermissions,
        row.cpHead,
        row.cpCheckpoint,
      ),
      devices: contiguousStreamDecision(
        query.devices,
        row.dHead,
        row.dOldest,
        row.dSnapSeq,
      ),
    };
  },
);
