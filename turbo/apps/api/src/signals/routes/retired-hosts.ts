import { command } from "ccstate";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { computerUseAuthorizationRequestsContract } from "@okouai/api-contracts/contracts/computer-use";
import { vncAuthorizationContract } from "@okouai/api-contracts/contracts/vnc-authorization";
import { vncConnectionsContract } from "@okouai/api-contracts/contracts/vnc-connections";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { sshAuthorizationContract } from "@okouai/api-contracts/contracts/ssh-authorization";

// Installed iOS clients still address these paths. Remove with their API floor.
const unavailable = command(() => {
  return notFound("Standalone remote host support has ended");
});
// Surface: old app -> API. Pre-cutover iOS builds still address legacy
// Computer Use authorization requests (locked in ios-routes.ts). Remove once
// iOS client-version floors exclude pre-cutover builds (#55971).
const retiredComputerUseAuthorization = command(() => {
  return notFound("Computer Use authorization request not found");
});
export const retiredHostRoutes: readonly RouteEntry[] = [
  ...[
    ...Object.values(vncAuthorizationContract),
    ...Object.values(vncConnectionsContract),
    ...Object.values(chatRemoteAccessContract),
    ...Object.values(sshAuthorizationContract),
  ].map((route) => {
    return { route, handler: unavailable };
  }),
  ...Object.values(computerUseAuthorizationRequestsContract).map((route) => {
    return { route, handler: retiredComputerUseAuthorization };
  }),
];
