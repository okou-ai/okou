import { describe, expect, it } from "vitest";
import { parseTerminalEvent } from "../terminal-event";

const id = "15644a61-b339-4f5b-88f1-b08ee02f801c";

describe("terminal event decoding", () => {
  it("reads each frame and drops fields outside its wire shape", () => {
    const frames = [
      { type: "list", ids: [] },
      { type: "list", ids: [id], watch: true },
      { type: "list", ids: [id], titles: { [id]: "Build" } },
      { type: "snapshot", id, cols: 2, rows: 2 },
      { type: "size", cols: 400, rows: 160 },
      { type: "output", data: "dGVzdA==" },
      { type: "control", control: false },
      { type: "ended", id },
      { type: "detached" },
      { type: "unavailable" },
    ];
    for (const frame of frames) {
      expect(parseTerminalEvent({ ...frame, extra: true })).toEqual(frame);
    }
  });

  it("rejects invalid session identifiers, title maps and terminal sizes", () => {
    for (const frame of [
      { type: "list", ids: ["bad"] },
      { type: "list", ids: [], watch: "yes" },
      { type: "list", ids: [], titles: { bad: "shell" } },
      { type: "list", ids: [id], titles: { [id]: false } },
      { type: "list", ids: [], titles: null },
      { type: "ended", id: id.replace("88f1", "78f1") },
      { type: "snapshot", cols: 80, rows: 24 },
      { type: "snapshot", id, cols: 1, rows: 24 },
      { type: "size", cols: 401, rows: 24 },
      { type: "size", cols: 80, rows: 161 },
      { type: "size", cols: 80, rows: 1.5 },
    ]) {
      expect(() => {
        parseTerminalEvent(frame);
      }).toThrow();
    }
  });

  it("rejects unknown frame types and invalid output or ownership data", () => {
    for (const frame of [
      null,
      {},
      { type: "create" },
      { type: "control", control: "false" },
      { type: "output", data: 7 },
    ]) {
      expect(() => {
        parseTerminalEvent(frame);
      }).toThrow();
    }
  });
});
