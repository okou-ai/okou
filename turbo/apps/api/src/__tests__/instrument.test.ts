import { IncomingMessage } from "node:http";
import { Socket } from "node:net";
import { describe, expect, it, vi } from "vitest";

import { testContext } from "./test-context";

const context = testContext();

async function importInstrument(
  configureEnv?: (
    envModule: Pick<typeof import("../lib/env"), "mockEnv">,
  ) => void,
): Promise<void> {
  vi.resetModules();
  const { mockEnv } = await import("../lib/env");
  configureEnv?.({ mockEnv });
  await import("../instrument");
}

describe("instrument", () => {
  it("registers OpenTelemetry with api metadata and an OTLP Axiom exporter", async () => {
    const { OTLPTraceExporter } =
      await import("@opentelemetry/exporter-trace-otlp-http");
    await importInstrument((envModule) => {
      envModule.mockEnv("GIT_COMMIT_SHA", "abc123");
    });

    expect(context.mocks.otel.registerOTel).toHaveBeenCalledWith(
      expect.objectContaining({
        attributes: {
          "service.version": "abc123",
        },
        serviceName: "vm0-api",
        traceExporter: expect.any(OTLPTraceExporter),
      }),
    );
  });

  it("does not initialize Sentry without a DSN", async () => {
    await importInstrument((envModule) => {
      envModule.mockEnv("SENTRY_DSN", undefined);
    });

    expect(context.mocks.sentry.init).not.toHaveBeenCalled();
  });

  it("does not initialize Sentry outside production", async () => {
    await importInstrument((envModule) => {
      envModule.mockEnv(
        "SENTRY_DSN",
        "https://examplePublicKey@o0.ingest.sentry.io/0",
      );
      envModule.mockEnv("ENV", "preview");
    });

    expect(context.mocks.sentry.init).not.toHaveBeenCalled();
  });

  it("initializes Sentry with api metadata", async () => {
    await importInstrument((envModule) => {
      envModule.mockEnv(
        "SENTRY_DSN",
        "https://examplePublicKey@o0.ingest.sentry.io/0",
      );
      envModule.mockEnv("ENV", "production");
      envModule.mockEnv("GIT_COMMIT_SHA", "abc123");
    });

    expect(context.mocks.sentry.init).toHaveBeenCalledWith(
      expect.objectContaining({
        dsn: "https://examplePublicKey@o0.ingest.sentry.io/0",
        beforeSendLog: expect.any(Function),
        environment: "production",
        initialScope: {
          tags: {
            app: "api",
          },
        },
        beforeSend: expect.any(Function),
        beforeBreadcrumb: expect.any(Function),
        integrations: [
          {
            name: "Http",
            options: {
              spans: false,
              tracePropagation: false,
              ignoreOutgoingRequests: expect.any(Function),
              ignoreRequestBody: expect.any(Function),
            },
          },
          {
            name: "NodeFetch",
            options: {
              tracePropagation: false,
              ignoreOutgoingRequests: expect.any(Function),
            },
          },
        ],
        release: "abc123",
        dataCollection: expect.objectContaining({
          userInfo: false,
          httpBodies: ["incomingRequest"],
        }),
        shutdownTimeout: 500,
        enableOpenTelemetrySetup: false,
        tracesSampleRate: 0,
      }),
    );
    expect(context.mocks.sentry.httpIntegration).toHaveBeenCalledWith({
      spans: false,
      tracePropagation: false,
      ignoreOutgoingRequests: expect.any(Function),
      ignoreRequestBody: expect.any(Function),
    });
    expect(
      context.mocks.sentry.nativeNodeFetchIntegration,
    ).toHaveBeenCalledWith({
      tracePropagation: false,
      ignoreOutgoingRequests: expect.any(Function),
    });
    // Body capture happens before beforeSend. Keep this collection boundary
    // covered in addition to the real transport assertions in instrument-export.
    const ignoreBody =
      context.mocks.sentry.httpIntegration.mock.calls[0]?.[0]
        ?.ignoreRequestBody;
    const request = new IncomingMessage(new Socket());
    for (const url of [
      "/api/integrations/telegram/auth-callback?hash=synthetic",
      "/api/integrations/telegram/auth-callback?callbackProtocol=invalid",
      "/api/integrations/discord/oauth/callback?code=synthetic",
    ]) {
      expect(ignoreBody?.(url, request)).toBeTruthy();
    }
    expect(ignoreBody?.("/health", request)).toBeFalsy();
  });
});
