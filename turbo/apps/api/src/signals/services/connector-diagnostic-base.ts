export const BASE_URL_VAR_PATTERN =
  /\$\{\{\s*vars\.([a-zA-Z_][a-zA-Z0-9_]*)\s*\}\}/g;

export function connectorDiagnosticBaseUrlVarNames(
  base: string,
): readonly string[] {
  return [
    ...new Set(
      [...base.matchAll(BASE_URL_VAR_PATTERN)].map((match) => {
        return match[1]!;
      }),
    ),
  ];
}

export function dynamicTemplateToPattern(base: string): string | null {
  const pattern = base.replace(BASE_URL_VAR_PATTERN, (_match, name: string) => {
    return `{${name}}`;
  });
  return pattern.includes("://") ? pattern : null;
}

/** The authority pattern a base can serve before its variables are known. */
export function connectorDiagnosticBasePattern(base: string): string | null {
  return connectorDiagnosticBaseUrlVarNames(base).length === 0
    ? base
    : dynamicTemplateToPattern(base);
}
