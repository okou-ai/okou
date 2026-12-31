type ModelSourceIdentity =
  | { readonly kind: "built-in"; readonly modelKeyId: string }
  | {
      readonly kind: "member";
      readonly accountId: string;
      readonly externalAccountId: string | null;
      readonly codexMemberDigest?: string;
    };
type ModelSourceCredential = ModelSecretReference | ManagedModelKeyReference;
interface ManagedModelKeyReference {
  readonly kind: "managed-key";
  readonly name: string;
  readonly modelKeyId: string;
}
interface ModelSecretReference {
  readonly kind: "secret-reference";
  readonly name: string;
}
interface ModelSourceConfiguration {
  readonly providerType: string;
  readonly authMethod: string | null;
}
export interface ModelSourceSnapshot {
  readonly identity: ModelSourceIdentity;
  readonly configuration: ModelSourceConfiguration;
  readonly credentials: readonly ModelSourceCredential[];
}
