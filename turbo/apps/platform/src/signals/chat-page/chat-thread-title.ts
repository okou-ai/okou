export const CHAT_THREAD_EMOJI_OPTIONS = [
  { emoji: "✅" },
  { emoji: "🔥" },
  { emoji: "❌" },
  { emoji: "⚠️" },
  { emoji: "💡" },
  { emoji: "❓" },
  { emoji: "⏳" },
  { emoji: "👀" },
  { emoji: "🚀" },
] as const;

// Match subdivision flags before Extended_Pictographic takes the black flag alone.
const CHAT_THREAD_EMOJI_PATTERN =
  /(?:[\u{1f1e6}-\u{1f1ff}]{2}|[#*0-9]\ufe0f?\u20e3|\u{1f3f4}[\u{e0061}-\u{e007a}]+\u{e007f}|\p{Extended_Pictographic}(?:\ufe0f|\ufe0e)?(?:[\u{1f3fb}-\u{1f3ff}])?(?:\u200d\p{Extended_Pictographic}(?:\ufe0f|\ufe0e)?(?:[\u{1f3fb}-\u{1f3ff}])?)*)/u;

interface ChatThreadTitleParts {
  readonly emoji: string | null;
  readonly text: string;
}

export function getChatThreadTitleParts(
  title: string | null | undefined,
): ChatThreadTitleParts {
  const trimmedTitle = title?.trim() ?? "";
  if (!trimmedTitle) {
    return { emoji: null, text: "" };
  }

  const match = trimmedTitle.match(CHAT_THREAD_EMOJI_PATTERN);
  if (!match || match.index === undefined) {
    return { emoji: null, text: trimmedTitle };
  }

  const beforeEmoji = trimmedTitle.slice(0, match.index).trim();
  const afterEmoji = trimmedTitle.slice(match.index + match[0].length).trim();
  return {
    emoji: match[0],
    text: [beforeEmoji, afterEmoji].filter(Boolean).join(" "),
  };
}

export function applyChatThreadEmoji(
  title: string | null | undefined,
  emoji: string,
): string {
  const { text } = getChatThreadTitleParts(title);
  return text ? `${emoji} ${text}` : emoji;
}

export function removeChatThreadEmoji(
  title: string | null | undefined,
): string {
  return getChatThreadTitleParts(title).text;
}
