/**
 * A copy of a provider response. Its shape belongs to the reader of each key,
 * which validates it and asks the provider again when it does not match.
 */
export type ProviderResponseCacheValue = Readonly<Record<string, unknown>>;
