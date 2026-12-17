export interface WechatDeliveryTarget {
  readonly connectionId: string;
  readonly generation: string;
  readonly contextId: string;
  readonly senderId: string;
  readonly messageId: string;
}
