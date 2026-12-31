// Switching tools keeps the device connection alive.
export type NodeTab =
  "dashboard" | "terminal" | "desktop" | "agent" | "project";

export function isNodeTab(value: unknown): value is NodeTab {
  return (
    value === "dashboard" ||
    value === "terminal" ||
    value === "desktop" ||
    value === "agent" ||
    value === "project"
  );
}

const panelTypes = [
  "start",
  "device",
  "sharedThread",
  "image",
  "chat",
  "mail",
  "mails",
  "mail-batch",
  "browser",
  "artifacts",
  "artifact",
  "attachment",
  "computers",
  "automations",
  "queue",
  "skill",
] as const;

export type PanelType = (typeof panelTypes)[number] | NodeTab;

export function isPanel(id: string | null): id is PanelType {
  return (
    isNodeTab(id) ||
    panelTypes.some((type) => {
      return type === id;
    })
  );
}

// Decode the resource directly from existing links. The remaining fields
// describe selections such as the current image, Git file or mail filter.
export function panelPath(params: URLSearchParams) {
  const type = params.get("pnl_type");
  if (!isPanel(type)) {
    return null;
  }
  if (isNodeTab(type)) {
    return {
      type: "node" as const,
      pathParams: { connectionId: params.get("pnl_connectionId") },
    };
  }
  if (type === "skill") {
    return { type, pathParams: { workflowId: params.get("pnl_workflowId") } };
  }
  if (type === "device") {
    return { type, pathParams: { deviceId: params.get("pnl_deviceId") } };
  }
  if (type === "start" || type === "queue") {
    return { type, pathParams: null };
  }
  const threadId = params.get("pnl_threadId");
  if (type === "artifact" || type === "sharedThread") {
    const artifactId = params.get("pnl_artifactId");
    const artifactSource = params.get("pnl_artifactSource");
    return {
      type,
      pathParams: {
        artifactId,
        artifactSource,
        threadId: type === "artifact" ? threadId : null,
      },
    };
  }
  if (type === "attachment") {
    return {
      type,
      pathParams: { threadId, attachmentId: params.get("pnl_attachmentId") },
    };
  }
  if (type === "image") {
    return {
      type,
      pathParams: { threadId, groupId: params.get("pnl_groupId") },
    };
  }
  return { type, pathParams: { threadId } };
}
