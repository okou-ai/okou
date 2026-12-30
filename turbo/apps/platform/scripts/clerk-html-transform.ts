import {
  CLERK_JS_VERSION,
  CLERK_UI_VERSION,
} from "../src/lib/clerk-versions.ts";

const CLERK_BROWSER_SCRIPT_URL_MARKER = "__OKOU_CLERK_BROWSER_SCRIPT_URL__";
const scriptPath = `/npm/@clerk/clerk-js@${CLERK_JS_VERSION}/dist/clerk.browser.js`;

export function transformClerkCoreScriptUrls(html: string): string {
  return html
    .replaceAll(
      CLERK_BROWSER_SCRIPT_URL_MARKER,
      `https://cdn.jsdelivr.net${scriptPath}`,
    )
    .replaceAll("__OKOU_CLERK_UI_VERSION__", CLERK_UI_VERSION);
}
