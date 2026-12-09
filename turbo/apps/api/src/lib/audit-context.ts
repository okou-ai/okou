import { AsyncLocalStorage } from "node:async_hooks";
import { singleton } from "./singleton";

const context = singleton(() => {
  return new AsyncLocalStorage<{
    readonly auth: {
      readonly tokenType: string;
      readonly userId: string;
      readonly runId?: string;
    };
    readonly requestId: string;
    readonly source: string;
  }>();
});

export function withAuditContext<T>(
  value: NonNullable<ReturnType<ReturnType<typeof context>["getStore"]>>,
  work: () => T,
): T {
  return context().run(value, work);
}

export function currentAuditContext() {
  return context().getStore();
}
