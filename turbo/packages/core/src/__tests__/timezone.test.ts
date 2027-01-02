import { describe, expect, it } from "vitest";

import { hasExplicitDateTimeOffset, parseScheduledAtTime } from "../timezone";

describe("parseScheduledAtTime", () => {
  it("keeps explicit UTC and offset inputs as exact instants", () => {
    expect(
      parseScheduledAtTime("2026-06-22T07:55:00Z", "Asia/Shanghai"),
    ).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("2026-06-22T07:55:00.000Z"),
    });
    expect(
      parseScheduledAtTime("2026-06-22T15:55:00+08:00", "UTC"),
    ).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("2026-06-22T07:55:00.000Z"),
    });
    expect(parseScheduledAtTime("2028-02-29T10:00:00Z", "UTC")).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("2028-02-29T10:00:00.000Z"),
    });
    expect(parseScheduledAtTime("0099-01-01T12:34:00Z", "UTC")).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("0099-01-01T12:34:00.000Z"),
    });
    expect(
      parseScheduledAtTime("+010000-01-01T00:00:00.000Z", "UTC"),
    ).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("+010000-01-01T00:00:00.000Z"),
    });
    expect(
      parseScheduledAtTime("2026-06-22T07:55:00.123456Z", "UTC"),
    ).toMatchObject({
      ok: true,
      hasExplicitOffset: true,
      date: new Date("2026-06-22T07:55:00.123Z"),
    });
  });

  it("rejects impossible calendar dates and hours with explicit offsets", () => {
    for (const bad of [
      "2027-02-29T10:00:00Z",
      "2027-02-31T10:00:00Z",
      "2027-04-31T10:00:00+02:00",
      "2027-02-28T24:00:00Z",
      "2027-02-31Z",
    ]) {
      expect(parseScheduledAtTime(bad, "UTC")).toMatchObject({
        ok: false,
        code: "invalid-at-time",
      });
    }
  });

  it("interprets local wall-clock inputs in the provided timezone", () => {
    const parsed = parseScheduledAtTime("2026-06-22T15:55:00", "Asia/Shanghai");

    expect(parsed).toMatchObject({
      ok: true,
      hasExplicitOffset: false,
      date: new Date("2026-06-22T07:55:00.000Z"),
    });
  });

  it("rejects nonexistent and ambiguous local wall-clock inputs", () => {
    expect(
      parseScheduledAtTime("2026-03-08T02:30:00", "America/New_York"),
    ).toMatchObject({
      ok: false,
      code: "nonexistent-local-time",
    });
    expect(
      parseScheduledAtTime("2026-11-01T01:30:00", "America/New_York"),
    ).toMatchObject({
      ok: false,
      code: "ambiguous-local-time",
    });
  });
});

describe("hasExplicitDateTimeOffset", () => {
  it("detects UTC and numeric timezone offsets", () => {
    expect(hasExplicitDateTimeOffset("2026-06-22T07:55:00Z")).toBe(true);
    expect(hasExplicitDateTimeOffset("2026-06-22T15:55:00+08:00")).toBe(true);
    expect(hasExplicitDateTimeOffset("2026-06-22T15:55:00+0800")).toBe(true);
    expect(hasExplicitDateTimeOffset("2026-06-22T15:55:00")).toBe(false);
  });
});
