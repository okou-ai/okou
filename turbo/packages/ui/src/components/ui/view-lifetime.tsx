import { createContext, useContext } from "react";

// A portal inherits the lifetime of the view that rendered it, even when its
// DOM node is outside that view. The host owns cancellation.
export const ViewLifetime = createContext<AbortSignal | undefined>(undefined);

export function useViewSignal(): AbortSignal {
  const signal = useContext(ViewLifetime);
  if (!signal) {
    throw new Error("Missing view lifetime");
  }
  return signal;
}
