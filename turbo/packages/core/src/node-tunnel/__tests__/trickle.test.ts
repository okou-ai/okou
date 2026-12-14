import { describe, it, expect } from "vitest";
import { answerInbox } from "../trickle";

describe("trickle ICE", () => {
  it("applies a replayed answer and early candidates once in sequence", async () => {
    const applied: unknown[] = [];
    const push = answerInbox(
      {
        async setRemoteDescription(description) {
          await Promise.resolve();
          applied.push(description);
        },
        addIceCandidate(candidate) {
          applied.push(candidate);
          return Promise.resolve();
        },
      },
      () => {
        applied.push("answer");
      },
    );
    const first = { seq: 1, kind: "candidate", value: "host" };
    const answer = { seq: 0, kind: "answer", value: "sdp" };
    await push({ seq: 3, kind: "end-of-candidates", value: "" });
    await push(first);
    await push(first);
    expect(applied).toStrictEqual([]);
    await Promise.all([
      push(answer),
      push(answer),
      push(first),
      push({ seq: 2, kind: "candidate", value: "stun" }),
    ]);
    expect(applied).toStrictEqual([
      "answer",
      { type: "answer", sdp: "sdp" },
      { candidate: "host", sdpMLineIndex: 0 },
      { candidate: "stun", sdpMLineIndex: 0 },
      null,
    ]);
  });
});
