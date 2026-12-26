export const GEMINI_CALLBACK = "http://localhost:51121/oauth-callback";

// Only allow a complete callback from this sign-in through to the API.
// In particular, never send unrelated clipboard text to the server.
export function checkGeminiCallback(address: string, browserUrl: string) {
  if (address.length > 4096 || !address.startsWith(GEMINI_CALLBACK + "?")) {
    return "invalidAddress";
  }
  const params = new URL(address).searchParams;
  const state = new URL(browserUrl).searchParams.get("state");
  if (
    !state ||
    params.getAll("state").length !== 1 ||
    params.get("state") !== state
  ) {
    return "wrongSession";
  }
  if (params.has("error")) {
    return "notApproved";
  }
  if (params.getAll("code").length !== 1 || !params.get("code")?.trim()) {
    return "invalidAddress";
  }
  return null;
}
