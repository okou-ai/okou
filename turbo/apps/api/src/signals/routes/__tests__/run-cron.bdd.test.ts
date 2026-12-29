import { randomUUID } from "node:crypto";

import { testContext } from "../../../__tests__/test-context";
import { nowDate } from "../../../lib/time";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);

describe("RUN-01..04 and CHAIN-RUN: run admission, runner, and visible reads", () => {
  it("run-cron.bdd-002 accepts an official runner heartbeat that reports a held reusable sandbox", async () => {
    const group = `vm0/cron-${randomUUID().slice(0, 8)}`;

    const response = await runs.requestHeartbeatRunner(true, [200], {
      runnerHostname: "runner-held.okou.app",
      group,
      heldSandboxStates: [
        {
          reuseKey: `thread:${randomUUID()}`,
          lastCompletedAt: nowDate().toISOString(),
          reusableSandbox: {
            profile: "vm0/default",
            sourceRunId: randomUUID(),
          },
        },
      ],
      ingressServiceActive: true,
    });

    expect(response.body).toStrictEqual({ ok: true });
  });

  it("run-cron.bdd-001 (1/4) accepts a member's chat message but rejects its Run without credits", async () => {
    const { member } = await uncreditedMemberWithRunnerGroup();

    const rejection = await runs.readThreadRunRejection(member, {
      prompt: "Summarize today's work",
    });

    expect(rejection).toBe("insufficient_credits");
  });

  it("run-cron.bdd-001 (2/4) shows no active Run in the queue and accepts the Runner heartbeat", async () => {
    const { member, group } = await uncreditedMemberWithRunnerGroup();
    await runs.readThreadRunRejection(member, {
      prompt: "Summarize today's work",
    });

    const queue = await runs.readRunQueue(member);
    const heartbeat = await runs.heartbeatRunner(group);

    expect(queue.body).toMatchObject({
      concurrency: { active: 0 },
      runningTasks: [],
    });
    expect(heartbeat.body).toStrictEqual({ ok: true });
  });
});

/** A member with a personal subscription model but no credits, and a Runner group. */
async function uncreditedMemberWithRunnerGroup() {
  const member = bdd.user();
  const [group] = await Promise.all([
    runs.configureRunnerGroup({ registerRunner: false }),
    runs.ensurePersonalSubscriptionModel(member),
  ]);
  return { member, group };
}
