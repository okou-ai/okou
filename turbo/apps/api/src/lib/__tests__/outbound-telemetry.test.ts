import { SpanKind, SpanStatusCode } from "@opentelemetry/api";
import {
  BasicTracerProvider,
  InMemorySpanExporter,
  SimpleSpanProcessor,
} from "@opentelemetry/sdk-trace-base";
import { describe, expect, it, onTestFinished } from "vitest";
import {
  containsCredentialPathUrl,
  isCredentialPathUrl,
  outboundSpanRedaction,
} from "../outbound-telemetry";

describe("outbound telemetry", () => {
  // Security regression at the telemetry SDK export boundary.
  it.each([
    {
      endpoint: "an outbound URL with special characters",
      safeUrl: "https://provider.example/media",
      rawUrl: String.raw`https://fixture-user:fixture-password@provider.example/media?signature=fixture-signature\fixture-suffix#'fixture-fragment`,
    },
    {
      endpoint: "Meta Ads token exchange",
      safeUrl: "https://graph.facebook.com/v22.0/oauth/access_token",
      rawUrl:
        "https://graph.facebook.com/v22.0/oauth/access_token?grant_type=fb_exchange_token&client_id=fixture-client&client_secret=fixture-secret&fb_exchange_token=fixture-token",
    },
    {
      endpoint: "Meta Ads profile lookup",
      safeUrl: "https://graph.facebook.com/v22.0/me",
      rawUrl:
        "https://graph.facebook.com/v22.0/me?fields=id%2Cname%2Cemail&access_token=fixture-token",
    },
  ])(
    "sanitizes $endpoint before every exporter",
    async ({ safeUrl, rawUrl: input }) => {
      const sinks = [new InMemorySpanExporter(), new InMemorySpanExporter()];
      const provider = new BasicTracerProvider({
        spanProcessors: [
          outboundSpanRedaction,
          ...sinks.map((sink) => {
            return new SimpleSpanProcessor(sink);
          }),
        ],
      });

      onTestFinished(async () => {
        await provider.shutdown();
      });

      const tracer = provider.getTracer("@vercel/otel/fetch");
      const rawUrl = new URL(input).href;
      const span = tracer.startSpan(`http GET ${rawUrl}`, {
        kind: SpanKind.CLIENT,
        attributes: {
          "http.url": rawUrl,
          "resource.name": rawUrl.slice(0, rawUrl.indexOf("?")),
        },
      });
      span.recordException(new Error(`Failed to reach "${rawUrl}"`));
      span.setStatus({
        code: SpanStatusCode.ERROR,
        message: `Failed to reach "${rawUrl}"`,
      });
      span.end();

      tracer
        .startSpan(`fetch GET ${safeUrl}`, {
          kind: SpanKind.CLIENT,
          attributes: { "http.url": safeUrl, "resource.name": safeUrl },
        })
        .end();
      await provider.forceFlush();

      for (const sink of sinks) {
        const exported = sink
          .getFinishedSpans()
          .map(({ name, attributes, status, events }) => {
            return { name, attributes, status, events };
          });
        expect(exported).toMatchObject([
          {
            name: `http GET ${safeUrl}`,
            attributes: { "http.url": safeUrl, "resource.name": safeUrl },
            status: {
              code: SpanStatusCode.ERROR,
              message: `Failed to reach "${safeUrl}"`,
            },
            events: [
              {
                name: "exception",
                attributes: {
                  "exception.message": `Failed to reach "${safeUrl}"`,
                },
              },
            ],
          },
          {
            name: `fetch GET ${safeUrl}`,
            attributes: { "http.url": safeUrl, "resource.name": safeUrl },
          },
        ]);
        expect(JSON.stringify(exported)).not.toMatch(
          /fixture-(?:user|password|signature|suffix|fragment|secret|token)/u,
        );
      }
    },
  );

  it("detects credential-bearing URLs before capture and inside parent errors", () => {
    const sensitiveUrls = [
      "https://api.telegram.org/botfixture-token/sendMessage",
      "https://api.telegram.org/file/botfixture-token/file",
      "https://api.hubapi.com/oauth/v1/access-tokens/fixture-token",
      "https://dashboard.stripe.com/stripecli/auth/fixture-token",
      "https://discord.com/api/v10/interactions/123/fixture-token/callback",
      "https://discord.com/api/v10/webhooks/123/fixture-token/messages/@original",
      "https://hooks.slack.com/actions/123/fixture-token",
      "https://hooks.slack-gov.com/actions/123/fixture-token",
    ];
    for (const url of sensitiveUrls) {
      expect(isCredentialPathUrl(url)).toBeTruthy();
      expect(
        containsCredentialPathUrl({ message: `Failed for "${url}"` }),
      ).toBeTruthy();
    }
    expect(
      isCredentialPathUrl("https://discord.com/api/v10/channels/123"),
    ).toBeFalsy();
    expect(
      isCredentialPathUrl("https://dashboard.stripe.com/stripecli/auth"),
    ).toBeFalsy();
  });
});
