import { singleton } from "../lib/singleton";
import { settleIncludingAbort } from "../signals/utils";
import {
  createIsolatedDatabase,
  type IsolatedTestDatabase,
} from "./pglite-database";

interface CaseDatabase {
  sharedAccessed: boolean;
  isolated?: Promise<IsolatedTestDatabase>;
  ready?: IsolatedTestDatabase;
}

interface DatabaseState {
  snapshotPath: string;
  prepared?: Promise<IsolatedTestDatabase>;
  current?: CaseDatabase;
}

// Cases in a file run serially. Database selection needs no async-local scope.
const state = singleton((): DatabaseState => {
  return { snapshotPath: "" };
});

export function configureCaseDatabase(snapshotPath: string): void {
  state().snapshotPath = snapshotPath;
}

/** Own the pending copy before the setup hook can time out. */
export async function prepareIsolatedBaseline(
  onFinished: (cleanup: () => Promise<void>) => void,
): Promise<void> {
  const scope = state();
  const pending = createIsolatedDatabase(scope.snapshotPath);
  scope.prepared = pending;
  onFinished(async () => {
    if (scope.prepared !== pending) {
      return;
    }
    scope.prepared = undefined;
    // Setup reports creation failures. Only successful restores need closing.
    const unused = await settleIncludingAbort(pending);
    if (unused.ok) {
      await unused.value.close();
    }
  });
  await pending;
}

/** testContext owns disposal after request cleanup and tracked background work. */
export function beginCaseDatabase(): () => Promise<void> {
  const scope = state();
  const current: CaseDatabase = { sharedAccessed: false };
  scope.current = current;
  return async () => {
    const closed = await settleIncludingAbort(async () => {
      const isolated = await current.isolated;
      await isolated?.close();
    });
    // A timed-out finished hook can resume after the next case has started.
    if (scope.current === current) {
      scope.current = undefined;
    }
    if (!closed.ok) {
      throw closed.error;
    }
  };
}

/** Called by setupApp before any fixture or application database access. */
export async function initializeCaseDatabase(): Promise<void> {
  const scope = state();
  const { current, snapshotPath } = scope;
  if (!current) {
    throw new Error("Database isolation requires an active test case");
  }
  if (current.sharedAccessed) {
    throw new Error(
      "Call setupApp({ isolatePg: true }) before accessing the database",
    );
  }
  if (!snapshotPath) {
    throw new Error("The API test database snapshot was not provided");
  }
  if (!current.isolated) {
    current.isolated = scope.prepared ?? createIsolatedDatabase(snapshotPath);
    scope.prepared = undefined;
  }
  current.ready = await current.isolated;
}

export function caseDatabase() {
  const current = state().current;
  if (!current) {
    return undefined;
  }
  if (current.isolated && !current.ready) {
    throw new Error(
      "Await setupApp({ isolatePg: true }) before accessing the database",
    );
  }
  if (current.ready) {
    return current.ready.database;
  }
  current.sharedAccessed = true;
  return undefined;
}
