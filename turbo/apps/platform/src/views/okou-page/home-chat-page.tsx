import { CapabilityHomePage } from "./capability-home-page.tsx";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { user$ } from "../../signals/auth.ts";
import { chatReplyLayout$ } from "../../signals/external/feature-switch.ts";
import {
  userModelIconType,
  userModels$,
} from "../../signals/external/user-models.ts";
import { wordSegmenter$ } from "../../signals/locale-formatters.ts";

import {
  chatGreetingShouldAnimate$,
  chatPageModelSelection$,
  chatPageTaglineIndex$,
  finishChatGreetingEntrance$,
} from "../../signals/okou-page/chat-page.ts";
import { workspaceChatComposerSignals$ } from "../../signals/okou-page/workspace-composer-signals.ts";
import { workspaceSidebar$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { pwaChatListVisible$ } from "../../signals/okou-page/pwa-navigation.ts";
import { OkouMessageAvatar } from "../components/okou-message-avatar.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import { PwaChatListPage } from "./pwa-chat-list-page.tsx";
import { MyOkouAvatarButton } from "./my-okou-avatar-button.tsx";

function localizedAnonymousTaglines(t: TFunction<"common">): string[] {
  return [
    t(($) => {
      return $.chat.homePage.taglines.anonymous.welcomeBack;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.whatsTheMove;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.goodToSeeYou;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.whatsOnYourMind;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.readyToRoll;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.buildSomething;
    }),
    t(($) => {
      return $.chat.homePage.taglines.anonymous.whatAreWeWorkingOn;
    }),
  ];
}

function localizedUserTaglines(
  t: TFunction<"common">,
  userName: string,
): string[] {
  return [
    t(
      ($) => {
        return $.chat.homePage.taglines.welcomeBack;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.whatsTheMove;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.goodToSeeYou;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.whatsOnYourMind;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.anotherWin;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.readyToBuild;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.enteredChat;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.savedYourSeat;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.makeTodayCount;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.coffeeReady;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.knewYouWouldCome;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.whatsCooking;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.newIdeas;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.rightOnTime;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.whatAreWeWorkingOn;
      },
      { userName },
    ),
    t(
      ($) => {
        return $.chat.homePage.taglines.theUsual;
      },
      { userName },
    ),
  ];
}

function useTagline(
  userName: string | null | undefined,
  index: number,
): string {
  const { t } = useTranslation();
  if (userName === undefined) {
    return "";
  }
  const taglines = userName
    ? localizedUserTaglines(t, userName)
    : localizedAnonymousTaglines(t);
  return taglines[index % taglines.length];
}

const GREETING_TOKEN_STEP_MS = 70;
const GREETING_MAX_STAGGER_SPAN_MS = 560;
const OPENING_PUNCTUATION = /^[\p{Ps}\p{Pi}¿¡]+$/u;
const TRAILING_WHITESPACE = /\s+$/;

interface GreetingToken {
  readonly start: number;
  readonly word: string;
  readonly trailingWhitespace: string;
}

function greetingStepMs(segmentCount: number): number {
  if (segmentCount <= 0) {
    return GREETING_TOKEN_STEP_MS;
  }
  const defaultSpan = segmentCount * GREETING_TOKEN_STEP_MS;
  return defaultSpan <= GREETING_MAX_STAGGER_SPAN_MS
    ? GREETING_TOKEN_STEP_MS
    : Math.max(1, Math.floor(GREETING_MAX_STAGGER_SPAN_MS / segmentCount));
}

function isCompoundHyphenGap(gap: string): boolean {
  return gap === "-" || gap === "\u2010" || gap === "\u2011";
}

function splitTrailingWhitespace(slice: string, start: number): GreetingToken {
  const match = TRAILING_WHITESPACE.exec(slice);
  if (!match) {
    return { start, word: slice, trailingWhitespace: "" };
  }
  return {
    start,
    word: slice.slice(0, match.index),
    trailingWhitespace: match[0],
  };
}

function findSegmentSplit(
  raw: readonly Intl.SegmentData[],
  currentIdx: number,
  nextIdx: number,
): number {
  let split = raw[nextIdx].index;
  for (let g = nextIdx - 1; g > currentIdx; g -= 1) {
    if (OPENING_PUNCTUATION.test(raw[g].segment)) {
      split = raw[g].index;
    } else {
      break;
    }
  }
  return split;
}

function segmentGreeting(
  text: string,
  segmenter: Intl.Segmenter,
): GreetingToken[] {
  if (text.length === 0) {
    return [];
  }
  const raw = [...segmenter.segment(text)];
  const wordIndices: number[] = [];
  for (let i = 0; i < raw.length; i += 1) {
    if (raw[i].isWordLike) {
      wordIndices.push(i);
    }
  }
  if (wordIndices.length === 0) {
    return [splitTrailingWhitespace(text, 0)];
  }
  const tokens: GreetingToken[] = [];
  let segmentStart = 0;
  for (let w = 0; w < wordIndices.length; w += 1) {
    if (w === wordIndices.length - 1) {
      tokens.push(
        splitTrailingWhitespace(text.slice(segmentStart), segmentStart),
      );
      continue;
    }
    const currentIdx = wordIndices[w];
    const nextIdx = wordIndices[w + 1];
    const current = raw[currentIdx];
    const next = raw[nextIdx];
    const gapStart = current.index + current.segment.length;
    if (isCompoundHyphenGap(text.slice(gapStart, next.index))) {
      continue;
    }
    const split = findSegmentSplit(raw, currentIdx, nextIdx);
    tokens.push(
      splitTrailingWhitespace(text.slice(segmentStart, split), segmentStart),
    );
    segmentStart = split;
  }
  return tokens;
}

function AnimatingGreetingTokens({ text }: { text: string }) {
  const segmenter = useGet(wordSegmenter$);
  const onAnimationComplete = useSet(finishChatGreetingEntrance$);
  const tokens = segmentGreeting(text, segmenter);
  const stepMs = greetingStepMs(tokens.length);

  return (
    <span aria-hidden data-slot="chat-tagline-text" data-greeting-entering>
      {tokens.map((item, index) => {
        return (
          <span key={item.start}>
            <span
              data-slot="chat-tagline-word"
              className="inline-block motion-safe:animate-chat-greeting-token"
              style={{
                animationDelay: `${String((index + 1) * stepMs)}ms`,
              }}
              onAnimationEnd={
                index === tokens.length - 1 ? onAnimationComplete : undefined
              }
            >
              {item.word}
            </span>
            {item.trailingWhitespace}
          </span>
        );
      })}
    </span>
  );
}

/**
 * The greeting arrives one word at a time, and nothing is ever cut.
 *
 * Locale-aware word segmentation keeps punctuation attached to its word and
 * omits synthetic spaces for scripts without word spaces (such as Chinese and
 * Japanese). Each word is its own `inline-block` sitting in its final position
 * from the first frame, so the only thing that changes is the word's own ink.
 * Once the entrance settles, the greeting collapses to plain text with no extra
 * spans or animation styles.
 *
 * Any trailing whitespace belongs to the outer span, not to the animated box,
 * so a word's blur cannot smear into its neighbour's gap.
 */
function GreetingTokens({ text }: { text: string }) {
  const animate = useGet(chatGreetingShouldAnimate$);
  if (!animate) {
    return (
      <span aria-hidden data-slot="chat-tagline-text">
        {text}
      </span>
    );
  }

  return <AnimatingGreetingTokens text={text} />;
}

const GREETING_AVATAR_SIZE = 56;

function GreetingModelIcon() {
  const selection = useLastResolved(chatPageModelSelection$);
  const models = useLastResolved(userModels$);
  const type = selection
    ? userModelIconType(models, selection.selectedModel)
    : undefined;
  return <ProviderIcon type={type} size={GREETING_AVATAR_SIZE} />;
}

function WorkspaceGreeting() {
  const { hideAvatar } = useGet(chatReplyLayout$);
  const user = useLastResolved(user$);
  const userFirstName =
    user === undefined ? undefined : (user.firstName ?? null);

  const taglineIndex = useGet(chatPageTaglineIndex$);
  const tagline = useTagline(userFirstName, taglineIndex);
  const greetingIdentity = tagline;

  const taglineHeading = (
    <h2
      aria-label={tagline}
      data-testid="chat-tagline"
      className="min-w-0 text-2xl sm:text-3xl font-semibold tracking-tight text-foreground"
    >
      <GreetingTokens text={tagline} />
    </h2>
  );
  return tagline === "" ? null : (
    <div
      key={greetingIdentity}
      data-slot="chat-greeting"
      data-testid="chat-greeting"
      className="group/greeting flex min-w-0 max-w-full flex-1 items-center gap-4"
    >
      {/* On the first greeting, the avatar follows the words' entrance marker. */}
      <span
        data-slot="chat-greeting-avatar"
        className="shrink-0 motion-safe:group-has-[[data-greeting-entering]]/greeting:animate-chat-greeting-avatar"
      >
        <MyOkouAvatarButton>
          {hideAvatar ? (
            <GreetingModelIcon />
          ) : (
            <OkouMessageAvatar size={GREETING_AVATAR_SIZE} animated />
          )}
        </MyOkouAvatarButton>
      </span>
      {taglineHeading}
    </div>
  );
}

/**
 * The new-chat page of an Agent, and of a Project. A Project's page is the
 * same page: it keeps the greeting, because the conversation is still with
 * Okou, and the composer's toolbar names the Project the chat starts in.
 */
export function WorkspaceComposerPage() {
  const composerSignals = useGet(workspaceChatComposerSignals$);
  return (
    <CapabilityHomePage
      signals={composerSignals}
      heading={<WorkspaceGreeting />}
    />
  );
}

export function HomeChatPage({ project = false }: { project?: boolean }) {
  const showChatList = useGet(pwaChatListVisible$);
  const unified = useGet(workspaceSidebar$);
  if (showChatList && !project) {
    return unified ? null : <PwaChatListPage />;
  }
  return <WorkspaceComposerPage />;
}
