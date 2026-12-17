import { describe, expect, it } from "vitest";

import {
  campaignEmailStrategyRefUrl,
  campaignRefUrl,
  parseCampaignEmailStrategyRefParams,
  parseCampaignRefParams,
  parsePeopleFormRefParams,
  peopleFormRefUrl,
} from "../campaign-workspace";

const FORM_ID = "11111111-1111-4111-8111-111111111111";
const CAMPAIGN_ID = "22222222-2222-4222-8222-222222222222";
const STRATEGY_ID = "33333333-3333-4333-8333-333333333333";

describe("campaign-workspace ref URLs", () => {
  it("round-trips people form URLs", () => {
    const url = peopleFormRefUrl("https://app.okou.ai", FORM_ID);
    expect(url.href).toBe(`https://app.okou.ai/people/forms?form=${FORM_ID}`);
    expect(parsePeopleFormRefParams(url.searchParams, url.hash)).toBe(FORM_ID);
  });

  it("round-trips campaign URLs", () => {
    const url = campaignRefUrl("https://app.okou.ai", CAMPAIGN_ID);
    expect(url.href).toBe(
      `https://app.okou.ai/campaigns?campaign=${CAMPAIGN_ID}`,
    );
    expect(parseCampaignRefParams(url.searchParams, url.hash)).toBe(
      CAMPAIGN_ID,
    );
  });

  it("round-trips email strategy URLs", () => {
    const url = campaignEmailStrategyRefUrl("https://app.okou.ai", STRATEGY_ID);
    expect(url.href).toBe(
      `https://app.okou.ai/campaigns/email-strategies?strategy=${STRATEGY_ID}`,
    );
    expect(
      parseCampaignEmailStrategyRefParams(url.searchParams, url.hash),
    ).toBe(STRATEGY_ID);
  });

  it("rejects extra params, hashes, or non-UUID values", () => {
    expect(
      parseCampaignRefParams(
        new URLSearchParams(`campaign=${CAMPAIGN_ID}&x=1`),
      ),
    ).toBeNull();
    expect(
      parseCampaignRefParams(
        new URLSearchParams(`campaign=${CAMPAIGN_ID}`),
        "#h",
      ),
    ).toBeNull();
    expect(
      parsePeopleFormRefParams(new URLSearchParams("form=not-a-uuid")),
    ).toBeNull();
  });
});
