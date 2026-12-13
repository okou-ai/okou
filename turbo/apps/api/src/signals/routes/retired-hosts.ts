import { command } from "ccstate";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { vncAuthorizationContract } from "@okouai/api-contracts/contracts/vnc-authorization";
import { vncConnectionsContract } from "@okouai/api-contracts/contracts/vnc-connections";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { sshAuthorizationContract } from "@okouai/api-contracts/contracts/ssh-authorization";

// Installed iOS clients still address these paths. Remove with their API floor.
const unavailable = command(() => {
  return notFound("Standalone remote host support has ended");
});
export const retiredHostRoutes: readonly RouteEntry[] = [
  ...Object.values(vncAuthorizationContract),
  ...Object.values(vncConnectionsContract),
  ...Object.values(chatRemoteAccessContract),
  ...Object.values(sshAuthorizationContract),
].map((route) => {
  return { route, handler: unavailable };
});
