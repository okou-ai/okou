import assert from "node:assert/strict";
import { test } from "node:test";

import "../src/__tests__/global-setup-env.ts";
import {
  observeWaitUntilLifecycle,
  waitUntil,
} from "../src/signals/context/wait-until.ts";

test(
  "a pending nested task is identified before drain and keeps its own duration",
  { timeout: 15_000 },
  async () => {
    const parent = Promise.withResolvers();
    const child = Promise.withResolvers();
    const slow = Promise.withResolvers();
    const complete = Promise.withResolvers();
    const warnings = [];
    await observeWaitUntilLifecycle(
      () => {
        waitUntil(
          "publish",
          (async () => {
            await parent.promise;
            waitUntil("publish", child.promise);
          })(),
        );
      },
      (task) => {
        warnings.push(task);
        slow.resolve(task);
      },
      complete.resolve,
    );
    parent.resolve();
    const pending = await slow.promise;
    child.resolve();
    const result = await complete.promise;
    assert.equal(pending.task_name, "publish");
    assert.equal(pending.task_status, "pending");
    assert.ok(pending.duration_ms >= 4990);
    assert.equal(warnings.length, 1);
    assert.equal(result.taskCount, 2);
    assert.equal(result.failureCount, 0);
    const [first, second] = result.tasks;
    assert.notEqual(first.task_id, pending.task_id);
    assert.equal(second.task_id, pending.task_id);
    assert.equal(second.task_status, "fulfilled");
    assert.ok(second.duration_ms >= pending.duration_ms);
    assert.ok(first.duration_ms < pending.duration_ms);
  },
);

test("overlapping requests account for rejected and fulfilled tasks independently", async () => {
  const failed = Promise.withResolvers();
  const first = Promise.withResolvers();
  const second = Promise.withResolvers();
  await observeWaitUntilLifecycle(
    () => {
      waitUntil("send", failed.promise);
    },
    assert.fail,
    first.resolve,
  );
  await observeWaitUntilLifecycle(
    () => {
      waitUntil("send", Promise.resolve());
    },
    assert.fail,
    second.resolve,
  );
  const success = await second.promise;
  failed.reject(new globalThis.DOMException("Cancelled", "AbortError"));
  const failure = await first.promise;
  assert.equal(success.taskCount, 1);
  assert.equal(success.failureCount, 0);
  assert.equal(success.tasks[0].task_status, "fulfilled");
  assert.equal(failure.taskCount, 1);
  assert.equal(failure.failureCount, 1);
  assert.equal(failure.tasks[0].task_status, "rejected");
});
