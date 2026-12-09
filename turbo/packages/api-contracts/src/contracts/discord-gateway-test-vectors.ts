/** Public, synthetic vectors shared by the API verifier and Gateway signer tests. */
export const DISCORD_GATEWAY_AUTH_TEST_VECTORS = [
  {
    secret: "discord-gateway-test-secret-32-bytes",
    timestamp: "1790240400",
    rawBody:
      '{"version":1,"applicationId":"123456789012345678","eventType":"MESSAGE_CREATE","eventId":"MESSAGE_CREATE:987654321098765432","payload":{"id":"987654321098765432","content":"<@123456789012345678> hello"}}',
    signature:
      "ae2bacbf1245b1ecafb3eace48aa3b3efec7d2678deb86100eec6eda66676a69",
  },
  {
    secret: "discord-gateway-test-secret-32-bytes",
    timestamp: "1790240400",
    rawBody:
      '{\n  "version": 1, "applicationId": "123456789012345678",\n  "eventType": "GUILD_DELETE", "eventId": "GUILD_DELETE:session:42",\n  "payload": {"id": "234567890123456789", "unavailable": true, "name": "测试 👋"}\n}\n',
    signature:
      "a1b23228ae197d42d55e0ce484bcdc8cefa1923407d4d5a5b68f8f6e79e091da",
  },
] as const;
