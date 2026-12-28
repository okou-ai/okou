import type { SendSlackMessageBody } from "@okouai/api-contracts/contracts/integrations";
import type {
  SlackAnyBlock,
  SlackMarkdownBlock,
} from "../signals/external/slack-block-kit";

const MARKDOWN_BLOCK_MAX_LENGTH = 12_000;
const SECTION_LIMIT = 3000;
const MESSAGE_BLOCK_LIMIT = 50;

function buildMarkdownMessage(content: string): SlackAnyBlock[] {
  const truncationSuffix = "\n\n_(Message too long to view in Slack.)_";
  const truncated =
    content.length > MARKDOWN_BLOCK_MAX_LENGTH
      ? content.substring(
          0,
          MARKDOWN_BLOCK_MAX_LENGTH - truncationSuffix.length,
        ) + truncationSuffix
      : content;

  const block: SlackMarkdownBlock = {
    type: "markdown",
    text: truncated,
  };

  return [block];
}

export function buildAgentResponseMessage(
  content: string,
  footerText?: string,
): SlackAnyBlock[] {
  const blocks: SlackAnyBlock[] = [...buildMarkdownMessage(content)];

  if (footerText) {
    blocks.push({
      type: "context",
      elements: [
        {
          type: "mrkdwn",
          text: footerText,
        },
      ],
    });
  }

  return blocks;
}

/**
 * Build a divider + context block pair for message footers.
 */
function buildFooterBlocks(text: string): SlackAnyBlock[] {
  return [
    { type: "divider" },
    {
      type: "context",
      elements: [
        {
          type: "mrkdwn",
          text,
        },
      ],
    },
  ];
}

// Mark grapheme boundaries, then rule out breaks inside Slack markup. Index
// the original string so splitting never normalizes whitespace or rewrites IDs.
function sectionBreaks(text: string) {
  const breaks = new Uint8Array(text.length);
  const segmenter = new Intl.Segmenter(undefined, { granularity: "grapheme" });
  for (const { index } of segmenter.segment(text)) {
    breaks[index] = 1;
  }
  const markup =
    /```[\s\S]*?(?:```|$)|`[^`\n]+`|<[^<>\n]+>|https?:\/\/[^\s<>]+|&(?:amp|lt|gt);|:[\w+-]+:/giu;
  for (const match of text.matchAll(markup)) {
    breaks.fill(0, match.index + 1, match.index + match[0].length);
  }
  // Delimiters inside two separate URLs or identifiers cannot form a span.
  const emphasis = /(?<!\w)(?:\*[^*\n]+\*|_[^_\n]+_|~[^~\n]+~)(?!\w)/gu;
  for (const match of text.matchAll(emphasis)) {
    const end = match.index + match[0].length;
    if (breaks[match.index] && (end === text.length || breaks[end])) {
      breaks.fill(0, match.index + 1, end);
    }
  }
  return breaks;
}

function sectionEnd(text: string, start: number, breaks: Uint8Array): number {
  if (text.length - start <= SECTION_LIMIT) {
    return text.length;
  }
  // Keep some visible text on both sides, even at a trailing newline.
  const limit = Math.min(start + SECTION_LIMIT, text.trimEnd().length - 1);
  const first = text.slice(start, limit).search(/\S/u);
  if (first < 0) {
    return start;
  }
  let word = 0;
  let grapheme = 0;
  for (let end = limit; end > start + first; end--) {
    if (!breaks[end]) {
      continue;
    }
    if (text[end - 1] === "\n") {
      return end;
    }
    if (!word && /\s/u.test(text.charAt(end - 1))) {
      word = end;
    }
    grapheme ||= end;
  }
  return word || grapheme || start;
}

// Count code points for caller-supplied text. Bound the work for oversized
// payloads since a code point takes at most two UTF-16 code units.
function blockLength(text: string, limit: number) {
  return text.length > limit * 2 ? limit + 1 : Array.from(text).length;
}

function validateRichBlocks(
  blocks: NonNullable<SendSlackMessageBody["blocks"]>,
) {
  let markdownLength = 0;
  for (const [index, block] of blocks.entries()) {
    if (block.type === "markdown" && typeof block.text === "string") {
      markdownLength += blockLength(block.text, MARKDOWN_BLOCK_MAX_LENGTH);
      if (markdownLength > MARKDOWN_BLOCK_MAX_LENGTH) {
        return `Slack markdown blocks may contain at most ${MARKDOWN_BLOCK_MAX_LENGTH} characters in total.`;
      }
    }
    const text = block.text;
    if (
      block.type === "section" &&
      text &&
      typeof text === "object" &&
      "text" in text &&
      typeof text.text === "string" &&
      text.text.length > SECTION_LIMIT &&
      blockLength(text.text, SECTION_LIMIT) > SECTION_LIMIT
    ) {
      return `Slack blocks[${index}].text.text exceeds ${SECTION_LIMIT} characters. Split it into smaller sections.`;
    }
  }
  return undefined;
}

/** Preserve caller-built blocks. Only section plain text when adding attribution. */
export function buildSlackMessageBlocks(
  { text, blocks }: SendSlackMessageBody,
  footerText: string | undefined,
): { blocks: SlackAnyBlock[] | undefined } | { error: string } {
  const footer = footerText ? buildFooterBlocks(footerText) : [];
  const budget = MESSAGE_BLOCK_LIMIT - footer.length;
  const tooMany = `Slack allows at most ${budget} content blocks (${MESSAGE_BLOCK_LIMIT} total, ${footer.length} reserved for attribution).`;
  if (blocks?.length) {
    if (blocks.length > budget) {
      return { error: tooMany };
    }
    const error = validateRichBlocks(blocks);
    return error ? { error } : { blocks: [...blocks, ...footer] };
  }
  if (!footer.length || !text) {
    return { blocks: footer.length ? footer : blocks };
  }
  if (text.length > SECTION_LIMIT * budget) {
    return { error: tooMany };
  }
  const sections: SlackAnyBlock[] = [];
  const breaks = text.length > SECTION_LIMIT ? sectionBreaks(text) : undefined;
  let start = 0;
  while (start < text.length) {
    if (sections.length === budget) {
      return { error: tooMany };
    }
    const end = breaks ? sectionEnd(text, start, breaks) : text.length;
    if (end === start) {
      return {
        error: `Cannot split this Slack message safely into ${SECTION_LIMIT}-character sections. Shorten long links or code spans.`,
      };
    }
    sections.push({
      type: "section",
      text: { type: "mrkdwn", text: text.slice(start, end) },
    });
    start = end;
  }
  return { blocks: [...sections, ...footer] };
}
