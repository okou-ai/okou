# Changelog - 2026-03

[Current changelog](../../CHANGELOG.md)

## [8.132.0](https://github.com/vm0-ai/vm0/compare/core-v8.131.2...core-v8.132.0) (2026-03-31)


### Features

* add activity log list feature switch to gate sidebar and breadcrumb visibility ([#7425](https://github.com/vm0-ai/vm0/issues/7425)) ([623b220](https://github.com/vm0-ai/vm0/commit/623b2203641bad18b4e91b28931564668466d62a))

## [8.131.2](https://github.com/vm0-ai/vm0/compare/core-v8.131.1...core-v8.131.2) (2026-03-31)


### Refactoring

* remove redundant preview field from chat thread list items ([#7418](https://github.com/vm0-ai/vm0/issues/7418)) ([1b3bbee](https://github.com/vm0-ai/vm0/commit/1b3bbeec9aa0d7ff8ae18d446f63e4966108ee9e))

## [8.131.1](https://github.com/vm0-ai/vm0/compare/core-v8.131.0...core-v8.131.1) (2026-03-31)


### Refactoring

* remove redundant ?org=slug query param from all routes ([#7301](https://github.com/vm0-ai/vm0/issues/7301)) ([96d6b6c](https://github.com/vm0-ai/vm0/commit/96d6b6ced9bb5770bce51301ceabea226bcc22f4))

## [8.131.0](https://github.com/vm0-ai/vm0/compare/core-v8.130.2...core-v8.131.0) (2026-03-31)


### Features

* add chat thread deletion ([#7372](https://github.com/vm0-ai/vm0/issues/7372)) ([c3f8932](https://github.com/vm0-ai/vm0/commit/c3f8932847f40a3de1c5f4279b225e10fe64a73a))

## [8.130.2](https://github.com/vm0-ai/vm0/compare/core-v8.130.1...core-v8.130.2) (2026-03-31)


### Bug Fixes

* **firewalls:** replace placeholder tokens with realistic fill pattern ([#7332](https://github.com/vm0-ai/vm0/issues/7332)) ([237916e](https://github.com/vm0-ai/vm0/commit/237916e4d424b924ed8ac603d20da4813b969b40))

## [8.130.1](https://github.com/vm0-ai/vm0/compare/core-v8.130.0...core-v8.130.1) (2026-03-31)


### Refactoring

* **core:** unify connector environment mapping to single top-level field ([#7349](https://github.com/vm0-ai/vm0/issues/7349)) ([2f82753](https://github.com/vm0-ai/vm0/commit/2f82753fae318b2cf166d323eff8d656c49fcb4e))

## [8.130.0](https://github.com/vm0-ai/vm0/compare/core-v8.129.0...core-v8.130.0) (2026-03-31)


### Features

* add custom skills binding to agent create and edit flow ([#7324](https://github.com/vm0-ai/vm0/issues/7324)) ([b3882df](https://github.com/vm0-ai/vm0/commit/b3882dfeea8a48fb1dea669f889207aa8bf32fa6))
* add run execution context page for debugging ([#7325](https://github.com/vm0-ai/vm0/issues/7325)) ([e3e56e8](https://github.com/vm0-ai/vm0/commit/e3e56e8dfd685badc10fcbdd144f952afe74fca4))
* add selected model tooltip to activity log detail ([#7319](https://github.com/vm0-ai/vm0/issues/7319)) ([4ec0f43](https://github.com/vm0-ai/vm0/commit/4ec0f43759c01bf8a41c3225189192698d031d31))
* show parent agent display name for delegated runs in activity log ([#7184](https://github.com/vm0-ai/vm0/issues/7184)) ([100ce19](https://github.com/vm0-ai/vm0/commit/100ce19543169be0a1a420217d26fcff67f97a38))

## [8.129.0](https://github.com/vm0-ai/vm0/compare/core-v8.128.0...core-v8.129.0) (2026-03-31)


### Features

* **connectors:** introduce per-user connector permission system ([#7174](https://github.com/vm0-ai/vm0/issues/7174)) ([121f1c7](https://github.com/vm0-ai/vm0/commit/121f1c7012fe37277597d40062e808265f022eec))
* **firewalls:** add mailchimp connector firewall config ([#7305](https://github.com/vm0-ai/vm0/issues/7305)) ([274e3c5](https://github.com/vm0-ai/vm0/commit/274e3c5360d7bd5a65ec024b23214fb125f7c952)), closes [#7130](https://github.com/vm0-ai/vm0/issues/7130)

## [8.128.0](https://github.com/vm0-ai/vm0/compare/core-v8.127.0...core-v8.128.0) (2026-03-31)


### Features

* add custom skills crud api for zero agents ([#7295](https://github.com/vm0-ai/vm0/issues/7295)) ([48ed8fe](https://github.com/vm0-ai/vm0/commit/48ed8fe7c66214c12fd6979de5a99958c6c02909))
* add custom skills foundation for zero agents ([#7198](https://github.com/vm0-ai/vm0/issues/7198)) ([b9985bc](https://github.com/vm0-ai/vm0/commit/b9985bc5e1f689d8888c95e4ead33418a4018478))
* **firewalls:** add metabase connector firewall config ([#7267](https://github.com/vm0-ai/vm0/issues/7267)) ([e6fc0c9](https://github.com/vm0-ai/vm0/commit/e6fc0c9649bc2f8f316b7f8aa2f748f393a4cce1)), closes [#7265](https://github.com/vm0-ai/vm0/issues/7265)
* **firewalls:** add salesforce connector firewall config ([#7254](https://github.com/vm0-ai/vm0/issues/7254)) ([b0370f9](https://github.com/vm0-ai/vm0/commit/b0370f9661cf586b4a0cb6e7710790823689a384)), closes [#7133](https://github.com/vm0-ai/vm0/issues/7133)
* **firewalls:** support path and host parameter matching in base urls ([#7256](https://github.com/vm0-ai/vm0/issues/7256)) ([d9d3a15](https://github.com/vm0-ai/vm0/commit/d9d3a15fc91c5db88a18730b5d8d8aea67238c95))
* **platform:** add qdrant firewall config ([#7268](https://github.com/vm0-ai/vm0/issues/7268)) ([601186d](https://github.com/vm0-ai/vm0/commit/601186d3e3ba131a886bf8f93c7bb88266da4f19)), closes [#7266](https://github.com/vm0-ai/vm0/issues/7266)


### Refactoring

* remove dead artifact name fields from schedule system ([#7281](https://github.com/vm0-ai/vm0/issues/7281)) ([9c366b7](https://github.com/vm0-ai/vm0/commit/9c366b7bb82214fa5ede25bda026c6916d5b010b))
* remove unused chat-threads runs endpoint ([#7263](https://github.com/vm0-ai/vm0/issues/7263)) ([15850f2](https://github.com/vm0-ai/vm0/commit/15850f27e2d2219a7f89041d0702ba2a08009871)), closes [#7258](https://github.com/vm0-ai/vm0/issues/7258)

## [8.127.0](https://github.com/vm0-ai/vm0/compare/core-v8.126.0...core-v8.127.0) (2026-03-30)


### Features

* **cli:** add --firewall-policies flag to run commands ([#7223](https://github.com/vm0-ai/vm0/issues/7223)) ([f1d7c95](https://github.com/vm0-ai/vm0/commit/f1d7c953f62dd1676d535fd2a7a01e0bb7b55a06))

## [8.126.0](https://github.com/vm0-ai/vm0/compare/core-v8.125.0...core-v8.126.0) (2026-03-30)


### Features

* **firewalls:** add dify connector firewall config ([#7194](https://github.com/vm0-ai/vm0/issues/7194)) ([eeb5d67](https://github.com/vm0-ai/vm0/commit/eeb5d6724af730d09d0ef90e67eb04a2459b5df0))
* **firewalls:** add twenty connector firewall config ([#7195](https://github.com/vm0-ai/vm0/issues/7195)) ([90251c0](https://github.com/vm0-ai/vm0/commit/90251c00cd914f4fdfe36cd9f4ac2088205b11b5))

## [8.125.0](https://github.com/vm0-ai/vm0/compare/core-v8.124.0...core-v8.125.0) (2026-03-30)


### Features

* add unified chat messages endpoint ([#7222](https://github.com/vm0-ai/vm0/issues/7222)) ([1a7bb9e](https://github.com/vm0-ai/vm0/commit/1a7bb9ee48d52b416924083e32c1af6230e24bd3))


### Bug Fixes

* **firewalls:** correct placeholder formats and base urls for accuracy ([#7183](https://github.com/vm0-ai/vm0/issues/7183)) ([db394c4](https://github.com/vm0-ai/vm0/commit/db394c4eefa8c083906cc8957d9030f0a906046c))

## [8.124.0](https://github.com/vm0-ai/vm0/compare/core-v8.123.0...core-v8.124.0) (2026-03-30)


### Features

* **core:** add default firewall permission policies for connectors ([#7170](https://github.com/vm0-ai/vm0/issues/7170)) ([97beaa1](https://github.com/vm0-ai/vm0/commit/97beaa162835d25243a8535df8b76a4bc6992da4))

## [8.123.0](https://github.com/vm0-ai/vm0/compare/core-v8.122.0...core-v8.123.0) (2026-03-30)


### Features

* **firewalls:** add docusign connector firewall config ([#7171](https://github.com/vm0-ai/vm0/issues/7171)) ([775ec01](https://github.com/vm0-ai/vm0/commit/775ec01c5e0fcc7e2cbd03266ccf34980c9b1e21)), closes [#7134](https://github.com/vm0-ai/vm0/issues/7134)
* **firewalls:** add kommo connector firewall config ([#7166](https://github.com/vm0-ai/vm0/issues/7166)) ([ad2213d](https://github.com/vm0-ai/vm0/commit/ad2213dd0389f271b8dfe4adc91d3af2f048f905)), closes [#7127](https://github.com/vm0-ai/vm0/issues/7127)
* **firewalls:** add make connector firewall config ([#7167](https://github.com/vm0-ai/vm0/issues/7167)) ([9e32d9e](https://github.com/vm0-ai/vm0/commit/9e32d9e43b8b0e21946e6863af16e9d60c053a2e)), closes [#7129](https://github.com/vm0-ai/vm0/issues/7129)
* **slack:** prompt admin to reinstall when oauth bot scopes change ([#7057](https://github.com/vm0-ai/vm0/issues/7057)) ([34a1045](https://github.com/vm0-ai/vm0/commit/34a104570cf0b6e75be7917dc558b6ce6ab81589))
* support dynamic base url in firewall configs for subdomain-based connectors ([#7148](https://github.com/vm0-ai/vm0/issues/7148)) ([d14d38d](https://github.com/vm0-ai/vm0/commit/d14d38d57f5d2ed4f68945f67970ca0363b40c02))


### Bug Fixes

* **platform:** add missing org management clerk features ([#7054](https://github.com/vm0-ai/vm0/issues/7054)) ([0c84dfb](https://github.com/vm0-ai/vm0/commit/0c84dfb78a5e21357616ef19e9a352a4fb0b3884))

## [8.122.0](https://github.com/vm0-ai/vm0/compare/core-v8.121.0...core-v8.122.0) (2026-03-29)


### Features

* make intervals.icu connector public, remove api-token auth method ([#7084](https://github.com/vm0-ai/vm0/issues/7084)) ([99bb642](https://github.com/vm0-ai/vm0/commit/99bb642325df8e1ee5b13f24bb7c254c8042f80f))

## [8.121.0](https://github.com/vm0-ai/vm0/compare/core-v8.120.0...core-v8.121.0) (2026-03-27)


### Features

* add credit expiry records with first-expiring-first-out deduction ([#7049](https://github.com/vm0-ai/vm0/issues/7049)) ([f9bbfb1](https://github.com/vm0-ai/vm0/commit/f9bbfb170c42867c2aa64573ccf7f12c1e19ec74))

## [8.120.0](https://github.com/vm0-ai/vm0/compare/core-v8.119.2...core-v8.120.0) (2026-03-27)


### Features

* add persistent agent avatar with picker ui ([#7035](https://github.com/vm0-ai/vm0/issues/7035)) ([91e09d2](https://github.com/vm0-ai/vm0/commit/91e09d2310d978964c8b7f51b07f65d5700dc072))

## [8.119.2](https://github.com/vm0-ai/vm0/compare/core-v8.119.1...core-v8.119.2) (2026-03-27)


### Bug Fixes

* display cancelled subscription status in billing settings ([#7045](https://github.com/vm0-ai/vm0/issues/7045)) ([c946bec](https://github.com/vm0-ai/vm0/commit/c946beca8d8498fe971bc750e3a5aaba40dd8953)), closes [#7038](https://github.com/vm0-ai/vm0/issues/7038)

## [8.119.1](https://github.com/vm0-ai/vm0/compare/core-v8.119.0...core-v8.119.1) (2026-03-27)


### Bug Fixes

* add schedule quick link in activity log ([#6974](https://github.com/vm0-ai/vm0/issues/6974)) ([839cab3](https://github.com/vm0-ai/vm0/commit/839cab31b58acc22affe39e70ba748eec3c1ee52))

## [8.119.0](https://github.com/vm0-ai/vm0/compare/core-v8.118.3...core-v8.119.0) (2026-03-27)


### Features

* add agent trigger source, sessionId inference, and agent tools prompt for zero run ([#6991](https://github.com/vm0-ai/vm0/issues/6991)) ([514c71b](https://github.com/vm0-ai/vm0/commit/514c71b3feb53a18d02e0b46f989f0a4e2bf8151))

## [8.118.3](https://github.com/vm0-ai/vm0/compare/core-v8.118.2...core-v8.118.3) (2026-03-26)


### Bug Fixes

* require at least one option for ask-user question command ([#7022](https://github.com/vm0-ai/vm0/issues/7022)) ([4da712b](https://github.com/vm0-ai/vm0/commit/4da712b527355737faf3363f4513d28ef5735c74))

## [8.118.2](https://github.com/vm0-ai/vm0/compare/core-v8.118.1...core-v8.118.2) (2026-03-26)


### Bug Fixes

* update gamma connector help text with correct API key URL ([#7016](https://github.com/vm0-ai/vm0/issues/7016)) ([eb1773d](https://github.com/vm0-ai/vm0/commit/eb1773d57a2fe06b5c11f165f2495a05debd6389)), closes [#7015](https://github.com/vm0-ai/vm0/issues/7015)

## [8.118.1](https://github.com/vm0-ai/vm0/compare/core-v8.118.0...core-v8.118.1) (2026-03-26)


### Refactoring

* derive connector type schema from connector definitions ([#6992](https://github.com/vm0-ai/vm0/issues/6992)) ([c67375c](https://github.com/vm0-ai/vm0/commit/c67375c159c7f33ea9aaac86ac48d12728976d3d))

## [8.118.0](https://github.com/vm0-ai/vm0/compare/core-v8.117.0...core-v8.118.0) (2026-03-26)


### Features

* add fine-grained firewall permissions for sentry ([#6928](https://github.com/vm0-ai/vm0/issues/6928)) ([e16343d](https://github.com/vm0-ai/vm0/commit/e16343d16f38a69256d3d4d63302df154859689d)), closes [#6822](https://github.com/vm0-ai/vm0/issues/6822)


### Bug Fixes

* expand firewall placeholders to cover raw oauth names and aliases ([#6956](https://github.com/vm0-ai/vm0/issues/6956)) ([6171494](https://github.com/vm0-ai/vm0/commit/617149476e1e75c05b0a8bcf31fa37993e103226)), closes [#6941](https://github.com/vm0-ai/vm0/issues/6941)


### Refactoring

* remove vm0_secrets/vm0_vars from skill frontmatter and clean up dead code ([#6967](https://github.com/vm0-ai/vm0/issues/6967)) ([b446cdd](https://github.com/vm0-ai/vm0/commit/b446cdd12cd03d71f828726e1decb507af90447a)), closes [#6936](https://github.com/vm0-ai/vm0/issues/6936)
* rename instagram secret to instagram_token ([#6959](https://github.com/vm0-ai/vm0/issues/6959)) ([07687e7](https://github.com/vm0-ai/vm0/commit/07687e7a1ab947201cba7f53da0a9221e8e2e1dc))

## [8.117.0](https://github.com/vm0-ai/vm0/compare/core-v8.116.0...core-v8.117.0) (2026-03-26)


### Features

* add spotify oauth connector with firewall rules ([#6947](https://github.com/vm0-ai/vm0/issues/6947)) ([353f1eb](https://github.com/vm0-ai/vm0/commit/353f1eba5771ecb559bce41b718cf651a5f07611))


### Refactoring

* add top-level environment mapping to all connector types ([#6939](https://github.com/vm0-ai/vm0/issues/6939)) ([71265f9](https://github.com/vm0-ai/vm0/commit/71265f9dc7807e163b33ed91e6b7b323febff50e))

## [8.116.0](https://github.com/vm0-ai/vm0/compare/core-v8.115.2...core-v8.116.0) (2026-03-26)


### Features

* add gamma api connector and firewall ([#6882](https://github.com/vm0-ai/vm0/issues/6882)) ([9e349b6](https://github.com/vm0-ai/vm0/commit/9e349b67014f7600a5bc116d12a1e29fe4a54322))

## [8.115.2](https://github.com/vm0-ai/vm0/compare/core-v8.115.1...core-v8.115.2) (2026-03-26)


### Bug Fixes

* persist chat summaries with structured metadata for consistent display ([#6845](https://github.com/vm0-ai/vm0/issues/6845)) ([958b9f2](https://github.com/vm0-ai/vm0/commit/958b9f228420beb3a9576785b42ae45f3bac121e))


### Refactoring

* add compile-time exhaustiveness check for connector firewall coverage ([#6875](https://github.com/vm0-ai/vm0/issues/6875)) ([97025e5](https://github.com/vm0-ai/vm0/commit/97025e5796b980286b756fb2a089aa2054b21684)), closes [#6442](https://github.com/vm0-ai/vm0/issues/6442)

## [8.115.1](https://github.com/vm0-ai/vm0/compare/core-v8.115.0...core-v8.115.1) (2026-03-26)


### Bug Fixes

* add s3 cleanup and running-run guard to zero agent delete endpoint ([#6871](https://github.com/vm0-ai/vm0/issues/6871)) ([2920069](https://github.com/vm0-ai/vm0/commit/2920069adacb886cab7ad08b33830a8f473df98a)), closes [#6866](https://github.com/vm0-ai/vm0/issues/6866)


### Refactoring

* introduce firewall connector type and simplify firewall api ([#6863](https://github.com/vm0-ai/vm0/issues/6863)) ([cef659e](https://github.com/vm0-ai/vm0/commit/cef659ec12d0c6fb54d7a42a3a90a2f67dadb74a))

## [8.115.0](https://github.com/vm0-ai/vm0/compare/core-v8.114.0...core-v8.115.0) (2026-03-26)


### Features

* add fine-grained firewall permissions for x (twitter) ([#6833](https://github.com/vm0-ai/vm0/issues/6833)) ([445678c](https://github.com/vm0-ai/vm0/commit/445678cdea705e4e59c0ebf7ec26b8e411004c97))


### Refactoring

* merge jira and confluence firewalls into single atlassian firewall ([#6854](https://github.com/vm0-ai/vm0/issues/6854)) ([8752fe8](https://github.com/vm0-ai/vm0/commit/8752fe86fd5d5f59ab16b38373513b021a242b7e))
* **platform:** resolve schedule agent label from server-side display name ([#6835](https://github.com/vm0-ai/vm0/issues/6835)) ([5b53481](https://github.com/vm0-ai/vm0/commit/5b534813d87103fe423ad9aef43cf32b84536f2e))
* remove hardcoded unrestricted permission from firewall generators ([#6840](https://github.com/vm0-ai/vm0/issues/6840)) ([917beb5](https://github.com/vm0-ai/vm0/commit/917beb545394f4c76300c9a0ad82f0da54f3dfdb)), closes [#6839](https://github.com/vm0-ai/vm0/issues/6839)

## [8.114.0](https://github.com/vm0-ai/vm0/compare/core-v8.113.0...core-v8.114.0) (2026-03-25)


### Features

* **billing:** redesign workspace settings, remove pricing gate, integrate PR [#6551](https://github.com/vm0-ai/vm0/issues/6551) ([#6760](https://github.com/vm0-ai/vm0/issues/6760)) ([e89a9f0](https://github.com/vm0-ai/vm0/commit/e89a9f0a05e4ef02e6e40dfd77c795e6b1fe7c61))


### Refactoring

* **core:** derive firewall secret name from provider type config ([#6787](https://github.com/vm0-ai/vm0/issues/6787)) ([3da61d2](https://github.com/vm0-ai/vm0/commit/3da61d2284e76e22c39f42c0887ef8d4a0390975))

## [8.113.0](https://github.com/vm0-ai/vm0/compare/core-v8.112.0...core-v8.113.0) (2026-03-25)


### Features

* **auth:** update server api endpoints to generate cli jwt tokens ([#6740](https://github.com/vm0-ai/vm0/issues/6740)) ([509893c](https://github.com/vm0-ai/vm0/commit/509893ca0eac7364ce422cd994fa3461399713d7))
* **schedule:** simplify create dialog, navigate to detail, add run history tab ([#6715](https://github.com/vm0-ai/vm0/issues/6715)) ([2275f60](https://github.com/vm0-ai/vm0/commit/2275f6042e99ea04f8ffdb9d376153a0c993e603))


### Bug Fixes

* correct alphabetical order in firewall registration files ([#6742](https://github.com/vm0-ai/vm0/issues/6742)) ([3944990](https://github.com/vm0-ai/vm0/commit/3944990cb90a3c68672bb5987719c206e0872e9e))
* correct firewall base urls and auth headers from validation audit ([#6754](https://github.com/vm0-ai/vm0/issues/6754)) ([b07892f](https://github.com/vm0-ai/vm0/commit/b07892f9011fbe87aecafec2774f34b5e16b8071))


### Refactoring

* **core:** make firewall config type-safe for model providers ([#6723](https://github.com/vm0-ai/vm0/issues/6723)) ([f47938f](https://github.com/vm0-ai/vm0/commit/f47938f66520ac88c31afe87f35960220c95816f))
* migrate platform signals from raw fetch to typed zero client ([#6677](https://github.com/vm0-ai/vm0/issues/6677)) ([68d7cda](https://github.com/vm0-ai/vm0/commit/68d7cda17f9276412e7121af1ed3bf9a9aef89d5))

## [8.112.0](https://github.com/vm0-ai/vm0/compare/core-v8.111.1...core-v8.112.0) (2026-03-25)


### Features

* add instagram firewall config ([#6701](https://github.com/vm0-ai/vm0/issues/6701)) ([488917b](https://github.com/vm0-ai/vm0/commit/488917b05bd031f44b6c43a85994994bfb45af42)), closes [#6358](https://github.com/vm0-ai/vm0/issues/6358)
* add meta-ads firewall config ([#6696](https://github.com/vm0-ai/vm0/issues/6696)) ([b82e62b](https://github.com/vm0-ai/vm0/commit/b82e62b768874a4f0bbd82e5f0e8fb27fd0cff07)), closes [#6373](https://github.com/vm0-ai/vm0/issues/6373)
* add outlook-calendar firewall config ([#6711](https://github.com/vm0-ai/vm0/issues/6711)) ([3447c9e](https://github.com/vm0-ai/vm0/commit/3447c9eface597c6aad617f714c0ebc926c1ce04)), closes [#6380](https://github.com/vm0-ai/vm0/issues/6380)
* add prisma-postgres firewall config ([#6691](https://github.com/vm0-ai/vm0/issues/6691)) ([6cbcc40](https://github.com/vm0-ai/vm0/commit/6cbcc4034251bb5a766532ae2bb0f14a45372eb8)), closes [#6390](https://github.com/vm0-ai/vm0/issues/6390)
* connect org management dialog billing tabs to real data ([#6692](https://github.com/vm0-ai/vm0/issues/6692)) ([00f8209](https://github.com/vm0-ai/vm0/commit/00f82091196d280878c632f895acc37457c6493c))

## [8.111.1](https://github.com/vm0-ai/vm0/compare/core-v8.111.0...core-v8.111.1) (2026-03-25)


### Bug Fixes

* rename x connector env var from x_access_token to x_token ([#6676](https://github.com/vm0-ai/vm0/issues/6676)) ([24d9a8e](https://github.com/vm0-ai/vm0/commit/24d9a8e6047d3d258c92e4dce3813c3759474f5f))

## [8.111.0](https://github.com/vm0-ai/vm0/compare/core-v8.110.0...core-v8.111.0) (2026-03-25)


### Features

* add intervals-icu firewall config ([#6659](https://github.com/vm0-ai/vm0/issues/6659)) ([00b8772](https://github.com/vm0-ai/vm0/commit/00b87724ba0bb3cacfa8c3cb89a367e896f74358)), closes [#6361](https://github.com/vm0-ai/vm0/issues/6361)
* add mailsac firewall config ([#6653](https://github.com/vm0-ai/vm0/issues/6653)) ([fadd4a7](https://github.com/vm0-ai/vm0/commit/fadd4a7f7bbf216513ae9f160682eb609abe5f23)), closes [#6370](https://github.com/vm0-ai/vm0/issues/6370)
* add pdforge firewall config ([#6656](https://github.com/vm0-ai/vm0/issues/6656)) ([a8b0cac](https://github.com/vm0-ai/vm0/commit/a8b0cac98c4700a9b6d95951442b01baf2ecf9a1)), closes [#6384](https://github.com/vm0-ai/vm0/issues/6384)
* add productlane firewall config ([#6661](https://github.com/vm0-ai/vm0/issues/6661)) ([11b4f84](https://github.com/vm0-ai/vm0/commit/11b4f84fe118f302eea0f0f1f0668cac3c4f5425)), closes [#6391](https://github.com/vm0-ai/vm0/issues/6391)
* **cli:** add zero slack message send command ([#6652](https://github.com/vm0-ai/vm0/issues/6652)) ([da77c47](https://github.com/vm0-ai/vm0/commit/da77c47885aba80bad5d15ca3710d7f65524f57e))


### Refactoring

* remove global notification preferences ([#6548](https://github.com/vm0-ai/vm0/issues/6548)) ([1d500cd](https://github.com/vm0-ai/vm0/commit/1d500cdf0d0571c8a92d22b5cd8fdf27f44c649e))

## [8.110.0](https://github.com/vm0-ai/vm0/compare/core-v8.109.0...core-v8.110.0) (2026-03-25)


### Features

* add cronlytic firewall config ([#6635](https://github.com/vm0-ai/vm0/issues/6635)) ([0933cea](https://github.com/vm0-ai/vm0/commit/0933cea2a3b98046f0cc5f063bda345c5c89a7dd))
* add explorium firewall config ([#6640](https://github.com/vm0-ai/vm0/issues/6640)) ([c076731](https://github.com/vm0-ai/vm0/commit/c0767317bd9cc0e030f80f877173658923f3bc8a))
* add pdfco firewall config ([#6644](https://github.com/vm0-ai/vm0/issues/6644)) ([484ebb4](https://github.com/vm0-ai/vm0/commit/484ebb4c1b4be739a1b21a05756eb2e3c899384d)), closes [#6383](https://github.com/vm0-ai/vm0/issues/6383)
* add pushinator firewall config ([#6627](https://github.com/vm0-ai/vm0/issues/6627)) ([0e22fce](https://github.com/vm0-ai/vm0/commit/0e22fceffc8387e50567484c1da87dbb3846da25))
* add revenuecat firewall config ([#6648](https://github.com/vm0-ai/vm0/issues/6648)) ([fa79a9b](https://github.com/vm0-ai/vm0/commit/fa79a9b65f61c6a2c7cdd96d80fbfb2ea5b3a16c)), closes [#6396](https://github.com/vm0-ai/vm0/issues/6396)
* add scrapeninja firewall config ([#6651](https://github.com/vm0-ai/vm0/issues/6651)) ([4c7c96c](https://github.com/vm0-ai/vm0/commit/4c7c96cd79c013a5de70fe1fbae99ef4bd35d6a6)), closes [#6401](https://github.com/vm0-ai/vm0/issues/6401)
* add similarweb firewall config ([#6641](https://github.com/vm0-ai/vm0/issues/6641)) ([efcc637](https://github.com/vm0-ai/vm0/commit/efcc6377a8019be166b79ead5350e6bee6f87f11)), closes [#6404](https://github.com/vm0-ai/vm0/issues/6404)
* add v0 firewall config ([#6623](https://github.com/vm0-ai/vm0/issues/6623)) ([7494cdd](https://github.com/vm0-ai/vm0/commit/7494cdd23ea1f92ee50af9b062ccb322fdd67921))


### Bug Fixes

* **core:** align agent-run:write capability meta label with actual route usage ([#6615](https://github.com/vm0-ai/vm0/issues/6615)) ([b651a19](https://github.com/vm0-ai/vm0/commit/b651a194670d895a8682480c146a1f965aa2ba54))
* validate uuid format in zero agent api path params ([#6629](https://github.com/vm0-ai/vm0/issues/6629)) ([cebaef4](https://github.com/vm0-ai/vm0/commit/cebaef4ddb7dddde3ba8e5113c6772aa2f134fa9))

## [8.109.0](https://github.com/vm0-ai/vm0/compare/core-v8.108.0...core-v8.109.0) (2026-03-25)


### Features

* add apify firewall config ([#6557](https://github.com/vm0-ai/vm0/issues/6557)) ([0227e98](https://github.com/vm0-ai/vm0/commit/0227e98cf780f7e1611a551f85540a7c871146d4))
* add brevo firewall config ([#6559](https://github.com/vm0-ai/vm0/issues/6559)) ([bcf0442](https://github.com/vm0-ai/vm0/commit/bcf044278287fbfb77a73f3d64114800fc6be345))
* add bright-data firewall config ([#6577](https://github.com/vm0-ai/vm0/issues/6577)) ([4711334](https://github.com/vm0-ai/vm0/commit/471133473beb67c88e97a20c6940150928748820)), closes [#6323](https://github.com/vm0-ai/vm0/issues/6323)
* add browserbase firewall config ([#6578](https://github.com/vm0-ai/vm0/issues/6578)) ([c7ea00d](https://github.com/vm0-ai/vm0/commit/c7ea00d2f4a4477cb69463a16fc812b2226407da)), closes [#6324](https://github.com/vm0-ai/vm0/issues/6324)
* add browserless firewall config ([#6581](https://github.com/vm0-ai/vm0/issues/6581)) ([e8a6706](https://github.com/vm0-ai/vm0/commit/e8a67066b6d8e3cf78f7c759371ecbef82908069)), closes [#6325](https://github.com/vm0-ai/vm0/issues/6325)
* add cal-com firewall config ([#6582](https://github.com/vm0-ai/vm0/issues/6582)) ([f3cefce](https://github.com/vm0-ai/vm0/commit/f3cefce73f2e69e44c792ab4b33ff37001c1542f)), closes [#6327](https://github.com/vm0-ai/vm0/issues/6327)
* add calendly firewall config ([#6583](https://github.com/vm0-ai/vm0/issues/6583)) ([b19b384](https://github.com/vm0-ai/vm0/commit/b19b38485c069c43b18fefe890e8a3e06229ff6a)), closes [#6328](https://github.com/vm0-ai/vm0/issues/6328)
* add canva firewall config ([#6594](https://github.com/vm0-ai/vm0/issues/6594)) ([919e9fc](https://github.com/vm0-ai/vm0/commit/919e9fc2b58d3d30a55b71d0bbfdf035eefb2443))
* add close firewall config ([#6545](https://github.com/vm0-ai/vm0/issues/6545)) ([aab02c4](https://github.com/vm0-ai/vm0/commit/aab02c4fdfb75be97b247f25752c09256a662e01))
* add customer-io firewall config ([#6584](https://github.com/vm0-ai/vm0/issues/6584)) ([764215b](https://github.com/vm0-ai/vm0/commit/764215b977bd83fa59629a1e75d7e3b579340d9b)), closes [#6336](https://github.com/vm0-ai/vm0/issues/6336)
* add deel firewall config ([#6596](https://github.com/vm0-ai/vm0/issues/6596)) ([cfb0791](https://github.com/vm0-ai/vm0/commit/cfb07918395a16790021d7b561be51f75ed1195a))
* add devto firewall config ([#6558](https://github.com/vm0-ai/vm0/issues/6558)) ([765b7a9](https://github.com/vm0-ai/vm0/commit/765b7a929f2186df5da2525d2a9e7e4b9d25a5b4))
* add dropbox firewall config ([#6586](https://github.com/vm0-ai/vm0/issues/6586)) ([d88125f](https://github.com/vm0-ai/vm0/commit/d88125f1ff7c0528bc3cc8f13ccc4f15dfd1848f)), closes [#6585](https://github.com/vm0-ai/vm0/issues/6585)
* add fireflies firewall config ([#6560](https://github.com/vm0-ai/vm0/issues/6560)) ([7f24432](https://github.com/vm0-ai/vm0/commit/7f24432919060346381bf72fd3a14d2f957b336f))
* add granola firewall config ([#6612](https://github.com/vm0-ai/vm0/issues/6612)) ([5be68de](https://github.com/vm0-ai/vm0/commit/5be68dedd596d82908c9b8ed10c5a81bb0db0ab6))
* add heygen firewall config ([#6568](https://github.com/vm0-ai/vm0/issues/6568)) ([c7bcf93](https://github.com/vm0-ai/vm0/commit/c7bcf933bff2fc53f34138cee26be7f38d4cabd4))
* add hugging-face firewall config ([#6562](https://github.com/vm0-ai/vm0/issues/6562)) ([8d04655](https://github.com/vm0-ai/vm0/commit/8d04655020de8d5c61cf1b66dacab176a1ec2dcf))
* add hume firewall config ([#6593](https://github.com/vm0-ai/vm0/issues/6593)) ([d4c892b](https://github.com/vm0-ai/vm0/commit/d4c892b0b4ce69cc4bebba436a75d29f0fe951d3)), closes [#6355](https://github.com/vm0-ai/vm0/issues/6355)
* add imgur firewall config ([#6590](https://github.com/vm0-ai/vm0/issues/6590)) ([fea8612](https://github.com/vm0-ai/vm0/commit/fea8612f6a763ee80370567efb1f1387143aaeaf)), closes [#6356](https://github.com/vm0-ai/vm0/issues/6356)
* add instantly firewall config ([#6601](https://github.com/vm0-ai/vm0/issues/6601)) ([664dcb4](https://github.com/vm0-ai/vm0/commit/664dcb47f31a04aee71fa6f2b36f5f7247a4b4f1))
* add intercom firewall config ([#6555](https://github.com/vm0-ai/vm0/issues/6555)) ([90d48a2](https://github.com/vm0-ai/vm0/commit/90d48a280002645cdac93d42be75539be42a15de))
* add jotform firewall config ([#6591](https://github.com/vm0-ai/vm0/issues/6591)) ([9c2ca1e](https://github.com/vm0-ai/vm0/commit/9c2ca1eda3975b1cb84a8ded37f10c795ce6d707)), closes [#6363](https://github.com/vm0-ai/vm0/issues/6363)
* add lark firewall config ([#6597](https://github.com/vm0-ai/vm0/issues/6597)) ([2a6a7be](https://github.com/vm0-ai/vm0/commit/2a6a7be0e53570171aa02c9fc35e6739f30fe3d1))
* add line firewall config ([#6616](https://github.com/vm0-ai/vm0/issues/6616)) ([b5ae39e](https://github.com/vm0-ai/vm0/commit/b5ae39e70d4a3f406e36ef3c50916309c074d7dc))
* add loops firewall config ([#6564](https://github.com/vm0-ai/vm0/issues/6564)) ([d1e6658](https://github.com/vm0-ai/vm0/commit/d1e66589c0089776256b013a57b61dc4330d1033))
* add mercury firewall config ([#6604](https://github.com/vm0-ai/vm0/issues/6604)) ([cea918e](https://github.com/vm0-ai/vm0/commit/cea918e236bd276a2f5964a8abe3ae4727740fda))
* add minimax firewall config ([#6592](https://github.com/vm0-ai/vm0/issues/6592)) ([08700a1](https://github.com/vm0-ai/vm0/commit/08700a17c4c5e151a8065b7e99739f381f7fa5ff)), closes [#6375](https://github.com/vm0-ai/vm0/issues/6375)
* add plausible firewall config ([#6566](https://github.com/vm0-ai/vm0/issues/6566)) ([1f8e884](https://github.com/vm0-ai/vm0/commit/1f8e884fe94850165da2041febbf8985e0f081f5))
* add qiita firewall config ([#6598](https://github.com/vm0-ai/vm0/issues/6598)) ([0a35b06](https://github.com/vm0-ai/vm0/commit/0a35b06687cbc8973444978a0ca9cb64ce7f12a2))
* add reddit firewall config ([#6587](https://github.com/vm0-ai/vm0/issues/6587)) ([6d55c8c](https://github.com/vm0-ai/vm0/commit/6d55c8c711f85adf46b8170cdd34fc47353919c3)), closes [#6395](https://github.com/vm0-ai/vm0/issues/6395)
* add runway firewall config ([#6563](https://github.com/vm0-ai/vm0/issues/6563)) ([fe230f9](https://github.com/vm0-ai/vm0/commit/fe230f925c4084d2d61b7aaf0a2b1e91fec91471))
* add shortio firewall config ([#6567](https://github.com/vm0-ai/vm0/issues/6567)) ([b2688e2](https://github.com/vm0-ai/vm0/commit/b2688e27f24501ae684189594e9c2b9c92433556))
* add strava firewall config ([#6588](https://github.com/vm0-ai/vm0/issues/6588)) ([05acfa6](https://github.com/vm0-ai/vm0/commit/05acfa660a930c9581371a5bc30eddca920e729a)), closes [#6406](https://github.com/vm0-ai/vm0/issues/6406)
* add supadata firewall config ([#6602](https://github.com/vm0-ai/vm0/issues/6602)) ([0903fb9](https://github.com/vm0-ai/vm0/commit/0903fb96ceed4ea3a6bb134b93733563ce6d6191))
* add tldv firewall config ([#6603](https://github.com/vm0-ai/vm0/issues/6603)) ([f65963a](https://github.com/vm0-ai/vm0/commit/f65963a4ff6b116357a9a422d4e59cc157cce1eb))
* add webflow firewall config ([#6589](https://github.com/vm0-ai/vm0/issues/6589)) ([ab43e84](https://github.com/vm0-ai/vm0/commit/ab43e84e852fd5fd64ec6164f7e2c0af9aeaf1a3)), closes [#6415](https://github.com/vm0-ai/vm0/issues/6415)
* add wix firewall config ([#6599](https://github.com/vm0-ai/vm0/issues/6599)) ([b744f09](https://github.com/vm0-ai/vm0/commit/b744f09355d48ba6af6387572669ca40964273d9))
* add xero firewall config ([#6595](https://github.com/vm0-ai/vm0/issues/6595)) ([02e7b19](https://github.com/vm0-ai/vm0/commit/02e7b194fe3a174ecbe71f49185476f4e54ca759))


### Bug Fixes

* align firewall secret names with connector env var names ([#6554](https://github.com/vm0-ai/vm0/issues/6554)) ([0e47a77](https://github.com/vm0-ai/vm0/commit/0e47a77f039cc4c3e82908450d942c1227e7b50f))
* **core:** correct stale cli hint references in run error guidance ([#6569](https://github.com/vm0-ai/vm0/issues/6569)) ([#6575](https://github.com/vm0-ai/vm0/issues/6575)) ([4fd95eb](https://github.com/vm0-ai/vm0/commit/4fd95eb648315bdb97854c3de605cb0951bf1660))
* revert x connector env var name from x_token to x_access_token ([#6611](https://github.com/vm0-ai/vm0/issues/6611)) ([0710a09](https://github.com/vm0-ai/vm0/commit/0710a0981886dd226bf2a854c483c0534fd3ece6)), closes [#6600](https://github.com/vm0-ai/vm0/issues/6600)
* **web:** harden zero token validation and update stale capability jsdoc ([#6580](https://github.com/vm0-ai/vm0/issues/6580)) ([4f38903](https://github.com/vm0-ai/vm0/commit/4f3890374ba0c20275108cd1d26623013452c431)), closes [#6565](https://github.com/vm0-ai/vm0/issues/6565)


### Refactoring

* remove experimental_capabilities and make vm0_token injection unconditional ([#6573](https://github.com/vm0-ai/vm0/issues/6573)) ([#6579](https://github.com/vm0-ai/vm0/issues/6579)) ([1fb7df0](https://github.com/vm0-ai/vm0/commit/1fb7df0201d70223d486c91b536cad93a78c23a3))

## [8.108.0](https://github.com/vm0-ai/vm0/compare/core-v8.107.0...core-v8.108.0) (2026-03-24)


### Features

* add brave-search firewall config ([#6530](https://github.com/vm0-ai/vm0/issues/6530)) ([4de222c](https://github.com/vm0-ai/vm0/commit/4de222c606582003033e6443816488cd9430ea59))
* add clickup firewall config ([#6544](https://github.com/vm0-ai/vm0/issues/6544)) ([42176ee](https://github.com/vm0-ai/vm0/commit/42176ee72e18c1f97ea891e42806fb1cdee0167e))
* add fal firewall config ([#6539](https://github.com/vm0-ai/vm0/issues/6539)) ([08ffd95](https://github.com/vm0-ai/vm0/commit/08ffd953522aa43e7992cb074ba6434a8c211104))
* add neon firewall config ([#6535](https://github.com/vm0-ai/vm0/issues/6535)) ([d913266](https://github.com/vm0-ai/vm0/commit/d91326620b79ffed981c3804650ec3ab8db9c726))
* add perplexity firewall config ([#6528](https://github.com/vm0-ai/vm0/issues/6528)) ([df5d0aa](https://github.com/vm0-ai/vm0/commit/df5d0aab2a0cdb87a56b2a946c3edf1dc1d80ef6))
* add serpapi firewall config ([#6537](https://github.com/vm0-ai/vm0/issues/6537)) ([fd48c2d](https://github.com/vm0-ai/vm0/commit/fd48c2d79269efeadab717c92f1a203e4314892d))
* add tavily firewall config ([#6532](https://github.com/vm0-ai/vm0/issues/6532)) ([d34552d](https://github.com/vm0-ai/vm0/commit/d34552d7406518e7072b096232c0da781e43d7b3))


### Bug Fixes

* add upload and resumable upload base urls for gmail and google-drive ([#6524](https://github.com/vm0-ai/vm0/issues/6524)) ([f0273a5](https://github.com/vm0-ai/vm0/commit/f0273a5ba1671b209b6027a29d9daf01a4073518))

## [8.107.0](https://github.com/vm0-ai/vm0/compare/core-v8.106.0...core-v8.107.0) (2026-03-24)


### Features

* add supabase firewall config ([#6517](https://github.com/vm0-ai/vm0/issues/6517)) ([ed2dc84](https://github.com/vm0-ai/vm0/commit/ed2dc8449b0c3547051ce153c7fce684dbbf6306))


### Bug Fixes

* correct firewall placeholder formats for monday, axiom, posthog ([#6522](https://github.com/vm0-ai/vm0/issues/6522)) ([9dca1e6](https://github.com/vm0-ai/vm0/commit/9dca1e66c72c8fc0f434e14b12ae83ece294216d))


### Refactoring

* unify agent identity fields across all zero api endpoints ([#6302](https://github.com/vm0-ai/vm0/issues/6302)) ([83a0e5d](https://github.com/vm0-ai/vm0/commit/83a0e5d5b5981b709b1dd8e8e318946b6330d2c7))

## [8.106.0](https://github.com/vm0-ai/vm0/compare/core-v8.105.0...core-v8.106.0) (2026-03-24)


### Features

* add cloudflare firewall config ([#6498](https://github.com/vm0-ai/vm0/issues/6498)) ([e1d8580](https://github.com/vm0-ai/vm0/commit/e1d858086f3326f77e742b57cb858a46b0b1c21a)), closes [#6333](https://github.com/vm0-ai/vm0/issues/6333)
* add deepseek firewall config ([#6507](https://github.com/vm0-ai/vm0/issues/6507)) ([500aae1](https://github.com/vm0-ai/vm0/commit/500aae19be402307cc2585953713be1723e6d63b)), closes [#6338](https://github.com/vm0-ai/vm0/issues/6338)
* add hubspot firewall config ([#6493](https://github.com/vm0-ai/vm0/issues/6493)) ([d93bd6b](https://github.com/vm0-ai/vm0/commit/d93bd6b77a49b36d4f1ce04bec4f7a2d15798287)), closes [#6354](https://github.com/vm0-ai/vm0/issues/6354)
* add monday firewall config ([#6501](https://github.com/vm0-ai/vm0/issues/6501)) ([b2616b8](https://github.com/vm0-ai/vm0/commit/b2616b8f077120b751fab20effc92185a2a827e8)), closes [#6377](https://github.com/vm0-ai/vm0/issues/6377)
* add posthog firewall config ([#6506](https://github.com/vm0-ai/vm0/issues/6506)) ([a05515f](https://github.com/vm0-ai/vm0/commit/a05515f3eb42458197ecdff5ff62b0a871245894)), closes [#6389](https://github.com/vm0-ai/vm0/issues/6389)
* add resend firewall config ([#6495](https://github.com/vm0-ai/vm0/issues/6495)) ([719af5e](https://github.com/vm0-ai/vm0/commit/719af5e734641315030378ca234b943c18efcf47))
* add stripe firewall config ([#6482](https://github.com/vm0-ai/vm0/issues/6482)) ([c9a734f](https://github.com/vm0-ai/vm0/commit/c9a734fab05bcd4c427884211f938f2210074e39))
* add todoist firewall config ([#6504](https://github.com/vm0-ai/vm0/issues/6504)) ([bd31d3e](https://github.com/vm0-ai/vm0/commit/bd31d3ed61877462635077de39cf0bdb751124d8)), closes [#6412](https://github.com/vm0-ai/vm0/issues/6412)
* **core:** add zero capabilities constants for zero-layer capability system ([#6492](https://github.com/vm0-ai/vm0/issues/6492)) ([bed3414](https://github.com/vm0-ai/vm0/commit/bed3414badf03440b9d990777d4f73dd38b7f08c))


### Refactoring

* **web:** remove capability checks from infra routes ([#6496](https://github.com/vm0-ai/vm0/issues/6496)) ([af72f21](https://github.com/vm0-ai/vm0/commit/af72f21c901b702689040e308cb3aa177c77f137))

## [8.105.0](https://github.com/vm0-ai/vm0/compare/core-v8.104.0...core-v8.105.0) (2026-03-24)


### Features

* add elevenlabs firewall config ([#6467](https://github.com/vm0-ai/vm0/issues/6467)) ([0ef2086](https://github.com/vm0-ai/vm0/commit/0ef20866fbd67d30985b2a5ea213fd1004cbc1c0))
* add firewall config for asana connector ([#6453](https://github.com/vm0-ai/vm0/issues/6453)) ([ab8a1bc](https://github.com/vm0-ai/vm0/commit/ab8a1bcb0c2d72b999f7f6066ae2ebc48024f083)), closes [#6319](https://github.com/vm0-ai/vm0/issues/6319)
* add firewall config for axiom connector ([#6460](https://github.com/vm0-ai/vm0/issues/6460)) ([802c9ef](https://github.com/vm0-ai/vm0/commit/802c9ef8b56773f6c40a1fb31dfed8f6f919f6a9)), closes [#6320](https://github.com/vm0-ai/vm0/issues/6320)
* add firewall config for discord connector ([#6458](https://github.com/vm0-ai/vm0/issues/6458)) ([00ba3a1](https://github.com/vm0-ai/vm0/commit/00ba3a17a3e91171fd2e9eeba44f7e28d0f6e506)), closes [#6341](https://github.com/vm0-ai/vm0/issues/6341)
* add firewall config for linear connector ([#6448](https://github.com/vm0-ai/vm0/issues/6448)) ([823f8a0](https://github.com/vm0-ai/vm0/commit/823f8a0c9daa8af14bb0ff0049ffb1a12b902968))
* add firewall config for youtube connector ([#6464](https://github.com/vm0-ai/vm0/issues/6464)) ([fa266ff](https://github.com/vm0-ai/vm0/commit/fa266ff73ceb35b1ac7f537cbe4fd8bb3c91e267)), closes [#6420](https://github.com/vm0-ai/vm0/issues/6420)
* add firewall config for zapier connector ([#6451](https://github.com/vm0-ai/vm0/issues/6451)) ([c02ea77](https://github.com/vm0-ai/vm0/commit/c02ea777aff14b0da9c8472077c5b960b63821cf)), closes [#6421](https://github.com/vm0-ai/vm0/issues/6421)
* add openai firewall config ([#6479](https://github.com/vm0-ai/vm0/issues/6479)) ([8c60546](https://github.com/vm0-ai/vm0/commit/8c605466323f5bf3d4b404dad1c88c745a60581c)), closes [#6379](https://github.com/vm0-ai/vm0/issues/6379)
* add slack channel selection for schedule notifications ([#6156](https://github.com/vm0-ai/vm0/issues/6156)) ([059f723](https://github.com/vm0-ai/vm0/commit/059f72309f67fe99bb1259ded54c56c2da33df2d))
* add x (twitter) firewall config ([#6474](https://github.com/vm0-ai/vm0/issues/6474)) ([d6cf277](https://github.com/vm0-ai/vm0/commit/d6cf2770a3f5418326c0fd6081b08fbb15de1dc3))

## [8.104.0](https://github.com/vm0-ai/vm0/compare/core-v8.103.0...core-v8.104.0) (2026-03-24)


### Features

* add firewall config for airtable connector ([#6447](https://github.com/vm0-ai/vm0/issues/6447)) ([623ce21](https://github.com/vm0-ai/vm0/commit/623ce216937ac92fd0bc588e2ef2e8962f9efed4)), closes [#6318](https://github.com/vm0-ai/vm0/issues/6318)
* add firewall config for zapsign connector ([#6444](https://github.com/vm0-ai/vm0/issues/6444)) ([5779f7c](https://github.com/vm0-ai/vm0/commit/5779f7cd6c8d5518f918bc0de9c42f164f5a2e1e)), closes [#6422](https://github.com/vm0-ai/vm0/issues/6422)

## [8.103.0](https://github.com/vm0-ai/vm0/compare/core-v8.102.0...core-v8.103.0) (2026-03-24)


### Features

* add firewall config for agentmail connector ([#6430](https://github.com/vm0-ai/vm0/issues/6430)) ([0909453](https://github.com/vm0-ai/vm0/commit/0909453a790adef33343f534a25a0a341756869e)), closes [#6316](https://github.com/vm0-ai/vm0/issues/6316)
* add firewall config for zeptomail connector ([#6436](https://github.com/vm0-ai/vm0/issues/6436)) ([a4c8553](https://github.com/vm0-ai/vm0/commit/a4c855325740fd962b883954135add341fd3e79b)), closes [#6424](https://github.com/vm0-ai/vm0/issues/6424)


### Refactoring

* **db:** rename zeroAgentId to agentId across codebase ([#6272](https://github.com/vm0-ai/vm0/issues/6272)) ([4d3b01d](https://github.com/vm0-ai/vm0/commit/4d3b01de976b2a200117f3b0deed8bb841f24a62))

## [8.102.0](https://github.com/vm0-ai/vm0/compare/core-v8.101.0...core-v8.102.0) (2026-03-24)


### Features

* apply firewall policies when running zero agents ([#6288](https://github.com/vm0-ai/vm0/issues/6288)) ([f7a3f59](https://github.com/vm0-ai/vm0/commit/f7a3f594a5cf5a0eb8ace683da643d0e7276c4ab))

## [8.101.0](https://github.com/vm0-ai/vm0/compare/core-v8.100.0...core-v8.101.0) (2026-03-24)


### Features

* add zero connector contracts for sessions, computer, and get-by-type ([#6286](https://github.com/vm0-ai/vm0/issues/6286)) ([ce04430](https://github.com/vm0-ai/vm0/commit/ce044303cb2c3ba9bc1d6b8b03d10d0815a750de))


### Refactoring

* migrate /api/agent/integrations/slack/message to /api/zero/integrations/slack/message ([#6279](https://github.com/vm0-ai/vm0/issues/6279)) ([e2c50dd](https://github.com/vm0-ai/vm0/commit/e2c50dde55ddb649a0cfbe661829955a40740955)), closes [#6276](https://github.com/vm0-ai/vm0/issues/6276)

## [8.100.0](https://github.com/vm0-ai/vm0/compare/core-v8.99.0...core-v8.100.0) (2026-03-24)


### Features

* **platform:** firewall permissions drawer with persistent policies ([#5467](https://github.com/vm0-ai/vm0/issues/5467)) ([829485f](https://github.com/vm0-ai/vm0/commit/829485f8222f732217e68daae10fe0d56567cc81))
* remove feature switches from all google connectors for general availability ([#6253](https://github.com/vm0-ai/vm0/issues/6253)) ([666766c](https://github.com/vm0-ai/vm0/commit/666766cd2360f0a6ff84e6c39fb179ac2194496d))


### Bug Fixes

* accept compose id as alternative to zero agent id in schedule api ([#6265](https://github.com/vm0-ai/vm0/issues/6265)) ([e3061eb](https://github.com/vm0-ai/vm0/commit/e3061eb1a2b274040e337d5b5eb95b2d2de81c85))


### Refactoring

* clean up old agent schedule routes, cli commands, and compose-id column ([#6240](https://github.com/vm0-ai/vm0/issues/6240)) ([a77c622](https://github.com/vm0-ai/vm0/commit/a77c622ae11dde9f32d7a1ff0dea54f202f8f735))

## [8.99.0](https://github.com/vm0-ai/vm0/compare/core-v8.98.1...core-v8.99.0) (2026-03-23)


### Features

* bundle vercel firewall into @vm0/core ([#6207](https://github.com/vm0-ai/vm0/issues/6207)) ([b79bda5](https://github.com/vm0-ai/vm0/commit/b79bda56eb9acd426ab94241296856181fe5523a))
* switch zero schedule contracts to use zero agent id ([#6172](https://github.com/vm0-ai/vm0/issues/6172)) ([9b74977](https://github.com/vm0-ai/vm0/commit/9b749779d4c79795d8c982fb684fbc5ab1dbe624))

## [8.98.1](https://github.com/vm0-ai/vm0/compare/core-v8.98.0...core-v8.98.1) (2026-03-23)


### Refactoring

* separate connectors from seed skills in zero agent API ([#6204](https://github.com/vm0-ai/vm0/issues/6204)) ([c7fd608](https://github.com/vm0-ai/vm0/commit/c7fd608cc73b9ae95725bc4828440b38d700f67c))

## [8.98.0](https://github.com/vm0-ai/vm0/compare/core-v8.97.0...core-v8.98.0) (2026-03-23)


### Features

* **api:** add get and delete endpoints for zero secrets and variables ([#6144](https://github.com/vm0-ai/vm0/issues/6144)) ([5b41bac](https://github.com/vm0-ai/vm0/commit/5b41bac8297c8f924261b53dd58a3ca40cd9a749)), closes [#6138](https://github.com/vm0-ai/vm0/issues/6138)


### CI

* upgrade deploy-web job to ubuntu-8core runner ([#6122](https://github.com/vm0-ai/vm0/issues/6122)) ([eba7167](https://github.com/vm0-ai/vm0/commit/eba7167567cbce76db7b0878d863e89784fe3191))

## [8.97.0](https://github.com/vm0-ai/vm0/compare/core-v8.96.0...core-v8.97.0) (2026-03-23)


### Features

* **api:** add zero org list endpoint ([#6150](https://github.com/vm0-ai/vm0/issues/6150)) ([98b39e9](https://github.com/vm0-ai/vm0/commit/98b39e96779d0d016aaa02ee0ff2cd4a68604f6f)), closes [#6139](https://github.com/vm0-ai/vm0/issues/6139)
* bundle notion firewall into @vm0/core ([#6140](https://github.com/vm0-ai/vm0/issues/6140)) ([253778d](https://github.com/vm0-ai/vm0/commit/253778d4b70acb3e23952ac89f4b65482cfd247e))


### Refactoring

* migrate remaining non-zero api calls to /api/zero/ and add lint rule ([#6116](https://github.com/vm0-ai/vm0/issues/6116)) ([853e76a](https://github.com/vm0-ai/vm0/commit/853e76ac623682e91e31b5a9e87338fb3875cc0c))


## [8.96.0](https://github.com/vm0-ai/vm0/compare/core-v8.95.0...core-v8.96.0) (2026-03-23)


### Features

* add description field to schedule with auto-generation fallback ([#6113](https://github.com/vm0-ai/vm0/issues/6113)) ([699c2ac](https://github.com/vm0-ai/vm0/commit/699c2acc587f3a118c49d3c2943090c1c923eab7))
* bundle confluence firewall into @vm0/core ([#6110](https://github.com/vm0-ai/vm0/issues/6110)) ([3bc2deb](https://github.com/vm0-ai/vm0/commit/3bc2deba9537282a6dca4d63af58f84edb3541dc))
* bundle jira firewall into @vm0/core ([#6128](https://github.com/vm0-ai/vm0/issues/6128)) ([fb111bb](https://github.com/vm0-ai/vm0/commit/fb111bb57a7765629156586c31f14b740024fc59))
* **platform:** zero chat ux improvements ([#6067](https://github.com/vm0-ai/vm0/issues/6067)) ([8f1b188](https://github.com/vm0-ai/vm0/commit/8f1b188ffb795440858dc16b6f45a23d4ae55c40))


### Bug Fixes

* rename reserved "all" permission to "unrestricted" in model provider firewalls ([#6114](https://github.com/vm0-ai/vm0/issues/6114)) ([64f294b](https://github.com/vm0-ai/vm0/commit/64f294b70cd4bd194662e5a821ce26b327b57a12))

## [8.95.0](https://github.com/vm0-ai/vm0/compare/core-v8.94.0...core-v8.95.0) (2026-03-23)


### Features

* add trigger source filter to activity page ([#6091](https://github.com/vm0-ai/vm0/issues/6091)) ([89013bb](https://github.com/vm0-ai/vm0/commit/89013bb68137e74f355f7f6330cc17c394990c26))


### Refactoring

* enforce no-self-api-call eslint rule globally ([#6054](https://github.com/vm0-ai/vm0/issues/6054)) ([a9131c0](https://github.com/vm0-ai/vm0/commit/a9131c083971c66ec2e2193cbf7fe015742c44a2))

## [8.94.0](https://github.com/vm0-ai/vm0/compare/core-v8.93.0...core-v8.94.0) (2026-03-23)


### Features

* add connector search endpoint for connector discovery ([#6065](https://github.com/vm0-ai/vm0/issues/6065)) ([54cf245](https://github.com/vm0-ai/vm0/commit/54cf245a0fc4d768ded13aadb30b0437c2e79700))
* auto-generate chat thread titles via lightweight model ([#6063](https://github.com/vm0-ai/vm0/issues/6063)) ([86f3bfb](https://github.com/vm0-ai/vm0/commit/86f3bfb82258ebe9cc8740e58755e03bf6d6eebb))
* bundle google firewalls into @vm0/core ([#6097](https://github.com/vm0-ai/vm0/issues/6097)) ([cd1dfd5](https://github.com/vm0-ai/vm0/commit/cd1dfd50ca0b69a352940747ecd45ada282a4e68))

## [8.93.0](https://github.com/vm0-ai/vm0/compare/core-v8.92.0...core-v8.93.0) (2026-03-23)


### Features

* add usage page showing per-member token consumption in billing period ([#6019](https://github.com/vm0-ai/vm0/issues/6019)) ([b88b6b3](https://github.com/vm0-ai/vm0/commit/b88b6b33276c7551203f6ef91318439fb94cfcb5))
* bundle github firewall config into @vm0/core ([#6034](https://github.com/vm0-ai/vm0/issues/6034)) ([60116c9](https://github.com/vm0-ai/vm0/commit/60116c99afc538a3cf63776db90148740aa69711))
* bundle slack firewall config into @vm0/core ([#6052](https://github.com/vm0-ai/vm0/issues/6052)) ([9251638](https://github.com/vm0-ai/vm0/commit/92516386a782340e85aa18d6054cb1fa04452944))
* create zero-run-service to unify all zero trigger paths ([#6028](https://github.com/vm0-ai/vm0/issues/6028)) ([97f1854](https://github.com/vm0-ai/vm0/commit/97f1854c2b3458642022cb6430cf33b4db953b07))


### Refactoring

* remove non-anthropic vm0 model providers ([#6066](https://github.com/vm0-ai/vm0/issues/6066)) ([04e13fc](https://github.com/vm0-ai/vm0/commit/04e13fc8386361690f72f520d0810aeb0302c733))
* remove vm0 model provider feature switch and auto-init during onboarding ([#6042](https://github.com/vm0-ai/vm0/issues/6042)) ([37dfd70](https://github.com/vm0-ai/vm0/commit/37dfd707b1c92def0237641293ee782843fc8bd8)), closes [#6033](https://github.com/vm0-ai/vm0/issues/6033)
* rename organization tier 'max' to 'team' ([#6043](https://github.com/vm0-ai/vm0/issues/6043)) ([9727f5a](https://github.com/vm0-ai/vm0/commit/9727f5aee40559e7a2cc65db91c10c7f96e22556))

## [8.92.0](https://github.com/vm0-ai/vm0/compare/core-v8.91.0...core-v8.92.0) (2026-03-23)


### Features

* **platform:** add org management dialog with billing, members, and invoices tabs ([#5605](https://github.com/vm0-ai/vm0/issues/5605)) ([a7b3e28](https://github.com/vm0-ai/vm0/commit/a7b3e28c9bd1dbc61d79ee0d8d1155faea14915c))


### Bug Fixes

* return chat message summaries on page refresh ([#6003](https://github.com/vm0-ai/vm0/issues/6003)) ([51aa74f](https://github.com/vm0-ai/vm0/commit/51aa74f9e4b6d0ac7bf44b8776064b78a22ce49b))


### Refactoring

* add zero model-providers update-model endpoint and cleanup orphans ([#5759](https://github.com/vm0-ai/vm0/issues/5759)) ([298a384](https://github.com/vm0-ai/vm0/commit/298a384ad2c95de4af1a685875ebf25a552e64b3))

## [8.91.0](https://github.com/vm0-ai/vm0/compare/core-v8.90.0...core-v8.91.0) (2026-03-22)


### Features

* add integration-slack:write capability and proxy api endpoint ([#5970](https://github.com/vm0-ai/vm0/issues/5970)) ([afafbfc](https://github.com/vm0-ai/vm0/commit/afafbfc74e3f82ec9c80170869d0594713bf0385))
* add pre-flight credit check for vm0 model provider runs ([#5917](https://github.com/vm0-ai/vm0/issues/5917)) ([3bc42e8](https://github.com/vm0-ai/vm0/commit/3bc42e8662e8b7f54aab394401444fb7e6d74794))
* structured error codes for pre-run checks with client-side guidance ([#5936](https://github.com/vm0-ai/vm0/issues/5936)) ([c6c0dda](https://github.com/vm0-ai/vm0/commit/c6c0ddaebfc7b0b2fc188a537e16d45fa7a65c02))


### Refactoring

* migrate remaining agent api routes to ts-rest contracts ([#5971](https://github.com/vm0-ai/vm0/issues/5971)) ([0dabe60](https://github.com/vm0-ai/vm0/commit/0dabe60a38e3d8bb96326ab701a272a1a3ac2d6c))

## [8.90.0](https://github.com/vm0-ai/vm0/compare/core-v8.89.0...core-v8.90.0) (2026-03-20)


### Features

* enable pricing feature switch for staff users ([#5784](https://github.com/vm0-ai/vm0/issues/5784)) ([1e9cd9e](https://github.com/vm0-ai/vm0/commit/1e9cd9ede3573b2536e405f759023b78ca03f901))

## [8.89.0](https://github.com/vm0-ai/vm0/compare/core-v8.88.0...core-v8.89.0) (2026-03-20)


### Features

* support --settings flag for vm0 run ([#5663](https://github.com/vm0-ai/vm0/issues/5663)) ([#5753](https://github.com/vm0-ai/vm0/issues/5753)) ([d0aad87](https://github.com/vm0-ai/vm0/commit/d0aad87539c31ae4664d41b1cca46b556b3de66e))
* support --tools cli parameter across full pipeline ([#5752](https://github.com/vm0-ai/vm0/issues/5752)) ([b0cf364](https://github.com/vm0-ai/vm0/commit/b0cf364a8598dcd36ed1a6ffffdb8c1e03d1841c))


### Refactoring

* separate auth error from firewall action in network logs ([#5756](https://github.com/vm0-ai/vm0/issues/5756)) ([7b56aed](https://github.com/vm0-ai/vm0/commit/7b56aedb93ba323a4076af6ca19fb43a520aa6e1)), closes [#5754](https://github.com/vm0-ai/vm0/issues/5754)

## [8.88.0](https://github.com/vm0-ai/vm0/compare/core-v8.87.0...core-v8.88.0) (2026-03-20)


### Features

* add firewall fields to network logs and improve action handling ([#5745](https://github.com/vm0-ai/vm0/issues/5745)) ([ff2d271](https://github.com/vm0-ai/vm0/commit/ff2d271d7040f6367dd19a7f0e6f21fdd35a19c1))


### Refactoring

* api layer separation phase 5 — application-layer endpoint migration ([#5721](https://github.com/vm0-ai/vm0/issues/5721)) ([3ec2080](https://github.com/vm0-ai/vm0/commit/3ec2080b722dc02d1dc07caeabbd780b4f87c93f))

## [8.87.0](https://github.com/vm0-ai/vm0/compare/core-v8.86.0...core-v8.87.0) (2026-03-20)


### Features

* add brevo api-token connector ([#5734](https://github.com/vm0-ai/vm0/issues/5734)) ([dd1cb42](https://github.com/vm0-ai/vm0/commit/dd1cb4262e948fad5a585ea474f9583d59800499)), closes [#5712](https://github.com/vm0-ai/vm0/issues/5712)
* add cal-com api-token connector ([#5729](https://github.com/vm0-ai/vm0/issues/5729)) ([9a8165a](https://github.com/vm0-ai/vm0/commit/9a8165ad65920f19271769f9ae06f4f8d66b335c)), closes [#5713](https://github.com/vm0-ai/vm0/issues/5713)
* add loops api-token connector ([#5744](https://github.com/vm0-ai/vm0/issues/5744)) ([62895ea](https://github.com/vm0-ai/vm0/commit/62895eaa443aa23910181d15255dff2a3c2ea6d9)), closes [#5717](https://github.com/vm0-ai/vm0/issues/5717)
* add salesforce api-token connector ([#5735](https://github.com/vm0-ai/vm0/issues/5735)) ([2b5866f](https://github.com/vm0-ai/vm0/commit/2b5866f1e43d29fa966edddf6eabb90c2e66d5ee))
* improve v0 connector description and auth setup instructions ([#5742](https://github.com/vm0-ai/vm0/issues/5742)) ([1a0696e](https://github.com/vm0-ai/vm0/commit/1a0696ebec1dd75369ceb412482839421e43cea7)), closes [#5741](https://github.com/vm0-ai/vm0/issues/5741)

## [8.86.0](https://github.com/vm0-ai/vm0/compare/core-v8.85.0...core-v8.86.0) (2026-03-20)


### Features

* add calendly api-token connector ([#5727](https://github.com/vm0-ai/vm0/issues/5727)) ([b11325d](https://github.com/vm0-ai/vm0/commit/b11325d7696d67f823b2b5c48509b674eab017df)), closes [#5714](https://github.com/vm0-ai/vm0/issues/5714)
* add cloudinary api-token connector ([#5724](https://github.com/vm0-ai/vm0/issues/5724)) ([d1734d1](https://github.com/vm0-ai/vm0/commit/d1734d19408bc5e3c5eddfd9b44e2bfbff8b354e))
* add customer-io api-token connector ([#5730](https://github.com/vm0-ai/vm0/issues/5730)) ([04e85a7](https://github.com/vm0-ai/vm0/commit/04e85a7d01da9472a9f4f11e742fa5a0db10a9e7))
* add v0 api-token connector ([#5725](https://github.com/vm0-ai/vm0/issues/5725)) ([ce9481f](https://github.com/vm0-ai/vm0/commit/ce9481fd0fcfdd3e089c36773572ef680c07384b)), closes [#5710](https://github.com/vm0-ai/vm0/issues/5710)


### Refactoring

* api layer separation phase 3 — core domain proxies ([#5694](https://github.com/vm0-ai/vm0/issues/5694)) ([9e94027](https://github.com/vm0-ai/vm0/commit/9e940274deab747aa8bf72de1c55a5c918f25e12))
* unify inconsistent api paths for model-providers, user-preferences, secrets ([#5689](https://github.com/vm0-ai/vm0/issues/5689)) ([cb986be](https://github.com/vm0-ai/vm0/commit/cb986beb3a9d103f51c967cb200b85c50507c0ca))

## [8.85.0](https://github.com/vm0-ai/vm0/compare/core-v8.84.0...core-v8.85.0) (2026-03-20)


### Features

* add files:write scope to Slack connector ([#5666](https://github.com/vm0-ai/vm0/issues/5666)) ([32adabf](https://github.com/vm0-ai/vm0/commit/32adabffe9fc967c7e052e3b64940d9292e5191f))
* add trigger_source column to agent_runs for fine-grained run origin tracking ([#5602](https://github.com/vm0-ai/vm0/issues/5602)) ([55fd4bf](https://github.com/vm0-ai/vm0/commit/55fd4bf4209ff92ca7ad8142e07dce7a91b67a4e))


### Bug Fixes

* **platform:** show error in chat for timeout and cancelled runs ([#5627](https://github.com/vm0-ai/vm0/issues/5627)) ([87b7a07](https://github.com/vm0-ai/vm0/commit/87b7a0738411190691bb2bc365e15ef09b730f58))


### Refactoring

* api layer separation phase 2 — simple proxy domains (connectors, org) ([#5686](https://github.com/vm0-ai/vm0/issues/5686)) ([8534f59](https://github.com/vm0-ai/vm0/commit/8534f5957817e3576845971c1a536c2a117457ab))

## [8.84.0](https://github.com/vm0-ai/vm0/compare/core-v8.83.0...core-v8.84.0) (2026-03-19)


### Features

* add disallowed_tools to vm0.yaml schema and server pipeline ([#5576](https://github.com/vm0-ai/vm0/issues/5576)) ([6ac49d7](https://github.com/vm0-ai/vm0/commit/6ac49d7434b456e01df4d3fa6bf918923b07b2f5))
* add email-based feature switch targeting ([#5588](https://github.com/vm0-ai/vm0/issues/5588)) ([096c5e4](https://github.com/vm0-ai/vm0/commit/096c5e4c8452b01f901d21c3e94b440bee432be4))
* add storage version lineage table for artifact/memory parent tracking ([#5501](https://github.com/vm0-ai/vm0/issues/5501)) ([c2b3115](https://github.com/vm0-ai/vm0/commit/c2b311506f65889215730b27a4ad0d244c651747))
* add zero agents rest api and remove compose jobs ([#5594](https://github.com/vm0-ai/vm0/issues/5594)) ([8e428bb](https://github.com/vm0-ai/vm0/commit/8e428bb40c663b50bb481928f708e004601ee1af))
* **connectors:** add bitrix, brave-search, cronlytic connectors ([#5528](https://github.com/vm0-ai/vm0/issues/5528)) ([21821cd](https://github.com/vm0-ai/vm0/commit/21821cd973e36e7906aa7ef97329e9c751cee491))
* **connectors:** add discord, discord-webhook, gitlab connectors ([#5542](https://github.com/vm0-ai/vm0/issues/5542)) ([99fb554](https://github.com/vm0-ai/vm0/commit/99fb5543059f62aa37625e3bb1ef3b405f787978)), closes [#5519](https://github.com/vm0-ai/vm0/issues/5519)
* **connectors:** add htmlcsstoimage, imgur, instagram api token connectors ([#5538](https://github.com/vm0-ai/vm0/issues/5538)) ([7c75fce](https://github.com/vm0-ai/vm0/commit/7c75fce26c15ad1f6781c71bea15ef108ed067f6)), closes [#5520](https://github.com/vm0-ai/vm0/issues/5520)
* **connectors:** add instantly, jira, and kommo API token connectors ([#5561](https://github.com/vm0-ai/vm0/issues/5561)) ([257b637](https://github.com/vm0-ai/vm0/commit/257b6377eb77b15db23dbdfd7ee66b129d082dc8))
* **connectors:** add lark, mailsac, minio api token connectors ([#5543](https://github.com/vm0-ai/vm0/issues/5543)) ([bb81ced](https://github.com/vm0-ai/vm0/commit/bb81ced1c3c53ea78e428b0a737ce62b0f59b086))
* **connectors:** add pdforge, slack-webhook, wix api token connectors ([#5545](https://github.com/vm0-ai/vm0/issues/5545)) ([5471a13](https://github.com/vm0-ai/vm0/commit/5471a1348897a4d045bbbdaa8cc8e5a4f8ed04e1)), closes [#5523](https://github.com/vm0-ai/vm0/issues/5523)
* hide aws-bedrock and azure-foundry from model provider selection ([#5601](https://github.com/vm0-ai/vm0/issues/5601)) ([f3ffb11](https://github.com/vm0-ai/vm0/commit/f3ffb11cf2962f665e1aa4e2e14267ffc5542c97)), closes [#5599](https://github.com/vm0-ai/vm0/issues/5599)
* implement vm0 managed model provider with meta-provider resolution ([#5623](https://github.com/vm0-ai/vm0/issues/5623)) ([b20b330](https://github.com/vm0-ai/vm0/commit/b20b330d5f83d3cef4591866eaec460c9ebedef0))
* **platform:** auto-pin on chat, remove pin limit, fix team nav ([#5536](https://github.com/vm0-ai/vm0/issues/5536)) ([f210650](https://github.com/vm0-ai/vm0/commit/f210650bc393fce2fb2d43156caab6c0a985a478))
* protect model provider tokens from sandbox exposure via firewall gateway ([#5464](https://github.com/vm0-ai/vm0/issues/5464)) ([5f3caee](https://github.com/vm0-ai/vm0/commit/5f3caeeddb8cf434976afe9fb8c03d637efc8443))


### Refactoring

* merge browser profile into default, install chromium in base rootfs ([#5568](https://github.com/vm0-ai/vm0/issues/5568)) ([e014dd1](https://github.com/vm0-ai/vm0/commit/e014dd1d9778d739b66844f2d67871ba61af9107)), closes [#5554](https://github.com/vm0-ai/vm0/issues/5554)
* move disallowed_tools from vm0.yaml to run-time parameter ([#5625](https://github.com/vm0-ai/vm0/issues/5625)) ([63b431c](https://github.com/vm0-ai/vm0/commit/63b431c86fb4548c51a5b2b02bc9887a04d7dfa4)), closes [#5614](https://github.com/vm0-ai/vm0/issues/5614)
* remove metadata field from compose pipeline ([#5549](https://github.com/vm0-ai/vm0/issues/5549)) ([#5566](https://github.com/vm0-ai/vm0/issues/5566)) ([aeaf504](https://github.com/vm0-ai/vm0/commit/aeaf504dc6b84dd32f09f9278c58fed417d4ecbf))
* **slack:** move integration context from userPrompt to systemPrompt ([#5569](https://github.com/vm0-ai/vm0/issues/5569)) ([7e9469b](https://github.com/vm0-ai/vm0/commit/7e9469bef3da52a352900f58d02776c4b187ea7f))

## [8.83.0](https://github.com/vm0-ai/vm0/compare/core-v8.82.0...core-v8.83.0) (2026-03-19)


### Features

* add provider compatibility utility ([#5448](https://github.com/vm0-ai/vm0/issues/5448)) ([#5458](https://github.com/vm0-ai/vm0/issues/5458)) ([9d2a8ab](https://github.com/vm0-ai/vm0/commit/9d2a8ab053581d5cecbc392f62965c36c720b846))

## [8.82.0](https://github.com/vm0-ai/vm0/compare/core-v8.81.0...core-v8.82.0) (2026-03-19)


### Features

* add append-system-prompt support to schedule system ([#5426](https://github.com/vm0-ai/vm0/issues/5426)) ([56fcb08](https://github.com/vm0-ai/vm0/commit/56fcb082797280d0129f3fb3be287bb9b1290aa9)), closes [#5377](https://github.com/vm0-ai/vm0/issues/5377)
* inject agent identity env vars and add whoami command ([#5461](https://github.com/vm0-ai/vm0/issues/5461)) ([76ceb92](https://github.com/vm0-ai/vm0/commit/76ceb92d5559ed2987abbacc24fcf422ebad2753))


### Refactoring

* migrate agent metadata to zero_agents table ([#5393](https://github.com/vm0-ai/vm0/issues/5393)) ([a6bc58d](https://github.com/vm0-ai/vm0/commit/a6bc58db3a554ff76a37554c553fe180c9d1a9c8))
* remove instructions metadata injection system ([#5445](https://github.com/vm0-ai/vm0/issues/5445)) ([d9d11ca](https://github.com/vm0-ai/vm0/commit/d9d11cabce49d1dea783a12c86f59328af336ab0)), closes [#5380](https://github.com/vm0-ai/vm0/issues/5380)

## [8.81.0](https://github.com/vm0-ai/vm0/compare/core-v8.80.0...core-v8.81.0) (2026-03-19)


### Features

* add append-system-prompt to web api pipeline ([#5385](https://github.com/vm0-ai/vm0/issues/5385)) ([d91d73c](https://github.com/vm0-ai/vm0/commit/d91d73cfdf338e7ab7ba9fb0d7581a57a7739f3e))

## [8.80.0](https://github.com/vm0-ai/vm0/compare/core-v8.79.2...core-v8.80.0) (2026-03-18)


### Features

* add append-system-prompt support to runner and guest-agent ([#5384](https://github.com/vm0-ai/vm0/issues/5384)) ([37aaa76](https://github.com/vm0-ai/vm0/commit/37aaa76b7acdf8c24f2928590de54317870c3a21)), closes [#5375](https://github.com/vm0-ai/vm0/issues/5375)

## [8.79.2](https://github.com/vm0-ai/vm0/compare/core-v8.79.1...core-v8.79.2) (2026-03-18)


### Refactoring

* **platform:** derive capability groups from valid capabilities constant ([#5367](https://github.com/vm0-ai/vm0/issues/5367)) ([90cc985](https://github.com/vm0-ai/vm0/commit/90cc985f5d7345e88dc17ca6c402406c22a37120)), closes [#5364](https://github.com/vm0-ai/vm0/issues/5364)
* remove deprecated image and working_dir fields from compose ([#5352](https://github.com/vm0-ai/vm0/issues/5352)) ([4768f00](https://github.com/vm0-ai/vm0/commit/4768f009118889681bb5c8b86a822ea0a4266eeb))
* remove unused user-level model provider exports ([#5349](https://github.com/vm0-ai/vm0/issues/5349)) ([53716e0](https://github.com/vm0-ai/vm0/commit/53716e0b57bb7a826786c71738e7800db9a8ad03))

## [8.79.1](https://github.com/vm0-ai/vm0/compare/core-v8.79.0...core-v8.79.1) (2026-03-18)


### Refactoring

* remove model provider step from member onboarding flow ([#5326](https://github.com/vm0-ai/vm0/issues/5326)) ([8dc83b4](https://github.com/vm0-ai/vm0/commit/8dc83b48159cb36994734c752d1b46dfd24ce188))
* remove platform naming remnants from codebase ([#5336](https://github.com/vm0-ai/vm0/issues/5336)) ([a846586](https://github.com/vm0-ai/vm0/commit/a84658654b6b9ae11801aa0c8ac0dd30a3d8fa9f)), closes [#5327](https://github.com/vm0-ai/vm0/issues/5327)

## [8.79.0](https://github.com/vm0-ai/vm0/compare/core-v8.78.0...core-v8.79.0) (2026-03-18)


### Features

* add organization-wide run queue web interface ([#4988](https://github.com/vm0-ai/vm0/issues/4988)) ([2da3dfd](https://github.com/vm0-ai/vm0/commit/2da3dfd5f6e8b0eced19135ad86333c8146d9f7e))
* prompt users to review and approve oauth scope changes ([#5312](https://github.com/vm0-ai/vm0/issues/5312)) ([6cd80bf](https://github.com/vm0-ai/vm0/commit/6cd80bfeee99e0e13935222cb1081837ac31ed05))

## [8.78.0](https://github.com/vm0-ai/vm0/compare/core-v8.77.1...core-v8.78.0) (2026-03-18)


### Features

* **platform:** add member onboarding flow and welcome animation ([#5060](https://github.com/vm0-ai/vm0/issues/5060)) ([de6b1e1](https://github.com/vm0-ai/vm0/commit/de6b1e1cf9467bf1171fd67b5ebbc560373322a2))


### Refactoring

* platform to app comprehensive rename (phase 2) ([#5275](https://github.com/vm0-ai/vm0/issues/5275)) ([73e8a5f](https://github.com/vm0-ai/vm0/commit/73e8a5f0edfac2a0b73a9f4d86812fd747de98db))

## [8.77.1](https://github.com/vm0-ai/vm0/compare/core-v8.77.0...core-v8.77.1) (2026-03-17)


### Bug Fixes

* revert merged provider list to return only user providers ([#5261](https://github.com/vm0-ai/vm0/issues/5261)) ([a5783c7](https://github.com/vm0-ai/vm0/commit/a5783c7376dc7b6584c189d55a31269ccaf5aabd)), closes [#5259](https://github.com/vm0-ai/vm0/issues/5259)

## [8.77.0](https://github.com/vm0-ai/vm0/compare/core-v8.76.0...core-v8.77.0) (2026-03-17)


### Features

* add org secret and variable api routes and cli commands ([#5213](https://github.com/vm0-ai/vm0/issues/5213)) ([01b3662](https://github.com/vm0-ai/vm0/commit/01b3662aeaea0e7f32faacb1148e9722d45ef981)), closes [#5200](https://github.com/vm0-ai/vm0/issues/5200)
* add org/personal tabs for model provider settings ([#5214](https://github.com/vm0-ai/vm0/issues/5214)) ([d035f1d](https://github.com/vm0-ai/vm0/commit/d035f1d7b372f07c6054e27fd71b2ac437f8bb26))
* remove vercel ai gateway feature flag ([#5211](https://github.com/vm0-ai/vm0/issues/5211)) ([15f9a11](https://github.com/vm0-ai/vm0/commit/15f9a1108009d12a5c5e32f6c9bfd592afc4d590))

## [8.76.0](https://github.com/vm0-ai/vm0/compare/core-v8.75.0...core-v8.76.0) (2026-03-17)


### Features

* add org model-provider management api (admin-only) ([#5187](https://github.com/vm0-ai/vm0/issues/5187)) ([10e79f9](https://github.com/vm0-ai/vm0/commit/10e79f969862e66f845a7b56a3ed90b47e6d6575))
* add scope field to merged model provider list endpoint ([#5182](https://github.com/vm0-ai/vm0/issues/5182)) ([2b3d4ef](https://github.com/vm0-ai/vm0/commit/2b3d4ef87af7ba9831ffb34ba2a207d1114decc6))
* enable model selection for vercel-ai-gateway provider ([#5197](https://github.com/vm0-ai/vm0/issues/5197)) ([120134b](https://github.com/vm0-ai/vm0/commit/120134ba777647d32cb75c2335e3e2c9b84a2fe3)), closes [#5196](https://github.com/vm0-ai/vm0/issues/5196)

## [8.75.0](https://github.com/vm0-ai/vm0/compare/core-v8.74.0...core-v8.75.0) (2026-03-17)


### Features

* add user settings ui for gdpr data export ([#5152](https://github.com/vm0-ai/vm0/issues/5152)) ([46c8c96](https://github.com/vm0-ai/vm0/commit/46c8c960ad1ab6969ba04b11fa61d1f914ea12d5))
* **platform:** add talk route for url-driven agent chat selection ([#5098](https://github.com/vm0-ai/vm0/issues/5098)) ([34b6800](https://github.com/vm0-ai/vm0/commit/34b68005429fcfbede85fed2d55e8f54fd7a9ae1))


### Refactoring

* return display name from logs api instead of frontend mapping ([#5150](https://github.com/vm0-ai/vm0/issues/5150)) ([92d7877](https://github.com/vm0-ai/vm0/commit/92d787709fabc58b557a807749cf9d261bac707b))

## [8.74.0](https://github.com/vm0-ai/vm0/compare/core-v8.73.0...core-v8.74.0) (2026-03-17)


### Features

* add chat threads for instant sidebar and stable url routing ([#5102](https://github.com/vm0-ai/vm0/issues/5102)) ([c902c8c](https://github.com/vm0-ai/vm0/commit/c902c8c892f93e3496c94a5fda0e835b1957086d))
* add needs-reconnect flag for connector token refresh failures ([#5128](https://github.com/vm0-ai/vm0/issues/5128)) ([5da9c4e](https://github.com/vm0-ai/vm0/commit/5da9c4e15385589a41a49007dfc2b0009f58bbe8))
* **runner:** add experimental profile passthrough from compose to runner ([#5100](https://github.com/vm0-ai/vm0/issues/5100)) ([5eb8dd4](https://github.com/vm0-ai/vm0/commit/5eb8dd44baaa24ea40baf2804ec022a3d006528a)), closes [#5037](https://github.com/vm0-ai/vm0/issues/5037)


### Bug Fixes

* compare with zeroChatThreadId$ and add loading guard. ([c902c8c](https://github.com/vm0-ai/vm0/commit/c902c8c892f93e3496c94a5fda0e835b1957086d))
* **e2e:** update firewall permission name from repo-read to metadata-read ([#5127](https://github.com/vm0-ai/vm0/issues/5127)) ([a866782](https://github.com/vm0-ai/vm0/commit/a86678248a34639c6176530b8ba24e310f38635c))


### Refactoring

* remove deprecated capability aliases ([#5135](https://github.com/vm0-ai/vm0/issues/5135)) ([c2680d3](https://github.com/vm0-ai/vm0/commit/c2680d3d06da36cda2c139b232641931c44f4400)), closes [#5130](https://github.com/vm0-ai/vm0/issues/5130)
* update vercel ai gateway to use anthropic/claude-sonnet-4.6 ([#5123](https://github.com/vm0-ai/vm0/issues/5123)) ([41a0442](https://github.com/vm0-ai/vm0/commit/41a0442039f6597963fa83bd8a4c0e799881ce8f)), closes [#5119](https://github.com/vm0-ai/vm0/issues/5119)

## [8.73.0](https://github.com/vm0-ai/vm0/compare/core-v8.72.2...core-v8.73.0) (2026-03-17)


### Features

* support {param*} wildcard for zero-or-more path segments ([#5114](https://github.com/vm0-ai/vm0/issues/5114)) ([408c637](https://github.com/vm0-ai/vm0/commit/408c637b37ed74ce20c9ac48b778f1a363dbe842))

## [8.72.2](https://github.com/vm0-ai/vm0/compare/core-v8.72.1...core-v8.72.2) (2026-03-17)


### Bug Fixes

* add missing linear oauth scopes and force consent prompt ([#5109](https://github.com/vm0-ai/vm0/issues/5109)) ([cfee675](https://github.com/vm0-ai/vm0/commit/cfee675ef64aa7226cccd8547c45be60cb38db53))


### Refactoring

* remove all non-zero platform pages and feature flag ([#5095](https://github.com/vm0-ai/vm0/issues/5095)) ([fa7f011](https://github.com/vm0-ai/vm0/commit/fa7f01187b84d7046b150f46f217c191d5ad5670))

## [8.72.1](https://github.com/vm0-ai/vm0/compare/core-v8.72.0...core-v8.72.1) (2026-03-17)


### Refactoring

* **core:** replace deprecated z.string().url() with z.url() ([#5077](https://github.com/vm0-ai/vm0/issues/5077)) ([a093545](https://github.com/vm0-ai/vm0/commit/a0935459d145e06d71ad91abce9e70d7e2d4210f))
* replace deprecated z.string().uuid() with z.uuid() ([#5076](https://github.com/vm0-ai/vm0/issues/5076)) ([a11783d](https://github.com/vm0-ai/vm0/commit/a11783dc38e5c5226a7110a0bf64e519971249f6))

## [8.72.0](https://github.com/vm0-ai/vm0/compare/core-v8.71.3...core-v8.72.0) (2026-03-16)


### Features

* add vercel ai gateway as staff-only model provider ([#5032](https://github.com/vm0-ai/vm0/issues/5032)) ([53b5845](https://github.com/vm0-ai/vm0/commit/53b5845a8903721ea0d6dbafcd2815641552f254)), closes [#5029](https://github.com/vm0-ai/vm0/issues/5029)
* constrain vercel ai gateway to moonshot provider with kimi-k2.5 model ([#5049](https://github.com/vm0-ai/vm0/issues/5049)) ([6ac1739](https://github.com/vm0-ai/vm0/commit/6ac1739e5d07ca86675a8b577b5f139a70ba6a07)), closes [#5048](https://github.com/vm0-ai/vm0/issues/5048)
* **docs:** add claude 4.6 series models to openrouter available models ([#5056](https://github.com/vm0-ai/vm0/issues/5056)) ([f7330c3](https://github.com/vm0-ai/vm0/commit/f7330c38507c7fce49d99a8ee8d366b80acb78c4)), closes [#5041](https://github.com/vm0-ai/vm0/issues/5041)


### Refactoring

* align experimental_capabilities with resource model ([#5063](https://github.com/vm0-ai/vm0/issues/5063)) ([9d025ce](https://github.com/vm0-ai/vm0/commit/9d025ce6e43570242af0604181adb3047fe81370))
* rename firewall array fields to plural form ([#5034](https://github.com/vm0-ai/vm0/issues/5034)) ([79bd167](https://github.com/vm0-ai/vm0/commit/79bd1675288e6a5a92acb6ef9c199099b9dd11bf))

## [8.71.3](https://github.com/vm0-ai/vm0/compare/core-v8.71.2...core-v8.71.3) (2026-03-16)


### Bug Fixes

* model provider auto-default, onboarding, profile save, and slack install flow ([#4967](https://github.com/vm0-ai/vm0/issues/4967)) ([5d6c132](https://github.com/vm0-ai/vm0/commit/5d6c1327f8f4f41fa44bf5753030db67867d0a75))

## [8.71.2](https://github.com/vm0-ai/vm0/compare/core-v8.71.1...core-v8.71.2) (2026-03-16)


### Bug Fixes

* normalize deprecated capability names to unified storage prefix ([#4996](https://github.com/vm0-ai/vm0/issues/4996)) ([c13cffa](https://github.com/vm0-ai/vm0/commit/c13cffa1d050dd1fe189ab5b20d05ae8663b7907))

## [8.71.1](https://github.com/vm0-ai/vm0/compare/core-v8.71.0...core-v8.71.1) (2026-03-16)


### Bug Fixes

* **auth:** return 403 instead of 401 for sandbox tokens with insufficient capabilities ([#4955](https://github.com/vm0-ai/vm0/issues/4955)) ([14f8a6c](https://github.com/vm0-ai/vm0/commit/14f8a6c2c7904f9ada120ce103ffc8d1c3b94a32))

## [8.71.0](https://github.com/vm0-ai/vm0/compare/core-v8.70.0...core-v8.71.0) (2026-03-16)


### Features

* configurable send mode preference (enter vs cmd+enter) ([#4953](https://github.com/vm0-ai/vm0/issues/4953)) ([d8a43b8](https://github.com/vm0-ai/vm0/commit/d8a43b846595cf4beec259e50400e3d3ccd04a62))
* **firewall:** support github-hosted yaml firewall configs ([#4940](https://github.com/vm0-ai/vm0/issues/4940)) ([8f75e89](https://github.com/vm0-ai/vm0/commit/8f75e89c1d786242c4ce39880f032ccf9d118ef4)), closes [#4853](https://github.com/vm0-ai/vm0/issues/4853)


### Refactoring

* merge volume/artifact/memory capabilities into storage:read and storage:write ([#4959](https://github.com/vm0-ai/vm0/issues/4959)) ([cc0c3b4](https://github.com/vm0-ai/vm0/commit/cc0c3b40c3c6a5a8a6167a46531fb1db16191341)), closes [#4956](https://github.com/vm0-ai/vm0/issues/4956)

## [8.70.0](https://github.com/vm0-ai/vm0/compare/core-v8.69.1...core-v8.70.0) (2026-03-16)


### Features

* add org run queue visibility api and cli command ([#4946](https://github.com/vm0-ai/vm0/issues/4946)) ([18f877a](https://github.com/vm0-ai/vm0/commit/18f877a1a5987b2653d2ea363e255cc6239d1912))


### Bug Fixes

* use last-loadable pattern, filter orphan connectors, and flex run result schema ([#4943](https://github.com/vm0-ai/vm0/issues/4943)) ([f5c6234](https://github.com/vm0-ai/vm0/commit/f5c623434401b0265912b325ebb44afc25d92027))

## [8.69.1](https://github.com/vm0-ai/vm0/compare/core-v8.69.0...core-v8.69.1) (2026-03-16)


### Refactoring

* remove server-side acl permission system and shared agent ui ([#4881](https://github.com/vm0-ai/vm0/issues/4881)) ([123c1cf](https://github.com/vm0-ai/vm0/commit/123c1cf5dd28cb7e9b5980ad1dfc97d052b4ce8f))

## [8.69.0](https://github.com/vm0-ai/vm0/compare/core-v8.68.0...core-v8.69.0) (2026-03-16)


### Features

* add per-schedule notification control ([#4885](https://github.com/vm0-ai/vm0/issues/4885)) ([904cdfb](https://github.com/vm0-ai/vm0/commit/904cdfb0fd6f8ce241420b288cc43860ba1c55f0))

## [8.68.0](https://github.com/vm0-ai/vm0/compare/core-v8.67.0...core-v8.68.0) (2026-03-16)


### Features

* flow experimental_capabilities through execution context pipeline ([#4883](https://github.com/vm0-ai/vm0/issues/4883)) ([beeee92](https://github.com/vm0-ai/vm0/commit/beeee92b8c41bb8f46a232b4a248e4ecb3136111))


### Bug Fixes

* rename missed service comment to firewall in composes.ts ([#4907](https://github.com/vm0-ai/vm0/issues/4907)) ([d30e3fd](https://github.com/vm0-ai/vm0/commit/d30e3fd0893a26af2ecbb810e571052155e6cf16))


### Refactoring

* improve zero onboarding post-completion navigation ([#4908](https://github.com/vm0-ai/vm0/issues/4908)) ([c3d95b8](https://github.com/vm0-ai/vm0/commit/c3d95b884fcece0a3a73d8128469e6f81a7cc650))
* rename service to firewall across entire codebase ([#4877](https://github.com/vm0-ai/vm0/issues/4877)) ([#4895](https://github.com/vm0-ai/vm0/issues/4895)) ([d40192b](https://github.com/vm0-ai/vm0/commit/d40192b6df5672d525dd39b9215a167ba42a3722))

## [8.67.0](https://github.com/vm0-ai/vm0/compare/core-v8.66.1...core-v8.67.0) (2026-03-16)


### Features

* add experimental_capabilities to compose schema and types ([#4876](https://github.com/vm0-ai/vm0/issues/4876)) ([09d8080](https://github.com/vm0-ai/vm0/commit/09d8080a9d155eb24816272d9824289c0c15f290))

## [8.66.1](https://github.com/vm0-ai/vm0/compare/core-v8.66.0...core-v8.66.1) (2026-03-16)


### Refactoring

* **services:** unify secret template syntax to ${{ }} ([#4862](https://github.com/vm0-ai/vm0/issues/4862)) ([607e8e9](https://github.com/vm0-ai/vm0/commit/607e8e9be8eb83b60895898686ca94f711f6debb)), closes [#4806](https://github.com/vm0-ai/vm0/issues/4806)

## [8.66.0](https://github.com/vm0-ai/vm0/compare/core-v8.65.1...core-v8.66.0) (2026-03-15)


### Features

* **core:** add github user-read and user-write service permissions ([#4850](https://github.com/vm0-ai/vm0/issues/4850)) ([d54aadc](https://github.com/vm0-ai/vm0/commit/d54aadcd1e62c9047b7e99959c5f185f63b4ecba))

## [8.65.1](https://github.com/vm0-ai/vm0/compare/core-v8.65.0...core-v8.65.1) (2026-03-15)


### Bug Fixes

* **web:** add atomic run status transition guards to prevent race conditions ([#4829](https://github.com/vm0-ai/vm0/issues/4829)) ([6f1d29e](https://github.com/vm0-ai/vm0/commit/6f1d29e0324cd6cf857ddd72dd9414c11aa2c34c))


### Refactoring

* extract service expander utilities to @vm0/core ([#4839](https://github.com/vm0-ai/vm0/issues/4839)) ([02d70a5](https://github.com/vm0-ai/vm0/commit/02d70a597bddfef047c43cc83bf49b310335d577))

## [8.65.0](https://github.com/vm0-ai/vm0/compare/core-v8.64.0...core-v8.65.0) (2026-03-14)


### Features

* add skills resolve endpoint for instant skill lookup ([#4781](https://github.com/vm0-ai/vm0/issues/4781)) ([63070a1](https://github.com/vm0-ai/vm0/commit/63070a1010bda485314c3a0f275494347377b177))
* **runner:** plumb secret-connector map from build to proxy addon ([#4764](https://github.com/vm0-ai/vm0/issues/4764)) ([dcde11d](https://github.com/vm0-ai/vm0/commit/dcde11dd12a1484e4050370848e51f8bd4a14946))

## [8.64.0](https://github.com/vm0-ai/vm0/compare/core-v8.63.0...core-v8.64.0) (2026-03-14)


### Features

* add skills table and system org id constant ([#4770](https://github.com/vm0-ai/vm0/issues/4770)) ([68ebaeb](https://github.com/vm0-ai/vm0/commit/68ebaebafd0b9159e5c8218a32048af31e18b684)), closes [#4769](https://github.com/vm0-ai/vm0/issues/4769)


### Bug Fixes

* **services:** allow same permission name across different api_entries ([#4754](https://github.com/vm0-ai/vm0/issues/4754)) ([2b84536](https://github.com/vm0-ai/vm0/commit/2b845369ead0589dfc6e26dded933b75f94f2ab0))

## [8.63.0](https://github.com/vm0-ai/vm0/compare/core-v8.62.0...core-v8.63.0) (2026-03-13)


### Features

* remove org_id from cli_tokens, use org_members_cache for verification ([#4723](https://github.com/vm0-ai/vm0/issues/4723)) ([0c47323](https://github.com/vm0-ai/vm0/commit/0c473236a096b720e612e8084e553eeecfbf6e0b))
* **services:** add strict validation for service configs at compose time ([#4749](https://github.com/vm0-ai/vm0/issues/4749)) ([1674b3a](https://github.com/vm0-ai/vm0/commit/1674b3a0ed15d42ac8c63c8c2349ee9092eb12ce))

## [8.62.0](https://github.com/vm0-ai/vm0/compare/core-v8.61.0...core-v8.62.0) (2026-03-13)


### Features

* **zero:** add pinned agents, agent switching, and per-agent sessions ([#4727](https://github.com/vm0-ai/vm0/issues/4727)) ([d3ee3af](https://github.com/vm0-ai/vm0/commit/d3ee3af19e34c583efc8f9b6b4da1bf48de9f0fb))

## [8.61.0](https://github.com/vm0-ai/vm0/compare/core-v8.60.0...core-v8.61.0) (2026-03-13)


### Features

* **compose:** add permission validation and filtering for experimental_services ([#4680](https://github.com/vm0-ai/vm0/issues/4680)) ([05a8638](https://github.com/vm0-ai/vm0/commit/05a86380f0652f182a3b09b938b7417a5f1111e7))
* **services:** permission-based request matching in mitm_addon ([#4721](https://github.com/vm0-ai/vm0/issues/4721)) ([98267dd](https://github.com/vm0-ai/vm0/commit/98267ddeb6d01e7b9b1c4599ead7a9c173b67130))


### Bug Fixes

* resolve redos vulnerability in profile regex ([#4694](https://github.com/vm0-ai/vm0/issues/4694)) ([bec01d8](https://github.com/vm0-ai/vm0/commit/bec01d8b38b9bf206914d41d84e317727433bd2b)), closes [#4692](https://github.com/vm0-ai/vm0/issues/4692)


### Refactoring

* change experimental services from flat apis to nested service entries ([#4711](https://github.com/vm0-ai/vm0/issues/4711)) ([a7dbfc8](https://github.com/vm0-ai/vm0/commit/a7dbfc8a18e65350ef701628f1b3e6ed6837d282))
* eliminate remaining scope references ([#4703](https://github.com/vm0-ai/vm0/issues/4703)) ([fd85a3b](https://github.com/vm0-ai/vm0/commit/fd85a3b6b4f4fe10eb0ff36a1f5140888d9a57f1))
* rename remaining scope references to org in contracts ([#4695](https://github.com/vm0-ai/vm0/issues/4695)) ([9d4a05e](https://github.com/vm0-ai/vm0/commit/9d4a05e89cd28a98f3496149bdaf5f19e93207eb)), closes [#4688](https://github.com/vm0-ai/vm0/issues/4688)
* rename scope wire format to org across all packages ([#4656](https://github.com/vm0-ai/vm0/issues/4656)) ([43ac1f3](https://github.com/vm0-ai/vm0/commit/43ac1f30220a0d285b639f35cacaac842bccd5ff))
* rename VOLUME_SCOPE_USER_ID to VOLUME_ORG_USER_ID with data migration ([#4697](https://github.com/vm0-ai/vm0/issues/4697)) ([4ab266c](https://github.com/vm0-ai/vm0/commit/4ab266cebf9096caa4718a452680e91a74000e36))

## [8.60.0](https://github.com/vm0-ai/vm0/compare/core-v8.59.2...core-v8.60.0) (2026-03-13)


### Features

* **services:** add full-access catch-all permissions to all service configs ([#4665](https://github.com/vm0-ai/vm0/issues/4665)) ([cfde72c](https://github.com/vm0-ai/vm0/commit/cfde72c41df1a6b38eea92bd25ad1479d0f69a9e)), closes [#4664](https://github.com/vm0-ai/vm0/issues/4664)
* **services:** add permission type definitions ([#4659](https://github.com/vm0-ai/vm0/issues/4659)) ([5c7e96a](https://github.com/vm0-ai/vm0/commit/5c7e96ab41040602ca40a55fd966e2ba2b5dab7d))


### Bug Fixes

* **cli:** add path traversal guard to agent clone instructions download ([#4660](https://github.com/vm0-ai/vm0/issues/4660)) ([7f6799b](https://github.com/vm0-ai/vm0/commit/7f6799bdb6d2f4e3bbcca848b1f35e963049f260)), closes [#4620](https://github.com/vm0-ai/vm0/issues/4620)

## [8.59.2](https://github.com/vm0-ai/vm0/compare/core-v8.59.1...core-v8.59.2) (2026-03-12)


### Refactoring

* **core:** rename scope-reference to org-reference ([#4615](https://github.com/vm0-ai/vm0/issues/4615)) ([f034820](https://github.com/vm0-ai/vm0/commit/f03482031f7cd3d3d20dea47309a606a1c8387c9)), closes [#4608](https://github.com/vm0-ai/vm0/issues/4608)

## [8.59.1](https://github.com/vm0-ai/vm0/compare/core-v8.59.0...core-v8.59.1) (2026-03-12)


### Refactoring

* rename internal scope terminology to org ([#4590](https://github.com/vm0-ai/vm0/issues/4590)) ([af7e338](https://github.com/vm0-ai/vm0/commit/af7e3381e4a50b34699642511583eccebe842240))

## [8.59.0](https://github.com/vm0-ai/vm0/compare/core-v8.58.3...core-v8.59.0) (2026-03-12)


### Features

* **zero:** add recent chat sidebar, file attachments, and session switching ([#4582](https://github.com/vm0-ai/vm0/issues/4582)) ([d460861](https://github.com/vm0-ai/vm0/commit/d4608610fa4eda2ffa8ff53663187f430987283c))


### Bug Fixes

* add explicit file size limits to storage upload handlers ([#4586](https://github.com/vm0-ai/vm0/issues/4586)) ([d899fdb](https://github.com/vm0-ai/vm0/commit/d899fdbc23a30b5e586fa0755a22f0c4d6826d8b)), closes [#4576](https://github.com/vm0-ai/vm0/issues/4576)


### Refactoring

* change encrypted-secrets from value array to key-value map ([#4584](https://github.com/vm0-ai/vm0/issues/4584)) ([9ec335a](https://github.com/vm0-ai/vm0/commit/9ec335a86832c4b2347232840c62d1ba55501591))
* remove experimental_mitm and always enable mitm when proxy is active ([#4568](https://github.com/vm0-ai/vm0/issues/4568)) ([34e1257](https://github.com/vm0-ai/vm0/commit/34e1257a96ceb70a50c07fa258a442c940b5ef95))
* remove sni mode dead code from network logging ([#4592](https://github.com/vm0-ai/vm0/issues/4592)) ([20a55a8](https://github.com/vm0-ai/vm0/commit/20a55a8cc7cfd5284b072ec945c23185a58d1d8f))
* **services:** expand service configs at compose stage with secret-name keyed placeholders ([#4548](https://github.com/vm0-ai/vm0/issues/4548)) ([519df6c](https://github.com/vm0-ai/vm0/commit/519df6cd8125971c7aa46a478e7bcd1e6731d59b))
* **services:** pass encrypted-secrets blob in claim response to runner ([#4599](https://github.com/vm0-ai/vm0/issues/4599)) ([ffdfe6e](https://github.com/vm0-ai/vm0/commit/ffdfe6e617cceb1823e700f3754aa55dde3d5def))

## [8.58.3](https://github.com/vm0-ai/vm0/compare/core-v8.58.2...core-v8.58.3) (2026-03-12)


### Refactoring

* drop scope_id column from 9 tables (phase 6) ([#4551](https://github.com/vm0-ai/vm0/issues/4551)) ([4d454d0](https://github.com/vm0-ai/vm0/commit/4d454d02e45414c4c7efcb02afd84e880aeba5bb))
* remove proxy rewrite endpoint and seal secrets ([#4539](https://github.com/vm0-ai/vm0/issues/4539)) ([f7af830](https://github.com/vm0-ai/vm0/commit/f7af8301f67b87f4615dad8e9b8a00adb449aeba))
* reuse grouped message components in zero activity detail ([#4525](https://github.com/vm0-ai/vm0/issues/4525)) ([a6b4f1e](https://github.com/vm0-ai/vm0/commit/a6b4f1ec48f38b2156900d869cab3b5b24a42b39))

## [8.58.2](https://github.com/vm0-ai/vm0/compare/core-v8.58.1...core-v8.58.2) (2026-03-12)


### Bug Fixes

* resolve 5 codeql code scanning alerts ([#4533](https://github.com/vm0-ai/vm0/issues/4533)) ([948b7af](https://github.com/vm0-ai/vm0/commit/948b7afa72d0ecf95095a704ada241ed1bc2c3bb))


### Refactoring

* remove all scopes table runtime dependencies (5b-5) ([#4484](https://github.com/vm0-ai/vm0/issues/4484)) ([4cfbb5a](https://github.com/vm0-ai/vm0/commit/4cfbb5a164c79cec7768fc6d6dc91c141bb34705))
* remove unused full-match field from variable reference ([#4523](https://github.com/vm0-ai/vm0/issues/4523)) ([6b9fa20](https://github.com/vm0-ai/vm0/commit/6b9fa200ea00706dc9304f7aba6041bc12f3d563))

## [8.58.1](https://github.com/vm0-ai/vm0/compare/core-v8.58.0...core-v8.58.1) (2026-03-12)


### Refactoring

* add extract-and-group-variables convenience function ([#4517](https://github.com/vm0-ai/vm0/issues/4517)) ([fe13128](https://github.com/vm0-ai/vm0/commit/fe13128c1a0b0e619c9a585867c3d3f5f81e2f9b))

## [8.58.0](https://github.com/vm0-ai/vm0/compare/core-v8.57.0...core-v8.58.0) (2026-03-12)


### Features

* fix agent connections page to handle api-token connectors and unify layout ([#4480](https://github.com/vm0-ai/vm0/issues/4480)) ([9b55546](https://github.com/vm0-ai/vm0/commit/9b55546c85671b811130010c5cb32b7bc878cf3b))
* **zero:** enhance schedule management with toggle, calendar, and multi-day support ([#4374](https://github.com/vm0-ai/vm0/issues/4374)) ([75b1539](https://github.com/vm0-ai/vm0/commit/75b1539e929a2d83b858d88e77f7cf05df97c197))


### Refactoring

* remove secret names from execution context ([#4489](https://github.com/vm0-ai/vm0/issues/4489)) ([bc70477](https://github.com/vm0-ai/vm0/commit/bc704775200d97dac742f730cb93350609636006))

## [8.57.0](https://github.com/vm0-ai/vm0/compare/core-v8.56.0...core-v8.57.0) (2026-03-11)


### Features

* add explorium api-token connector ([#4404](https://github.com/vm0-ai/vm0/issues/4404)) ([27113d0](https://github.com/vm0-ai/vm0/commit/27113d0908d2c2d2608307e06b7d69d8a9e1853c))
* add fireflies api-token connector ([#4378](https://github.com/vm0-ai/vm0/issues/4378)) ([c3f0156](https://github.com/vm0-ai/vm0/commit/c3f01564303aea49597df043e8582ee466a249a8))
* add granola api-token connector ([#4413](https://github.com/vm0-ai/vm0/issues/4413)) ([28b8605](https://github.com/vm0-ai/vm0/commit/28b8605983b604539f05877634eb06f29b365fda))
* add jam api-token connector ([#4421](https://github.com/vm0-ai/vm0/issues/4421)) ([73b8a98](https://github.com/vm0-ai/vm0/commit/73b8a98912ca3c7ce65c698d4d1a928f8fc600a0))
* add jotform api-token connector ([#4387](https://github.com/vm0-ai/vm0/issues/4387)) ([72407b5](https://github.com/vm0-ai/vm0/commit/72407b562785cdaa238c23feed05e0235ea5f619))
* add metabase api-token connector ([#4399](https://github.com/vm0-ai/vm0/issues/4399)) ([29061c6](https://github.com/vm0-ai/vm0/commit/29061c676f0816b1322fe386250878f74787ebe4))
* add prisma-postgres api-token connector ([#4375](https://github.com/vm0-ai/vm0/issues/4375)) ([86fd6e6](https://github.com/vm0-ai/vm0/commit/86fd6e6d2b7dc63a99f1bdcbad17bc79c8335900))
* add revenuecat api-token connector ([#4368](https://github.com/vm0-ai/vm0/issues/4368)) ([8eddaa5](https://github.com/vm0-ai/vm0/commit/8eddaa5678095b03896c42d750049fe882fc207c))
* add tldv api-token connector ([#4383](https://github.com/vm0-ai/vm0/issues/4383)) ([fb67e47](https://github.com/vm0-ai/vm0/commit/fb67e475455dfdb2527bbaaba945b031920980bb))
* add zapier api-token connector ([#4401](https://github.com/vm0-ai/vm0/issues/4401)) ([b1a7f52](https://github.com/vm0-ai/vm0/commit/b1a7f52da40763510e4b64014fd6f21025608387))
* inject agent metadata into instructions as frontmatter during compose ([#4382](https://github.com/vm0-ai/vm0/issues/4382)) ([c9e4c02](https://github.com/vm0-ai/vm0/commit/c9e4c02ce0bea2182f14269856f21222a5b0d94f))
* **platform:** add agent metadata and improve meet settings ([#4351](https://github.com/vm0-ai/vm0/issues/4351)) ([8e6a34c](https://github.com/vm0-ai/vm0/commit/8e6a34cbf5efecf52b94a4f495a174f2aa5f27ac))


### Bug Fixes

* add security response headers for casa compliance ([#4403](https://github.com/vm0-ai/vm0/issues/4403)) ([d504851](https://github.com/vm0-ai/vm0/commit/d504851f2247c325d4fc10ff7d3e15c834a85044))
* **core:** rename zapier services/service to apis/api ([#4406](https://github.com/vm0-ai/vm0/issues/4406)) ([30bf35a](https://github.com/vm0-ai/vm0/commit/30bf35a8a82635091e08a55d3d917bae7d42dd00))
* merge compose job cleanup into per-minute cleanup-sandboxes cron ([#4354](https://github.com/vm0-ai/vm0/issues/4354)) ([74579bc](https://github.com/vm0-ai/vm0/commit/74579bc1885caec2d5994f75a933501d06f49210))


### Refactoring

* **core:** extract service proxy config to services.ts ([#4411](https://github.com/vm0-ai/vm0/issues/4411)) ([2b33ebf](https://github.com/vm0-ai/vm0/commit/2b33ebf30be5d0ee737a71f51e1baafe56d870e3))
* decouple service proxy config from connector concept ([#4388](https://github.com/vm0-ai/vm0/issues/4388)) ([b970b33](https://github.com/vm0-ai/vm0/commit/b970b33d97fc4f1cf825215e4b94ed182110c31f))
* remove e2b executor and sandbox service ([#4365](https://github.com/vm0-ai/vm0/issues/4365)) ([8feb5cb](https://github.com/vm0-ai/vm0/commit/8feb5cbd65b55fdedb54ffeba498c458cf12af01))
* standardize connector secret names to use token convention ([#4385](https://github.com/vm0-ai/vm0/issues/4385)) ([470101f](https://github.com/vm0-ai/vm0/commit/470101f7612e95e8826653b33df819cf0de49b26))

## [8.56.0](https://github.com/vm0-ai/vm0/compare/core-v8.55.0...core-v8.56.0) (2026-03-11)


### Features

* add atlassian api-token connector ([#4326](https://github.com/vm0-ai/vm0/issues/4326)) ([8bc6ee2](https://github.com/vm0-ai/vm0/commit/8bc6ee27d66094c1ac18dacf82b2b721b8d49b4f))
* add clickup api-token connector ([#4322](https://github.com/vm0-ai/vm0/issues/4322)) ([583127c](https://github.com/vm0-ai/vm0/commit/583127cd041eecb0aabba535aeba0e2af08e6778))
* add cloudflare api-token connector ([#4324](https://github.com/vm0-ai/vm0/issues/4324)) ([614123b](https://github.com/vm0-ai/vm0/commit/614123badce9868ffce2e83c22452314a401e2c6))
* add domain and email variables to atlassian connector ([#4353](https://github.com/vm0-ai/vm0/issues/4353)) ([07bf564](https://github.com/vm0-ai/vm0/commit/07bf56464de196c0a7b5f905df42ec52615fb4cb)), closes [#4349](https://github.com/vm0-ai/vm0/issues/4349)
* add heygen api-token connector ([#4346](https://github.com/vm0-ai/vm0/issues/4346)) ([230d6f5](https://github.com/vm0-ai/vm0/commit/230d6f5331b04931f55f893d87aee095d2c4e345))
* add hugging-face api-token connector ([#4362](https://github.com/vm0-ai/vm0/issues/4362)) ([d1e9a14](https://github.com/vm0-ai/vm0/commit/d1e9a14e38997f4522ba00519618241945d02632))
* add intercom api-token connector ([#4332](https://github.com/vm0-ai/vm0/issues/4332)) ([a29e8dd](https://github.com/vm0-ai/vm0/commit/a29e8ddb957bf1a49e927a372ecb13eff3d4863c))
* add line api-token connector ([#4325](https://github.com/vm0-ai/vm0/issues/4325)) ([b5d65e6](https://github.com/vm0-ai/vm0/commit/b5d65e652552ee33115fd51a8e5ca4b2e384d2e6))
* add make api-token connector ([#4329](https://github.com/vm0-ai/vm0/issues/4329)) ([2d619dc](https://github.com/vm0-ai/vm0/commit/2d619dce7b7afc11620a876c4fb84cf442597d80))
* add wrike api-token connector ([#4340](https://github.com/vm0-ai/vm0/issues/4340)) ([ddd3785](https://github.com/vm0-ai/vm0/commit/ddd3785fc219ce6711ac246597b7880d3558f61d))
* support org query param as alternative to scope slug ([#4237](https://github.com/vm0-ai/vm0/issues/4237)) ([f06a15b](https://github.com/vm0-ai/vm0/commit/f06a15b833d40b7b4066ad89365bf25bfab36655))


### Refactoring

* remove legacy credential concept entirely ([#4345](https://github.com/vm0-ai/vm0/issues/4345)) ([13919fe](https://github.com/vm0-ai/vm0/commit/13919fe66518807d6598a202033af74a562fbf0b))
* remove unused default flag from agent compose response ([#4348](https://github.com/vm0-ai/vm0/issues/4348)) ([bb36686](https://github.com/vm0-ai/vm0/commit/bb36686d533dd8fce1c51d364cd9705a60ab1898)), closes [#4337](https://github.com/vm0-ai/vm0/issues/4337)

## [8.55.0](https://github.com/vm0-ai/vm0/compare/core-v8.54.1...core-v8.55.0) (2026-03-11)


### Features

* add 8 api-token connectors in batch ([#4315](https://github.com/vm0-ai/vm0/issues/4315)) ([f97b48a](https://github.com/vm0-ai/vm0/commit/f97b48a8f870f496ed13015d3e28fa7bbab9f463))
* add chatwoot connector with api token authentication ([#4254](https://github.com/vm0-ai/vm0/issues/4254)) ([e421500](https://github.com/vm0-ai/vm0/commit/e421500d107ff5e1852f100b88ed103e40a9a12d))
* add deepseek connector with api key authentication ([#4246](https://github.com/vm0-ai/vm0/issues/4246)) ([a6486ce](https://github.com/vm0-ai/vm0/commit/a6486ced94ae2da8735fc74970e8bf0e9305485e))
* add dev.to api-token connector ([#4257](https://github.com/vm0-ai/vm0/issues/4257)) ([327703f](https://github.com/vm0-ai/vm0/commit/327703f7ae7e1e83abb1cfb95f8eebe94d738450))
* add dify api-token connector ([#4320](https://github.com/vm0-ai/vm0/issues/4320)) ([fca1b95](https://github.com/vm0-ai/vm0/commit/fca1b95939a7327da9ef37667da53f108f0ccd65))
* add elevenlabs api-token connector ([#4250](https://github.com/vm0-ai/vm0/issues/4250)) ([09f4258](https://github.com/vm0-ai/vm0/commit/09f425850da50466ddf7c95cb0c5fedb9daf114b))
* add fal.ai connector for ai model execution ([#4247](https://github.com/vm0-ai/vm0/issues/4247)) ([9a90bdb](https://github.com/vm0-ai/vm0/commit/9a90bdbecc7f67f7924ef8ec2513eb611c42b51d))
* add minimax connector ([#4248](https://github.com/vm0-ai/vm0/issues/4248)) ([f388dfc](https://github.com/vm0-ai/vm0/commit/f388dfc36fa3b27aeac8801adf7d57a13aea0a93))
* add openai connector with api key authentication ([#4251](https://github.com/vm0-ai/vm0/issues/4251)) ([c2c6b16](https://github.com/vm0-ai/vm0/commit/c2c6b16105c812a97db9700561716dfccd50b62e))
* add pdf4me connector with api token authentication ([#4260](https://github.com/vm0-ai/vm0/issues/4260)) ([8995cf4](https://github.com/vm0-ai/vm0/commit/8995cf4c352f5fa315f028a56e8e9b0f18f09670))
* add pdfco connector with api key authentication ([#4259](https://github.com/vm0-ai/vm0/issues/4259)) ([e98abf5](https://github.com/vm0-ai/vm0/commit/e98abf53d9c64ea9b04eea38840674328d6af11f))
* add perplexity connector with api key authentication ([#4249](https://github.com/vm0-ai/vm0/issues/4249)) ([1b55c46](https://github.com/vm0-ai/vm0/commit/1b55c46798f7ae99ec63995bff5b3b5b918a4677))
* add podchaser connector with api token authentication ([#4261](https://github.com/vm0-ai/vm0/issues/4261)) ([b20c28a](https://github.com/vm0-ai/vm0/commit/b20c28a37fbc62b9c1cb622e1f1c4fa41963c820))
* add pushinator api-token connector ([#4278](https://github.com/vm0-ai/vm0/issues/4278)) ([d905bf1](https://github.com/vm0-ai/vm0/commit/d905bf10aae155a9d1d7e59f887ffcd8bc0dd9ce)), closes [#4262](https://github.com/vm0-ai/vm0/issues/4262)
* add qdrant api-token connector ([#4300](https://github.com/vm0-ai/vm0/issues/4300)) ([72c0cab](https://github.com/vm0-ai/vm0/commit/72c0cab8812b5841a3f21d1235729007346ff20a)), closes [#4263](https://github.com/vm0-ai/vm0/issues/4263)
* add qiita api-token connector ([#4301](https://github.com/vm0-ai/vm0/issues/4301)) ([93ce728](https://github.com/vm0-ai/vm0/commit/93ce72858d43d332b7c65a970266176b9e086576)), closes [#4264](https://github.com/vm0-ai/vm0/issues/4264)
* add reportei api-token connector ([#4303](https://github.com/vm0-ai/vm0/issues/4303)) ([44717e3](https://github.com/vm0-ai/vm0/commit/44717e33a0c1b2138efe28ce4a5e5270d00f214c))
* add serpapi api-token connector ([#4305](https://github.com/vm0-ai/vm0/issues/4305)) ([4adade6](https://github.com/vm0-ai/vm0/commit/4adade60428328ef0caa53ddda1a7a87c94c24e7))
* add web scraping and browser automation connectors ([#4258](https://github.com/vm0-ai/vm0/issues/4258)) ([d168594](https://github.com/vm0-ai/vm0/commit/d1685943f8c7ee979d2a06f5995d5ad1b2de8b77))
* add zendesk api-token connector ([#4319](https://github.com/vm0-ai/vm0/issues/4319)) ([e442fed](https://github.com/vm0-ai/vm0/commit/e442fed3f9d2a1bf8e081a6de719b38019c9cb6a))
* add zeptomail connector ([#4255](https://github.com/vm0-ai/vm0/issues/4255)) ([55fe174](https://github.com/vm0-ai/vm0/commit/55fe17453dfc912f34e0d3d3444dc77650d1d0d3))

## [8.54.1](https://github.com/vm0-ai/vm0/compare/core-v8.54.0...core-v8.54.1) (2026-03-10)


### Bug Fixes

* resolve circular type reference in connector types ([#4207](https://github.com/vm0-ai/vm0/issues/4207)) ([37594f9](https://github.com/vm0-ai/vm0/commit/37594f901bf3fb26782d87427035b75149a1737c))


### Refactoring

* inline connector feature flags into connector types config ([#4203](https://github.com/vm0-ai/vm0/issues/4203)) ([99168e3](https://github.com/vm0-ai/vm0/commit/99168e3f8e253c3488112f822111c2e66af152dd))

## [8.54.0](https://github.com/vm0-ai/vm0/compare/core-v8.53.0...core-v8.54.0) (2026-03-10)


### Features

* add agentmail connector (api-token only) ([#4181](https://github.com/vm0-ai/vm0/issues/4181)) ([72eb5b1](https://github.com/vm0-ai/vm0/commit/72eb5b1952fc7ef0119bcfe01edc047e0791676b))
* add axiom connector with api token auth ([#4182](https://github.com/vm0-ai/vm0/issues/4182)) ([d7586c4](https://github.com/vm0-ai/vm0/commit/d7586c4579e0d84fe618c4559c1b4c4621dc7a15))
* add plausible analytics connector ([#4178](https://github.com/vm0-ai/vm0/issues/4178)) ([da9b451](https://github.com/vm0-ai/vm0/commit/da9b4517edc58c3db5f200958db760680971e049))
* add productlane connector with api-token auth ([#4183](https://github.com/vm0-ai/vm0/issues/4183)) ([ea7f8db](https://github.com/vm0-ai/vm0/commit/ea7f8db0dd3fae77091c97155d9524d587ccdb5c))
* add resend connector with api key authentication ([#4191](https://github.com/vm0-ai/vm0/issues/4191)) ([dc32ab8](https://github.com/vm0-ai/vm0/commit/dc32ab88eeb0c4f052458b5f3ab094bb7bf46b53))
* wire zero onboarding to real api calls ([#4128](https://github.com/vm0-ai/vm0/issues/4128)) ([b756f8a](https://github.com/vm0-ai/vm0/commit/b756f8aab13d8b5ebf5e8383e96538fd0d980d61))


### Refactoring

* remove feature switch for api-token-only axiom connector ([#4194](https://github.com/vm0-ai/vm0/issues/4194)) ([90673ca](https://github.com/vm0-ai/vm0/commit/90673cad686f82549c5f360a607fe0f9a7b50c95))

## [8.53.0](https://github.com/vm0-ai/vm0/compare/core-v8.52.0...core-v8.53.0) (2026-03-10)


### Features

* **connectors:** implement proxy-side auth header injection for experimental connectors ([#4072](https://github.com/vm0-ai/vm0/issues/4072)) ([dabc986](https://github.com/vm0-ai/vm0/commit/dabc986158c0d98068a06599724da3307a4904f7))


### Refactoring

* fix ahrefs and mailchimp connector secret naming ([#4140](https://github.com/vm0-ai/vm0/issues/4140)) ([57716ed](https://github.com/vm0-ai/vm0/commit/57716ed243d53d51f7b119a84a6e570493081e26))
* standardize connector api-token secret naming convention ([#4137](https://github.com/vm0-ai/vm0/issues/4137)) ([cc32c55](https://github.com/vm0-ai/vm0/commit/cc32c55527d76f5d7d8e83090d3bbfa06858ea5c))
* treat api-token connector secrets as user secrets ([#4156](https://github.com/vm0-ai/vm0/issues/4156)) ([d12f5f6](https://github.com/vm0-ai/vm0/commit/d12f5f6060519514b316a6b126e5b30915ae54a1))

## [8.52.0](https://github.com/vm0-ai/vm0/compare/core-v8.51.0...core-v8.52.0) (2026-03-10)


### Features

* add ahrefs connector with api-token and oauth auth methods ([#4113](https://github.com/vm0-ai/vm0/issues/4113)) ([5c282b8](https://github.com/vm0-ai/vm0/commit/5c282b80719758dc0734f9c59d525934b03a366f))
* add mailchimp connector with oauth and api key auth ([#4116](https://github.com/vm0-ai/vm0/issues/4116)) ([eb72755](https://github.com/vm0-ai/vm0/commit/eb72755110adfe18e7f90ac07ecd59cc6038fe9f))
* add similarweb connector with api key authentication ([#4106](https://github.com/vm0-ai/vm0/issues/4106)) ([ae97fdb](https://github.com/vm0-ai/vm0/commit/ae97fdb399f28100780ca232e3023ff2f31a61b9))
* enable asana connector for all users ([#4111](https://github.com/vm0-ai/vm0/issues/4111)) ([a961c9b](https://github.com/vm0-ai/vm0/commit/a961c9b7688153599afda2da79231f2d310397ac))

## [8.51.0](https://github.com/vm0-ai/vm0/compare/core-v8.50.0...core-v8.51.0) (2026-03-10)


### Features

* **platform:** add organization switching to zero page sidebar ([#4064](https://github.com/vm0-ai/vm0/issues/4064)) ([03fc6af](https://github.com/vm0-ai/vm0/commit/03fc6aff684efc65235dc74fe2ec689776bb8b05))
* **scope:** add default agent compose field to scopes ([#4067](https://github.com/vm0-ai/vm0/issues/4067)) ([529b7fd](https://github.com/vm0-ai/vm0/commit/529b7fd3c559342c0eaba5c307ab0b879c5442d5))


### Refactoring

* align remaining scope terminology with resource model ([#4094](https://github.com/vm0-ai/vm0/issues/4094)) ([e4df6c9](https://github.com/vm0-ai/vm0/commit/e4df6c96f84ef0e0e1393215a08122bf83a73a21))

## [8.50.0](https://github.com/vm0-ai/vm0/compare/core-v8.49.0...core-v8.50.0) (2026-03-09)


### Features

* add close crm connector integration ([#4056](https://github.com/vm0-ai/vm0/issues/4056)) ([08134ea](https://github.com/vm0-ai/vm0/commit/08134ea6a8e90139eb55ed776e75b0ce3d97869f))
* add multi-auth method support for connectors ([#4053](https://github.com/vm0-ai/vm0/issues/4053)) ([b89cbdc](https://github.com/vm0-ai/vm0/commit/b89cbdcac841824b20feb93c50afdfb216a1d9ff))
* add outlook calendar connector with microsoft oauth ([#4059](https://github.com/vm0-ai/vm0/issues/4059)) ([5a6572d](https://github.com/vm0-ai/vm0/commit/5a6572d01028177e22215646eb9c32ab28464343))

## [8.49.0](https://github.com/vm0-ai/vm0/compare/core-v8.48.0...core-v8.49.0) (2026-03-09)


### Features

* add asana oauth connector integration ([#4066](https://github.com/vm0-ai/vm0/issues/4066)) ([488c35d](https://github.com/vm0-ai/vm0/commit/488c35d1bf8ff0fdf60730f5989c39c8433d1ba2))
* add meta ads oauth connector integration ([#4058](https://github.com/vm0-ai/vm0/issues/4058)) ([f887225](https://github.com/vm0-ai/vm0/commit/f88722560ef6cc5a06259a783f3cad7cc3b65861))
* add stripe oauth connector integration ([#4054](https://github.com/vm0-ai/vm0/issues/4054)) ([c9927fc](https://github.com/vm0-ai/vm0/commit/c9927fc1ec08bd4a46f3a10770610ed4979caf2d))

## [8.48.0](https://github.com/vm0-ai/vm0/compare/core-v8.47.0...core-v8.48.0) (2026-03-09)


### Features

* **connectors:** add experimental connectors data pipeline ([#4048](https://github.com/vm0-ai/vm0/issues/4048)) ([f3ad976](https://github.com/vm0-ai/vm0/commit/f3ad976c82d86300636b545aa8b5b23c6ebfc744))
* **schedule:** associate schedules with scope and user identity for cross-scope sharing ([#4011](https://github.com/vm0-ai/vm0/issues/4011)) ([ac3e58b](https://github.com/vm0-ai/vm0/commit/ac3e58b100d7b272b54abc2e1ec962b40652f0d2))

## [8.47.0](https://github.com/vm0-ai/vm0/compare/core-v8.46.0...core-v8.47.0) (2026-03-09)


### Features

* **scope:** add max tier to three-tier concurrency system ([#3981](https://github.com/vm0-ai/vm0/issues/3981)) ([573d124](https://github.com/vm0-ai/vm0/commit/573d12423cff1d56c81b79c5c01b2866dfee3c99))
* **storage:** add user-scope isolation for artifacts and memory ([#3996](https://github.com/vm0-ai/vm0/issues/3996)) ([94525c0](https://github.com/vm0-ai/vm0/commit/94525c00b5f14694a8f83ad48e92632ede7756d3))

## [8.46.0](https://github.com/vm0-ai/vm0/compare/core-v8.45.0...core-v8.46.0) (2026-03-09)


### Features

* **cli:** add vm0 logs search subcommand ([#3845](https://github.com/vm0-ai/vm0/issues/3845)) ([b3e0b4d](https://github.com/vm0-ai/vm0/commit/b3e0b4deda133396223b1e1b5b3d043454451144))


### Refactoring

* **scope:** eliminate org layer and consolidate into scope ([#3901](https://github.com/vm0-ai/vm0/issues/3901)) ([622fc9d](https://github.com/vm0-ai/vm0/commit/622fc9db32ded7ad82da013550c9c5c9cbc0f283))

## [8.45.0](https://github.com/vm0-ai/vm0/compare/core-v8.44.1...core-v8.45.0) (2026-03-07)


### Features

* add --memory flag for agent long-term memory ([#3424](https://github.com/vm0-ai/vm0/issues/3424)) ([9e0279f](https://github.com/vm0-ai/vm0/commit/9e0279f618efe5396dda9e1aaac43a72bba70bfe))
* add webflow oauth connector ([#3883](https://github.com/vm0-ai/vm0/issues/3883)) ([2024d3e](https://github.com/vm0-ai/vm0/commit/2024d3e0f570980a48685851dc1f20e93dada88c))
* remove airtable connector feature switch ([#3886](https://github.com/vm0-ai/vm0/issues/3886)) ([98dafdc](https://github.com/vm0-ai/vm0/commit/98dafdcc1057633e33973b92152ace10401c46ef))


### Bug Fixes

* remove defensive try-catch in skill-frontmatter ([#3875](https://github.com/vm0-ai/vm0/issues/3875)) ([d8df142](https://github.com/vm0-ai/vm0/commit/d8df14284a507a6f52e5a9e4b377b860bb3830ee))

## [8.44.1](https://github.com/vm0-ai/vm0/compare/core-v8.44.0...core-v8.44.1) (2026-03-07)


### Bug Fixes

* use server-computed connector-provided secret names in compose warning ([#3843](https://github.com/vm0-ai/vm0/issues/3843)) ([b66c877](https://github.com/vm0-ai/vm0/commit/b66c87774aa6fd21c73878026f3d0f2e7420928b))


### Refactoring

* unify scope creation and migrate org endpoints ([#3847](https://github.com/vm0-ai/vm0/issues/3847)) ([df5317c](https://github.com/vm0-ai/vm0/commit/df5317cd3eb171eaaf1f19148db58a754a68bf5e))

## [8.44.0](https://github.com/vm0-ai/vm0/compare/core-v8.43.0...core-v8.44.0) (2026-03-07)


### Features

* **connectors:** gate airtable connector behind internal feature switch ([#3864](https://github.com/vm0-ai/vm0/issues/3864)) ([5250661](https://github.com/vm0-ai/vm0/commit/5250661e5a48673b9f843a9d03385f7e825a163d))

## [8.43.0](https://github.com/vm0-ai/vm0/compare/core-v8.42.0...core-v8.43.0) (2026-03-07)


### Features

* **connector:** add airtable oauth connector ([#3852](https://github.com/vm0-ai/vm0/issues/3852)) ([1ce19d3](https://github.com/vm0-ai/vm0/commit/1ce19d337819c07ae9fda94e44e1f04fa8146511))
* **connector:** make airtable connector public ([#3856](https://github.com/vm0-ai/vm0/issues/3856)) ([7484935](https://github.com/vm0-ai/vm0/commit/7484935441e18ce10661f47b37eafc7d6bfc9b85))
* **connectors:** add canva oauth connector ([#3837](https://github.com/vm0-ai/vm0/issues/3837)) ([522fe59](https://github.com/vm0-ai/vm0/commit/522fe59a0dc16478ee97907c8f143e98579635c4))
* **connectors:** add hubspot oauth connector ([#3835](https://github.com/vm0-ai/vm0/issues/3835)) ([1cc3e37](https://github.com/vm0-ai/vm0/commit/1cc3e3795879b7a3988ec999ef16bca0cecd5ee9))
* **connectors:** add supabase oauth connector ([#3836](https://github.com/vm0-ai/vm0/issues/3836)) ([b7c2d2e](https://github.com/vm0-ai/vm0/commit/b7c2d2e5146de7c429113c07291886afbd1ec7b5))
* **connectors:** add todoist oauth connector ([#3850](https://github.com/vm0-ai/vm0/issues/3850)) ([7cce2b8](https://github.com/vm0-ai/vm0/commit/7cce2b89cfd5dc051d9fb0001be329ab5e17a46d))
* **connectors:** add wix oauth connector ([#3851](https://github.com/vm0-ai/vm0/issues/3851)) ([faa337d](https://github.com/vm0-ai/vm0/commit/faa337d1e4513851024cb57c3e2d1f0de09cd11a))

## [8.42.0](https://github.com/vm0-ai/vm0/compare/core-v8.41.0...core-v8.42.0) (2026-03-06)


### Features

* add airtable oauth connector with pkce support ([#3833](https://github.com/vm0-ai/vm0/issues/3833)) ([2e64f13](https://github.com/vm0-ai/vm0/commit/2e64f1363058e9d258073c140f9a669047321438))

## [8.41.0](https://github.com/vm0-ai/vm0/compare/core-v8.40.0...core-v8.41.0) (2026-03-06)


### Features

* **connectors:** add project oauth scope to github connector ([#3828](https://github.com/vm0-ai/vm0/issues/3828)) ([e30136f](https://github.com/vm0-ai/vm0/commit/e30136f650e587c226d91f86d96b088d97aa7464)), closes [#3761](https://github.com/vm0-ai/vm0/issues/3761)

## [8.40.0](https://github.com/vm0-ai/vm0/compare/core-v8.39.0...core-v8.40.0) (2026-03-06)


### Features

* add scope tier with per-scope concurrency limits ([#3802](https://github.com/vm0-ai/vm0/issues/3802)) ([210a307](https://github.com/vm0-ai/vm0/commit/210a307d12be7dcc33c17af1c8c641feb3a1044a))

## [8.39.0](https://github.com/vm0-ai/vm0/compare/core-v8.38.1...core-v8.39.0) (2026-03-06)


### Features

* **run-queue:** implement per-user run queue mechanism ([#3764](https://github.com/vm0-ai/vm0/issues/3764)) ([85a4fbd](https://github.com/vm0-ai/vm0/commit/85a4fbd7707e72f31631c21ae6a3f5698cd138bf))

## [8.38.1](https://github.com/vm0-ai/vm0/compare/core-v8.38.0...core-v8.38.1) (2026-03-06)


### Bug Fixes

* remove unused refresh_token from cli auth token response ([#3747](https://github.com/vm0-ai/vm0/issues/3747)) ([0f5a09a](https://github.com/vm0-ai/vm0/commit/0f5a09a784b8d11ab242942c0ab145c3c1148193))

## [8.38.0](https://github.com/vm0-ai/vm0/compare/core-v8.37.0...core-v8.38.0) (2026-03-05)


### Features

* **docusign:** add pkce support and expand oauth scopes ([#3725](https://github.com/vm0-ai/vm0/issues/3725)) ([8aa15f3](https://github.com/vm0-ai/vm0/commit/8aa15f3e39c34c7c2486386ab00a25bbc7fdb1f1))
* **monday:** add monday.com oauth connector ([#3753](https://github.com/vm0-ai/vm0/issues/3753)) ([8bdf5fb](https://github.com/vm0-ai/vm0/commit/8bdf5fb29edb1f309d692ee6f5d5fe0c74634ca5))
* scope unification phase 3 — constraints, cleanup, and token simplification ([#3719](https://github.com/vm0-ai/vm0/issues/3719)) ([9ecbb1b](https://github.com/vm0-ai/vm0/commit/9ecbb1b1addfb855b0ac17fe45508bddd483485f))
* **xero:** add xero oauth connector and remove feature switch ([#3717](https://github.com/vm0-ai/vm0/issues/3717)) ([8fb5fec](https://github.com/vm0-ai/vm0/commit/8fb5fecb58c9776a3900a3678939c8ca2ab40442))

## [8.37.0](https://github.com/vm0-ai/vm0/compare/core-v8.36.0...core-v8.37.0) (2026-03-05)


### Features

* add oauth scope mismatch detection in connector settings ([#3704](https://github.com/vm0-ai/vm0/issues/3704)) ([77e2fcf](https://github.com/vm0-ai/vm0/commit/77e2fcfd80359e0310a1b0ccc6b2a9ad440a6dff)), closes [#3648](https://github.com/vm0-ai/vm0/issues/3648)

## [8.36.0](https://github.com/vm0-ai/vm0/compare/core-v8.35.0...core-v8.36.0) (2026-03-05)


### Features

* **vercel:** switch to integration oauth flow ([#3676](https://github.com/vm0-ai/vm0/issues/3676)) ([c35545b](https://github.com/vm0-ai/vm0/commit/c35545be2c3d180a0e82baa02d852db078ff65f1))

## [8.35.0](https://github.com/vm0-ai/vm0/compare/core-v8.34.0...core-v8.35.0) (2026-03-05)


### Features

* unify scope types with scope_members table (Phase 1+2) ([#3592](https://github.com/vm0-ai/vm0/issues/3592)) ([60bb170](https://github.com/vm0-ai/vm0/commit/60bb1709832dfe7337ffa419702ce524c06441ed))

## [8.34.0](https://github.com/vm0-ai/vm0/compare/core-v8.33.0...core-v8.34.0) (2026-03-04)


### Features

* add intervals.icu oauth connector ([#3608](https://github.com/vm0-ai/vm0/issues/3608)) ([6bae2a2](https://github.com/vm0-ai/vm0/commit/6bae2a24c261527f4c1d1467f52b7611501ad5b5)), closes [#3606](https://github.com/vm0-ai/vm0/issues/3606)
* add xero oauth connector ([#3601](https://github.com/vm0-ai/vm0/issues/3601)) ([40e51d4](https://github.com/vm0-ai/vm0/commit/40e51d4a0246d1c419a554d62f5112ef5ff980b6)), closes [#3598](https://github.com/vm0-ai/vm0/issues/3598)
* **compose:** migrate platform compose to e2b sandbox execution ([#3593](https://github.com/vm0-ai/vm0/issues/3593)) ([cbed13c](https://github.com/vm0-ai/vm0/commit/cbed13c2901ac87b38e3c1041b43f431b670d2c6))
* **connectors:** add neon oauth connector ([#3591](https://github.com/vm0-ai/vm0/issues/3591)) ([5024986](https://github.com/vm0-ai/vm0/commit/5024986a1f4d2440b503f1b5dbf9bda7267c55f3))

## [8.33.0](https://github.com/vm0-ai/vm0/compare/core-v8.32.1...core-v8.33.0) (2026-03-04)


### Features

* add sentry oauth connector ([#3582](https://github.com/vm0-ai/vm0/issues/3582)) ([b80aa49](https://github.com/vm0-ai/vm0/commit/b80aa49255a0aa493cc217885ed80fad17c5a801))
* add vercel oauth connector ([#3590](https://github.com/vm0-ai/vm0/issues/3590)) ([b5d8898](https://github.com/vm0-ai/vm0/commit/b5d8898bcca548e1300cc1f14b7ebdfa1a1c57c3)), closes [#3586](https://github.com/vm0-ai/vm0/issues/3586)
* complete reddit and x connector integration ([#3581](https://github.com/vm0-ai/vm0/issues/3581)) ([c4e038e](https://github.com/vm0-ai/vm0/commit/c4e038ea6dc329aee10df96cb0c5291e5fb9957e))

## [8.32.1](https://github.com/vm0-ai/vm0/compare/core-v8.32.0...core-v8.32.1) (2026-03-04)


### Bug Fixes

* **platform:** remove agent rename to fix storage reference bug ([#3545](https://github.com/vm0-ai/vm0/issues/3545)) ([c8c5156](https://github.com/vm0-ai/vm0/commit/c8c5156160cafe54b1049585df32eed7b440d94f))

## [8.32.0](https://github.com/vm0-ai/vm0/compare/core-v8.31.0...core-v8.32.0) (2026-03-04)


### Features

* add reddit oauth connector ([#3532](https://github.com/vm0-ai/vm0/issues/3532)) ([ecc31b4](https://github.com/vm0-ai/vm0/commit/ecc31b45276946812962d6877ff5072e1e4d55e9))
* add x (twitter) read-only connector ([#3554](https://github.com/vm0-ai/vm0/issues/3554)) ([05dca8a](https://github.com/vm0-ai/vm0/commit/05dca8ab0f6fd9c535b534bcf54cf15eced72afb))
* **platform:** add chat session history and message persistence ([#3520](https://github.com/vm0-ai/vm0/issues/3520)) ([f02f228](https://github.com/vm0-ai/vm0/commit/f02f228c78e2e53ce64bc2b36f08b937e42f2ec2))
* **schedules:** add loop execution mode for recurring agent runs ([#3423](https://github.com/vm0-ai/vm0/issues/3423)) ([00d8876](https://github.com/vm0-ai/vm0/commit/00d8876ada1144fee2d40e2e6e4eb60ab893c4fd))


### Bug Fixes

* narrow google oauth scopes from restricted to sensitive ([#3568](https://github.com/vm0-ai/vm0/issues/3568)) ([441e07e](https://github.com/vm0-ai/vm0/commit/441e07e766e11d9e644c07aaac7b76a3d4000ddc))

## [8.31.0](https://github.com/vm0-ai/vm0/compare/core-v8.30.0...core-v8.31.0) (2026-03-03)


### Features

* **connectors:** add google calendar connector ([#3522](https://github.com/vm0-ai/vm0/issues/3522)) ([878ef7d](https://github.com/vm0-ai/vm0/commit/878ef7d3979ac161fdf822d7c674bad51c5000a3))

## [8.30.0](https://github.com/vm0-ai/vm0/compare/core-v8.29.0...core-v8.30.0) (2026-03-03)


### Features

* **github:** add oauth installation flow for github app ([#3466](https://github.com/vm0-ai/vm0/issues/3466)) ([5e07a31](https://github.com/vm0-ai/vm0/commit/5e07a3154da03b64d6e5553ee0cecc05ebc43a7a))
* support bare skill names in vm0.yaml with default registry ([#3465](https://github.com/vm0-ai/vm0/issues/3465)) ([353d295](https://github.com/vm0-ai/vm0/commit/353d29501a569620118203b71dc1b1a99f891b3a))

## [8.29.0](https://github.com/vm0-ai/vm0/compare/core-v8.28.0...core-v8.29.0) (2026-03-03)


### Features

* **connectors:** filter connector types by configured oauth credentials ([#3477](https://github.com/vm0-ai/vm0/issues/3477)) ([09319ec](https://github.com/vm0-ai/vm0/commit/09319ec9081e38d476b6f0e4b9c1e106ba0df8cb))
* **core:** add user-targeted feature switch with enabled user ids ([#3451](https://github.com/vm0-ai/vm0/issues/3451)) ([9e1c37a](https://github.com/vm0-ai/vm0/commit/9e1c37ac3a66882f29db39d0d1b11f165bc12f42))
* **web:** update connector oauth scopes and add deel pkce support ([#3459](https://github.com/vm0-ai/vm0/issues/3459)) ([3c9926a](https://github.com/vm0-ai/vm0/commit/3c9926ac223b3458c9ffc38600e0c19cc552b044))

## [8.28.0](https://github.com/vm0-ai/vm0/compare/core-v8.27.0...core-v8.28.0) (2026-03-02)


### Features

* **connector:** add deel oauth2 connector ([#3401](https://github.com/vm0-ai/vm0/issues/3401)) ([8128da7](https://github.com/vm0-ai/vm0/commit/8128da7cb693bdb51b006edc7ed8cc1aae14b9c2))
* **connector:** add docusign oauth2 connector ([#3402](https://github.com/vm0-ai/vm0/issues/3402)) ([2273b1c](https://github.com/vm0-ai/vm0/commit/2273b1c3db937c8c2e5794c0348f2d5a063c724e))
* **connector:** add google sheets, docs, and drive oauth2 connectors ([#3403](https://github.com/vm0-ai/vm0/issues/3403)) ([97cca63](https://github.com/vm0-ai/vm0/commit/97cca638861824b887feaa3d97372028e8affdba))
* **connector:** add mercury oauth2 connector ([#3397](https://github.com/vm0-ai/vm0/issues/3397)) ([a5f4e79](https://github.com/vm0-ai/vm0/commit/a5f4e794fe12e6250d770fef1d8ec444a5cdcec3))
* **connector:** add strava and garmin connect oauth2 connectors ([#3399](https://github.com/vm0-ai/vm0/issues/3399)) ([2aa431a](https://github.com/vm0-ai/vm0/commit/2aa431ae1142234ee0d2add1438249540dc91ad8))


### Bug Fixes

* **platform:** resolve empty logs page for scoped agents ([#3392](https://github.com/vm0-ai/vm0/issues/3392)) ([d611bd0](https://github.com/vm0-ai/vm0/commit/d611bd026a6f74a27707c3877c1c4f9cb19acb65))
* **schedule:** reject schedule creation for organization-scoped agents ([#3420](https://github.com/vm0-ai/vm0/issues/3420)) ([7945a10](https://github.com/vm0-ai/vm0/commit/7945a10ea3d2c21e8bde0516326f98804e61ea87))

## [8.27.0](https://github.com/vm0-ai/vm0/compare/core-v8.26.0...core-v8.27.0) (2026-03-02)


### Features

* **connectors:** remove linear connector feature flag ([#3394](https://github.com/vm0-ai/vm0/issues/3394)) ([bcb0266](https://github.com/vm0-ai/vm0/commit/bcb02665109aeda6e5c6052dcdaa8ebe261545e3))

## [8.26.0](https://github.com/vm0-ai/vm0/compare/core-v8.25.0...core-v8.26.0) (2026-03-02)


### Features

* **connector:** add gmail connector feature flag ([#3381](https://github.com/vm0-ai/vm0/issues/3381)) ([50b45eb](https://github.com/vm0-ai/vm0/commit/50b45eb00469afce5b433e03e590fa0070c77458))

## [8.25.0](https://github.com/vm0-ai/vm0/compare/core-v8.24.0...core-v8.25.0) (2026-03-01)


### Features

* **scope:** enable vm0 admin users to activate system scope ([#3378](https://github.com/vm0-ai/vm0/issues/3378)) ([c4d05ac](https://github.com/vm0-ai/vm0/commit/c4d05acc257e7777dab8822362e07437add11511))

## [8.24.0](https://github.com/vm0-ai/vm0/compare/core-v8.23.0...core-v8.24.0) (2026-03-01)


### Features

* **runner:** inject agent name and scope env vars into sandbox runtime ([#3375](https://github.com/vm0-ai/vm0/issues/3375)) ([53a1d42](https://github.com/vm0-ai/vm0/commit/53a1d4211cf4dbb477b1fb92a2412b719d46d8a8))

## [8.23.0](https://github.com/vm0-ai/vm0/compare/core-v8.22.0...core-v8.23.0) (2026-03-01)


### Features

* **connectors:** add dropbox oauth connector ([#3368](https://github.com/vm0-ai/vm0/issues/3368)) ([1dc5d4c](https://github.com/vm0-ai/vm0/commit/1dc5d4c151f986ded68c169b19bd7c9c6a07f4b6))
* **connectors:** add feature flag for linear connector visibility ([#3372](https://github.com/vm0-ai/vm0/issues/3372)) ([f6da04e](https://github.com/vm0-ai/vm0/commit/f6da04e4653c62103975cb43f44d7c70067e4dc1))
* **connectors:** add figma oauth connector ([#3369](https://github.com/vm0-ai/vm0/issues/3369)) ([4d93f59](https://github.com/vm0-ai/vm0/commit/4d93f59827c3567ba83ef115d90decc4ca7fa294))
* **connectors:** add linear oauth connector ([#3366](https://github.com/vm0-ai/vm0/issues/3366)) ([f943498](https://github.com/vm0-ai/vm0/commit/f94349842e5501fe487d078fa7138a3010d65635))

## [8.22.0](https://github.com/vm0-ai/vm0/compare/core-v8.21.0...core-v8.22.0) (2026-03-01)


### Features

* **connectors:** add gmail oauth connector ([#3332](https://github.com/vm0-ai/vm0/issues/3332)) ([ca303b7](https://github.com/vm0-ai/vm0/commit/ca303b71916095e799c22b975f71216ea89df021))

## [8.21.0](https://github.com/vm0-ai/vm0/compare/core-v8.20.0...core-v8.21.0) (2026-03-01)


### Features

* add organization scope support with clerk integration ([#2863](https://github.com/vm0-ai/vm0/issues/2863)) ([ec821d7](https://github.com/vm0-ai/vm0/commit/ec821d79768153368aa3ff213b31e3e219baf320))
