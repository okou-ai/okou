export interface LinkInstructionOptions {
  readonly target?: string;
  readonly ownLine?: boolean;
  readonly endTurn?: boolean;
  readonly callback?: boolean;
  readonly note?: string;
}

export function formatLinkInstruction(
  options: LinkInstructionOptions = {},
): string {
  const {
    callback = false,
    endTurn = callback,
    ownLine = false,
    target = callback ? "the exact callback URL above" : "the exact URL above",
    note,
  } = options;
  const placement = ownLine
    ? " on its own line, separated from other text by blank lines"
    : "";
  const sentences = [
    `Return ${target} verbatim${placement}, without rewriting, shortening, reconstructing, or omitting any query parameters.`,
  ];
  if (endTurn) {
    sentences.push("Then end the current turn.");
  }
  if (callback) {
    sentences.push(
      "When the user completes the action, Okou will automatically start the next round with the callback prompt.",
    );
  }
  if (note) {
    sentences.push(note);
  }
  return sentences.join(" ");
}

export function printLinkInstruction(
  options: LinkInstructionOptions = {},
): void {
  console.log("");
  console.log(formatLinkInstruction(options));
}

export function printCallbackTurnInstruction(note?: string): void {
  printLinkInstruction({ callback: true, note });
}
