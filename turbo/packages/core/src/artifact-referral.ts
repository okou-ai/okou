const homeCampaigns = [
  "shared_logo",
  "shared_continue",
  "shared_back",
  "hosted_logo",
  "hosted_continue",
  "hosted_back",
] as const;
const signInCampaigns = ["shared_access", "hosted_access"] as const;

function referralParams(campaign: string) {
  return new URLSearchParams({
    utm_source: "artifact",
    utm_medium: "referral",
    utm_campaign: campaign,
  });
}

export function artifactHomePath(campaign: (typeof homeCampaigns)[number]) {
  return "/?" + referralParams(campaign);
}

export function tagArtifactSignIn(
  url: URL,
  campaign: (typeof signInCampaigns)[number],
) {
  for (const [key, value] of referralParams(campaign)) {
    url.searchParams.set(key, value);
  }
}

/** Rebuild from fixed values. Never pass through a prompt, return URL or share ID. */
export function artifactLandingParams(path: string, params: URLSearchParams) {
  const name = params.get("utm_campaign");
  if (!name) return null;
  const campaigns =
    path === "/" ? homeCampaigns : path === "/sign-in" ? signInCampaigns : [];
  const campaign = campaigns.find((entry) => {
    return entry === name;
  });
  if (!campaign) return null;
  const expected = referralParams(campaign);
  for (const [key, value] of expected) {
    const values = params.getAll(key);
    if (values.length !== 1 || values[0] !== value) {
      return null;
    }
  }
  return expected;
}
