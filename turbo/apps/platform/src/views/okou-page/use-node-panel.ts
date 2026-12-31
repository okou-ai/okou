import { useGet } from "ccstate-react";
import { nodePanel$ } from "../../signals/remote-node.ts";

export function useNodePanel() {
  const panel = useGet(nodePanel$);
  if (!panel) {
    throw new Error("Device controls require a node panel");
  }
  return panel;
}
