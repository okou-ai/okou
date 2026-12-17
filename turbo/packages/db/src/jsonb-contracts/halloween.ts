export type HalloweenStoredQuestions = {
  id: string;
  text: string;
  explanation: string;
  options: { id: string; text: string; correct: boolean }[];
}[];

export type HalloweenSnapshot = {
  userId: string;
  email: string | null;
  orgId: string;
  firstPlayedAt: string;
  lastPlayedAt: string;
  rounds: {
    id: string;
    outcome: "playing" | "success" | "wrong" | "left";
    startedAt: string;
    completedAt: string | null;
  }[];
  decision: "pending" | "winner" | "not_selected";
  notifiedAt: string | null;
  rewardedAt: string | null;
}[];
