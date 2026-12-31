export const TEAMS_FILES_SLUG = "_teams-files";
export const TEAMS_FILES_PREFIX = "https://graph.microsoft.com/v1.0/shares/";
export const TEAMS_FILES_BUNDLE = "builtin:teams-files@1";
export const TEAMS_FILES_PERMISSION = "Files.Read.All";
export const TEAMS_AUTHORIZATION_URL =
  "https://login.microsoftonline.com/common/oauth2/v2.0/authorize";
export const TEAMS_TOKEN_URL =
  "https://login.microsoftonline.com/common/oauth2/v2.0/token";

export const TEAMS_IDENTITY_SCOPES = [
  "openid",
  "profile",
  "email",
  "User.Read",
] as const;
export const TEAMS_FILE_SCOPES = [
  ...TEAMS_IDENTITY_SCOPES,
  "offline_access",
  TEAMS_FILES_PERMISSION,
] as const;

export function isTeamsFileGrant(scopes: readonly string[]) {
  return (
    scopes.length === TEAMS_FILE_SCOPES.length &&
    TEAMS_FILE_SCOPES.every((scope) => {
      return scopes.includes(scope);
    })
  );
}

/** Graph can return resource-qualified permissions and omit identity scopes. */
export function teamsFileGrantedScopes(
  scopes: readonly string[] | null | undefined,
) {
  const granted = scopes?.map((scope) => {
    return scope.replace(/^https:\/\/graph\.microsoft\.com\//iu, "");
  });
  const allowed: readonly string[] = TEAMS_FILE_SCOPES;
  return granted?.includes(TEAMS_FILES_PERMISSION) &&
    granted.every((scope) => {
      return allowed.includes(scope);
    })
    ? granted
    : null;
}
