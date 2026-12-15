import { discordApplicationSchema } from "@okouai/api-contracts/contracts/discord-application";
import { describe, expect, it } from "vitest";
import { gatewayBotSchema } from "../protocol";
import { APPLICATION_ID } from "./relay-fixture";

const validGatewayBot = {
  url: "wss://gateway.discord.gg",
  shards: 1,
  session_start_limit: {
    total: 1000,
    remaining: 1000,
    reset_after: 86_400_000,
    max_concurrency: 1,
  },
};

describe("Discord Gateway protocol schemas", () => {
  describe("discordApplicationSchema", () => {
    it.each([
      { flags: 0, messageContentEnabled: false },
      { flags: 1 << 14, messageContentEnabled: false },
      { flags: 1 << 18, messageContentEnabled: true },
      { flags: 1 << 19, messageContentEnabled: true },
      { flags: (1 << 18) | (1 << 19), messageContentEnabled: true },
      { flags: 1 << 18, flags_new: "0", messageContentEnabled: false },
      {
        flags_new: String((1n << 40n) | (1n << 19n)),
        messageContentEnabled: true,
      },
    ])(
      "derives messageContentEnabled=$messageContentEnabled for flags=$flags flags_new=$flags_new",
      ({ messageContentEnabled, ...flags }) => {
        expect(
          discordApplicationSchema.parse({ id: APPLICATION_ID, ...flags }),
        ).toEqual({
          id: APPLICATION_ID,
          messageContentEnabled,
        });
      },
    );

    it.each([
      { id: APPLICATION_ID },
      { id: APPLICATION_ID, flags: -1 },
      { id: APPLICATION_ID, flags_new: "invalid" },
    ])("rejects malformed application metadata %o", (application) => {
      expect(discordApplicationSchema.safeParse(application).success).toBe(
        false,
      );
    });
  });

  describe("gatewayBotSchema", () => {
    it("accepts a zero session_start_limit.reset_after delay", () => {
      expect(
        gatewayBotSchema.parse({
          ...validGatewayBot,
          session_start_limit: {
            ...validGatewayBot.session_start_limit,
            reset_after: 0,
          },
        }).session_start_limit.reset_after,
      ).toBe(0);
    });

    it.each([-1, 0.5])(
      "rejects an invalid session_start_limit.reset_after delay of %s",
      (resetAfter) => {
        expect(
          gatewayBotSchema.safeParse({
            ...validGatewayBot,
            session_start_limit: {
              ...validGatewayBot.session_start_limit,
              reset_after: resetAfter,
            },
          }).success,
        ).toBe(false);
      },
    );
  });
});
