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

function ctCursorCheckSql(userId: string, orgId: string, ctSince: number) {
  if (ctSince === 0) {
    return sql`COALESCE((SELECT latest_event_seq_id FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId}), 0) = 0`;
  }
  return sql`(
    EXISTS(SELECT 1 FROM chat_thread_events WHERE user_id=${userId} AND org_id=${orgId} AND seq_id=${ctSince})
    OR EXISTS(SELECT 1 FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId} AND latest_event_seq_id=${ctSince})
  )`;
}

function frontierSql(scope: SyncFrontierScope, ctSince: number | undefined) {
  const { userId, orgId } = scope;
  const ctCursorCheck =
    ctSince === undefined
      ? sql`false`
      : ctCursorCheckSql(userId, orgId, ctSince);
  return sql`
    SELECT
      GREATEST(
        COALESCE((SELECT seq_id FROM chat_thread_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id DESC LIMIT 1), 0),
        COALESCE((SELECT latest_event_seq_id FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId}), 0)
      )::float8 AS "ctHead",
      (SELECT object_key FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "ctSnapKey",
      (SELECT latest_event_id FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "ctSnapEventId",
      (SELECT latest_event_seq_id::float8 FROM chat_thread_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "ctSnapSeq",
      ${ctCursorCheck} AS "ctCursorValid",

      GREATEST(
        COALESCE((SELECT seq_id FROM project_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id DESC LIMIT 1), 0),
        COALESCE((SELECT latest_event_seq_id FROM project_snapshots WHERE user_id=${userId} AND org_id=${orgId}), 0)
      )::float8 AS "pHead",
      (SELECT seq_id::float8 FROM project_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id ASC LIMIT 1) AS "pOldest",
      (SELECT object_key FROM project_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "pSnapKey",
      (SELECT latest_event_id FROM project_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "pSnapEventId",
      (SELECT latest_event_seq_id::float8 FROM project_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "pSnapSeq",
      EXISTS(SELECT 1 FROM projects WHERE user_id=${userId} AND org_id=${orgId}) AS "pHasRows",

      COALESCE((SELECT last_seq_id FROM artifact_event_sequences WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "aHead",
      (SELECT seq_id::float8 FROM artifact_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id ASC LIMIT 1) AS "aOldest",
      (SELECT object_key FROM artifact_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "aSnapKey",
      (SELECT through_seq::float8 FROM artifact_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "aSnapSeq",

      COALESCE((SELECT last_seq_id FROM user_artifact_event_sequences WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "fHead",
      (SELECT seq_id::float8 FROM user_artifact_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id ASC LIMIT 1) AS "fOldest",
      (SELECT through_seq::float8 FROM user_artifact_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "fSnapSeq",

      COALESCE((SELECT last_seq_id FROM connector_event_sequences WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "caHead",
      COALESCE((SELECT through_seq FROM connector_snapshots WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "caCheckpoint",

      COALESCE((SELECT last_seq_id FROM connector_permission_event_sequences WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "cpHead",
      COALESCE((SELECT through_seq FROM connector_permission_snapshots WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "cpCheckpoint",

      COALESCE((SELECT last_seq_id FROM remote_device_event_sequences WHERE user_id=${userId} AND org_id=${orgId}), 0)::float8 AS "dHead",
      (SELECT seq_id::float8 FROM remote_device_events WHERE user_id=${userId} AND org_id=${orgId} ORDER BY seq_id ASC LIMIT 1) AS "dOldest",
      (SELECT through_seq::float8 FROM remote_device_snapshots WHERE user_id=${userId} AND org_id=${orgId}) AS "dSnapSeq"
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
