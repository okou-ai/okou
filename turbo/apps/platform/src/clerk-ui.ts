import { ui } from "@clerk/ui";
import { mountAccount } from "./views/clerk-account.tsx";

export type ClerkUi = typeof ui & {
  readonly mountAccount: typeof mountAccount;
};
window.__okouClerkUI = { ...ui, mountAccount };
