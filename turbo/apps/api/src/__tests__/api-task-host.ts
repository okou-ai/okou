import { singleton } from "../lib/singleton";
import { settleIncludingAbort } from "../signals/utils";

// Local equivalent of accepting a Workflow.create call. The API supplies the
// real entry point and the fresh consumer graph. Keep every outcome until
// test teardown, including tasks scheduled by another task.
const pending = singleton(() => {
  return new Set<Promise<Awaited<ReturnType<typeof settleIncludingAbort>>>>();
});

export function createLocalTask(
  _id: string,
  execute: () => Promise<string>,
): Promise<void> {
  pending().add(settleIncludingAbort(execute));
  return Promise.resolve();
}

export async function flushApiTasksForTest(): Promise<void> {
  const errors: unknown[] = [];
  while (pending().size) {
    const current = [...pending()];
    pending().clear();
    const results = await Promise.all(current);
    for (const result of results) {
      if (!result.ok) {
        errors.push(result.error);
      } else if (result.value === "failed" || result.value === "deferred") {
        errors.push(new Error(`Workflow delivery ended as ${result.value}`));
      }
    }
  }
  if (errors.length) {
    throw errors[0];
  }
}
