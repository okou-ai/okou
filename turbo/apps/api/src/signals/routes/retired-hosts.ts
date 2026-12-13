import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { runnerVncContract } from "@okouai/api-contracts/contracts/runner-vnc";
import { command } from "ccstate";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { vncAuthorizationContract } from "@okouai/api-contracts/contracts/vnc-authorization";
import { sshHostsContract } from "@okouai/api-contracts/contracts/ssh-access";
import { vncHostsContract } from "@okouai/api-contracts/contracts/vnc-access";
import { vncConnectionsContract } from "@okouai/api-contracts/contracts/vnc-connections";
import { vncCredentialsContract } from "@okouai/api-contracts/contracts/vnc-credentials";
import { chatRemoteAccessContract } from "@okouai/api-contracts/contracts/chat-remote-access";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { sshCredentialsContract } from "@okouai/api-contracts/contracts/ssh-credentials";
import { sshAuthorizationContract } from "@okouai/api-contracts/contracts/ssh-authorization";

// Installed clients and pinned guests still address these paths. Remove after their drain.
const unavailable = command(() => {
  return notFound("Standalone remote host support has ended");
});
export const retiredHostRoutes: readonly RouteEntry[] = [
  ...Object.values(runnerSshContract),
  ...Object.values(runnerVncContract),
  ...Object.values(vncAuthorizationContract),
  ...Object.values(sshHostsContract),
  ...Object.values(vncHostsContract),
  ...Object.values(vncConnectionsContract),
  ...Object.values(vncCredentialsContract),
  ...Object.values(chatRemoteAccessContract),
  ...Object.values(sshConnectionsContract),
  ...Object.values(sshCredentialsContract),
  ...Object.values(sshAuthorizationContract),
].map((route) => {
  return { route, handler: unavailable };
});
