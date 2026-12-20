import { describe, expect, it } from "vitest";
import {
  irohHostTransportSchema,
  irohSandboxTransportSchema,
} from "../node-tunnel";

describe("iroh relay registration", () => {
  it.each([
    ["host", irohHostTransportSchema],
    ["sandbox", irohSandboxTransportSchema],
  ] as const)("accepts up to 16 relay URLs from a %s", (_, schema) => {
    const relayUrls = Array.from({ length: 16 }, (_, i) => {
      return `https://${i}.relay.example.com`;
    });
    const transport = {
      endpointId: "a".repeat(64),
      endpointProof: "b".repeat(86),
      proofTimestamp: 1,
      relayUrls,
    };
    expect(schema.parse(transport).relayUrls).toStrictEqual(relayUrls);
    expect(
      schema.safeParse({
        ...transport,
        relayUrls: [...relayUrls, "https://extra.relay.example.com"],
      }).success,
    ).toBe(false);
  });
});
