# Official upstream iroh-relay v1.7.0 (zero fork, aligned with workspace iroh 1.7.0).
# Built and pushed exclusively by CI; never deployed manually.
FROM alpine:3.23

ARG IROH_RELAY_VERSION=v1.7.0
ARG IROH_RELAY_SHA256=5bae9cb4a5cc08a727d2dc8cb1572908daf1311db60daff863b60cb021f53704

RUN apk add --no-cache ca-certificates curl \
    && curl -fsSL \
      "https://github.com/n0-computer/iroh/releases/download/${IROH_RELAY_VERSION}/iroh-relay-${IROH_RELAY_VERSION}-x86_64-unknown-linux-musl.tar.gz" \
      -o /tmp/iroh-relay.tar.gz \
    && printf '%s  %s\n' "${IROH_RELAY_SHA256}" "/tmp/iroh-relay.tar.gz" | sha256sum -c - \
    && mkdir -p /tmp/iroh-relay-extract \
    && tar -xzf /tmp/iroh-relay.tar.gz -C /tmp/iroh-relay-extract \
    && install -m 0755 /tmp/iroh-relay-extract/iroh-relay /usr/local/bin/iroh-relay \
    && /usr/local/bin/iroh-relay --version \
    && rm -rf /tmp/iroh-relay.tar.gz /tmp/iroh-relay-extract \
    && apk del curl \
    && adduser -D -u 10001 -H -s /sbin/nologin relay

COPY relay-entrypoint.sh /usr/local/bin/relay-entrypoint
RUN chmod 0755 /usr/local/bin/relay-entrypoint

USER relay

EXPOSE 8080 9090

ENTRYPOINT ["/usr/local/bin/relay-entrypoint"]
