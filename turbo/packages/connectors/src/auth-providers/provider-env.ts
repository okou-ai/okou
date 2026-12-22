export interface ProviderEnv {
  readonly [name: string]: string | undefined;
}

export interface ConnectorOAuthSettings {
  readonly vercelIntegrationSlug: string | undefined;
  readonly mercuryOAuthEnvironment: string | undefined;
}
