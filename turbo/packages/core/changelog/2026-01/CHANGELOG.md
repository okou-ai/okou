# Changelog - 2026-01

[Current changelog](../../CHANGELOG.md)

## [7.5.0](https://github.com/vm0-ai/vm0/compare/core-v7.4.2...core-v7.5.0) (2026-01-31)


### Features

* enable observation logs and redirect logged-in users to platform ([#2027](https://github.com/vm0-ai/vm0/issues/2027)) ([eb51f47](https://github.com/vm0-ai/vm0/commit/eb51f47cfea75abaf1aee0a0a288bf1497675a15))

## [7.4.2](https://github.com/vm0-ai/vm0/compare/core-v7.4.1...core-v7.4.2) (2026-01-31)


### Performance Improvements

* **runner:** remove preflight check and fail fast on first heartbeat ([#1976](https://github.com/vm0-ai/vm0/issues/1976)) ([1bb881a](https://github.com/vm0-ai/vm0/commit/1bb881a4a4b77eaa740cc98cd545bfc722bd1fac))

## [7.4.1](https://github.com/vm0-ai/vm0/compare/core-v7.4.0...core-v7.4.1) (2026-01-30)


### Bug Fixes

* **contracts:** use c.nobody() for 204 responses ([#1910](https://github.com/vm0-ai/vm0/issues/1910)) ([9ba5354](https://github.com/vm0-ai/vm0/commit/9ba5354aa76182540a398ced5e5e968d6c9878e2)), closes [#1902](https://github.com/vm0-ai/vm0/issues/1902)

## [7.4.0](https://github.com/vm0-ai/vm0/compare/core-v7.3.0...core-v7.4.0) (2026-01-29)


### Features

* add E2E timing metrics from API to agent start ([#1830](https://github.com/vm0-ai/vm0/issues/1830)) ([4884e14](https://github.com/vm0-ai/vm0/commit/4884e143b81334f06d3863ad70ba7885c2ba8a5f))
* **cli:** add `vm0 run list` and `vm0 run kill` commands ([#1826](https://github.com/vm0-ai/vm0/issues/1826)) ([7b42a47](https://github.com/vm0-ai/vm0/commit/7b42a47bba2da1bfe5ac59c9ce01b242e9c8524f))

## [7.3.0](https://github.com/vm0-ai/vm0/compare/core-v7.2.0...core-v7.3.0) (2026-01-28)


### Features

* **runner:** add Ably realtime job notifications with polling fallback ([#1783](https://github.com/vm0-ai/vm0/issues/1783)) ([eef9cfc](https://github.com/vm0-ai/vm0/commit/eef9cfc1ce959d708043b5355a42160c306c8de4))

## [7.2.0](https://github.com/vm0-ai/vm0/compare/core-v7.1.0...core-v7.2.0) (2026-01-28)


### Features

* **web:** add per-user concurrent run limit ([#1749](https://github.com/vm0-ai/vm0/issues/1749)) ([a0277ff](https://github.com/vm0-ai/vm0/commit/a0277ffda3efe2aed0e1e32a7313f14d8b89dcd0))


### Bug Fixes

* **api:** remove unimplemented filters and fix docs gaps ([#1775](https://github.com/vm0-ai/vm0/issues/1775)) ([ca4a728](https://github.com/vm0-ai/vm0/commit/ca4a72839895235e0b873374909fc4a8de80607a))

## [7.1.0](https://github.com/vm0-ai/vm0/compare/core-v7.0.0...core-v7.1.0) (2026-01-28)


### Features

* **platform:** add log detail page with agent events and artifact download ([#1738](https://github.com/vm0-ai/vm0/issues/1738)) ([ef8b01d](https://github.com/vm0-ai/vm0/commit/ef8b01d3ef809ed8c6c3e2ce2061b4f65c0fc69e))
* **platform:** improve logs page ui styling and layout ([#1759](https://github.com/vm0-ai/vm0/issues/1759)) ([e0f7568](https://github.com/vm0-ai/vm0/commit/e0f7568fa001e44c41d7191b370ddea4f3aceb0b))


### Bug Fixes

* **platform:** correct artifact extraction and rename provider to framework ([#1745](https://github.com/vm0-ai/vm0/issues/1745)) ([f53f75a](https://github.com/vm0-ai/vm0/commit/f53f75a81a920fcf4eca12c84e098b7432287161))

## [7.0.0](https://github.com/vm0-ai/vm0/compare/core-v6.3.0...core-v7.0.0) (2026-01-27)


### ⚠ BREAKING CHANGES

* **api:** All Public API v1 endpoints now use camelCase field names instead of snake_case. This affects request bodies, response bodies, and query parameters.

### Code Refactoring

* **api:** migrate public API v1 from snake_case to camelCase ([#1730](https://github.com/vm0-ai/vm0/issues/1730)) ([5dfcc28](https://github.com/vm0-ai/vm0/commit/5dfcc28597991f408a33bbd565b6619f47d6b92c))

## [6.3.0](https://github.com/vm0-ai/vm0/compare/core-v6.2.0...core-v6.3.0) (2026-01-27)


### Features

* **api:** add platform logs API endpoints ([#1717](https://github.com/vm0-ai/vm0/issues/1717)) ([9c87393](https://github.com/vm0-ai/vm0/commit/9c873936dec218536a1ffa810eb2d9fd7032d373))

## [6.2.0](https://github.com/vm0-ai/vm0/compare/core-v6.1.0...core-v6.2.0) (2026-01-27)


### Features

* **docs:** trigger release for documentation updates ([#1697](https://github.com/vm0-ai/vm0/issues/1697)) ([c078287](https://github.com/vm0-ai/vm0/commit/c078287de06336abd3157fcaa056bdedcb47838d))

## [6.1.0](https://github.com/vm0-ai/vm0/compare/core-v6.0.1...core-v6.1.0) (2026-01-26)


### Features

* **platform:** redesign homepage and add settings page ([#1639](https://github.com/vm0-ai/vm0/issues/1639)) ([b0515d5](https://github.com/vm0-ai/vm0/commit/b0515d5e75149dd92a11f14f6b80c6661f76afa5))

## [6.0.1](https://github.com/vm0-ai/vm0/compare/core-v6.0.0...core-v6.0.1) (2026-01-24)


### Bug Fixes

* **ci:** add production environment to release workflow jobs ([#1612](https://github.com/vm0-ai/vm0/issues/1612)) ([96912b0](https://github.com/vm0-ai/vm0/commit/96912b0329960f4404087418323266c0c711d599))

## [6.0.0](https://github.com/vm0-ai/vm0/compare/core-v5.5.0...core-v6.0.0) (2026-01-24)


### ⚠ BREAKING CHANGES

* The experimental_secrets and experimental_vars fields have been removed from the agent compose schema. Users must migrate to the environment syntax with ${{ secrets.X }} and ${{ vars.X }} patterns.

### Features

* **cli:** rename experimental-credential to credential ([#1582](https://github.com/vm0-ai/vm0/issues/1582)) ([499e605](https://github.com/vm0-ai/vm0/commit/499e605c046f7f048c96f3ca6d8b257189aca40c))


### Miscellaneous Chores

* remove experimental_secrets/vars syntax sugar ([#1588](https://github.com/vm0-ai/vm0/issues/1588)) ([7960555](https://github.com/vm0-ai/vm0/commit/79605555ec153c21a689d0b15e61ab40e05ad073))

## [5.5.0](https://github.com/vm0-ai/vm0/compare/core-v5.4.0...core-v5.5.0) (2026-01-23)


### Features

* **platform:** add onboarding ui and model providers signal ([#1575](https://github.com/vm0-ai/vm0/issues/1575)) ([4e2c017](https://github.com/vm0-ai/vm0/commit/4e2c0173a258779e971dc4b7834746f0be63e1c5))


### Bug Fixes

* unify terminology from llm to model provider ([#1580](https://github.com/vm0-ai/vm0/issues/1580)) ([dfe6a2c](https://github.com/vm0-ai/vm0/commit/dfe6a2c99f9b8a0de02cb3afc902ae2eb57cefd3))

## [5.4.0](https://github.com/vm0-ai/vm0/compare/core-v5.3.1...core-v5.4.0) (2026-01-23)


### Features

* **cli:** add help text for credential acquisition in model-provider setup ([#1562](https://github.com/vm0-ai/vm0/issues/1562)) ([3230f08](https://github.com/vm0-ai/vm0/commit/3230f0872227319519e473ecc53b053d4673f03a)), closes [#1558](https://github.com/vm0-ai/vm0/issues/1558)
* **cli:** improve vm0 init onboarding with model-provider setup ([#1571](https://github.com/vm0-ai/vm0/issues/1571)) ([e4e4c23](https://github.com/vm0-ai/vm0/commit/e4e4c23c7d5681965f573e1795b360b5cc3d07b1))
* **platform:** add feature switches for sidebar navigation sections ([#1556](https://github.com/vm0-ai/vm0/issues/1556)) ([993375f](https://github.com/vm0-ai/vm0/commit/993375f342b4f11d6e8b050ac9c8b6dfdc27c410))

## [5.3.1](https://github.com/vm0-ai/vm0/compare/core-v5.3.0...core-v5.3.1) (2026-01-23)


### Bug Fixes

* **web:** cors, auth token identification, and scope error responses ([#1506](https://github.com/vm0-ai/vm0/issues/1506)) ([b14ec55](https://github.com/vm0-ai/vm0/commit/b14ec559743c9538af5f6294d6581fbaff15a434))

## [5.3.0](https://github.com/vm0-ai/vm0/compare/core-v5.2.0...core-v5.3.0) (2026-01-22)


### Features

* add cyclomatic complexity checking to eslint ([#1502](https://github.com/vm0-ai/vm0/issues/1502)) ([d3b2859](https://github.com/vm0-ai/vm0/commit/d3b2859ca7374964c78fc5a4f0a76566c01551e3))

## [5.2.0](https://github.com/vm0-ai/vm0/compare/core-v5.1.0...core-v5.2.0) (2026-01-22)


### Features

* **run:** integrate model provider with vm0 run command ([#1472](https://github.com/vm0-ai/vm0/issues/1472)) ([74c0a4c](https://github.com/vm0-ai/vm0/commit/74c0a4cfbc10683359065249dfbd9b8e282c2b84))

## [5.1.0](https://github.com/vm0-ai/vm0/compare/core-v5.0.0...core-v5.1.0) (2026-01-21)


### Features

* add model provider entity and CLI commands ([#1452](https://github.com/vm0-ai/vm0/issues/1452)) ([86900d2](https://github.com/vm0-ai/vm0/commit/86900d2aa26420e1b940c039a87755c3feda531b))

## [5.0.0](https://github.com/vm0-ai/vm0/compare/core-v4.9.0...core-v5.0.0) (2026-01-21)


### ⚠ BREAKING CHANGES

* The `provider` field in vm0.yaml has been renamed to `framework`. Users must update their vm0.yaml files to use `framework` instead of `provider`.

### Features

* rename provider to framework in vm0.yaml configuration ([#1430](https://github.com/vm0-ai/vm0/issues/1430)) ([e2a242e](https://github.com/vm0-ai/vm0/commit/e2a242ef2b9c337b29dc992524abf6ebf2181804))

## [4.9.0](https://github.com/vm0-ai/vm0/compare/core-v4.8.0...core-v4.9.0) (2026-01-21)


### Features

* **cli:** add experimental realtime event streaming with ably ([#1383](https://github.com/vm0-ai/vm0/issues/1383)) ([a37b177](https://github.com/vm0-ai/vm0/commit/a37b1776819c9c1653f214a513c206032e37af01))

## [4.8.0](https://github.com/vm0-ai/vm0/compare/core-v4.7.0...core-v4.8.0) (2026-01-20)


### Features

* **credentials:** add persistent credential management for third-party services ([#1303](https://github.com/vm0-ai/vm0/issues/1303)) ([ceff78a](https://github.com/vm0-ai/vm0/commit/ceff78a8285454f69ee3c25190c305795c6b327f))

## [4.7.0](https://github.com/vm0-ai/vm0/compare/core-v4.6.1...core-v4.7.0) (2026-01-20)


### Features

* add --debug-no-mock-claude flag for real Claude E2E tests ([#1324](https://github.com/vm0-ai/vm0/issues/1324)) ([f75cdb5](https://github.com/vm0-ai/vm0/commit/f75cdb5cc5f27b5979f4d8f882af5fdfdce9c07c))

## [4.6.1](https://github.com/vm0-ai/vm0/compare/core-v4.6.0...core-v4.6.1) (2026-01-19)


### Bug Fixes

* **sandbox:** use ignore for stdin to prevent claude code hang ([#1316](https://github.com/vm0-ai/vm0/issues/1316)) ([5e4a279](https://github.com/vm0-ai/vm0/commit/5e4a2790a79459a05da4430f8222f0fa23fd502c))

## [4.6.0](https://github.com/vm0-ai/vm0/compare/core-v4.5.0...core-v4.6.0) (2026-01-14)


### Features

* **schedule:** add api endpoint to view schedule run history ([#1204](https://github.com/vm0-ai/vm0/issues/1204)) ([c53f1a6](https://github.com/vm0-ai/vm0/commit/c53f1a664ecbf460727217364f62089eff1cc408))

## [4.5.0](https://github.com/vm0-ai/vm0/compare/core-v4.4.0...core-v4.5.0) (2026-01-14)


### Features

* **metrics:** add sandbox internal metrics for operation timing ([#1202](https://github.com/vm0-ai/vm0/issues/1202)) ([7134662](https://github.com/vm0-ai/vm0/commit/7134662d5351ef8debc795e9a1c1e61a86a7df4c)), closes [#1174](https://github.com/vm0-ai/vm0/issues/1174)

## [4.4.0](https://github.com/vm0-ai/vm0/compare/core-v4.3.0...core-v4.4.0) (2026-01-14)


### Features

* **schedule:** add vm0 schedule command for automated agent runs ([#1105](https://github.com/vm0-ai/vm0/issues/1105)) ([ecdc2c5](https://github.com/vm0-ai/vm0/commit/ecdc2c5c01ea1340aefdc8ea20407fce1c264a34))

## [4.3.0](https://github.com/vm0-ai/vm0/compare/core-v4.2.1...core-v4.3.0) (2026-01-13)


### Features

* **runner:** add benchmark command for VM performance testing ([#1171](https://github.com/vm0-ai/vm0/issues/1171)) ([b7ab24f](https://github.com/vm0-ai/vm0/commit/b7ab24f1fa24bef883e662f1610fa69c5ee9d838))


### Bug Fixes

* **cli:** quote version parameter to prevent scientific notation parsing ([#1155](https://github.com/vm0-ai/vm0/issues/1155)) ([792dbc1](https://github.com/vm0-ai/vm0/commit/792dbc15714fe788d9ae519dd7be0e8061046506))
* **docs:** trigger production deployment for cli reference updates ([#1173](https://github.com/vm0-ai/vm0/issues/1173)) ([57baf42](https://github.com/vm0-ai/vm0/commit/57baf42d83a19652c9db2881e48f50fd1a0054e6))

## [4.2.1](https://github.com/vm0-ai/vm0/compare/core-v4.2.0...core-v4.2.1) (2026-01-13)


### Bug Fixes

* **docs:** trigger production deployment for quick start updates ([#1142](https://github.com/vm0-ai/vm0/issues/1142)) ([f8fb029](https://github.com/vm0-ai/vm0/commit/f8fb029227bfc5151a5af30154a0cfb4bc28b480)), closes [#1118](https://github.com/vm0-ai/vm0/issues/1118)

## [4.2.0](https://github.com/vm0-ai/vm0/compare/core-v4.1.1...core-v4.2.0) (2026-01-12)


### Features

* **lifecycle:** add postCreateCommand hook and hardcode working_dir ([#1077](https://github.com/vm0-ai/vm0/issues/1077)) ([86f7077](https://github.com/vm0-ai/vm0/commit/86f70777701d2d8715edec620e804c9ceeea0bad))

## [4.1.1](https://github.com/vm0-ai/vm0/compare/core-v4.1.0...core-v4.1.1) (2026-01-11)


### Bug Fixes

* **runner:** support SNI-only mode network logs in experimental_firewall ([#1088](https://github.com/vm0-ai/vm0/issues/1088)) ([c8308ef](https://github.com/vm0-ai/vm0/commit/c8308ef3490b03069b2a65253ab2209c9ba30eac)), closes [#1063](https://github.com/vm0-ai/vm0/issues/1063)

## [4.1.0](https://github.com/vm0-ai/vm0/compare/core-v4.0.0...core-v4.1.0) (2026-01-10)


### Features

* remove v1 API create and delete endpoints for agents, volumes, artifacts ([#1062](https://github.com/vm0-ai/vm0/issues/1062)) ([b54697f](https://github.com/vm0-ai/vm0/commit/b54697fdfbee82e28de43d74bc2ac63403ea9ebe))

## [4.0.0](https://github.com/vm0-ai/vm0/compare/core-v3.4.0...core-v4.0.0) (2026-01-10)


### ⚠ BREAKING CHANGES

* experimental_network_security field removed from agent compose schema

### Code Refactoring

* remove deprecated experimental_network_security feature ([#1057](https://github.com/vm0-ai/vm0/issues/1057)) ([457864b](https://github.com/vm0-ai/vm0/commit/457864bcea4665b302f9f0df265233aa3f9270d5))

## [3.4.0](https://github.com/vm0-ai/vm0/compare/core-v3.3.0...core-v3.4.0) (2026-01-10)


### Features

* **api:** add name query parameter to GET /v1/agents ([#1044](https://github.com/vm0-ai/vm0/issues/1044)) ([8339227](https://github.com/vm0-ai/vm0/commit/83392274a34deb966d71dea8d2aaf0f3bb05671b)), closes [#1043](https://github.com/vm0-ai/vm0/issues/1043)
* **runner:** add experimental_firewall configuration with domain/IP rules ([#1027](https://github.com/vm0-ai/vm0/issues/1027)) ([18be77e](https://github.com/vm0-ai/vm0/commit/18be77e69f437e1f4cc536f7caf438bdf3321948))

## [3.3.0](https://github.com/vm0-ai/vm0/compare/core-v3.2.0...core-v3.3.0) (2026-01-09)


### Features

* **cli:** add vm0 agents list and inspect commands ([#1003](https://github.com/vm0-ai/vm0/issues/1003)) ([a214d3b](https://github.com/vm0-ai/vm0/commit/a214d3b08e5cb78d27033dc6b5e23601993472bc))
* **public-api:** add tokens api for self-service token management ([#1019](https://github.com/vm0-ai/vm0/issues/1019)) ([63c2195](https://github.com/vm0-ai/vm0/commit/63c21958b94d8ba9cda78fa355e8f82cbeac2075))
* **web:** add public api v1 foundation and infrastructure ([#997](https://github.com/vm0-ai/vm0/issues/997)) ([#1004](https://github.com/vm0-ai/vm0/issues/1004)) ([3a8dd44](https://github.com/vm0-ai/vm0/commit/3a8dd4400493a833f676441c0ebfef838cb18096))

## [3.2.0](https://github.com/vm0-ai/vm0/compare/core-v3.1.1...core-v3.2.0) (2026-01-09)


### Features

* **runner:** move network security proxy to runner host level ([#964](https://github.com/vm0-ai/vm0/issues/964)) ([6a77a51](https://github.com/vm0-ai/vm0/commit/6a77a51f8bec551b3ff8dec278456a2a53cd3aac))

## [3.1.1](https://github.com/vm0-ai/vm0/compare/core-v3.1.0...core-v3.1.1) (2026-01-09)


### Bug Fixes

* **docs:** trigger release for documentation updates ([#993](https://github.com/vm0-ai/vm0/issues/993)) ([1f3e2be](https://github.com/vm0-ai/vm0/commit/1f3e2be18c74219b2954c0d98a6456bf35b055ca))

## [3.1.0](https://github.com/vm0-ai/vm0/compare/core-v3.0.2...core-v3.1.0) (2026-01-08)


### Features

* replace custom image building with apps-based image selection ([#963](https://github.com/vm0-ai/vm0/issues/963)) ([231f9b0](https://github.com/vm0-ai/vm0/commit/231f9b0890b07baaa618be58a7da14cc52b0ec7d))

## [3.0.2](https://github.com/vm0-ai/vm0/compare/core-v3.0.1...core-v3.0.2) (2026-01-06)


### Bug Fixes

* handle jsonQuery parsing hex version IDs as numbers ([#926](https://github.com/vm0-ai/vm0/issues/926)) ([b8cd4f8](https://github.com/vm0-ai/vm0/commit/b8cd4f8480f8ae103559c2ffd5f48cce2581c315))

## [3.0.1](https://github.com/vm0-ai/vm0/compare/core-v3.0.0...core-v3.0.1) (2026-01-05)


### Bug Fixes

* **runner:** use config server url instead of claim response ([#921](https://github.com/vm0-ai/vm0/issues/921)) ([f7b2b54](https://github.com/vm0-ai/vm0/commit/f7b2b54e61e2dafed797be155c5ed8200f5789eb))

## [3.0.0](https://github.com/vm0-ai/vm0/compare/core-v2.6.0...core-v3.0.0) (2026-01-05)


### ⚠ BREAKING CHANGES

* **runner:** stub_mode config option removed

### Features

* **runner:** implement @vm0/runner MVP with firecracker execution ([#851](https://github.com/vm0-ai/vm0/issues/851)) ([d2437a2](https://github.com/vm0-ai/vm0/commit/d2437a2cdc7b9df240b26b5cbcb00bf17334b509))

## [2.6.0](https://github.com/vm0-ai/vm0/compare/core-v2.5.0...core-v2.6.0) (2026-01-04)


### Features

* **docs:** trigger release for product philosophy page ([#884](https://github.com/vm0-ai/vm0/issues/884)) ([45ec3a2](https://github.com/vm0-ai/vm0/commit/45ec3a296b4d4ac01b4ac1f0536692d1626c7551))
