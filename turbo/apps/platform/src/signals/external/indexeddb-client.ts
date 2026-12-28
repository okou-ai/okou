import {
  clientTelemetryOutcomeForError,
  recordClientTelemetry,
  startClientTelemetryMeasurement,
  type ClientTelemetryOperation,
  type IndexedDbDatabase,
} from "../../lib/client-telemetry.ts";
import { onRejection } from "../utils.ts";

interface IndexedDbTransactionLike {
  readonly done: Promise<unknown>;
  readonly mode: IDBTransactionMode;
}

interface IndexedDbTransactionDetails {
  readonly database: IndexedDbDatabase;
  /** Stable operation shape only. Never include keys, ranges, or values. */
  readonly template: string;
  readonly transaction_mode: IDBTransactionMode;
}

export type TrackIndexedDbRequest = <TResult>(
  request: Promise<TResult>,
) => Promise<TResult>;

export async function runIndexedDbTransaction<
  TTransaction extends IndexedDbTransactionLike,
  TResult,
>(
  details: IndexedDbTransactionDetails,
  createTransaction: () => TTransaction,
  execute: (
    transaction: TTransaction,
    trackRequest: TrackIndexedDbRequest,
  ) => Promise<TResult>,
): Promise<TResult> {
  const creationMeasurement = startClientTelemetryMeasurement();
  const creationOperation = {
    event_name: "indexeddb.transaction.create",
    database: details.database,
    template: details.template,
    transaction_mode: details.transaction_mode,
  } satisfies ClientTelemetryOperation;
  // eslint-disable-next-line ccstate/no-on-rejection -- 存量 2026/10/21: transaction-creation telemetry.
  const transaction = await onRejection(createTransaction, (error) => {
    recordClientTelemetry(
      creationMeasurement,
      creationOperation,
      clientTelemetryOutcomeForError(error),
    );
  });
  const measurement = startClientTelemetryMeasurement();
  recordClientTelemetry(creationMeasurement, creationOperation, "success");
  let requestCount = 0;
  const trackRequest: TrackIndexedDbRequest = (request) => {
    requestCount += 1;
    return request;
  };

  // A request can fail before the transaction aborts, or the commit can
  // fail after all requests succeed. Observe both from the outset and
  // preserve the request failure when the abort is a consequence of it.
  const run = async () => {
    return await execute(transaction, trackRequest);
  };
  const [request, commit] = await Promise.allSettled([run(), transaction.done]);
  const operation = {
    event_name: "indexeddb.transaction",
    database: details.database,
    template: details.template,
    transaction_mode: transaction.mode,
    request_count: requestCount,
  } satisfies ClientTelemetryOperation;
  function fail(error: unknown): never {
    recordClientTelemetry(
      measurement,
      operation,
      clientTelemetryOutcomeForError(error),
    );
    throw error;
  }
  if (request.status === "rejected") {
    fail(request.reason);
  }
  if (commit.status === "rejected") {
    fail(commit.reason);
  }
  recordClientTelemetry(measurement, operation, "success");
  return request.value;
}
