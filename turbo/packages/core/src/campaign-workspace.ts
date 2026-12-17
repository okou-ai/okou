import { uuid } from "zod";

export const PEOPLE_FORM_PATH = "/people/forms";
export const CAMPAIGN_PATH = "/campaigns";
export const CAMPAIGN_EMAIL_STRATEGY_PATH = "/campaigns/email-strategies";

export const PEOPLE_FORM_TITLE_LIMIT = 140;
export const CAMPAIGN_TITLE_LIMIT = 140;

const PEOPLE_FORM_ID_PARAM = "form";
const CAMPAIGN_ID_PARAM = "campaign";
const CAMPAIGN_EMAIL_STRATEGY_ID_PARAM = "strategy";

function parseSingleUuidParam(
  params: URLSearchParams,
  paramName: string,
  hash = "",
): string | null {
  const values = params.getAll(paramName);
  if (hash || values.length !== 1 || [...params.keys()].length !== 1) {
    return null;
  }
  const parsed = uuid().safeParse(values[0]);
  return parsed.success ? parsed.data.toLowerCase() : null;
}

/** Short, copyable portable action link for a criteria clarification form. */
export function peopleFormRefUrl(origin: string, formId: string): URL {
  const url = new URL(PEOPLE_FORM_PATH, origin);
  url.searchParams.set(PEOPLE_FORM_ID_PARAM, uuid().parse(formId));
  return url;
}

export function parsePeopleFormRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  return parseSingleUuidParam(params, PEOPLE_FORM_ID_PARAM, hash);
}

/** Short, copyable portable action link for a campaign shortlist/workspace. */
export function campaignRefUrl(origin: string, campaignId: string): URL {
  const url = new URL(CAMPAIGN_PATH, origin);
  url.searchParams.set(CAMPAIGN_ID_PARAM, uuid().parse(campaignId));
  return url;
}

export function parseCampaignRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  return parseSingleUuidParam(params, CAMPAIGN_ID_PARAM, hash);
}

/** Short, copyable portable action link for an outreach email strategy card. */
export function campaignEmailStrategyRefUrl(
  origin: string,
  strategyId: string,
): URL {
  const url = new URL(CAMPAIGN_EMAIL_STRATEGY_PATH, origin);
  url.searchParams.set(
    CAMPAIGN_EMAIL_STRATEGY_ID_PARAM,
    uuid().parse(strategyId),
  );
  return url;
}

export function parseCampaignEmailStrategyRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  return parseSingleUuidParam(params, CAMPAIGN_EMAIL_STRATEGY_ID_PARAM, hash);
}
