const TOKEN_WHITESPACE_RE = /\s+/g;

export function sanitizeTokenInput(value: string): string {
  return value.replace(TOKEN_WHITESPACE_RE, "");
}

export function hasTokenInputValue(value: string | undefined): boolean {
  return value !== undefined && sanitizeTokenInput(value).length > 0;
}

export function sanitizeTokenInputRecord(
  values: Record<string, string>,
): Record<string, string> {
  return Object.fromEntries(
    Object.entries(values).map(([key, value]) => {
      return [key, sanitizeTokenInput(value)];
    }),
  );
}
