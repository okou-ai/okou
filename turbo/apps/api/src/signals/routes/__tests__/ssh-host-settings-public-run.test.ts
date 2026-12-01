import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { chatRemoteAccessRoutes } from "../chat-remote-access";
import { runnerSshRoutes } from "../runner-ssh";
import { sshConnectionsRoutes } from "../ssh-connections";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";

const context = testContext();
const hosts = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const remote = setupApp({ context, routes: chatRemoteAccessRoutes })(
  chatRemoteAccessContract,
);
const runner = setupApp({ context, routes: runnerSshRoutes })(
  runnerSshContract,
);

function observedKey(marker: number) {
  return {
    algorithm: "ssh-ed25519" as const,
    fingerprint: `SHA256:${Buffer.alloc(32, marker).toString("base64").slice(0, -1)}`,
  };
}

test(
  "ssh-connections-005 keeps SSH inventory and Runner credentials coherent through edits, trust resets and deletion",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const { actor } = owner;
    const id = randomUUID();
    const privateKey = "  synthetic release key\n";
    const passphrase = " synthetic release passphrase ";
    const originalKey = observedKey(1);
    useSecretKmsProbe();
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const headers = { authorization: "Bearer clerk-session" };
    const params = { connectionId: id };
    const created = await accept(
      hosts.create({
        headers,
        body: {
          id,
          displayName: "  Production  ",
          host: "  BÜCHER.Example.  ",
          credential: inlineSshKey("  deploy  ", privateKey, passphrase),
        },
      }),
      [201],
    );
    expect(created.body).toMatchObject({
      id,
      displayName: "Production",
      host: "xn--bcher-kva.example",
      port: 22,
      username: "deploy",
      generation: 1,
      learnedHostKey: null,
    });
    expect(JSON.stringify(created.body)).not.toMatch(
      /privateKey|passphrase|vm0secret:/u,
    );
    const [summary, list] = await Promise.all([
      accept(hosts.summary({ headers }), [200]),
      accept(hosts.list({ headers }), [200]),
    ]);
    expect(summary.body).toStrictEqual({ configuredCount: 1 });
    expect(list.body.connections).toStrictEqual([created.body]);
    await accept(
      remote.updateHostDefault({
        headers,
        params: { protocol: "ssh", ...params },
        body: { enabled: true },
      }),
      [200],
    );

    const run = await owner.sendChatRun(actor, {
      prompt: "Read my configured release host",
    });
    await owner.executionInput(run.runId);
    const { runnerId, heartbeatGeneration } = createRunsApi(
      context,
    ).dispatchedRun(run.runId);
    const onRun = {
      headers: {
        authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
      },
      params: { runId: run.runId },
    };
    const runnerHost = {
      connectionId: id,
      runnerIdentity: { runnerId, heartbeatGeneration },
    };
    const resolve = () => {
      return accept(runner.resolve({ ...onRun, body: runnerHost }), [200]);
    };
    const pin = (
      expectedGeneration: number,
      observedHostKey: ReturnType<typeof observedKey>,
    ) => {
      return accept(
        runner.pin({
          ...onRun,
          body: { ...runnerHost, expectedGeneration, observedHostKey },
        }),
        [200],
      );
    };
    const update = (body: Parameters<typeof hosts.update>[0]["body"]) => {
      return accept(hosts.update({ headers, params, body }), [200]);
    };
    const reset = (expectedGeneration: number) => {
      return accept(
        hosts.resetHostKey({ headers, params, body: { expectedGeneration } }),
        [200],
      );
    };

    expect((await resolve()).body).toMatchObject({
      outcome: "resolved",
      privateKey,
      passphrase,
    });
    expect((await pin(1, originalKey)).body).toStrictEqual({
      outcome: "pinned",
      generation: 2,
    });
    expect(
      (
        await update({
          expectedGeneration: 2,
          displayName: "Renamed",
          credential: inlineSshKey("operator", privateKey, passphrase),
        })
      ).body,
    ).toMatchObject({
      generation: 3,
      username: "operator",
      displayName: "Renamed",
      learnedHostKey: originalKey,
    });
    expect(
      (
        await update({
          expectedGeneration: 3,
          credential: inlineSshKey("operator", "replacement\n"),
        })
      ).body,
    ).toMatchObject({ generation: 4, learnedHostKey: originalKey });
    expect((await resolve()).body).toMatchObject({
      outcome: "resolved",
      privateKey: "replacement\n",
      passphrase: null,
    });
    expect(
      (
        await update({
          expectedGeneration: 4,
          host: "2001:0DB8:0:0::1",
          port: 2222,
        })
      ).body,
    ).toMatchObject({
      generation: 5,
      host: "2001:db8::1",
      port: 2222,
      learnedHostKey: null,
    });
    expect((await pin(5, observedKey(2))).body).toStrictEqual({
      outcome: "pinned",
      generation: 6,
    });
    expect((await reset(6)).body).toMatchObject({
      generation: 7,
      learnedHostKey: null,
    });
    expect((await reset(7)).body).toMatchObject({
      generation: 8,
      learnedHostKey: null,
    });

    const [staleUpdate, staleReset] = await Promise.all([
      accept(
        hosts.update({
          headers,
          params,
          body: { expectedGeneration: 7, displayName: "Stale" },
        }),
        [409],
      ),
      accept(
        hosts.resetHostKey({
          headers,
          params,
          body: { expectedGeneration: 7 },
        }),
        [409],
      ),
    ]);
    expect(staleUpdate.body.error.message).toContain("modified");
    expect(staleReset.body.error.message).toContain("modified");
    await accept(
      hosts.delete({ headers, params, body: { expectedGeneration: 8 } }),
      [204],
    );
    const remaining = await accept(hosts.summary({ headers }), [200]);
    expect(remaining.body).toStrictEqual({ configuredCount: 0 });
  },
);
