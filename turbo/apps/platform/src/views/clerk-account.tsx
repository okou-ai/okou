import { ClerkContextProvider } from "@clerk/shared/react";
import type { BrowserClerk } from "@clerk/shared/types";
import {
  UserProfileAccountPanel,
  UserProfileProvider,
  UserProfileSecurityPanel,
} from "@clerk/ui/experimental";
import { createRoot } from "react-dom/client";

// The optional UI asset owns its React runtime. Share the already loaded Clerk
// instance with its panels without starting another Clerk client.
export function mountAccount(node: HTMLElement, clerk: BrowserClerk) {
  const root = createRoot(node);
  root.render(
    <ClerkContextProvider clerk={clerk}>
      <UserProfileProvider>
        <UserProfileAccountPanel />
        <UserProfileSecurityPanel />
      </UserProfileProvider>
    </ClerkContextProvider>,
  );
  return () => {
    root.unmount();
  };
}
