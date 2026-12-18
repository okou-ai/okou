import { describe, expect, it } from "vitest";
import { webhookTelemetryContract } from "@okouai/api-contracts/contracts/webhooks";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();

function ingestedSandboxOpEvents(): Record<string, unknown>[] {
  const targetDataset = `vm0-sandbox-op-log-${env("AXIOM_DATASET_SUFFIX")}`;
  return context.mocks.axiom.clients.flatMap((client) => {
    return client.ingest.mock.calls.flatMap(([dataset, payload]) => {
      if (dataset !== targetDataset || !Array.isArray(payload)) {
        return [];
      }
      return payload.filter((item): item is Record<string, unknown> => {
        return item !== null && typeof item === "object";
      });
    });
  });
}

describe("telemetry webhook network operation metrics", () => {
  it("attributes first inference timings and network metrics after run completion", async () => {
    const owner = await publicChatActor(context);
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Summarize telemetry metrics",
    });
    const execution = await owner.executionInput(run.runId);
    const telemetry = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(webhookTelemetryContract);

    const t1 = nowDate().toISOString();
    const t2 = new Date(nowDate().getTime() + 2500).toISOString();
    const headers = { authorization: `Bearer ${execution.sandboxToken}` };
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: run.runId, exitCode: 0, completion: {} },
      headers,
      [200],
    );

    for (const client of context.mocks.axiom.clients) {
      client.ingest.mockClear();
    }

    await accept(
      telemetry.send({
        headers,
        body: {
          runId: run.runId,
          runnerHostname: "runner-metrics.okou.test",
          runnerVersion: "1.2.3",
          sandboxOperations: [
            {
              ts: t1,
              action_type: "spawn_to_first_llm_request",
              duration_ms: 800,
              success: true,
            },
            {
              ts: t1,
              action_type: "api_to_first_llm_request",
              duration_ms: 950,
              success: true,
            },
          ],
          networkLogs: [
            {
              timestamp: t1,
              type: "dns",
              host: "openrouter.ai",
              request_size: 9999,
              response_size: 9999,
              latency_ms: 999_999,
            },
            {
              timestamp: t1,
              type: "http",
              firewall_name: "model-provider:openrouter",
              status: 200,
              latency_ms: 1450,
              request_size: 12_000,
              response_size: 3500,
            },
            {
              timestamp: t2,
              type: "http",
              firewall_name: "model-provider:anthropic",
              status: 502,
              latency_ms: 320,
              request_size: 4000,
              response_size: 250,
              error: "upstream_502",
            },
            {
              timestamp: t2,
              type: "http",
              firewall_name: "github",
              status: 200,
              latency_ms: 640,
              request_size: 500,
              response_size: 1200,
            },
            {
              timestamp: t2,
              type: "tcp",
              host: "203.0.113.10",
              port: 443,
              latency_ms: 45_000,
              request_size: 8000,
              response_size: 20_000,
            },
            {
              timestamp: t2,
              type: "udp",
              host: "203.0.113.20",
              port: 443,
              request_size: 1500,
            },
          ],
        },
      }),
      [200],
    );

    const events = ingestedSandboxOpEvents().filter((event) => {
      return event.run_id === run.runId;
    });

    expect(events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          op_type: "spawn_to_first_llm_request",
          framework: execution.cliAgentType,
          duration_ms: 800,
        }),
        expect.objectContaining({
          op_type: "api_to_first_llm_request",
          framework: execution.cliAgentType,
          duration_ms: 950,
        }),
      ]),
    );

    const modelRequests = events.filter((event) => {
      return event.op_type === "model_provider_request";
    });
    expect(modelRequests).toStrictEqual([
      expect.objectContaining({
        _time: t1,
        source: "sandbox",
        op_type: "model_provider_request",
        sandbox_type: "runner",
        run_id: run.runId,
        user_id: owner.actor.userId,
        duration_ms: 1450,
        success: true,
        firewall_name: "model-provider:openrouter",
        http_status: 200,
        request_size: 12_000,
        response_size: 3500,
        runner_hostname: "runner-metrics.okou.test",
        runner_version: "1.2.3",
      }),
      expect.objectContaining({
        _time: t2,
        source: "sandbox",
        op_type: "model_provider_request",
        sandbox_type: "runner",
        run_id: run.runId,
        user_id: owner.actor.userId,
        duration_ms: 320,
        success: false,
        firewall_name: "model-provider:anthropic",
        http_status: 502,
        request_size: 4000,
        response_size: 250,
        runner_hostname: "runner-metrics.okou.test",
        runner_version: "1.2.3",
      }),
    ]);

    const summaries = events.filter((event) => {
      return event.op_type === "sandbox_network_summary";
    });
    expect(summaries).toStrictEqual([
      expect.objectContaining({
        source: "sandbox",
        op_type: "sandbox_network_summary",
        sandbox_type: "runner",
        run_id: run.runId,
        user_id: owner.actor.userId,
        duration_ms: 45_000,
        success: true,
        net_tx_bytes: 26_000,
        net_rx_bytes: 24_950,
        max_conn_duration_ms: 45_000,
        conn_count: 4,
        runner_hostname: "runner-metrics.okou.test",
        runner_version: "1.2.3",
      }),
    ]);
  });

  it("omits network summary and model request ops for dns-only batches", async () => {
    const owner = await publicChatActor(context);
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Check dns-only network telemetry",
    });
    const execution = await owner.executionInput(run.runId);
    const telemetry = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(webhookTelemetryContract);

    for (const client of context.mocks.axiom.clients) {
      client.ingest.mockClear();
    }

    await accept(
      telemetry.send({
        headers: { authorization: `Bearer ${execution.sandboxToken}` },
        body: {
          runId: run.runId,
          networkLogs: [
            {
              timestamp: nowDate().toISOString(),
              type: "dns",
              host: "example.com",
            },
          ],
        },
      }),
      [200],
    );

    const networkOps = ingestedSandboxOpEvents().filter((event) => {
      return (
        event.run_id === run.runId &&
        (event.op_type === "model_provider_request" ||
          event.op_type === "sandbox_network_summary")
      );
    });
    expect(networkOps).toStrictEqual([]);
  });
});
