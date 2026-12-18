import { describe, expect, it } from "vitest";
import { formatLinkInstruction } from "../action-link-instruction";

describe("formatLinkInstruction", () => {
  it("formats a plain verbatim link instruction by default", () => {
    expect(formatLinkInstruction()).toBe(
      "Return the exact URL above verbatim, without rewriting, shortening, reconstructing, or omitting any query parameters.",
    );
  });

  it("formats a callback turn instruction with automatic continuation", () => {
    expect(formatLinkInstruction({ callback: true })).toBe(
      "Return the exact callback URL above verbatim, without rewriting, shortening, reconstructing, or omitting any query parameters. Then end the current turn. When the user completes the action, Okou will automatically start the next round with the callback prompt.",
    );
  });

  it("supports standalone line placement, custom target, endTurn, and command-specific note", () => {
    expect(
      formatLinkInstruction({
        target: "actionUrl",
        ownLine: true,
        endTurn: true,
        note: "Opening it does not reset usage.",
      }),
    ).toBe(
      "Return actionUrl verbatim on its own line, separated from other text by blank lines, without rewriting, shortening, reconstructing, or omitting any query parameters. Then end the current turn. Opening it does not reset usage.",
    );
  });
});
