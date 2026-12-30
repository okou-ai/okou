export type ChatResponseFeedbackRating = "up" | "down";
export type ChatResponseFeedbackReason =
  | "inaccurate"
  | "instructions"
  | "incomplete"
  | "formatting"
  | "slow"
  | "other";

export interface ChatResponseFeedback {
  readonly rating: ChatResponseFeedbackRating;
  readonly reasons: readonly ChatResponseFeedbackReason[];
  readonly comment: string;
}
