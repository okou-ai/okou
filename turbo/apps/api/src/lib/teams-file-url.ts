const ALLOWED_TEAMS_FILE_HOSTS = [
  "1drv.ms",
  "onedrive.live.com",
  "sharepoint.com",
  "microsoft.com",
  "office.com",
] as const;

// The connector service supports both unprefixed and regional service URLs.
// Generic Microsoft file hosts never need the Bot Framework credential.
const BOT_ATTACHMENT_PATH =
  /^\/(?:(?:amer|emea|apac|in|teams)\/)?v3\/attachments\/[^/]+(?:\/views\/[^/]+)?\/?$/u;

export function teamsFileDownloadKind({
  url,
  downloadMode,
  downloadInfo,
}: {
  readonly url: string;
  readonly downloadMode?: "graph";
  readonly downloadInfo?: true;
}): "bot-attachment" | "graph" | "preauthenticated" | "file" | null {
  if (!URL.canParse(url)) {
    return null;
  }
  const parsed = new URL(url);
  if (
    parsed.protocol !== "https:" ||
    parsed.username ||
    parsed.password ||
    parsed.port
  ) {
    return null;
  }
  const host = parsed.hostname;
  if (downloadInfo) {
    return !downloadMode &&
      (host.endsWith(".sharepoint.com") || host.endsWith(".files.1drv.com"))
      ? "preauthenticated"
      : null;
  }
  if (!downloadMode && host === "smba.trafficmanager.net") {
    return BOT_ATTACHMENT_PATH.test(parsed.pathname) &&
      !/%(?:2f|5c)/iu.test(parsed.pathname)
      ? "bot-attachment"
      : null;
  }
  const allowedFile = ALLOWED_TEAMS_FILE_HOSTS.some((allowed) => {
    return host === allowed || host.endsWith(`.${allowed}`);
  });
  return allowedFile ? (downloadMode ?? "file") : null;
}
