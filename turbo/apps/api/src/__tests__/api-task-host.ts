import { singleton } from "../lib/singleton";
import { settleIncludingAbort } from "../signals/utils";

// Track both Worker lifetime extensions and Workflow deliveries, including
// any children they schedule after the HTTP response.
const pending = singleton(() => {
  return new Set<Promise<Awaited<ReturnType<typeof settleIncludingAbort>>>>();
});

export const webChatHost = Object.freeze({
  waitUntil(publication: Promise<unknown>) {
    pending().add(settleIncludingAbort(publication));
  },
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
    // Concurrent sends can drain the same batch. Keep it visible to every
    // caller until it settles, and leave newly scheduled children for the loop.
    const results = await Promise.all(current);
    for (const task of current) {
      pending().delete(task);
    }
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
