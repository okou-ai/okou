import { i18n } from "../../i18n/index.ts";

// A public redirect or saved receipt may only have a validated slug.
export function connectorDisplayName(connectorSlug: string | null): string {
  if (!connectorSlug) {
    return i18n.t(($) => {
      return $.connectors.callback.genericLabel;
    });
  }
  if (connectorSlug === "custom") {
    return i18n.t(($) => {
      return $.connectors.callback.customConnectorLabel;
    });
  }
  if (connectorSlug === "link") {
    return i18n.t(($) => {
      return $.connectors.callback.linkLabel;
    });
  }
  if (connectorSlug === "slack") {
    return i18n.t(($) => {
      return $.works.slack.title;
    });
  }
  if (connectorSlug === "microsoft-365") {
    return i18n.t(($) => {
      return $.works.teams.title;
    });
  }
  if (connectorSlug === "github") {
    return i18n.t(($) => {
      return $.connectors.callback.githubLabel;
    });
  }
  if (connectorSlug === "mercury") {
    return i18n.t(($) => {
      return $.connectors.callback.mercuryLabel;
    });
  }
  return connectorSlug
    .replace(/^google-workspace-(docs|drive|sheets|slides)-mcp$/u, "google-$1")
    .replaceAll("-", " ")
    .replace(/\b[a-z]/gu, (letter) => {
      return letter.toUpperCase();
    });
}
