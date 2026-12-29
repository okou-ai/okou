export type ConnectorOAuthBinding = {
  readonly family: "builtin" | "openid" | "automatic" | "custom";
} & (
  | {
      readonly mode: "web" | "native" | "sdk";
      readonly proofHash: string;
      readonly desktopReturn?: true;
    }
  | { readonly mode: "confirmation"; readonly source: "ios" | "cli" | "agent" }
);

export type ConnectorOAuthReturns = {
  readonly ticketHash: string;
  readonly encryptedResult: string;
}[];
