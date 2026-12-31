import {
  approvalPresentationSchema,
  type ChatAction,
  type ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  remoteServiceSchema,
  type RemoteBatchItem,
  type RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";

import { approvalCopy, type ApprovalCopy } from "./chat-action-copy";
type Group = NonNullable<ChatActionDialog["groups"]>[number];

function remoteScopes(items: RemoteBatchItem[]) {
  // Only combine operations with exactly the same targets. A device may have
  // separate control and network requests, each with its own reason.
  const scopes = new Map<
    string,
    { operations: RemoteService[]; targets: RemoteBatchItem[] }
  >();
  for (const op of remoteServiceSchema.options) {
    const targets = items.filter((item) => {
      return item.operations.includes(op);
    });
    if (!targets.length) {
      continue;
    }
    const key = targets
      .map((item) => {
        return item.deviceId + ":" + item.service;
      })
      .join(",");
    const scope = scopes.get(key);
    if (scope) {
      scope.operations.push(op);
    } else {
      scopes.set(key, { operations: [op], targets });
    }
  }
  return scopes;
}

export function remoteDetails(
  items: RemoteBatchItem[],
  devices: ReadonlyMap<
    string,
    { displayName: string; connections?: readonly { kind: string }[] }
  >,
  copy: ApprovalCopy,
  offline?: ReadonlySet<string>,
) {
  const english = copy === approvalCopy();
  const count = devices.size;
  const target = count === 1 ? items[0]!.deviceId : undefined;
  const label = target
    ? devices.get(target)!.displayName
    : english
      ? count + " devices"
      : copy.devices + " × " + count;
  const control = items.every((item) => {
    return item.service === "control";
  });
  const network = items.every((item) => {
    return item.service === "network";
  });
  const purpose = items.every((item) => {
    return item.reason === items[0]!.reason;
  })
    ? items[0]!.reason
    : undefined;
  const scopes = remoteScopes(items);
  const names = new Set<string>();
  const repeated = new Set<string>();
  for (const { displayName } of devices.values()) {
    if (names.has(displayName)) {
      repeated.add(displayName);
    }
    names.add(displayName);
  }
  const groups: Group[] = [];
  for (const { operations, targets } of [...scopes.values()].sort((a, b) => {
    return b.targets.length - a.targets.length;
  })) {
    const size = targets.length;
    const operation = operations[0]!;
    groups.push({
      type: "group",
      icon:
        operation === "forward"
          ? "network"
          : operation === "desktop"
            ? "monitor"
            : "terminal",
      title: !english
        ? copy.devices + " · " + size + "/" + count
        : size !== count
          ? size + " of " + count + " devices"
          : count === 1
            ? "1 device"
            : "All " + count + " devices",
      description: operations
        .map((op) => {
          return copy[op];
        })
        .join(" · "),
      items: targets.map((item) => {
        const device = devices.get(item.deviceId)!;
        const kind = device.connections?.[0]?.kind;
        return {
          label: device.displayName,
          icon:
            kind === "android"
              ? "phone"
              : kind === "standalone"
                ? "server"
                : "monitor",
          description:
            [
              repeated.has(device.displayName)
                ? item.deviceId.slice(0, 8)
                : undefined,
              !purpose ? item.reason : undefined,
              offline
                ? offline.has(item.deviceId)
                  ? copy.offline
                  : copy.granted
                : undefined,
            ]
              .filter(Boolean)
              .join(" · ") || undefined,
        };
      }),
      previewCount: groups.length === 0 ? 4 : 0,
    });
  }
  return {
    title: !english
      ? [
          control
            ? copy.control
            : network
              ? copy.forwarding
              : copy.control + " + " + copy.forwarding,
          label,
        ].join(" · ")
      : control
        ? "Allow control of " + label + "?"
        : network
          ? "Allow network forwarding on " + label + "?"
          : "Allow control and network forwarding on " + label + "?",
    description: purpose ?? copy.purpose,
    groups,
  };
}

export function permissionGroups(
  items: Extract<
    ChatAction,
    { actionType: "connector.permission" }
  >["arguments"]["items"],
): Group[] {
  const byConnector = new Map<string, Group>();
  for (const item of items) {
    const { connectorSlug, permission } = item;
    let group = byConnector.get(connectorSlug);
    if (!group) {
      group = {
        type: "group",
        icon: "connector",
        title: connectorSlug,
        items: [],
        previewCount: 4,
      };
      byConnector.set(connectorSlug, group);
    }
    group.items.push({ label: permission });
  }
  return [...byConnector.values()];
}

// The scope, cost, recipients and decisions always come from the live dialog.
// Context can explain an operation, never replace any part of the grant.
export function addApprovalContext(
  dialog: ChatActionDialog,
  input: unknown,
  context: string,
) {
  const copy = approvalPresentationSchema.parse(input);
  const shown = new Set([dialog.title, dialog.description, ...dialog.details]);
  for (const group of dialog.groups ?? []) {
    shown.add(group.title);
    if (group.description) {
      shown.add(group.description);
    }
    for (const item of group.items) {
      shown.add(item.label);
      if (item.description) {
        shown.add(item.description);
      }
    }
  }
  const notes: string[] = [];
  for (const line of [copy.title, copy.description, ...(copy.details ?? [])]) {
    if (line && !shown.has(line)) {
      notes.push(line);
      shown.add(line);
    }
  }
  if (notes.length) {
    dialog.groups ??= [];
    dialog.groups.push({
      type: "group",
      title: "Agent · " + context,
      previewCount: 4,
      items: notes.map((label) => {
        return { label };
      }),
    });
  }
  for (const group of copy.groups ?? []) {
    const items = group.items.filter(({ label }) => {
      if (shown.has(label)) {
        return false;
      }
      shown.add(label);
      return true;
    });
    if (!items.length) {
      continue;
    }
    dialog.groups ??= [];
    dialog.groups.push({
      type: "group",
      title: "Agent · " + group.title,
      previewCount: 4,
      items,
    });
  }
}
