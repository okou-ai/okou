import { runWebhookContract } from "@okouai/api-contracts/contracts/webhooks";
import { randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { rm } from "node:fs/promises";

import { guestStreams } from "../../../test/fixtures/guest-streams";
import {
  target,
  endpointId,
  tickets,
} from "../../../commands/__tests__/forwarding";
import { http, HttpResponse } from "msw";
import { it, expect, vi } from "vitest";
import { agentContextFixture } from "../../../test/fixtures/agent-context";
import { testContext } from "../../../test/cli-context";
import { piContextService } from "../agent-context";
import { publishSandbox } from "../sandbox-node";
import { openCliTunnel } from "../tunnel";

const fixture = testContext();

// Replace the Runner helper process at its stdin/stdout boundary.
vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return {
    ...original,
    spawn(file: string) {
      expect(file).toBe("/usr/local/bin/runner-rpc-client");
      return original.spawn(process.execPath, [
        "-e",
        `
        let input = "";
        process.stdin.on("data", chunk => input += chunk);
        process.stdin.on("end", () => {
          const { method, params } = JSON.parse(input);
          const data = method === "run.diagnostics" && params.live
            ? {connectors: ["axiom", "clerk", "axiom"]} : {};
          process.stdout.end(JSON.stringify({ type: "result", data }));
        });
      `,
      ]);
    },
  };
});

it("replays a visited computer and live connectors without a task summary", async ({
  onTestFinished,
}) => {
  const guest = await agentContextFixture();
  const run = guest.env.OKOU_RUN_ID;
  vi.stubEnv("OKOU_TOKEN", guest.env.OKOU_TOKEN);
  vi.stubEnv("OKOU_RUN_ACTIVITY", "1");
  vi.stubEnv("OKOU_ACTIVITY_SNAPSHOT", guest.activity);
  const snapshots = new EventEmitter();
  const saved = once(snapshots, "saved");
  let writes = 0;
  const connectionId = randomUUID();
  const nodeId = randomUUID();
  const ticketExp = Math.floor(Date.now() / 1000) + 300;
  fixture.use(
    http.post(
      "https://api.okou.ai/api/webhooks/run/activity",
      async ({ request }) => {
        writes++;
        const { provisionalActivity } = runWebhookContract.activity.body.parse(
          await request.json(),
        );
        snapshots.emit("saved", provisionalActivity);
        return HttpResponse.json({ activity: null });
      },
    ),
    http.post(tickets, () => {
      return HttpResponse.json({
        service: "network",
        ticket: "ticket",
        ticketExp,
        target: target(nodeId),
      });
    }),
  );
  const lifetime = new AbortController();
  const publishing = publishSandbox(
    {
      ports: [],
      context: piContextService(() => {
        return undefined;
      }),
      log: console.error,
      ready: () => {},
    },
    lifetime.signal,
  );
  onTestFinished(async () => {
    lifetime.abort();
    await publishing;
    await rm("/tmp/okou-computers-" + run, { recursive: true, force: true });
  });
  await guest.register();
  guestStreams(
    run,
    {
      control: () => {
        return {
          type: "welcome",
          version: 3,
          endpointId,
          nodeId,
          kind: "standalone",
          nodeVersion: "1.8.0",
          services: ["svc:network"],
          limits: { maxStreams: 128 },
          sessionId: "session",
          ticketExp,
        };
      },
    },
    guest.node,
  );
  const tunnel = await openCliTunnel({
    connectionId,
    service: "network",
    services: ["tcp"],
  });
  tunnel.close("completed before opening the panel");
  expect(writes).toBe(0);
  const panel = {
    connectors: ["axiom", "clerk"],
    connections: [connectionId],
  };
  const viewer = guest.connect("T");
  expect((await viewer.next()).panel).toStrictEqual(panel);
  const closed = once(viewer.socket, "close");
  viewer.socket.end();
  await closed;
  await guest.record("Visited computer");
  const next = guest.connect("T");
  expect((await next.next()).panel).toStrictEqual(panel);
  expect((await saved)[0]).toStrictEqual({ panel: { ...panel, tasks: [] } });
  expect(writes).toBe(1);
  next.socket.destroy();
});
