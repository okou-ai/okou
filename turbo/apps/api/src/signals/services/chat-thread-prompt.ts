/**
 * Coordinates for the thread this run belongs to. The prior-round transcript is
 * only replayed when the CLI session cannot carry it, so this block is what
 * lets a run reach the rest of the conversation on demand instead.
 */
export function buildCurrentThreadContext(threadId: string): string {
  return `# This Chat Thread\nCHAT_THREAD_ID: ${threadId}\nRead this thread with \`okou chat messages --thread-id ${threadId} --output-dir /tmp/okou-chat-history\`. See \`okou chat messages --help\`. Keep caches outside Memory.`;
}
