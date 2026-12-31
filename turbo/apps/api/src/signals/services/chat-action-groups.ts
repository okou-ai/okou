import {
  approvalPresentationSchema,
  type ChatAction,
  type ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import {
  remoteServiceSchema,
  type RemoteBatchItem,
  type RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";

type Group = NonNullable<ChatActionDialog["groups"]>[number];
const permissions = {
  exec: "Run commands",
  fs: "Read and write files",
  resources: "View system usage",
  desktop: "Control the desktop",
  forward: "Forward network traffic",
} as const satisfies Record<RemoteService, string>;

export function remoteDetails(
  items: RemoteBatchItem[],
  devices: Map<string, RemoteDirectoryDevice>,
) {
  const count = devices.size;
  const target = count === 1 ? items[0]!.deviceId : undefined;
  const label = target ? devices.get(target)!.displayName : count + " devices";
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
      title:
        size !== count
          ? size + " of " + count + " devices"
          : count === 1
            ? "1 device"
            : "All " + count + " devices",
      description: operations
        .map((op) => {
          return permissions[op];
        })
        .join(" · "),
      items: targets.map((item) => {
        const device = devices.get(item.deviceId)!;
        const kind = device.connections[0]?.kind;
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
                ? device.id.slice(0, 8)
                : undefined,
              !purpose ? item.reason : undefined,
            ]
              .filter(Boolean)
              .join(" · ") || undefined,
        };
      }),
      previewCount: groups.length === 0 ? 4 : 0,
    });
  }
  return {
    title: control
      ? "Allow control of " + label + "?"
      : network
        ? "Allow network access on " + label + "?"
        : "Allow control and network access on " + label + "?",
    description: purpose ?? "Review what each device will be used for.",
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
export function addApprovalContext(dialog: ChatActionDialog, input: unknown) {
  const copy = approvalPresentationSchema.safeParse(input).data;
  if (!copy) {
    return;
  }
  // Keep the verified summary first, including on narrow cards.
  const shown = new Set([dialog.title, dialog.description, ...dialog.details]);
  if (!shown.has(copy.title)) {
    dialog.description += " · Agent · " + copy.title;
  }
  shown.add(copy.title);
  for (const line of [copy.description, ...(copy.details ?? [])]) {
    if (line && !shown.has(line)) {
      dialog.details.push(line);
      shown.add(line);
    }
  }
  for (const group of copy.groups ?? []) {
    dialog.groups ??= [];
    dialog.groups.push({
      type: "group",
      title: "Agent · " + group.title,
      previewCount: 4,
      items: group.items,
    });
  }
}
