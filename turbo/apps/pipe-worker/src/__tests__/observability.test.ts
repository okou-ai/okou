import { describe, expect, it, type TestContext } from "vitest";
import { useRelay } from "./relay";

const relay = useRelay();

// The Worker README defines pipe.closed as the operator-facing traffic export.
// Only this suite consumes that stream. Socket tests synchronize on frames.
function setupExport(context: TestContext) {
  const records: unknown[] = [];
  const received = Promise.withResolvers<void>();
  const ticket = relay.grant();
  const session = relay.session(context, {
    ticket,
    onLog(message) {
      if (!message.startsWith("{")) return;
      const record: unknown = JSON.parse(message);
      if (
        typeof record === "object" &&
        record !== null &&
        "event" in record &&
        record.event === "pipe.closed" &&
        "pipeId" in record &&
        record.pipeId === ticket.id
      ) {
        records.push(record);
        received.resolve();
      }
    },
  });
  async function summary() {
    await received.promise;
    expect(records).toHaveLength(1);
    const [record] = records;
    expect(record).toMatchObject({
      pipeId: ticket.id,
      orgId: "org_example",
      userId: "user_alice",
      durationMs: expect.any(Number),
    });
    return record;
  }
  return { ...session, summary };
}

describe("pipe.closed export", () => {
  it("attributes traffic to each direction without exposing grant signatures", async (context) => {
    const { pair, ticket, summary } = setupExport(context);
    const { client, host } = await pair();
    for (const payload of [new Uint8Array([1, 2, 3]), new Uint8Array([4])]) {
      client.socket.send(payload);
      expect(await host.next()).toEqual(payload.buffer);
    }
    const reply = new Uint8Array([5, 6]);
    host.socket.send(reply);
    expect(await client.next()).toEqual(reply.buffer);
    client.socket.send(JSON.stringify({ type: "close", reason: "done" }));
    await Promise.all([client.closed, host.closed]);
    const record = await summary();
    expect(record).toMatchObject({
      paired: true,
      closeOutcome: "peer_close",
      closeCode: 1000,
      closeReason: "done",
      clientConnects: 1,
      hostConnects: 1,
      pairLatencyMs: expect.any(Number),
      clientToHostFrames: 2,
      clientToHostBytes: 4,
      hostToClientFrames: 1,
      hostToClientBytes: 2,
      totalFrames: 3,
      totalBytes: 6,
      droppedFrames: 0,
      droppedBytes: 0,
    });
    for (const role of ["client", "host"] as const) {
      expect(JSON.stringify(record)).not.toContain(
        ticket.url(role).searchParams.get("sig"),
      );
    }
  });

  it("accounts for unpaired data as dropped when the caller cancels", async (context) => {
    const { connect, ticket, summary } = setupExport(context);
    const client = await connect(ticket.url("client"));
    client.socket.send(new Uint8Array([1, 2, 3, 4]));
    client.socket.close(1000, "cancelled");
    await client.closed;
    expect(await summary()).toMatchObject({
      paired: false,
      closeOutcome: "unpaired_disconnect",
      closeCode: 1000,
      closeReason: "cancelled",
      pairLatencyMs: null,
      clientConnects: 1,
      hostConnects: 0,
      totalFrames: 0,
      totalBytes: 0,
      droppedFrames: 1,
      droppedBytes: 4,
    });
  });
});
