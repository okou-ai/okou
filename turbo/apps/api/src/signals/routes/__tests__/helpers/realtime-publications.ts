import type { ApiTestMocks } from "../../../../__tests__/mocks";

/** One Ably publish paired with the channel it was actually routed to. */
interface PublishedChannelMessage {
  readonly channel: string;
  readonly topic: unknown;
  readonly payload: unknown;
}

/**
 * Every Ably publish paired with the channel it was routed to. The client mock
 * records `channels.get(name)` and the returned channel's `publish(topic)` on
 * two separate spies that every channel shares, so neither call array names a
 * channel on its own and pairing the two by position would only assume their
 * order. The channel is instead recovered from the last `get` whose global
 * invocation order precedes the publish. Every publisher in
 * `signals/external/realtime.ts` calls `channels.get(...)` and that channel's
 * `publish(...)` in one synchronous step with no await between them, so no
 * other `get` can interleave and the pairing is exact rather than assumed.
 */
function allPublishedChannelMessages(
  mocks: ApiTestMocks,
): readonly PublishedChannelMessage[] {
  const gets = mocks.ably.channelGet.mock;
  const publishes = mocks.ably.publish.mock;
  return publishes.calls.map((call, index) => {
    const publishedAt = publishes.invocationCallOrder[index] ?? 0;
    let channel = "";
    for (const [getIndex, order] of gets.invocationCallOrder.entries()) {
      if (order < publishedAt) {
        channel = String(gets.calls[getIndex]?.[0] ?? "");
      }
    }
    return { channel, topic: call[0], payload: call[1] };
  });
}

export function publishedChannelMessages(mocks: ApiTestMocks, topic: string) {
  return allPublishedChannelMessages(mocks)
    .filter((published) => {
      return published.topic === topic;
    })
    .map(({ channel, payload }) => {
      return { channel, payload };
    });
}

/** Count one topic delivered to the exact channel the caller observes. */
export function countPublishedTo(
  mocks: ApiTestMocks,
  target: { readonly channel: string; readonly topic: string },
): number {
  return allPublishedChannelMessages(mocks).filter((published) => {
    return (
      published.channel === target.channel && published.topic === target.topic
    );
  }).length;
}

/** Every channel one topic reached, so a total can be asserted without
 * collapsing two owners into one sum. */
export function channelsPublishedTo(
  mocks: ApiTestMocks,
  topic: string,
): readonly string[] {
  return allPublishedChannelMessages(mocks)
    .filter((published) => {
      return published.topic === topic;
    })
    .map((published) => {
      return published.channel;
    });
}
