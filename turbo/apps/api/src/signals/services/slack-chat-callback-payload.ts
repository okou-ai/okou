export interface SlackDeliveryTarget {
  readonly workspaceId?: string;
  readonly channelId: string;
  readonly threadTs: string;
  readonly routeThreadTs?: string;
}
