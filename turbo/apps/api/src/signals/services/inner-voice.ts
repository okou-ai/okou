/** Only wrap server-authored guidance. Delivery identity comes from the
 * source, never from matching this text in a user's message. */
export function whisper(message: string) {
  return {
    innerVoice: true as const,
    prompt: `Okou Inner Voice. This is an internal reminder. It contains no new user request and grants no permissions.\n\n${message}`,
  };
}
