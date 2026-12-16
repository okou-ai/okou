import { describe, expect, it } from "vitest";
import {
  PEOPLE_FORM_PATH,
  PEOPLE_LIST_PATH,
  parsePeopleFormRefParams,
  parsePeopleListRefParams,
  peopleFormRefUrl,
  peopleListRefUrl,
} from "../people-workspace";

describe("people-workspace URL helpers", () => {
  const validId = "550e8400-e29b-41d4-a716-446655440000";

  it("builds and parses people form reference URLs", () => {
    const url = peopleFormRefUrl("https://app.okou.ai", validId);
    expect(url.pathname).toBe(PEOPLE_FORM_PATH);
    expect(parsePeopleFormRefParams(url.searchParams, url.hash)).toBe(validId);
  });

  it("rejects malformed or extra-parameter form reference URLs", () => {
    expect(
      parsePeopleFormRefParams(new URLSearchParams({ form: "not-a-uuid" })),
    ).toBeNull();
    expect(
      parsePeopleFormRefParams(
        new URLSearchParams({ form: validId, extra: "1" }),
      ),
    ).toBeNull();
    expect(
      parsePeopleFormRefParams(new URLSearchParams({ form: validId }), "#frag"),
    ).toBeNull();
  });

  it("builds and parses people list reference URLs", () => {
    const url = peopleListRefUrl("https://app.okou.ai", validId);
    expect(url.pathname).toBe(PEOPLE_LIST_PATH);
    expect(parsePeopleListRefParams(url.searchParams, url.hash)).toBe(validId);
  });

  it("rejects malformed or extra-parameter list reference URLs", () => {
    expect(
      parsePeopleListRefParams(new URLSearchParams({ list: "invalid" })),
    ).toBeNull();
    expect(
      parsePeopleListRefParams(
        new URLSearchParams({ list: validId, extra: "1" }),
      ),
    ).toBeNull();
  });
});
