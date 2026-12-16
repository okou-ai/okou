import { createStore, type Store } from "ccstate";
import { beforeEach } from "vitest";

/** Keep successive sign-ins together only for the current test case. */
export function setupMembershipStore(): () => Store {
  let store: Store;
  beforeEach(() => {
    store = createStore();
  });
  return () => {
    return store;
  };
}
