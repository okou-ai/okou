export interface ConnectorOAuthBinding {
  readonly family: "builtin" | "openid" | "automatic" | "custom";
  readonly mode: "web" | "native" | "sdk";
  readonly proofHash: string;
}

export type ConnectorOAuthReturns = {
  readonly ticketHash: string;
  readonly encryptedResult: string;
}[];
