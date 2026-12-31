import { command } from "ccstate";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { vncConnectionsContract } from "@okouai/api-contracts/contracts/vnc-connections";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";

// Installed iOS clients still address these paths. Remove with their API floor.
const unavailable = command(() => {
  return notFound("Standalone remote host support has ended");
});
export const retiredHostRoutes: readonly RouteEntry[] = [
  ...Object.values(vncConnectionsContract),
  ...Object.values(chatRemoteAccessContract),
].map((route) => {
  return { route, handler: unavailable };
});
