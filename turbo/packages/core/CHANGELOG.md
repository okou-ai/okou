# Changelog

Older releases are archived by month:

- [2026-11](changelog/2026-11/CHANGELOG.md)
- [2026-10](changelog/2026-10/CHANGELOG.md)
- [2026-09](changelog/2026-09/CHANGELOG.md)
- [2026-08](changelog/2026-08/CHANGELOG.md)
- [2026-07](changelog/2026-07/CHANGELOG.md)
- [2026-06](changelog/2026-06/CHANGELOG.md)
- [2026-05](changelog/2026-05/CHANGELOG.md)
- [2026-04](changelog/2026-04/CHANGELOG.md)
- [2026-03](changelog/2026-03/CHANGELOG.md)
- [2026-02](changelog/2026-02/CHANGELOG.md)
- [2026-01](changelog/2026-01/CHANGELOG.md)
- [2025-12](changelog/2025-12/CHANGELOG.md)
- [2025-11](changelog/2025-11/CHANGELOG.md)
- [2025-08](changelog/2025-08/CHANGELOG.md)

## [8.1086.0](https://github.com/okou-ai/okou/compare/core-v8.1085.1...core-v8.1086.0) (2027-01-02)


### Features

* **platform:** add task-based builder onboarding ([#61480](https://github.com/okou-ai/okou/issues/61480)) ([4c720d4](https://github.com/okou-ai/okou/commit/4c720d4cd6fdce5ef5cfe0a2d4a0f579f4225f59))
* **platform:** ask work onboarding for industry and tools on one page ([#62307](https://github.com/okou-ai/okou/issues/62307)) ([22cd83c](https://github.com/okou-ai/okou/commit/22cd83c145c7b9ba07604bed13166c3b0a1a15d0))


### Bug Fixes

* **api:** preserve redacted call sites for failed R2 and S3 reads ([#62282](https://github.com/okou-ai/okou/issues/62282)) ([8657377](https://github.com/okou-ai/okou/commit/8657377352e3650f4f72c1c218e6218c5adf5bda))


### Refactoring

* **okou-node:** rename svc:fs tree transfer route and protocol to transfer ([#62286](https://github.com/okou-ai/okou/issues/62286)) ([f929438](https://github.com/okou-ai/okou/commit/f9294389fda9dbd3860f29867b4e6cd352418bf1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.10.0

## [8.1085.1](https://github.com/okou-ai/okou/compare/core-v8.1085.0...core-v8.1085.1) (2027-01-02)


### Performance Improvements

* **okou-node:** bypass node.js data plane and trim overwrite syscalls in svc:fs ([#62271](https://github.com/okou-ai/okou/issues/62271)) ([5afd797](https://github.com/okou-ai/okou/commit/5afd797d995b7870b3da1d75edc33fa7419d0854))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.9.0

## [8.1085.0](https://github.com/okou-ai/okou/compare/core-v8.1084.0...core-v8.1085.0) (2027-01-02)


### Features

* **platform:** add root-scoped voice recording behind beta switch ([#62254](https://github.com/okou-ai/okou/issues/62254)) ([9503e7b](https://github.com/okou-ai/okou/commit/9503e7bf48ef822a8c795ca536efa89c0c9a06ce))


### Refactoring

* **api:** retire the artifact upload format switch ([#62277](https://github.com/okou-ai/okou/issues/62277)) ([100210a](https://github.com/okou-ai/okou/commit/100210a9accf8cad05e1bccad84035bc85765a26))

## [8.1084.0](https://github.com/okou-ai/okou/compare/core-v8.1083.13...core-v8.1084.0) (2027-01-02)


### Features

* expire old approvals and add mac desktop approval popup ([#62172](https://github.com/okou-ai/okou/issues/62172)) ([9576dd4](https://github.com/okou-ai/okou/commit/9576dd498acd79d00634582207daa0024def2ac3))
* **runner:** pin grok build and bind direct cli requests to the run account ([#62171](https://github.com/okou-ai/okou/issues/62171)) ([43f31cc](https://github.com/okou-ai/okou/commit/43f31ccf6f15448259e292337cdb149b4d04037f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.8.0

## [8.1083.13](https://github.com/okou-ai/okou/compare/core-v8.1083.12...core-v8.1083.13) (2027-01-02)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.7.0

## [8.1083.12](https://github.com/okou-ai/okou/compare/core-v8.1083.11...core-v8.1083.12) (2027-01-01)


### Bug Fixes

* **app,node:** explain duplicate agent session names and illustrate unavailable states ([#62127](https://github.com/okou-ai/okou/issues/62127)) ([a463c42](https://github.com/okou-ai/okou/commit/a463c423a375c8411a6e044f1b79b0cdb40b7265))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.3

## [8.1083.11](https://github.com/okou-ai/okou/compare/core-v8.1083.10...core-v8.1083.11) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.2

## [8.1083.10](https://github.com/okou-ai/okou/compare/core-v8.1083.9...core-v8.1083.10) (2027-01-01)


### Refactoring

* remove skill import flow across api, app, onboarding, and android ([#62097](https://github.com/okou-ai/okou/issues/62097)) ([70f33b8](https://github.com/okou-ai/okou/commit/70f33b827a062d58e5bbc50f19b17a8851753197))
* retire twelve fully rolled out feature switches ([#62109](https://github.com/okou-ai/okou/issues/62109)) ([df60f03](https://github.com/okou-ai/okou/commit/df60f03026786afec5ab0d2b1db828d4d5bc1c90))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.1

## [8.1083.9](https://github.com/okou-ai/okou/compare/core-v8.1083.8...core-v8.1083.9) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.6.0

## [8.1083.8](https://github.com/okou-ai/okou/compare/core-v8.1083.7...core-v8.1083.8) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.5.0

## [8.1083.7](https://github.com/okou-ai/okou/compare/core-v8.1083.6...core-v8.1083.7) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.7

## [8.1083.6](https://github.com/okou-ai/okou/compare/core-v8.1083.5...core-v8.1083.6) (2027-01-01)


### Bug Fixes

* **api:** log redacted worker request exceptions ([#62031](https://github.com/okou-ai/okou/issues/62031)) ([0ce6c98](https://github.com/okou-ai/okou/commit/0ce6c98639477b32a26a2ac1436cdd3eecb9021a))

## [8.1083.5](https://github.com/okou-ai/okou/compare/core-v8.1083.4...core-v8.1083.5) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.6

## [8.1083.4](https://github.com/okou-ai/okou/compare/core-v8.1083.3...core-v8.1083.4) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.5

## [8.1083.3](https://github.com/okou-ai/okou/compare/core-v8.1083.2...core-v8.1083.3) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.4

## [8.1083.2](https://github.com/okou-ai/okou/compare/core-v8.1083.1...core-v8.1083.2) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.3

## [8.1083.1](https://github.com/okou-ai/okou/compare/core-v8.1083.0...core-v8.1083.1) (2027-01-01)


### Refactoring

* remove expired deployment compatibility ([#61988](https://github.com/okou-ai/okou/issues/61988)) ([274cfec](https://github.com/okou-ai/okou/commit/274cfec84332bcc70f3c7cbf257e88846ff89950))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.2

## [8.1083.0](https://github.com/okou-ai/okou/compare/core-v8.1082.0...core-v8.1083.0) (2026-12-31)


### Features

* **core:** release realtime drafts and sandbox peer services ([#61949](https://github.com/okou-ai/okou/issues/61949)) ([d4563f2](https://github.com/okou-ai/okou/commit/d4563f2b59e481131094c1f6387bf40017394b62))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.1

## [8.1082.0](https://github.com/okou-ai/okou/compare/core-v8.1081.0...core-v8.1082.0) (2026-12-31)


### Features

* connect active sandboxes for files, commands and loopback ports ([#61900](https://github.com/okou-ai/okou/issues/61900)) ([0ecd0d5](https://github.com/okou-ai/okou/commit/0ecd0d5f22663dc78edcaf688bbeb4afef0407c0))


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.0

## [8.1081.0](https://github.com/okou-ai/okou/compare/core-v8.1080.0...core-v8.1081.0) (2026-12-31)


### Features

* connect personal grok accounts with oauth device code behind a feature switch ([#61793](https://github.com/okou-ai/okou/issues/61793)) ([58d06c4](https://github.com/okou-ai/okou/commit/58d06c4930808b5e17f67f1f769a9d280c829b93))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.3.0

## [8.1080.0](https://github.com/okou-ai/okou/compare/core-v8.1079.2...core-v8.1080.0) (2026-12-31)


### Features

* review batch drive uploads in a chat card ([#61759](https://github.com/okou-ai/okou/issues/61759)) ([ab2eb95](https://github.com/okou-ai/okou/commit/ab2eb958d5c7852b996990d5468f13384c4910d2))


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.2.0

## [8.1079.2](https://github.com/okou-ai/okou/compare/core-v8.1079.1...core-v8.1079.2) (2026-12-31)


### Bug Fixes

* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))


### Refactoring

* retire the built-in connector sync feature switch ([#61811](https://github.com/okou-ai/okou/issues/61811)) ([8d694bb](https://github.com/okou-ai/okou/commit/8d694bb63d65a36580516d3064a6f910cebabd1d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.1.0

## [8.1079.1](https://github.com/okou-ai/okou/compare/core-v8.1079.0...core-v8.1079.1) (2026-12-31)


### Refactoring

* retire the personal device sync feature switch ([#61796](https://github.com/okou-ai/okou/issues/61796)) ([96ea30a](https://github.com/okou-ai/okou/commit/96ea30ad8e96457e3e8025944427d1cb6e56209b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.0.0

## [8.1079.0](https://github.com/okou-ai/okou/compare/core-v8.1078.1...core-v8.1079.0) (2026-12-31)


### Features

* enable built-in connector sync and notify members after account changes ([#61773](https://github.com/okou-ai/okou/issues/61773)) ([4c656a0](https://github.com/okou-ai/okou/commit/4c656a025a90e96cf08668c6613b54f8d2992a07))


### Bug Fixes

* **app:** apply image preview preferences when opening chat images ([#61770](https://github.com/okou-ai/okou/issues/61770)) ([6ee250a](https://github.com/okou-ai/okou/commit/6ee250a54cb22416f8d178a61dfd08346f2f8af5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.2

## [8.1078.1](https://github.com/okou-ai/okou/compare/core-v8.1078.0...core-v8.1078.1) (2026-12-31)


### Bug Fixes

* **okou-node:** preserve sandbox shutdown during tunnel handshakes ([#61662](https://github.com/okou-ai/okou/issues/61662)) ([4f47b46](https://github.com/okou-ai/okou/commit/4f47b464685ae418504137d1231018704e238f40))


### Refactoring

* **chat:** roll out media galleries and retire the feature switch ([#61182](https://github.com/okou-ai/okou/issues/61182)) ([35b4f98](https://github.com/okou-ai/okou/commit/35b4f98260e577dc490ff593c7a21dd7583213aa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.1

## [8.1078.0](https://github.com/okou-ai/okou/compare/core-v8.1077.0...core-v8.1078.0) (2026-12-31)


### Features

* **api:** proxy permitted http requests for connected accounts ([#61501](https://github.com/okou-ai/okou/issues/61501)) ([ed81a9a](https://github.com/okou-ai/okou/commit/ed81a9a46334fc77d0dee144196ad43b22612957))


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))
* use the existing iroh agent stream for session discovery ([#61761](https://github.com/okou-ai/okou/issues/61761)) ([095cc82](https://github.com/okou-ai/okou/commit/095cc8285d8d01d916e69d12e47948bd16c04568))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.0

## [8.1077.0](https://github.com/okou-ai/okou/compare/core-v8.1076.0...core-v8.1077.0) (2026-12-31)


### Features

* enable personal device sync and rank shared computers alongside owned devices ([#61764](https://github.com/okou-ai/okou/issues/61764)) ([169b5c6](https://github.com/okou-ai/okou/commit/169b5c62b75c13fdaa2acea934c7587154af1e2c))

## [8.1076.0](https://github.com/okou-ai/okou/compare/core-v8.1075.0...core-v8.1076.0) (2026-12-31)


### Features

* **core:** enable artifact upload format logging for everyone ([#61738](https://github.com/okou-ai/okou/issues/61738)) ([48e0130](https://github.com/okou-ai/okou/commit/48e0130beeda2ae9af2509fb68f9228683a9f729))
* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.137.0

## [8.1075.0](https://github.com/okou-ai/okou/compare/core-v8.1074.1...core-v8.1075.0) (2026-12-31)


### Features

* sync artifact favorites per workspace member across clients ([#61671](https://github.com/okou-ai/okou/issues/61671)) ([45be131](https://github.com/okou-ai/okou/commit/45be1318d1806d53b12d9dc61618cd4080b5f9b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.136.0

## [8.1074.1](https://github.com/okou-ai/okou/compare/core-v8.1074.0...core-v8.1074.1) (2026-12-31)


### Refactoring

* remove zoom connector feature switch ([#61731](https://github.com/okou-ai/okou/issues/61731)) ([320f580](https://github.com/okou-ai/okou/commit/320f580af350f988baccc4e4523e5c805cace146))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.135.0

## [8.1074.0](https://github.com/okou-ai/okou/compare/core-v8.1073.0...core-v8.1074.0) (2026-12-31)


### Features

* **app:** enable the campaign category in create by default ([#61719](https://github.com/okou-ai/okou/issues/61719)) ([0170896](https://github.com/okou-ai/okou/commit/0170896273a2615a03731757da2aefe902f86a82))
* rank local artifact mentions by chat, project and recent edits ([#61708](https://github.com/okou-ai/okou/issues/61708)) ([3ad9622](https://github.com/okou-ai/okou/commit/3ad96220b33e4d2f3808f65b5607941ecc7f6606))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.1

## [8.1073.0](https://github.com/okou-ai/okou/compare/core-v8.1072.0...core-v8.1073.0) (2026-12-31)


### Features

* **core:** enable Zoom OAuth by default ([#61687](https://github.com/okou-ai/okou/issues/61687)) ([58a31d1](https://github.com/okou-ai/okou/commit/58a31d14769ae785fc61ee90f5e2b582b6282e8d))
* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))
* steer active runs to wrap up on low subscription quota ([#61669](https://github.com/okou-ai/okou/issues/61669)) ([b19d54b](https://github.com/okou-ai/okou/commit/b19d54b051bee9051844f384345a83839a64a4c5))


### Bug Fixes

* **app:** pause live run diagnostics quietly on streaming timeouts ([#61649](https://github.com/okou-ai/okou/issues/61649)) ([bd551c5](https://github.com/okou-ai/okou/commit/bd551c588bffd14f867e0a96ff885d41ca3d157c))
* **cli:** put slide design guidance in presentation help ([#61444](https://github.com/okou-ai/okou/issues/61444)) ([6cd91e9](https://github.com/okou-ai/okou/commit/6cd91e99346fce461a03d4d61609c72142ce6ad8))
* **node:** report local bridge dial failures to the browser ([#61651](https://github.com/okou-ai/okou/issues/61651)) ([12f412b](https://github.com/okou-ai/okou/commit/12f412b1167c4f65b7aa33bcda4282291d1a19b4))


### Refactoring

* unify the google rollout for gmail, drive and slides ([#61150](https://github.com/okou-ai/okou/issues/61150)) ([9eb6acb](https://github.com/okou-ai/okou/commit/9eb6acbb4c9427d21adfff0459774e1763c38a42))
* use the personal artifact directory on all clients ([#61629](https://github.com/okou-ai/okou/issues/61629)) ([9d49d67](https://github.com/okou-ai/okou/commit/9d49d67de77a5aa1ce5fc9dc359b849b55c46572))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.0

## [8.1072.0](https://github.com/okou-ai/okou/compare/core-v8.1071.1...core-v8.1072.0) (2026-12-31)


### Features

* **browser:** make grouped cloud browser inputs available to everyone ([#61632](https://github.com/okou-ai/okou/issues/61632)) ([466bdb8](https://github.com/okou-ai/okou/commit/466bdb8ca94b7f6ee29c144a91b71f41e2086df2))
* **image:** enable qwen image 3.5 for everyone ([#61642](https://github.com/okou-ai/okou/issues/61642)) ([3a70d67](https://github.com/okou-ai/okou/commit/3a70d678babacf32961d29732671a8842d21bc4b))
* sync built-in connector accounts and permissions from member event streams ([#61589](https://github.com/okou-ai/okou/issues/61589)) ([25308cb](https://github.com/okou-ai/okou/commit/25308cbed82a46608e0c0706d9b74cd867c3f120))
* sync personal remote devices across web, ios and android ([#61588](https://github.com/okou-ai/okou/issues/61588)) ([ae3fb69](https://github.com/okou-ai/okou/commit/ae3fb69504b780083d6b20b0b43502ddaf4e7ebe))


### Bug Fixes

* **deps:** update ws and patch glob for sentry ([#61635](https://github.com/okou-ai/okou/issues/61635)) ([dd839ce](https://github.com/okou-ai/okou/commit/dd839ce134971be170c0dc0ceedf76119371afe1))
* **website:** pin the reduced-motion fix for frosted-scatter ([#61495](https://github.com/okou-ai/okou/issues/61495)) ([a192036](https://github.com/okou-ai/okou/commit/a1920366baeb0adedfa478acced6b5b8bf65c4e1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.133.0

## [8.1071.1](https://github.com/okou-ai/okou/compare/core-v8.1071.0...core-v8.1071.1) (2026-12-31)


### Bug Fixes

* **app:** show model icons in the existing chat reply avatar ([#61586](https://github.com/okou-ai/okou/issues/61586)) ([bf1a7d1](https://github.com/okou-ai/okou/commit/bf1a7d17bfce4133424288caaf6b3927a48c22a4))


### Refactoring

* remove standalone remote agent sessions ([#61584](https://github.com/okou-ai/okou/issues/61584)) ([7cdf5a3](https://github.com/okou-ai/okou/commit/7cdf5a33ebe1fa1195d49e2bab49bda6c631cf44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.1

## [8.1071.0](https://github.com/okou-ai/okou/compare/core-v8.1070.1...core-v8.1071.0) (2026-12-30)


### Features

* sync personal artifact lists across web, ios and android ([#61505](https://github.com/okou-ai/okou/issues/61505)) ([83eb526](https://github.com/okou-ai/okou/commit/83eb5260fae09f5cf79828e34debcd25bca24fa0))


### Refactoring

* **node:** remove eager sandbox relay binding after API rollout ([#61578](https://github.com/okou-ai/okou/issues/61578)) ([dc37887](https://github.com/okou-ai/okou/commit/dc378871abef88d1925aebfe92945c4bc59810f8)) [#60655](https://github.com/okou-ai/okou/issues/60655)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.0

## [8.1070.1](https://github.com/okou-ai/okou/compare/core-v8.1070.0...core-v8.1070.1) (2026-12-30)


### Performance Improvements

* **okou-node:** add adaptive block reuse for modified svc:fs transfers ([#61523](https://github.com/okou-ai/okou/issues/61523)) ([2ebc258](https://github.com/okou-ai/okou/commit/2ebc258348e6518a7439bfa5ba8ea13eca2f122d))

## [8.1070.0](https://github.com/okou-ai/okou/compare/core-v8.1069.0...core-v8.1070.0) (2026-12-30)


### Features

* **browser:** fill multiple single-character inputs from one field ([#61500](https://github.com/okou-ai/okou/issues/61500)) ([ea4bfc6](https://github.com/okou-ai/okou/commit/ea4bfc6bf55d34036bbb80f1aa661384fe062a9f))


### Bug Fixes

* **platform:** retire withdrawn run diagnostics through session handoff ([#61479](https://github.com/okou-ai/okou/issues/61479)) ([6c4ed24](https://github.com/okou-ai/okou/commit/6c4ed242f151e7fce9f9304b675a69d212d1b123))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.131.0

## [8.1069.0](https://github.com/okou-ai/okou/compare/core-v8.1068.1...core-v8.1069.0) (2026-12-30)


### Features

* **core:** enable skill terminology for staff workspaces ([#61516](https://github.com/okou-ai/okou/issues/61516)) ([4cbaa6a](https://github.com/okou-ai/okou/commit/4cbaa6a836fc3456facef7bc9f7dfee4c88cce27))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.130.0

## [8.1068.1](https://github.com/okou-ai/okou/compare/core-v8.1068.0...core-v8.1068.1) (2026-12-30)


### Bug Fixes

* **platform:** classify failures while opening live run diagnostics ([#61413](https://github.com/okou-ai/okou/issues/61413)) ([244242b](https://github.com/okou-ai/okou/commit/244242b834c937f133a4f908bf728e09a658b8f4))


### Refactoring

* retire nine fully rolled out feature switches ([#61433](https://github.com/okou-ai/okou/issues/61433)) ([7fbaef3](https://github.com/okou-ai/okou/commit/7fbaef3009b8f13a1f52335e321a19936b413709))

## [8.1068.0](https://github.com/okou-ai/okou/compare/core-v8.1067.0...core-v8.1068.0) (2026-12-30)


### Features

* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.129.0

## [8.1067.0](https://github.com/okou-ai/okou/compare/core-v8.1066.0...core-v8.1067.0) (2026-12-30)


### Features

* **app:** customize keyboard shortcuts by installed desktop platform ([#61462](https://github.com/okou-ai/okou/issues/61462)) ([996c324](https://github.com/okou-ai/okou/commit/996c32476607f306c38cd0ac1267b3c997c6cb7f))
* **app:** gate the client rename from workflows to skills ([#61451](https://github.com/okou-ai/okou/issues/61451)) ([8e36cb0](https://github.com/okou-ai/okou/commit/8e36cb04f6dd1d7f5770033d13fc060f240cae02))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.128.0

## [8.1066.0](https://github.com/okou-ai/okou/compare/core-v8.1065.0...core-v8.1066.0) (2026-12-30)


### Features

* **app:** unify workspace mode and move subscription token usage to alpha ([#61443](https://github.com/okou-ai/okou/issues/61443)) ([c9a7ca8](https://github.com/okou-ai/okou/commit/c9a7ca8580e6506ffe5cd8dad00cc5348a53da5c))
* **core:** release unified home, google postmaster and image preview modes ([#61452](https://github.com/okou-ai/okou/issues/61452)) ([c207f56](https://github.com/okou-ai/okou/commit/c207f56cec0ad52e3b85778f4dedbf6a3311b92d))


### Bug Fixes

* **core:** distinguish loopback cancellation from interrupted downloads ([#61439](https://github.com/okou-ai/okou/issues/61439)) ([114ed08](https://github.com/okou-ai/okou/commit/114ed08d5c8c910d54abd9255ca77b07b62bb70a))

## [8.1065.0](https://github.com/okou-ai/okou/compare/core-v8.1064.1...core-v8.1065.0) (2026-12-30)


### Features

* render subscription sign-in with ghostty and release google ai ([#61400](https://github.com/okou-ai/okou/issues/61400)) ([17c4182](https://github.com/okou-ai/okou/commit/17c41824e801514dede69be069af40104d004720))


### Bug Fixes

* **core:** return chat forms to beta ([#61422](https://github.com/okou-ai/okou/issues/61422)) ([66c67b9](https://github.com/okou-ai/okou/commit/66c67b9d7a84563e183969086592bfabe327e3f1))
* **node-tunnel:** correlate live diagnostics dial failures with sandbox relay state ([#61424](https://github.com/okou-ai/okou/issues/61424)) ([0e55aba](https://github.com/okou-ai/okou/commit/0e55aba3b047f9e31cb2ce1580ed63217b378ee9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.127.0

## [8.1064.1](https://github.com/okou-ai/okou/compare/core-v8.1064.0...core-v8.1064.1) (2026-12-30)


### Refactoring

* **app:** retire the composer website categories switch ([#61416](https://github.com/okou-ai/okou/issues/61416)) ([574ded2](https://github.com/okou-ai/okou/commit/574ded20f3ac3d8a3f757130265cf0a5475baee2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.126.0

## [8.1064.0](https://github.com/okou-ai/okou/compare/core-v8.1063.0...core-v8.1064.0) (2026-12-30)


### Features

* **app:** match terminal and agent colors to the workspace theme ([#61370](https://github.com/okou-ai/okou/issues/61370)) ([386347e](https://github.com/okou-ai/okou/commit/386347e71ed13b4d356756d06a4d4a7f540184c1))
* **chat:** roll out voice-only recording to all workspaces ([#61362](https://github.com/okou-ai/okou/issues/61362)) ([8b87128](https://github.com/okou-ai/okou/commit/8b871287671ede5f8df101dd2f99f6115ec00c96))


### Refactoring

* remove imagePanelThumbnails feature switch ([#61385](https://github.com/okou-ai/okou/issues/61385)) ([a350009](https://github.com/okou-ai/okou/commit/a350009a0742b6129ddb9e2dd62e644d2d3d05fe))

## [8.1063.0](https://github.com/okou-ai/okou/compare/core-v8.1062.2...core-v8.1063.0) (2026-12-30)


### Features

* **app:** add a unified workspace sidebar behind a beta switch ([#61329](https://github.com/okou-ai/okou/issues/61329)) ([f1074a7](https://github.com/okou-ai/okou/commit/f1074a779cdea1725c3dcc11486991e8fcb74a1c))


### Refactoring

* remove presentationTemplatePage feature switch ([#61346](https://github.com/okou-ai/okou/issues/61346)) ([f0b566f](https://github.com/okou-ai/okou/commit/f0b566fb9de2390a55637b63331ab98ea63b38d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.2

## [8.1062.2](https://github.com/okou-ai/okou/compare/core-v8.1062.1...core-v8.1062.2) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.1

## [8.1062.1](https://github.com/okou-ai/okou/compare/core-v8.1062.0...core-v8.1062.1) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.0

## [8.1062.0](https://github.com/okou-ai/okou/compare/core-v8.1061.0...core-v8.1062.0) (2026-12-30)


### Features

* **app:** pin the right panel across chats and pages ([#61257](https://github.com/okou-ai/okou/issues/61257)) ([6f2f393](https://github.com/okou-ai/okou/commit/6f2f393ca3a5b3c8d3236c9d2a660beae381f91e))

## [8.1061.0](https://github.com/okou-ai/okou/compare/core-v8.1060.0...core-v8.1061.0) (2026-12-30)


### Features

* **app:** add ten website templates with motion previews ([#61193](https://github.com/okou-ai/okou/issues/61193)) ([2c7252f](https://github.com/okou-ai/okou/commit/2c7252f8fa8cacb4a66c1900c1d679c78fe2c390))

## [8.1060.0](https://github.com/okou-ai/okou/compare/core-v8.1059.0...core-v8.1060.0) (2026-12-30)


### Features

* **desktop:** welcome users before opening their verified workspace ([#61185](https://github.com/okou-ai/okou/issues/61185)) ([b9f4bc7](https://github.com/okou-ai/okou/commit/b9f4bc792db08d891013d10676c31d691b04f748))
* **ios:** choose templates for slides, websites and images in a new chat ([#61254](https://github.com/okou-ai/okou/issues/61254)) ([9312fc8](https://github.com/okou-ai/okou/commit/9312fc8f812232a7ba09dae7db65510f7507c486))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.124.0

## [8.1059.0](https://github.com/okou-ai/okou/compare/core-v8.1058.0...core-v8.1059.0) (2026-12-29)


### Features

* **app:** show paired agent sessions above the home composer ([#60981](https://github.com/okou-ai/okou/issues/60981)) ([00c6802](https://github.com/okou-ai/okou/commit/00c6802eb88d2f0ee6152eb3c98d5777a3e38b1d))
* **connectors:** support google postmaster tools oauth ([#61108](https://github.com/okou-ai/okou/issues/61108)) ([ecee44b](https://github.com/okou-ai/okou/commit/ecee44b242b3786789476350dfb5d0b1f31c8fed))
* **core:** enable app store connect for everyone ([#61130](https://github.com/okou-ai/okou/issues/61130)) ([3b65fc4](https://github.com/okou-ai/okou/commit/3b65fc48bbd8aff4839355188fda7d43094f2ebd))
* install local coding agents from the computer panel ([#61163](https://github.com/okou-ai/okou/issues/61163)) ([70143cc](https://github.com/okou-ai/okou/commit/70143ccf273a643b39c88bf01798fc6905dc9462))
* order sidebar recents by latest run end ([#61181](https://github.com/okou-ai/okou/issues/61181)) ([2fdb528](https://github.com/okou-ai/okou/commit/2fdb5286c94423eeba848659ef570202288962a9))


### Refactoring

* **desktop:** retire the optional mac onboarding panels ([#61129](https://github.com/okou-ai/okou/issues/61129)) ([da8a754](https://github.com/okou-ai/okou/commit/da8a75428c39fd9222f9353291a2baf353f1af76))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.123.0

## [8.1058.0](https://github.com/okou-ai/okou/compare/core-v8.1057.1...core-v8.1058.0) (2026-12-29)


### Features

* **app:** toggle the right panel from desktop chat headers ([#61094](https://github.com/okou-ai/okou/issues/61094)) ([da07d7f](https://github.com/okou-ai/okou/commit/da07d7fd0a45b3d19ede669aa3f8bcdc0937c1c4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.122.0

## [8.1057.1](https://github.com/okou-ai/okou/compare/core-v8.1057.0...core-v8.1057.1) (2026-12-29)


### Bug Fixes

* open uploaded artifacts in google drive from the download menu ([#61061](https://github.com/okou-ai/okou/issues/61061)) ([b3de2c1](https://github.com/okou-ai/okou/commit/b3de2c1c192bdaa38bdc59ced7f39505cce81c52))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.1

## [8.1057.0](https://github.com/okou-ai/okou/compare/core-v8.1056.0...core-v8.1057.0) (2026-12-29)


### Features

* connect messaging integrations from chat and resume the task ([#60833](https://github.com/okou-ai/okou/issues/60833)) ([80a755c](https://github.com/okou-ai/okou/commit/80a755cb1485bf0af1d502fe17f8865caf23d8fe))
* **core:** enable desktop web chat by default for staff workspaces ([#61044](https://github.com/okou-ai/okou/issues/61044)) ([eea236a](https://github.com/okou-ai/okou/commit/eea236aaea90091e2deb42257aaacd31f4e1d915))


### Refactoring

* **app:** retire the hosted site account switching flag ([#61049](https://github.com/okou-ai/okou/issues/61049)) ([b564605](https://github.com/okou-ai/okou/commit/b564605a173428211bbaba4878acc992b5aa9fb1))
* remove the for you reflection feature switch ([#61004](https://github.com/okou-ai/okou/issues/61004)) ([f15eaaa](https://github.com/okou-ai/okou/commit/f15eaaa1718aa20e40c50f4d8b09c84c1c36ea35))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.0

## [8.1056.0](https://github.com/okou-ai/okou/compare/core-v8.1055.0...core-v8.1056.0) (2026-12-29)


### Features

* **app:** add a resizable recents panel below the chat list ([#60963](https://github.com/okou-ai/okou/issues/60963)) ([07b9f02](https://github.com/okou-ai/okou/commit/07b9f02d0a6277169a6c22b1a3b11ac04c9d6b03))

## [8.1055.0](https://github.com/okou-ai/okou/compare/core-v8.1054.0...core-v8.1055.0) (2026-12-29)


### Features

* **app:** follow the composer model in the new chat greeting ([#60964](https://github.com/okou-ai/okou/issues/60964)) ([e62cf60](https://github.com/okou-ai/okou/commit/e62cf6025b927e8eb9d18123cde8727a899d52ef))
* **app:** gate the unified build home behind a lab switch ([#60860](https://github.com/okou-ai/okou/issues/60860)) ([98f3a59](https://github.com/okou-ai/okou/commit/98f3a5957b1aaa74fe2a00a141ee8f5f21de3b53))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.120.0

## [8.1054.0](https://github.com/okou-ai/okou/compare/core-v8.1053.1...core-v8.1054.0) (2026-12-29)


### Features

* **core:** enable smooth mail draft expansion for everyone ([#60903](https://github.com/okou-ai/okou/issues/60903)) ([6b14bc5](https://github.com/okou-ai/okou/commit/6b14bc5e6b698776f7ab7443bea96822ab87df7b))


### Bug Fixes

* **core:** distinguish node shutdown during tunnel handshake and renewal ([#60873](https://github.com/okou-ai/okou/issues/60873)) ([8459dc5](https://github.com/okou-ai/okou/commit/8459dc5a1c428c3edbb84fd63f01795a5cadd57c))
* **platform:** preserve the cause of interrupted node subscription reads ([#60878](https://github.com/okou-ai/okou/issues/60878)) ([4c71c70](https://github.com/okou-ai/okou/commit/4c71c70b70aed35472e1ca071ea2b43a5c6d743d))


### Refactoring

* **app:** use one switch for image model guidance and native image tool copy ([#60901](https://github.com/okou-ai/okou/issues/60901)) ([065e592](https://github.com/okou-ai/okou/commit/065e592e94114ac76a74abadad04ae9166edbdfb))

## [8.1053.1](https://github.com/okou-ai/okou/compare/core-v8.1053.0...core-v8.1053.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.3

## [8.1053.0](https://github.com/okou-ai/okou/compare/core-v8.1052.0...core-v8.1053.0) (2026-12-29)


### Features

* **okou-node:** batch directory transfers and compare svc:fs with rsync in the cli ([#60753](https://github.com/okou-ai/okou/issues/60753)) ([5646080](https://github.com/okou-ai/okou/commit/564608099ea4f065df612d1dec0bab806f509b5d))

## [8.1052.0](https://github.com/okou-ai/okou/compare/core-v8.1051.1...core-v8.1052.0) (2026-12-29)


### Features

* **core:** enable presentation color themes for everyone ([#60859](https://github.com/okou-ai/okou/issues/60859)) ([52b77bc](https://github.com/okou-ai/okou/commit/52b77bc06647a14944def29bd08226ef3dfa9560))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.2

## [8.1051.1](https://github.com/okou-ai/okou/compare/core-v8.1051.0...core-v8.1051.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.1

## [8.1051.0](https://github.com/okou-ai/okou/compare/core-v8.1050.0...core-v8.1051.0) (2026-12-29)


### Features

* **app:** add challenge templates to create behind a feature switch ([#60505](https://github.com/okou-ai/okou/issues/60505)) ([7223b79](https://github.com/okou-ai/okou/commit/7223b7937a568f746ae71807d681bdd6f6195a78))

## [8.1050.0](https://github.com/okou-ai/okou/compare/core-v8.1049.1...core-v8.1050.0) (2026-12-28)


### Features

* decouple remote agent access from chat runs ([#60703](https://github.com/okou-ai/okou/issues/60703)) ([f033bb2](https://github.com/okou-ai/okou/commit/f033bb2904aac3c4b4a8a3da3acb551dbbe102cd))


### Bug Fixes

* **api:** unarchive chats on integration replies for all users ([#60721](https://github.com/okou-ai/okou/issues/60721)) ([3570f9a](https://github.com/okou-ai/okou/commit/3570f9a724c4849712649d07ae94cb6bbfce81ce))


### Refactoring

* **app:** retire four released chat and workspace switches ([#60707](https://github.com/okou-ai/okou/issues/60707)) ([dc75aa1](https://github.com/okou-ai/okou/commit/dc75aa14999a4ea81caf9c5f0e613312ce1ecea6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.0

## [8.1049.1](https://github.com/okou-ai/okou/compare/core-v8.1049.0...core-v8.1049.1) (2026-12-28)


### Bug Fixes

* **app:** show a fixed 16–35 seconds per slide for auto presentations ([#60624](https://github.com/okou-ai/okou/issues/60624)) ([714317c](https://github.com/okou-ai/okou/commit/714317c96de766dff1cbf2879d7e1de45e099701))


### Performance Improvements

* **node:** start sandbox relays on the first remote dial ([#60637](https://github.com/okou-ai/okou/issues/60637)) ([a54ef21](https://github.com/okou-ai/okou/commit/a54ef21fa5a073c0bad801bcf7203acf54b6c368))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.118.0

## [8.1049.0](https://github.com/okou-ai/okou/compare/core-v8.1048.0...core-v8.1049.0) (2026-12-28)


### Features

* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.117.0

## [8.1048.0](https://github.com/okou-ai/okou/compare/core-v8.1047.1...core-v8.1048.0) (2026-12-28)


### Features

* **core:** enable chatForms for everyone ([#60581](https://github.com/okou-ai/okou/issues/60581)) ([841e1c0](https://github.com/okou-ai/okou/commit/841e1c0f709aa7decd13be074acd7254511ffb0f))
* **core:** enable composer image categories for everyone ([#60579](https://github.com/okou-ai/okou/issues/60579)) ([16226e0](https://github.com/okou-ai/okou/commit/16226e0a04ccd75e0c5f88b1bc19a45973583f0d))
* **core:** enable composer website categories for everyone ([#60590](https://github.com/okou-ai/okou/issues/60590)) ([4643732](https://github.com/okou-ai/okou/commit/46437327ed07e886a2b17c0599ecc62a8b89ab93))


### Refactoring

* **app:** merge presentation color feature switches ([#60573](https://github.com/okou-ai/okou/issues/60573)) ([c029eb1](https://github.com/okou-ai/okou/commit/c029eb1de41af6b9f94db5ca9f90c037233ad53e))
* remove markdown html preview feature switch ([#60592](https://github.com/okou-ai/okou/issues/60592)) ([bd29e06](https://github.com/okou-ai/okou/commit/bd29e06a95a07e232beb11d91da97ab305778fa1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.1

## [8.1047.1](https://github.com/okou-ai/okou/compare/core-v8.1047.0...core-v8.1047.1) (2026-12-28)


### Bug Fixes

* **app:** restore hosted site access after switching accounts ([#59793](https://github.com/okou-ai/okou/issues/59793)) ([0bc7747](https://github.com/okou-ai/okou/commit/0bc7747fe9da0e6a4cb0ac32266c5e3596a93c06))
* **core:** distinguish tunnel handshake closure from caller cancellation ([#60466](https://github.com/okou-ai/okou/issues/60466)) ([664e705](https://github.com/okou-ai/okou/commit/664e7051bebeab9dd762dd54547cf86b92205bef))

## [8.1047.0](https://github.com/okou-ai/okou/compare/core-v8.1046.0...core-v8.1047.0) (2026-12-28)


### Features

* **presentation:** lock html-only built-in templates to web slides and verify pptx conversion ([#60543](https://github.com/okou-ai/okou/issues/60543)) ([b6b923f](https://github.com/okou-ai/okou/commit/b6b923fadb97823c87702dc8d25ea59cbcb4f0eb))


### Bug Fixes

* **platform:** distinguish node subscription loss from deliberate teardown ([#60478](https://github.com/okou-ai/okou/issues/60478)) ([fd376ec](https://github.com/okou-ai/okou/commit/fd376ec3b287d90c28f6050c45b44f3b48f80d2f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.0

## [8.1046.0](https://github.com/okou-ai/okou/compare/core-v8.1045.0...core-v8.1046.0) (2026-12-28)


### Features

* **core:** enable presentation template page for everyone ([#60526](https://github.com/okou-ai/okou/issues/60526)) ([8e90059](https://github.com/okou-ai/okou/commit/8e9005948f71d0cb3ce39034ad38b156c98ed485))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.115.0

## [8.1045.0](https://github.com/okou-ai/okou/compare/core-v8.1044.0...core-v8.1045.0) (2026-12-28)


### Features

* **app:** clarify native fallback and off copy for image generation ([#60520](https://github.com/okou-ai/okou/issues/60520)) ([5f678ca](https://github.com/okou-ai/okou/commit/5f678ca4c40464327748716a49e872dad2ddc4a3))
* **app:** fill presentation preview area behind staff feature switch ([#59716](https://github.com/okou-ai/okou/issues/59716)) ([4811662](https://github.com/okou-ai/okou/commit/4811662ce13ccc05fe1e35679a31dac3f5abb089))


### Bug Fixes

* **platform:** stop automatic redials after a bad local bridge reply ([#60476](https://github.com/okou-ai/okou/issues/60476)) ([d282363](https://github.com/okou-ai/okou/commit/d282363bbd2dba7178f8f62d86cb70f45a647e40))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.2

## [8.1044.0](https://github.com/okou-ai/okou/compare/core-v8.1043.0...core-v8.1044.0) (2026-12-28)


### Features

* **desktop:** start in chat and manage this mac from computer ([#60337](https://github.com/okou-ai/okou/issues/60337)) ([fec324a](https://github.com/okou-ai/okou/commit/fec324ac2fa7971654fa652dd573d1802ef06710))
* **preview:** use the shared api gateway for pull requests and staging ([#60395](https://github.com/okou-ai/okou/issues/60395)) ([561fd48](https://github.com/okou-ai/okou/commit/561fd4824d95173e72d2218f9da847bf3f84b985))


### Bug Fixes

* **core:** preserve cancellation during node tunnel handshakes ([#60487](https://github.com/okou-ai/okou/issues/60487)) ([dc6ba9a](https://github.com/okou-ai/okou/commit/dc6ba9afb3dcb829c537e0cfc5a576c4bfe7186d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.1

## [8.1043.0](https://github.com/okou-ai/okou/compare/core-v8.1042.0...core-v8.1043.0) (2026-12-28)


### Features

* **node:** add portable file management to the v3 file service ([#60242](https://github.com/okou-ai/okou/issues/60242)) ([9f5f2b5](https://github.com/okou-ai/okou/commit/9f5f2b5954348e60e5d5e21087928d9ecd1d6095))


### Bug Fixes

* **wechat:** retain provider error messages for delivery diagnostics ([#60460](https://github.com/okou-ai/okou/issues/60460)) ([127b20c](https://github.com/okou-ai/okou/commit/127b20c47a900fc51c67e7f9efc8c76a097a01ff))

## [8.1042.0](https://github.com/okou-ai/okou/compare/core-v8.1041.1...core-v8.1042.0) (2026-12-28)


### Features

* **core:** enable workspace computers by default for everyone ([#60343](https://github.com/okou-ai/okou/issues/60343)) ([971e3e1](https://github.com/okou-ai/okou/commit/971e3e138f19275dcbbdedd6734519042ef30859))
* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.0

## [8.1041.1](https://github.com/okou-ai/okou/compare/core-v8.1041.0...core-v8.1041.1) (2026-12-27)


### Bug Fixes

* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))
* isolate hosted site delivery for each preview environment ([#60328](https://github.com/okou-ai/okou/issues/60328)) ([54dcc83](https://github.com/okou-ai/okou/commit/54dcc836b21e60fbf78228278e47167b4072ddd0))


### Refactoring

* **platform:** keep api clients out of query state ([#60216](https://github.com/okou-ai/okou/issues/60216)) ([eb82d92](https://github.com/okou-ai/okou/commit/eb82d92ec14c0226780586176cea88afbf57fd10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.113.0

## [8.1041.0](https://github.com/okou-ai/okou/compare/core-v8.1040.0...core-v8.1041.0) (2026-12-27)


### Features

* add a voice-only recording option to chat composers ([#60237](https://github.com/okou-ai/okou/issues/60237)) ([96e09b5](https://github.com/okou-ai/okou/commit/96e09b510e3365f090bf8213d47c04e85680c2b4))
* **app:** hide okou avatars in chat replies behind an alpha switch ([#60221](https://github.com/okou-ai/okou/issues/60221)) ([21ac5b0](https://github.com/okou-ai/okou/commit/21ac5b01d01267ca478af2db5518563e8e1ada75))
* **app:** separate remote devices from workspace cloud computers ([#60238](https://github.com/okou-ai/okou/issues/60238)) ([d5f6e7a](https://github.com/okou-ai/okou/commit/d5f6e7a1a3a9b98bc7bc05a80c6712f43df97d30))

## [8.1040.0](https://github.com/okou-ai/okou/compare/core-v8.1039.2...core-v8.1040.0) (2026-12-27)


### Features

* **desktop:** open a signed-in web window from the mac status page ([#59648](https://github.com/okou-ai/okou/issues/59648)) ([3e6fac8](https://github.com/okou-ai/okou/commit/3e6fac8b80c286f9df3cab94668e508f4ca83da2))


### Refactoring

* **core:** remove expired website template archive compatibility ([#60212](https://github.com/okou-ai/okou/issues/60212)) ([b058c49](https://github.com/okou-ai/okou/commit/b058c496a5f2884495053849250cad2b93d1b467))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.112.0

## [8.1039.2](https://github.com/okou-ai/okou/compare/core-v8.1039.1...core-v8.1039.2) (2026-12-26)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.3

## [8.1039.1](https://github.com/okou-ai/okou/compare/core-v8.1039.0...core-v8.1039.1) (2026-12-26)


### Refactoring

* **local-agent:** remove legacy hook-based local-agent stack ([#59744](https://github.com/okou-ai/okou/issues/59744)) ([585b8cd](https://github.com/okou-ai/okou/commit/585b8cd4b28e52eb8fa80f13b2d99f548057ac44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.2

## [8.1039.0](https://github.com/okou-ai/okou/compare/core-v8.1038.0...core-v8.1039.0) (2026-12-26)


### Features

* **app:** collapse long sent user messages behind staff switch ([#59719](https://github.com/okou-ai/okou/issues/59719)) ([651bb15](https://github.com/okou-ai/okou/commit/651bb15a4b6defb23011131f40ffd9ec78da2d68))

## [8.1038.0](https://github.com/okou-ai/okou/compare/core-v8.1037.0...core-v8.1038.0) (2026-12-25)


### Features

* **app:** remember the choice between image dialog and sidebar ([#59829](https://github.com/okou-ai/okou/issues/59829)) ([d71442a](https://github.com/okou-ai/okou/commit/d71442a735b33bc67415d59e972c849508fbac0d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.1

## [8.1037.0](https://github.com/okou-ai/okou/compare/core-v8.1036.0...core-v8.1037.0) (2026-12-25)


### Features

* **desktop:** connect subscriptions and open a local project during mac setup ([#59756](https://github.com/okou-ai/okou/issues/59756)) ([2a845d4](https://github.com/okou-ai/okou/commit/2a845d41e3127cef71f30d0e4939ddc08db78cbd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.0

## [8.1036.0](https://github.com/okou-ai/okou/compare/core-v8.1035.0...core-v8.1036.0) (2026-12-25)


### Features

* **app:** support quoting chat images and website cards ([#59732](https://github.com/okou-ai/okou/issues/59732)) ([cffc115](https://github.com/okou-ai/okou/commit/cffc115d48235501eb455918fc7c3e800e50ba3f))

## [8.1035.0](https://github.com/okou-ai/okou/compare/core-v8.1034.0...core-v8.1035.0) (2026-12-25)


### Features

* **app:** add color swatch preview trigger on presentation templates ([#59715](https://github.com/okou-ai/okou/issues/59715)) ([5002b22](https://github.com/okou-ai/okou/commit/5002b2254977f3601f4476ca634c885e8dc44c75))
* **app:** add thumbnail strip to chat image preview panel ([#59720](https://github.com/okou-ai/okou/issues/59720)) ([c362894](https://github.com/okou-ai/okou/commit/c362894a0536a27a9591cc871e8cb60677dfad5e))
* **platform:** add hover copy card for external links in chat replies ([#59731](https://github.com/okou-ai/okou/issues/59731)) ([402f84c](https://github.com/okou-ai/okou/commit/402f84c09a5521a68327c663fa5a6a33318401be))

## [8.1034.0](https://github.com/okou-ai/okou/compare/core-v8.1033.5...core-v8.1034.0) (2026-12-25)


### Features

* roll out git panel to everyone and gate local coding agents behind beta switch ([#59636](https://github.com/okou-ai/okou/issues/59636)) ([b12b0d9](https://github.com/okou-ai/okou/commit/b12b0d9e8fb1d2c7e4605b4394b564d9e41385e8))

## [8.1033.5](https://github.com/okou-ai/okou/compare/core-v8.1033.4...core-v8.1033.5) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.3

## [8.1033.4](https://github.com/okou-ai/okou/compare/core-v8.1033.3...core-v8.1033.4) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.2

## [8.1033.3](https://github.com/okou-ai/okou/compare/core-v8.1033.2...core-v8.1033.3) (2026-12-25)


### Bug Fixes

* **platform:** refine local panel agent lifecycle, subscriptions, and ui primitives ([#59468](https://github.com/okou-ai/okou/issues/59468)) ([8c43267](https://github.com/okou-ai/okou/commit/8c4326756c2ae5c5e90367e6c1c9c13aad624254))

## [8.1033.2](https://github.com/okou-ai/okou/compare/core-v8.1033.1...core-v8.1033.2) (2026-12-25)


### Bug Fixes

* **api:** limit the google workspace mcp requirement to gmail ([#59543](https://github.com/okou-ai/okou/issues/59543)) ([3bbfbbd](https://github.com/okou-ai/okou/commit/3bbfbbdb9526e1a4bb336c8e454c4054c7fc4b10))

## [8.1033.1](https://github.com/okou-ai/okou/compare/core-v8.1033.0...core-v8.1033.1) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.1

## [8.1033.0](https://github.com/okou-ai/okou/compare/core-v8.1032.5...core-v8.1033.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))
* **app:** add new year templates and a shared holiday studio ([#59174](https://github.com/okou-ai/okou/issues/59174)) ([3059573](https://github.com/okou-ai/okou/commit/3059573704622c1942a2e56df749a31b22070354))
* **core:** enable google oauth remediation by default for staff ([#59299](https://github.com/okou-ai/okou/issues/59299)) ([7ab5544](https://github.com/okou-ai/okou/commit/7ab55443324af910f55a8d68db618a5f49c02faa))
* **core:** enable reply model logos and the workspace panel shortcut for everyone ([#59316](https://github.com/okou-ai/okou/issues/59316)) ([6e09d7d](https://github.com/okou-ai/okou/commit/6e09d7d7a1107126377750e2f968234bb08f61dc))
* **core:** enable session restore by default for staff workspaces ([#59355](https://github.com/okou-ai/okou/issues/59355)) ([f0976ef](https://github.com/okou-ai/okou/commit/f0976efa6180b4d511e5053a4fbaed7017977e85))


### Refactoring

* remove redundant timeouts and make mcp deadline tests deterministic ([#59431](https://github.com/okou-ai/okou/issues/59431)) ([77708c9](https://github.com/okou-ai/okou/commit/77708c92ab62662bf7d06b39b9b82e141c0f5047))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.0

## [8.1032.5](https://github.com/okou-ai/okou/compare/core-v8.1032.4...core-v8.1032.5) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.4

## [8.1032.4](https://github.com/okou-ai/okou/compare/core-v8.1032.3...core-v8.1032.4) (2026-12-24)


### Bug Fixes

* **app:** measure email draft details before expanding batch rows ([#59272](https://github.com/okou-ai/okou/issues/59272)) ([7b4e8a2](https://github.com/okou-ai/okou/commit/7b4e8a2dc1f7e583b241d1576689531ccf977f4b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.3

## [8.1032.3](https://github.com/okou-ai/okou/compare/core-v8.1032.2...core-v8.1032.3) (2026-12-24)


### Bug Fixes

* **app:** attribute artifact referrals in plausible ([#59248](https://github.com/okou-ai/okou/issues/59248)) ([bb38702](https://github.com/okou-ai/okou/commit/bb387024c640d614c73b843487b56b06abc7c431))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.2

## [8.1032.2](https://github.com/okou-ai/okou/compare/core-v8.1032.1...core-v8.1032.2) (2026-12-24)


### Bug Fixes

* **app:** show the active harness version in technical run stats ([#59231](https://github.com/okou-ai/okou/issues/59231)) ([580bdae](https://github.com/okou-ai/okou/commit/580bdaed248a90f10587552b13af731cbb42f057))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.1

## [8.1032.1](https://github.com/okou-ai/okou/compare/core-v8.1032.0...core-v8.1032.1) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.0

## [8.1032.0](https://github.com/okou-ai/okou/compare/core-v8.1031.0...core-v8.1032.0) (2026-12-24)


### Features

* **app:** toggle the workspace panel with a keyboard shortcut ([#59197](https://github.com/okou-ai/okou/issues/59197)) ([fdf4144](https://github.com/okou-ai/okou/commit/fdf41446eb8258e3d2d92f0dcac3507f8f3e19d4))
* **core:** roll out reply avatars, project git status and token usage to external beta batch 1 ([#59170](https://github.com/okou-ai/okou/issues/59170)) ([e48d318](https://github.com/okou-ai/okou/commit/e48d318e6eed7a3f6780760c9162ebfe06efb622))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.1

## [8.1031.0](https://github.com/okou-ai/okou/compare/core-v8.1030.2...core-v8.1031.0) (2026-12-24)


### Features

* **app:** shorten onboarding for developer landing page visitors ([#58962](https://github.com/okou-ai/okou/issues/58962)) ([26c5ed0](https://github.com/okou-ai/okou/commit/26c5ed026e621d97d10e69d384db63d7c4125e62))
* **core:** enable holiday templates for everyone ([#59167](https://github.com/okou-ai/okou/issues/59167)) ([c73184d](https://github.com/okou-ai/okou/commit/c73184db40eaed9ad08804dda4473bc239edf11a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.0

## [8.1030.2](https://github.com/okou-ai/okou/compare/core-v8.1030.1...core-v8.1030.2) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.107.0

## [8.1030.1](https://github.com/okou-ai/okou/compare/core-v8.1030.0...core-v8.1030.1) (2026-12-24)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.1

## [8.1030.0](https://github.com/okou-ai/okou/compare/core-v8.1029.1...core-v8.1030.0) (2026-12-23)


### Features

* **app:** promote reply model avatars to beta and label active runs ([#59069](https://github.com/okou-ai/okou/issues/59069)) ([5557696](https://github.com/okou-ai/okou/commit/555769660cc2d1d4154391752c2ad15c94aaf576))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.0

## [8.1029.1](https://github.com/okou-ai/okou/compare/core-v8.1029.0...core-v8.1029.1) (2026-12-23)


### Bug Fixes

* **app:** gate panel persistence across page navigation behind a beta switch ([#59056](https://github.com/okou-ai/okou/issues/59056)) ([abefb2e](https://github.com/okou-ai/okou/commit/abefb2e1165e6cd9b5d295ecc87cead0853867e2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.1

## [8.1029.0](https://github.com/okou-ai/okou/compare/core-v8.1028.0...core-v8.1029.0) (2026-12-23)


### Features

* **android:** import desktop skills into the workflow catalog ([#58993](https://github.com/okou-ai/okou/issues/58993)) ([5fab1da](https://github.com/okou-ai/okou/commit/5fab1dad862ceaa5dd7a010ed1fc690cd845a014))
* **core:** enable holidayTemplates for staff workspaces ([#58989](https://github.com/okou-ai/okou/issues/58989)) ([e7e8082](https://github.com/okou-ai/okou/commit/e7e8082f3dc86852d4963099414785ddc3f098a4))
* review local project git changes over the node filesystem ([#58816](https://github.com/okou-ai/okou/issues/58816)) ([b3c9e6a](https://github.com/okou-ai/okou/commit/b3c9e6a4d6cef3a53cfcd215710d1a8f9fc3bbf3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.0

## [8.1028.0](https://github.com/okou-ai/okou/compare/core-v8.1027.1...core-v8.1028.0) (2026-12-23)


### Features

* **app:** show model logos on chat replies behind an alpha switch ([#58966](https://github.com/okou-ai/okou/issues/58966)) ([089eb59](https://github.com/okou-ai/okou/commit/089eb5906c0aebe3a03633bc3be5ea9e859f4f57))
* **chat:** show inline images and videos in responsive galleries ([#58781](https://github.com/okou-ai/okou/issues/58781)) ([4eaa644](https://github.com/okou-ai/okou/commit/4eaa6445e343b636a4ead5a5991ceccdb2a2bcb5))
* **website:** list the new website templates first ([#58977](https://github.com/okou-ai/okou/issues/58977)) ([24b508f](https://github.com/okou-ai/okou/commit/24b508f1a90cbb3f0fd8388201c58edc246f3847))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.104.0

## [8.1027.1](https://github.com/okou-ai/okou/compare/core-v8.1027.0...core-v8.1027.1) (2026-12-23)


### Bug Fixes

* **android:** preserve cross-device references in chat drafts ([#58501](https://github.com/okou-ai/okou/issues/58501)) ([1f7a30a](https://github.com/okou-ai/okou/commit/1f7a30af79a8ed4ac4315480fadc8d93f1fc4e69))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.1

## [8.1027.0](https://github.com/okou-ai/okou/compare/core-v8.1026.1...core-v8.1027.0) (2026-12-23)


### Features

* **core:** enable the okou chrome extension beta for staff by default ([#58916](https://github.com/okou-ai/okou/issues/58916)) ([3f6357c](https://github.com/okou-ai/okou/commit/3f6357ce560bc8d0a68815787b473fe1a8bcefdb))
* **ios:** release computers in add to chat and retire both composer switches ([#58915](https://github.com/okou-ai/okou/issues/58915)) ([30fc6f8](https://github.com/okou-ai/okou/commit/30fc6f8faabae2b18f79871c5463d7a4280ce4a0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.0

## [8.1026.1](https://github.com/okou-ai/okou/compare/core-v8.1026.0...core-v8.1026.1) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.102.0

## [8.1026.0](https://github.com/okou-ai/okou/compare/core-v8.1025.3...core-v8.1026.0) (2026-12-23)


### Features

* **app:** add usage hints to the image model picker ([#58858](https://github.com/okou-ai/okou/issues/58858)) ([2d01ca7](https://github.com/okou-ai/okou/commit/2d01ca7b03b543c97d08e3ff1779bc80d8d8faed))


### Refactoring

* retire the lark official bot integration ([#58868](https://github.com/okou-ai/okou/issues/58868)) ([f04f452](https://github.com/okou-ai/okou/commit/f04f452fe25e64725afaf908bc87daf33023f939))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.1

## [8.1025.3](https://github.com/okou-ai/okou/compare/core-v8.1025.2...core-v8.1025.3) (2026-12-23)


### Bug Fixes

* **api:** redact database errors in shared logs ([#58833](https://github.com/okou-ai/okou/issues/58833)) ([4d5171c](https://github.com/okou-ai/okou/commit/4d5171c750d6b8fcf2e77278b520ce92b320d5b3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.0

## [8.1025.2](https://github.com/okou-ai/okou/compare/core-v8.1025.1...core-v8.1025.2) (2026-12-23)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.100.0

## [8.1025.1](https://github.com/okou-ai/okou/compare/core-v8.1025.0...core-v8.1025.1) (2026-12-23)


### Bug Fixes

* **core:** preserve bundle file modes on cloudflare workers ([#58767](https://github.com/okou-ai/okou/issues/58767)) ([4043a8e](https://github.com/okou-ai/okou/commit/4043a8e3ead0bf80bc22fd59054f799c97a6e7e5))

## [8.1025.0](https://github.com/okou-ai/okou/compare/core-v8.1024.0...core-v8.1025.0) (2026-12-22)


### Features

* **desktop:** add a computers tab and native remote desktop viewer ([#58730](https://github.com/okou-ai/okou/issues/58730)) ([97bdfae](https://github.com/okou-ai/okou/commit/97bdfaeeec6b6ff28f1806842591ffc761650ba8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.99.0

## [8.1024.0](https://github.com/okou-ai/okou/compare/core-v8.1023.0...core-v8.1024.0) (2026-12-22)


### Features

* **api:** capture committed template usage in posthog ([#58644](https://github.com/okou-ai/okou/issues/58644)) ([fc67bfb](https://github.com/okou-ai/okou/commit/fc67bfbb493daca9e06d39a82ca391e162c04484))
* **api:** record artifact format on upload completion requests ([#58621](https://github.com/okou-ai/okou/issues/58621)) ([3ec3287](https://github.com/okou-ai/okou/commit/3ec328724618d98ec4732fd4464f7631f5b42918))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.98.0

## [8.1023.0](https://github.com/okou-ai/okou/compare/core-v8.1022.0...core-v8.1023.0) (2026-12-22)


### Features

* **core:** enable markdown html previews by default for everyone ([#58620](https://github.com/okou-ai/okou/issues/58620)) ([a99192e](https://github.com/okou-ai/okou/commit/a99192eb27ecd7d4be08fd09fe1afd879c3b4e13))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.5

## [8.1022.0](https://github.com/okou-ai/okou/compare/core-v8.1021.0...core-v8.1022.0) (2026-12-22)


### Features

* **connectors:** support google oauth for the chrome web store ([#58542](https://github.com/okou-ai/okou/issues/58542)) ([06c109e](https://github.com/okou-ai/okou/commit/06c109e1c980bae7e3cca69a398bd06da93078e6))
* **website:** add 13 website templates and motion covers to both create entry points ([#58205](https://github.com/okou-ai/okou/issues/58205)) ([80e0c8e](https://github.com/okou-ai/okou/commit/80e0c8e58e035ee988aa18768e32ef41a74840ef))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.4

## [8.1021.0](https://github.com/okou-ai/okou/compare/core-v8.1020.0...core-v8.1021.0) (2026-12-22)


### Features

* **ios:** mention computers in chat and preserve device references in drafts ([#58519](https://github.com/okou-ai/okou/issues/58519)) ([01ea207](https://github.com/okou-ai/okou/commit/01ea207c0a44c89c317f29e7d935333ecd7123e6))


### Refactoring

* **node:** share v3 host handlers and retire exact tcp grants ([#58516](https://github.com/okou-ai/okou/issues/58516)) ([ff793af](https://github.com/okou-ai/okou/commit/ff793af32b67b44b2054fcf2c6e203ce2fbd8f77))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.3

## [8.1020.0](https://github.com/okou-ai/okou/compare/core-v8.1019.2...core-v8.1020.0) (2026-12-22)


### Features

* **desktop:** name new chrome tab groups after the task ([#58544](https://github.com/okou-ai/okou/issues/58544)) ([8bf6592](https://github.com/okou-ai/okou/commit/8bf6592b68ddb792d1b0c1b59321a9708e02c79a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.2

## [8.1019.2](https://github.com/okou-ai/okou/compare/core-v8.1019.1...core-v8.1019.2) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.1

## [8.1019.1](https://github.com/okou-ai/okou/compare/core-v8.1019.0...core-v8.1019.1) (2026-12-22)


### Bug Fixes

* **api:** route proactive runs through their dedicated OpenRouter preset ([#58530](https://github.com/okou-ai/okou/issues/58530)) ([aa78c10](https://github.com/okou-ai/okou/commit/aa78c10ab1a1c422ea9ba75f895541d91709753f))


### Refactoring

* **auth:** keep only conditional permissions in run tokens ([#58481](https://github.com/okou-ai/okou/issues/58481)) ([f7c1a21](https://github.com/okou-ai/okou/commit/f7c1a2191a937a2ae5641cdcfac0f18a4212c72f))


### Performance Improvements

* **chat:** replay thread snapshots from events and freeze visibility at creation ([#58480](https://github.com/okou-ai/okou/issues/58480)) ([29212fc](https://github.com/okou-ai/okou/commit/29212fc39209928d531f88d82e6e8b43e44655e9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.0

## [8.1019.0](https://github.com/okou-ai/okou/compare/core-v8.1018.1...core-v8.1019.0) (2026-12-22)


### Features

* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.96.0

## [8.1018.1](https://github.com/okou-ai/okou/compare/core-v8.1018.0...core-v8.1018.1) (2026-12-22)


### Refactoring

* **node:** switch hosts and thread pipes to the shared v3 protocol ([#58455](https://github.com/okou-ai/okou/issues/58455)) ([09d1e28](https://github.com/okou-ai/okou/commit/09d1e28a7c60460659813a0cbd210a29de40ec13))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.95.0

## [8.1018.0](https://github.com/okou-ai/okou/compare/core-v8.1017.1...core-v8.1018.0) (2026-12-22)


### Features

* **api:** collect complexity labels for auto run estimates ([#58283](https://github.com/okou-ai/okou/issues/58283)) ([fbbd2d8](https://github.com/okou-ai/okou/commit/fbbd2d8e0a742719286a2679641da3429dcc4a77))
* **ios:** add a switch for opening computers from the chat attachment menu ([#58406](https://github.com/okou-ai/okou/issues/58406)) ([ec4cde9](https://github.com/okou-ai/okou/commit/ec4cde9e02b4bdf2a6707a0fdfb9d34642c26278))
* **presentation:** enable native pptx for ambient and cmf styles ([#58295](https://github.com/okou-ai/okou/issues/58295)) ([6c6ba63](https://github.com/okou-ai/okou/commit/6c6ba63e94ac43705482102aa6763ad0e44e5aaa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.94.0

## [8.1017.1](https://github.com/okou-ai/okou/compare/core-v8.1017.0...core-v8.1017.1) (2026-12-22)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.93.0

## [8.1017.0](https://github.com/okou-ai/okou/compare/core-v8.1016.1...core-v8.1017.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))


### Refactoring

* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.92.0

## [8.1016.1](https://github.com/okou-ai/okou/compare/core-v8.1016.0...core-v8.1016.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.1

## [8.1016.0](https://github.com/okou-ai/okou/compare/core-v8.1015.2...core-v8.1016.0) (2026-12-21)


### Features

* **app:** enable markdown footnotes for everyone and remove the switch ([#58267](https://github.com/okou-ai/okou/issues/58267)) ([fcd7296](https://github.com/okou-ai/okou/commit/fcd7296a04f79cf85ef30efec389b8a439e9accd))
* **presentation:** register ambient and cmf native pptx archives for release ([#58279](https://github.com/okou-ai/okou/issues/58279)) ([835a997](https://github.com/okou-ai/okou/commit/835a9973d7a9253924f174b38a5ca78fff5c7644))


### Bug Fixes

* **api:** keep native codex questions in chat as text ([#58268](https://github.com/okou-ai/okou/issues/58268)) ([4821f7a](https://github.com/okou-ai/okou/commit/4821f7af76e42af236d5cbfcf732957ffb71fbc4))


### Refactoring

* **app:** unify website categories and video previews under one switch ([#58266](https://github.com/okou-ai/okou/issues/58266)) ([f288c73](https://github.com/okou-ai/okou/commit/f288c7370b46d12f63941c7f5245169fd06c5027))
* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.0

## [8.1015.2](https://github.com/okou-ai/okou/compare/core-v8.1015.1...core-v8.1015.2) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.90.0

## [8.1015.1](https://github.com/okou-ai/okou/compare/core-v8.1015.0...core-v8.1015.1) (2026-12-21)


### Refactoring

* retire sandbox leases in favor of thread nodes (release 3) ([#58031](https://github.com/okou-ai/okou/issues/58031)) ([61248bf](https://github.com/okou-ai/okou/commit/61248bfc57630dee400d2b10203dc68bf62e9ce0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.89.0

## [8.1015.0](https://github.com/okou-ai/okou/compare/core-v8.1014.0...core-v8.1015.0) (2026-12-21)


### Features

* **app:** add seven styles to the 3d & technical image category ([#57592](https://github.com/okou-ai/okou/issues/57592)) ([f0c7782](https://github.com/okou-ai/okou/commit/f0c7782edcd6499e1ca1bee60d3466d4bbb09f17))


### Refactoring

* **api:** move cron jobs to cloudflare and retire the traffic split ([#58085](https://github.com/okou-ai/okou/issues/58085)) ([98203bd](https://github.com/okou-ai/okou/commit/98203bd8ffb0e4378f7ffded94e15d34bad58a72))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.88.0

## [8.1014.0](https://github.com/okou-ai/okou/compare/core-v8.1013.0...core-v8.1014.0) (2026-12-21)


### Features

* **app:** add six material finish styles to product & material ([#57650](https://github.com/okou-ai/okou/issues/57650)) ([a8e3cb4](https://github.com/okou-ai/okou/commit/a8e3cb499917f45c5af9cbd4349ccd6e90327896))

## [8.1013.0](https://github.com/okou-ai/okou/compare/core-v8.1012.0...core-v8.1013.0) (2026-12-21)


### Features

* **core:** enable thread nodes by default for eligible runs ([#58077](https://github.com/okou-ai/okou/issues/58077)) ([5b7449d](https://github.com/okou-ai/okou/commit/5b7449d990e001cc2e8537008c612844aa88bf64))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.87.0

## [8.1012.0](https://github.com/okou-ai/okou/compare/core-v8.1011.0...core-v8.1012.0) (2026-12-21)


### Features

* **android:** sync official template previews from core ([#58028](https://github.com/okou-ai/okou/issues/58028)) ([bcae9a9](https://github.com/okou-ai/okou/commit/bcae9a96c1bc62c8371aebd1d702905a84ded644))

## [8.1011.0](https://github.com/okou-ai/okou/compare/core-v8.1010.0...core-v8.1011.0) (2026-12-20)


### Features

* connect sandbox services through run-owned thread nodes ([#58002](https://github.com/okou-ai/okou/issues/58002)) ([99e338e](https://github.com/okou-ai/okou/commit/99e338ebcffa77a1daaa6a29f7ff26d1d6743abe))
* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))


### Refactoring

* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.86.0

## [8.1010.0](https://github.com/okou-ai/okou/compare/core-v8.1009.0...core-v8.1010.0) (2026-12-20)


### Features

* **api:** prepare thread-addressed sandbox nodes and instance-bound tickets ([#57948](https://github.com/okou-ai/okou/issues/57948)) ([3be330e](https://github.com/okou-ai/okou/commit/3be330e69a3fb2c9d02af56ce511a9e72bfaa356))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.85.0

## [8.1009.0](https://github.com/okou-ai/okou/compare/core-v8.1008.0...core-v8.1009.0) (2026-12-20)


### Features

* **api:** use workers for previews, add lab routing and fix app store connect signing ([#57936](https://github.com/okou-ai/okou/issues/57936)) ([2f15667](https://github.com/okou-ai/okou/commit/2f15667d817dff79edd7cf024f76602ddd297c07))
* **app:** preview image templates and create six-page brand guides ([#57972](https://github.com/okou-ai/okou/issues/57972)) ([6224934](https://github.com/okou-ai/okou/commit/6224934d27fd429feda49168037b42e06a664774))
* **app:** roll out the enterprise plan card to everyone ([#57966](https://github.com/okou-ai/okou/issues/57966)) ([7f72b04](https://github.com/okou-ai/okou/commit/7f72b046afebf5447478ec3f9b3264a24e50d21e))
* **app:** roll out the tools settings cards to everyone ([#57968](https://github.com/okou-ai/okou/issues/57968)) ([85f3a3c](https://github.com/okou-ai/okou/commit/85f3a3cdd24b43dcaa10282d1de7f8185bbb713a))


### Performance Improvements

* load system guides on demand instead of mounting startup skills ([#57967](https://github.com/okou-ai/okou/issues/57967)) ([a85b883](https://github.com/okou-ai/okou/commit/a85b883f6be35516bf40996d1e388b88ca7f8701))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.84.0

## [8.1008.0](https://github.com/okou-ai/okou/compare/core-v8.1007.0...core-v8.1008.0) (2026-12-20)


### Features

* localize relay regions from the authorized tunnel directory ([#57951](https://github.com/okou-ai/okou/issues/57951)) ([0c2a90b](https://github.com/okou-ai/okou/commit/0c2a90b8257b5396ae1910f17e6f571aa70613b7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.83.0

## [8.1007.0](https://github.com/okou-ai/okou/compare/core-v8.1006.1...core-v8.1007.0) (2026-12-20)


### Features

* enable session output RPC by default for everyone ([#57930](https://github.com/okou-ai/okou/issues/57930)) ([84b25e1](https://github.com/okou-ai/okou/commit/84b25e14fa1b476ee08aca43c461712d38408d6d))
* keep for you suggestions current with passive inner voice ([#57924](https://github.com/okou-ai/okou/issues/57924)) ([1c37c14](https://github.com/okou-ai/okou/commit/1c37c14d5df627f8deb041bcca8e20d164f0d574))


### Refactoring

* retire legacy device access and simplify tunnel streams and skill parsing ([#57897](https://github.com/okou-ai/okou/issues/57897)) ([081268e](https://github.com/okou-ai/okou/commit/081268e6bde6a009acddcb6236840ca2085b319e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.82.0

## [8.1006.1](https://github.com/okou-ai/okou/compare/core-v8.1006.0...core-v8.1006.1) (2026-12-20)


### Bug Fixes

* **tunnel:** bound local websocket buffers for the quic bridge ([#57892](https://github.com/okou-ai/okou/issues/57892)) ([8d8fb6a](https://github.com/okou-ai/okou/commit/8d8fb6a0ef72bf7b9efc34e6c003aeb57b126fb9))

## [8.1006.0](https://github.com/okou-ai/okou/compare/core-v8.1005.1...core-v8.1006.0) (2026-12-20)


### Features

* authorize custom iroh relay domains through Stripe subscription scopes ([#57894](https://github.com/okou-ai/okou/issues/57894)) ([7aaaea1](https://github.com/okou-ai/okou/commit/7aaaea151b3ef3d4e48986d325e445732020e00f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.81.0

## [8.1005.1](https://github.com/okou-ai/okou/compare/core-v8.1005.0...core-v8.1005.1) (2026-12-20)


### Refactoring

* **runner:** retire startup template mounts ([#57875](https://github.com/okou-ai/okou/issues/57875)) ([af97cf4](https://github.com/okou-ai/okou/commit/af97cf49bb11b021e84d9dda68a16e32c9c92a76))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.1

## [8.1005.0](https://github.com/okou-ai/okou/compare/core-v8.1004.2...core-v8.1005.0) (2026-12-19)


### Features

* enable connector inner voice hints for everyone ([#57810](https://github.com/okou-ai/okou/issues/57810)) ([17fcdae](https://github.com/okou-ai/okou/commit/17fcdae594c4add8c907222c177f3d36ff936fab))
* **ios:** open computer desktops and terminals from settings and chat ([#57745](https://github.com/okou-ai/okou/issues/57745)) ([6b4c548](https://github.com/okou-ai/okou/commit/6b4c54806237f037fbbd22c53c5fe1db56cee0fb))


### Refactoring

* **chat:** remove instant mode and its stored data ([#57793](https://github.com/okou-ai/okou/issues/57793)) ([e0653a8](https://github.com/okou-ai/okou/commit/e0653a8bc2198d1ba017d8a23f9562c7c2fe1ddb))
* **chat:** resolve selected run resources on demand through the cli ([#57815](https://github.com/okou-ai/okou/issues/57815)) ([12e4cc7](https://github.com/okou-ai/okou/commit/12e4cc78b3dfd19c84cc19ab95cde27e8ad39663))
* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))


### Performance Improvements

* publish session output from the runner behind a beta switch ([#57816](https://github.com/okou-ai/okou/issues/57816)) ([33b4284](https://github.com/okou-ai/okou/commit/33b4284076d20b76c8f59562f237eef9b14cab17))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.0

## [8.1004.2](https://github.com/okou-ai/okou/compare/core-v8.1004.1...core-v8.1004.2) (2026-12-19)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.1

## [8.1004.1](https://github.com/okou-ai/okou/compare/core-v8.1004.0...core-v8.1004.1) (2026-12-19)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.0

## [8.1004.0](https://github.com/okou-ai/okou/compare/core-v8.1003.0...core-v8.1004.0) (2026-12-19)


### Features

* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))
* **tunnel:** bridge chrome v3 control sessions through local iroh ([#57739](https://github.com/okou-ai/okou/issues/57739)) ([216ae76](https://github.com/okou-ai/okou/commit/216ae76f69468b8772dc95b300482b659e3e96a1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.78.0

## [8.1003.0](https://github.com/okou-ai/okou/compare/core-v8.1002.0...core-v8.1003.0) (2026-12-19)


### Features

* **app:** open account settings in a standalone clerk dialog ([#57710](https://github.com/okou-ai/okou/issues/57710)) ([c4d54e0](https://github.com/okou-ai/okou/commit/c4d54e03f104f6d20756de711334d0f941e8f603))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0

## [8.1002.0](https://github.com/okou-ai/okou/compare/core-v8.1001.0...core-v8.1002.0) (2026-12-19)


### Features

* promote realtime drafts to beta ([#57692](https://github.com/okou-ai/okou/issues/57692)) ([fa963c5](https://github.com/okou-ai/okou/commit/fa963c5fa5f8404ed4cb48943e3207703741bf90))


### Bug Fixes

* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.1

## [8.1001.0](https://github.com/okou-ai/okou/compare/core-v8.1000.0...core-v8.1001.0) (2026-12-18)


### Features

* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **node:** replace custom tunnel, ticket and file handling with standard libraries ([#57666](https://github.com/okou-ai/okou/issues/57666)) ([da650bf](https://github.com/okou-ai/okou/commit/da650bf2c0e4063b28573fcdf0794544a29ece7c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.0

## [8.1000.0](https://github.com/okou-ai/okou/compare/core-v8.999.0...core-v8.1000.0) (2026-12-18)


### Features

* **app:** extend the preview-first template page to all create entry points ([#57636](https://github.com/okou-ai/okou/issues/57636)) ([9cb8417](https://github.com/okou-ai/okou/commit/9cb841775dc6e576d20ba9b25f69141f34f0c65f))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.75.0

## [8.999.0](https://github.com/okou-ai/okou/compare/core-v8.998.2...core-v8.999.0) (2026-12-18)


### Features

* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.74.0

## [8.998.2](https://github.com/okou-ai/okou/compare/core-v8.998.1...core-v8.998.2) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.73.0

## [8.998.1](https://github.com/okou-ai/okou/compare/core-v8.998.0...core-v8.998.1) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.1

## [8.998.0](https://github.com/okou-ai/okou/compare/core-v8.997.1...core-v8.998.0) (2026-12-18)


### Features

* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))


### Bug Fixes

* **remote-desktop:** show live iroh rtt and relay details for tunnel v3 ([#57590](https://github.com/okou-ai/okou/issues/57590)) ([5687e6e](https://github.com/okou-ai/okou/commit/5687e6e09aee691a59209c6d8702a5403a5d5ac4))


### Refactoring

* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.0

## [8.997.1](https://github.com/okou-ai/okou/compare/core-v8.997.0...core-v8.997.1) (2026-12-18)


### Refactoring

* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.71.0

## [8.997.0](https://github.com/okou-ai/okou/compare/core-v8.996.0...core-v8.997.0) (2026-12-18)


### Features

* **app:** add eight material & finish cube covers and move screen print to poster ([#57474](https://github.com/okou-ai/okou/issues/57474)) ([131796f](https://github.com/okou-ai/okou/commit/131796fa6bcafc4b9a497157390374a4411df7cc))

## [8.996.0](https://github.com/okou-ai/okou/compare/core-v8.995.0...core-v8.996.0) (2026-12-18)


### Features

* **app:** add five styles to the product & material image category ([#57380](https://github.com/okou-ai/okou/issues/57380)) ([e36a617](https://github.com/okou-ai/okou/commit/e36a617b09aa9876e89830d2d7fd5d73043fa759))
* **app:** show inline chat forms one question at a time ([#57509](https://github.com/okou-ai/okou/issues/57509)) ([b2aaa91](https://github.com/okou-ai/okou/commit/b2aaa916efb3d44da92530c6736e3794b5c474c1))


### Refactoring

* remove newTemplate feature switch ([#57515](https://github.com/okou-ai/okou/issues/57515)) ([e5c4bd9](https://github.com/okou-ai/okou/commit/e5c4bd98e0b161f7a26dfd04faa94ec9105056c8))
* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.70.0

## [8.995.0](https://github.com/okou-ai/okou/compare/core-v8.994.0...core-v8.995.0) (2026-12-18)


### Features

* **node-tunnel:** roll out tunnel v3 beta with bounded quic receive windows ([#57535](https://github.com/okou-ai/okou/issues/57535)) ([cd35707](https://github.com/okou-ai/okou/commit/cd357076dacd029443e1ee174c483858b7813463))


### Bug Fixes

* **api:** preserve nested error causes and claude dual-failure context in logs ([#57477](https://github.com/okou-ai/okou/issues/57477)) ([384518c](https://github.com/okou-ai/okou/commit/384518c10f2c7492cbb199e837bfe9b81947e6c8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.69.0

## [8.994.0](https://github.com/okou-ai/okou/compare/core-v8.993.0...core-v8.994.0) (2026-12-18)


### Features

* **connectors:** gate managed gmail mcp oauth for staff ([#57500](https://github.com/okou-ai/okou/issues/57500)) ([18883cf](https://github.com/okou-ai/okou/commit/18883cfec48b61630955344b74873ff7eee90823))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.68.0

## [8.993.0](https://github.com/okou-ai/okou/compare/core-v8.992.0...core-v8.993.0) (2026-12-18)


### Features

* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))

## [8.992.0](https://github.com/okou-ai/okou/compare/core-v8.991.1...core-v8.992.0) (2026-12-17)


### Features

* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))


### Bug Fixes

* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.67.0

## [8.991.1](https://github.com/okou-ai/okou/compare/core-v8.991.0...core-v8.991.1) (2026-12-17)


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.1

## [8.991.0](https://github.com/okou-ai/okou/compare/core-v8.990.1...core-v8.991.0) (2026-12-17)


### Features

* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.0

## [8.990.1](https://github.com/okou-ai/okou/compare/core-v8.990.0...core-v8.990.1) (2026-12-17)


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.65.0

## [8.990.0](https://github.com/okou-ai/okou/compare/core-v8.989.0...core-v8.990.0) (2026-12-17)


### Features

* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.64.0

## [8.989.0](https://github.com/okou-ai/okou/compare/core-v8.988.1...core-v8.989.0) (2026-12-17)


### Features

* enable workflow recap by default for all workspaces ([#57315](https://github.com/okou-ai/okou/issues/57315)) ([fd59c34](https://github.com/okou-ai/okou/commit/fd59c349f346d6185bdcf46516f8bbe8f4412e0d))

## [8.988.1](https://github.com/okou-ai/okou/compare/core-v8.988.0...core-v8.988.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.63.0

## [8.988.0](https://github.com/okou-ai/okou/compare/core-v8.987.1...core-v8.988.0) (2026-12-17)


### Features

* **core:** register internal google oauth remediation switch ([#57284](https://github.com/okou-ai/okou/issues/57284)) ([290a196](https://github.com/okou-ai/okou/commit/290a196c325a8b8424208028e549984047cc05d5))

## [8.987.1](https://github.com/okou-ai/okou/compare/core-v8.987.0...core-v8.987.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.62.0

## [8.987.0](https://github.com/okou-ai/okou/compare/core-v8.986.4...core-v8.987.0) (2026-12-17)


### Features

* **app:** add enterprise sales card to the plan chooser ([#57071](https://github.com/okou-ai/okou/issues/57071)) ([25c17c1](https://github.com/okou-ai/okou/commit/25c17c1071f73e56b9f1e703e0fdd4d109e7c359))

## [8.986.4](https://github.com/okou-ai/okou/compare/core-v8.986.3...core-v8.986.4) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.4

## [8.986.3](https://github.com/okou-ai/okou/compare/core-v8.986.2...core-v8.986.3) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.3

## [8.986.2](https://github.com/okou-ai/okou/compare/core-v8.986.1...core-v8.986.2) (2026-12-17)


### Refactoring

* retire legacy node ably transport ([#57204](https://github.com/okou-ai/okou/issues/57204)) ([ea9c145](https://github.com/okou-ai/okou/commit/ea9c145fc73f99d0296df5dfb62428dff8526172))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.2

## [8.986.1](https://github.com/okou-ai/okou/compare/core-v8.986.0...core-v8.986.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.1

## [8.986.0](https://github.com/okou-ai/okou/compare/core-v8.985.1...core-v8.986.0) (2026-12-16)


### Features

* release computer access limits and move pi delegation to alpha ([#57159](https://github.com/okou-ai/okou/issues/57159)) ([889e11a](https://github.com/okou-ai/okou/commit/889e11a4e39d7875c05cb65af5643e6290c4dd7f))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.0

## [8.985.1](https://github.com/okou-ai/okou/compare/core-v8.985.0...core-v8.985.1) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.1

## [8.985.0](https://github.com/okou-ai/okou/compare/core-v8.984.0...core-v8.985.0) (2026-12-16)


### Features

* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))


### Refactoring

* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.0

## [8.984.0](https://github.com/okou-ai/okou/compare/core-v8.983.0...core-v8.984.0) (2026-12-16)


### Features

* **app:** add five styles to the 3d & technical image category ([#57087](https://github.com/okou-ai/okou/issues/57087)) ([60c9d1c](https://github.com/okou-ai/okou/commit/60c9d1ca830647cec017a1d520b5134608e8a072))
* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.59.0

## [8.983.0](https://github.com/okou-ai/okou/compare/core-v8.982.0...core-v8.983.0) (2026-12-16)


### Features

* **core:** enable composer image categories for staff ([#57093](https://github.com/okou-ai/okou/issues/57093)) ([839da76](https://github.com/okou-ai/okou/commit/839da76d441735ac0d04ed8eafdd44160cda370c))
* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.58.0

## [8.982.0](https://github.com/okou-ai/okou/compare/core-v8.981.0...core-v8.982.0) (2026-12-16)


### Features

* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.57.0

## [8.981.0](https://github.com/okou-ai/okou/compare/core-v8.980.0...core-v8.981.0) (2026-12-16)


### Features

* **app:** add image category tabs and six poster templates ([#56993](https://github.com/okou-ai/okou/issues/56993)) ([ad21076](https://github.com/okou-ai/okou/commit/ad2107656974fe055343aeeebfc9549e476a4193))
* **core:** enable composer website categories for staff workspaces ([#57022](https://github.com/okou-ai/okou/issues/57022)) ([05ffc17](https://github.com/okou-ai/okou/commit/05ffc172fe65c7d33fd60a465663b01a50f424fb))


### Refactoring

* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.56.0

## [8.980.0](https://github.com/okou-ai/okou/compare/core-v8.979.0...core-v8.980.0) (2026-12-16)


### Features

* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.55.0

## [8.979.0](https://github.com/okou-ai/okou/compare/core-v8.978.1...core-v8.979.0) (2026-12-16)


### Features

* **app:** autoplay visible website template previews ([#56890](https://github.com/okou-ai/okou/issues/56890)) ([59ebc37](https://github.com/okou-ai/okou/commit/59ebc375b6391aefa7b2a708394b94326f5fdc8e))


### Refactoring

* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.54.0

## [8.978.1](https://github.com/okou-ai/okou/compare/core-v8.978.0...core-v8.978.1) (2026-12-16)


### Bug Fixes

* **app:** rename newTemplate switch and fix HTML preview themes and inline images ([#56917](https://github.com/okou-ai/okou/issues/56917)) ([a164229](https://github.com/okou-ai/okou/commit/a1642296467f9a139fd0b824d727a38cc6c3fa1a))

## [8.978.0](https://github.com/okou-ai/okou/compare/core-v8.977.0...core-v8.978.0) (2026-12-16)


### Features

* **app:** toggle image generation from the composer model picker ([#56929](https://github.com/okou-ai/okou/issues/56929)) ([e4b5e42](https://github.com/okou-ai/okou/commit/e4b5e4297b02d81111b9bd78875f443e7b6c6a96))
* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))

## [8.977.0](https://github.com/okou-ai/okou/compare/core-v8.976.0...core-v8.977.0) (2026-12-16)


### Features

* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))
* **presentation:** deliver pptx from selected html-only templates ([#56891](https://github.com/okou-ai/okou/issues/56891)) ([2532014](https://github.com/okou-ai/okou/commit/2532014cb3a1ef1a2e7c34c7850ee8d2952a4068))


### Refactoring

* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* rename the live progress switch for all agents ([#56893](https://github.com/okou-ai/okou/issues/56893)) ([2f03766](https://github.com/okou-ai/okou/commit/2f037668b6b78f1b6ec751ee8ad5049beda3254e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.53.0

## [8.976.0](https://github.com/okou-ai/okou/compare/core-v8.975.2...core-v8.976.0) (2026-12-16)


### Features

* **presentation:** add mediterranean presentation template ([#56678](https://github.com/okou-ai/okou/issues/56678)) ([a7f05f3](https://github.com/okou-ai/okou/commit/a7f05f3abc6955727db8e2133e99a6804ab47492))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.52.0

## [8.975.2](https://github.com/okou-ai/okou/compare/core-v8.975.1...core-v8.975.2) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.2

## [8.975.1](https://github.com/okou-ai/okou/compare/core-v8.975.0...core-v8.975.1) (2026-12-16)


### Refactoring

* retire five released computer and workspace feature switches ([#56825](https://github.com/okou-ai/okou/issues/56825)) ([3277263](https://github.com/okou-ai/okou/commit/3277263857da0384e04aa86f14194eab1a378b2b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.1

## [8.975.0](https://github.com/okou-ai/okou/compare/core-v8.974.2...core-v8.975.0) (2026-12-16)


### Features

* move node presence, wakes and signaling to pipe durable objects ([#56820](https://github.com/okou-ai/okou/issues/56820)) ([ad4793b](https://github.com/okou-ai/okou/commit/ad4793b06a1b48fc3092b90fd1b74d81337d6bf7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.0

## [8.974.2](https://github.com/okou-ai/okou/compare/core-v8.974.1...core-v8.974.2) (2026-12-16)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.2

## [8.974.1](https://github.com/okou-ai/okou/compare/core-v8.974.0...core-v8.974.1) (2026-12-15)


### Refactoring

* **app:** keep For you visible when the feed is empty ([#56743](https://github.com/okou-ai/okou/issues/56743)) ([22ccf01](https://github.com/okou-ai/okou/commit/22ccf01e7c8594568b5b765318c3f630b27f4675))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.1

## [8.974.0](https://github.com/okou-ai/okou/compare/core-v8.973.0...core-v8.974.0) (2026-12-15)


### Features

* authorize peer sandbox agent pipes with chat-event:write ([#56798](https://github.com/okou-ai/okou/issues/56798)) ([81f42cd](https://github.com/okou-ai/okou/commit/81f42cdb262495f9d6a9a4407d65d900a5ff897a))
* **cli:** support pi delegation and subagent results over svc:agent ([#56795](https://github.com/okou-ai/okou/issues/56795)) ([75984c5](https://github.com/okou-ai/okou/commit/75984c5fcd83257cc0f3d4f7f29d73dd6ca01620))
* release sandbox peer pipes to all users ([#56793](https://github.com/okou-ai/okou/issues/56793)) ([ff1202b](https://github.com/okou-ai/okou/commit/ff1202b74194018fc9efe9b87d26446052fc6b67))
* report live claude code subagents and plans in the thinking popover ([#56773](https://github.com/okou-ai/okou/issues/56773)) ([5d7bb6e](https://github.com/okou-ai/okou/commit/5d7bb6e079cf4734fbad15c15b6bfaa69595a78f))
* share clipboard content over paired desktop sessions ([#56791](https://github.com/okou-ai/okou/issues/56791)) ([02b3beb](https://github.com/okou-ai/okou/commit/02b3beb5ef3459518a628357d30967c4cd8cb3c6))


### Refactoring

* eliminate dead parameters, branches, and unused metadata fields across app and api ([#56812](https://github.com/okou-ai/okou/issues/56812)) ([ea16d2c](https://github.com/okou-ai/okou/commit/ea16d2c95ca88b710cc5b297a72cd83fa02b10c9))
* eliminate redundant queries, action-block fan-out and dead exports ([#56805](https://github.com/okou-ai/okou/issues/56805)) ([0f8983a](https://github.com/okou-ai/okou/commit/0f8983a3c4dbc81f7e8d33d6d87a82879045437c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.0

## [8.973.0](https://github.com/okou-ai/okou/compare/core-v8.972.0...core-v8.973.0) (2026-12-15)


### Features

* add desktop resolution controls, adaptive video bitrate and smoother input ([#56769](https://github.com/okou-ai/okou/issues/56769)) ([321bc77](https://github.com/okou-ai/okou/commit/321bc77ddc76fd149b8a880c35c70593f600d869))


### Refactoring

* eliminate redundant sql queries, banking polling fanout, and dead code ([#56788](https://github.com/okou-ai/okou/issues/56788)) ([44b8745](https://github.com/okou-ai/okou/commit/44b8745be0e7f417067a623c733daa4a1ccb5e19))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.49.0

## [8.972.0](https://github.com/okou-ai/okou/compare/core-v8.971.0...core-v8.972.0) (2026-12-15)


### Features

* forward published loopback ports between active sandbox runs ([#56679](https://github.com/okou-ai/okou/issues/56679)) ([785cae6](https://github.com/okou-ai/okou/commit/785cae6a88dbb9dea4845dd3cce36f4509d1bd42))
* release trickle ice and web terminals and unify computers controls ([#56746](https://github.com/okou-ai/okou/issues/56746)) ([305921e](https://github.com/okou-ai/okou/commit/305921ee6b616428203b7cbe6bbc7728a9f5c35f))


### Bug Fixes

* start web terminals in the project folder with the configured login shell ([#56761](https://github.com/okou-ai/okou/issues/56761)) ([345fef7](https://github.com/okou-ai/okou/commit/345fef7ae7f662b0fdfb6d0cc9fd422c4475e7a0))


### Refactoring

* remove subscription promotion codes feature switch ([#56753](https://github.com/okou-ai/okou/issues/56753)) ([f1d7c01](https://github.com/okou-ai/okou/commit/f1d7c0139613dd55d50e438535a7af2b85ae0a93))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.48.0

## [8.971.0](https://github.com/okou-ai/okou/compare/core-v8.970.0...core-v8.971.0) (2026-12-15)


### Features

* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))


### Bug Fixes

* remove ably history polling from webrtc tunnel setup ([#56647](https://github.com/okou-ai/okou/issues/56647)) ([232006e](https://github.com/okou-ai/okou/commit/232006e1392e60dc92f778fc45d01fa87711b18f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.47.0

## [8.970.0](https://github.com/okou-ai/okou/compare/core-v8.969.0...core-v8.970.0) (2026-12-15)


### Features

* **app:** enable composer tray categories for everyone ([#56605](https://github.com/okou-ai/okou/issues/56605)) ([09ad087](https://github.com/okou-ai/okou/commit/09ad087657e6df8d6645670297b6e5af3fadfd74))
* **app:** show workflow overview with triggers and recap flow ([#56597](https://github.com/okou-ai/okou/issues/56597)) ([79d52dc](https://github.com/okou-ai/okou/commit/79d52dc7696f3d8f86dfa375dfa7dd785efd84a8))
* enable presentation delivery actions for everyone ([#56606](https://github.com/okou-ai/okou/issues/56606)) ([6d7227b](https://github.com/okou-ai/okou/commit/6d7227b80d0dd5f276ea5bb818db69e4e591eb88))
* reverify sensitive grants and audit web terminal and desktop access ([#56554](https://github.com/okou-ai/okou/issues/56554)) ([1d86393](https://github.com/okou-ai/okou/commit/1d863930f12a16bac46893eb9fde3fc80c307529))


### Refactoring

* **platform:** always skip folders pasted or dropped into chat ([#56607](https://github.com/okou-ai/okou/issues/56607)) ([6fc5b2b](https://github.com/okou-ai/okou/commit/6fc5b2b9ac134a6898ded88aefa5201d3e1da184))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.46.0

## [8.969.0](https://github.com/okou-ai/okou/compare/core-v8.968.0...core-v8.969.0) (2026-12-15)


### Features

* replace novnc with paired remote desktop video streaming ([#56568](https://github.com/okou-ai/okou/issues/56568)) ([7d1bf44](https://github.com/okou-ai/okou/commit/7d1bf445310c04f3c7b948b705977f872e484c4c))


### Refactoring

* **platform:** keep the live usage popover read-only ([#56565](https://github.com/okou-ai/okou/issues/56565)) ([8a2e0e9](https://github.com/okou-ai/okou/commit/8a2e0e961e4ab4fe6d6b4ca2c167fd72a7e85786))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.45.0

## [8.968.0](https://github.com/okou-ai/okou/compare/core-v8.967.0...core-v8.968.0) (2026-12-15)


### Features

* probe the live sandbox and control the current run from the usage panel ([#56433](https://github.com/okou-ai/okou/issues/56433)) ([c93d337](https://github.com/okou-ai/okou/commit/c93d337cfa487d532e5887fd03c84e302f1f20b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.44.0

## [8.967.0](https://github.com/okou-ai/okou/compare/core-v8.966.0...core-v8.967.0) (2026-12-15)


### Features

* **app:** render static html previews in chat replies under the markdown switch ([#56327](https://github.com/okou-ai/okou/issues/56327)) ([d77f705](https://github.com/okou-ai/okou/commit/d77f70565a82c7131786d9a3b38391cbf34863b0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.1

## [8.966.0](https://github.com/okou-ai/okou/compare/core-v8.965.2...core-v8.966.0) (2026-12-15)


### Features

* **website:** add twelve wave-1 industry website templates to the picker ([#56357](https://github.com/okou-ai/okou/issues/56357)) ([45a78fd](https://github.com/okou-ai/okou/commit/45a78fdc6d2b2c0227879d5316c016acd957a77b))

## [8.965.2](https://github.com/okou-ai/okou/compare/core-v8.965.1...core-v8.965.2) (2026-12-15)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.0

## [8.965.1](https://github.com/okou-ai/okou/compare/core-v8.965.0...core-v8.965.1) (2026-12-14)


### Performance Improvements

* speed up resource cold starts with realtime signaling and trickle ice ([#56360](https://github.com/okou-ai/okou/issues/56360)) ([24b9d13](https://github.com/okou-ai/okou/commit/24b9d132d5475258c36676377a9215ee0108bc9b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.1

## [8.965.0](https://github.com/okou-ai/okou/compare/core-v8.964.0...core-v8.965.0) (2026-12-14)


### Features

* bring active tasks and shared devices together behind the computers beta ([#56349](https://github.com/okou-ai/okou/issues/56349)) ([9fda1d3](https://github.com/okou-ai/okou/commit/9fda1d33c5f3765d739eb0f35998324187cd3c2f))
* use native remote desktop for owners and shared users without vnc fallback ([#56352](https://github.com/okou-ai/okou/issues/56352)) ([448cf03](https://github.com/okou-ai/okou/commit/448cf034a644116b449869c4ea0074b4369cc76a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.0

## [8.964.0](https://github.com/okou-ai/okou/compare/core-v8.963.0...core-v8.964.0) (2026-12-14)


### Features

* add the culture stickerbomb website template to the picker ([#56237](https://github.com/okou-ai/okou/issues/56237)) ([6281c32](https://github.com/okou-ai/okou/commit/6281c3267425b886debcdcde1fc8c8aedc32ed18))
* show stripe discounts and accept promotion codes for plans and cloud computers ([#56320](https://github.com/okou-ai/okou/issues/56320)) ([c6f7070](https://github.com/okou-ai/okou/commit/c6f7070610f7e701e1017056369c6d61723f6335))


### Bug Fixes

* **api:** estimate image credits by model and calibrate the per-run base ([#56341](https://github.com/okou-ai/okou/issues/56341)) ([9e11165](https://github.com/okou-ai/okou/commit/9e11165d5d4153552ad5af2f22bfe5e2c96aaca8))
* **platform:** skip folders pasted or dropped into the chat composer ([#56342](https://github.com/okou-ai/okou/issues/56342)) ([2088f34](https://github.com/okou-ai/okou/commit/2088f342cde0a562c91590a7dd2babe025f631f2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.41.0

## [8.963.0](https://github.com/okou-ai/okou/compare/core-v8.962.1...core-v8.963.0) (2026-12-14)


### Features

* stream native mac and linux desktops over paired node sessions ([#56283](https://github.com/okou-ai/okou/issues/56283)) ([1ac527c](https://github.com/okou-ai/okou/commit/1ac527c7961a08ca243c030cf1a30800d9ecc47e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.40.0

## [8.962.1](https://github.com/okou-ai/okou/compare/core-v8.962.0...core-v8.962.1) (2026-12-14)


### Refactoring

* **app,api-contracts:** remove offline /activities/inspect log inspector ([#56292](https://github.com/okou-ai/okou/issues/56292)) ([6c0ad4d](https://github.com/okou-ai/okou/commit/6c0ad4d69d3ebc6a9d043d5241e440929ac1b4b5))
* **presentation:** remove worker scheduling from template guidance ([#56278](https://github.com/okou-ai/okou/issues/56278)) ([7eab8fc](https://github.com/okou-ai/okou/commit/7eab8fc4e84e44bad2a6984e2bc4a2992d9134c2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.39.0

## [8.962.0](https://github.com/okou-ai/okou/compare/core-v8.961.0...core-v8.962.0) (2026-12-14)


### Features

* show workflow recap cards in chat and workflow details ([#56200](https://github.com/okou-ai/okou/issues/56200)) ([8ff091b](https://github.com/okou-ai/okou/commit/8ff091bc2a193344b141b06f4c6f679ea6aec8b5))


### Bug Fixes

* **app:** show estimated credits on every plan for okou auto runs ([#56266](https://github.com/okou-ai/okou/issues/56266)) ([1a69897](https://github.com/okou-ai/okou/commit/1a69897ad0ba9cdb48c34b5e399eb57978b80cda))


### Refactoring

* retire the node tunnel loopback transport ([#56235](https://github.com/okou-ai/okou/issues/56235)) ([a5b4b3f](https://github.com/okou-ai/okou/commit/a5b4b3f1e7af106a7b1d621c974162d1187d1e99))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.38.0

## [8.961.0](https://github.com/okou-ai/okou/compare/core-v8.960.0...core-v8.961.0) (2026-12-14)


### Features

* **api:** calibrate future run estimates from settled usage ([#56202](https://github.com/okou-ai/okou/issues/56202)) ([9bae237](https://github.com/okou-ai/okou/commit/9bae237279ff5f36361a6229e8a52fdeef653734))
* **app:** open remote nodes in a shared sidebar and stop directory polling ([#56203](https://github.com/okou-ai/okou/issues/56203)) ([18001c5](https://github.com/okou-ai/okou/commit/18001c56af535c80fe8103a1c12e344613caca43))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.37.0

## [8.960.0](https://github.com/okou-ai/okou/compare/core-v8.959.1...core-v8.960.0) (2026-12-14)


### Features

* **app:** gate website categories separately in the composer tray ([#56224](https://github.com/okou-ai/okou/issues/56224)) ([5dee68c](https://github.com/okou-ai/okou/commit/5dee68cad8130ec4435758ce91520abb18199562))


### Refactoring

* remove composer placeholder feature switch ([#56223](https://github.com/okou-ai/okou/issues/56223)) ([2f0100d](https://github.com/okou-ai/okou/commit/2f0100dd3e74809a30a20d2e9a9a48df13e966c4))

## [8.959.1](https://github.com/okou-ai/okou/compare/core-v8.959.0...core-v8.959.1) (2026-12-14)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.36.0

## [8.959.0](https://github.com/okou-ai/okou/compare/core-v8.958.1...core-v8.959.0) (2026-12-14)


### Features

* **app:** choose projects above the composer and collapse queued automations ([#56188](https://github.com/okou-ai/okou/issues/56188)) ([ecf72bf](https://github.com/okou-ai/okou/commit/ecf72bf7d24a22cc3df90e598858bc13b352588d))
* **app:** show an estimated duration while an okou auto artifact run works ([#55714](https://github.com/okou-ai/okou/issues/55714)) ([372239c](https://github.com/okou-ai/okou/commit/372239cdaaa877b52b08f787cae5f532bc501483))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.35.0

## [8.958.1](https://github.com/okou-ai/okou/compare/core-v8.958.0...core-v8.958.1) (2026-12-14)


### Refactoring

* remove composer image model picker feature switch ([#56178](https://github.com/okou-ai/okou/issues/56178)) ([172ac45](https://github.com/okou-ai/okou/commit/172ac459bc259e5c4546952983c233860b9054cf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.1

## [8.958.0](https://github.com/okou-ai/okou/compare/core-v8.957.2...core-v8.958.0) (2026-12-14)


### Features

* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.0

## [8.957.2](https://github.com/okou-ai/okou/compare/core-v8.957.1...core-v8.957.2) (2026-12-14)


### Refactoring

* remove the node webrtc feature switch ([#56147](https://github.com/okou-ai/okou/issues/56147)) ([fde1216](https://github.com/okou-ai/okou/commit/fde1216a2b93f4b3d1233e82f760ed07a4ab1679))

## [8.957.1](https://github.com/okou-ai/okou/compare/core-v8.957.0...core-v8.957.1) (2026-12-13)


### Refactoring

* make 17 chat, model and remote features permanent ([#56097](https://github.com/okou-ai/okou/issues/56097)) ([759a6a7](https://github.com/okou-ai/okou/commit/759a6a74f5960e8663214832346cce9d9b83b458))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.1

## [8.957.0](https://github.com/okou-ai/okou/compare/core-v8.956.0...core-v8.957.0) (2026-12-13)


### Features

* add shared web terminals and direct node tunnels ([#56095](https://github.com/okou-ai/okou/issues/56095)) ([db12e6e](https://github.com/okou-ai/okou/commit/db12e6e25526725623acc09a1d9fed33a8e7960d))
* **cli:** show remote host status, latency and sharing details ([#56102](https://github.com/okou-ai/okou/issues/56102)) ([fbcf2bb](https://github.com/okou-ai/okou/commit/fbcf2bb53b06dfd44f0a04ede12f155ff5ed24d0))
* delegate revocable service-scoped node pipes and enable webrtc in beta ([#56085](https://github.com/okou-ai/okou/issues/56085)) ([26cf15b](https://github.com/okou-ai/okou/commit/26cf15bf054c2ea904d8734c84633cf69b219382))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.0

## [8.956.0](https://github.com/okou-ai/okou/compare/core-v8.955.0...core-v8.956.0) (2026-12-13)


### Features

* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.32.0

## [8.955.0](https://github.com/okou-ai/okou/compare/core-v8.954.0...core-v8.955.0) (2026-12-13)


### Features

* race direct webrtc node tunnels with pipe fallback ([#56059](https://github.com/okou-ai/okou/issues/56059)) ([fc92397](https://github.com/okou-ai/okou/commit/fc92397e6083c8d6df2def2ad299cdeb46b6d9e6))
* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.31.0

## [8.954.0](https://github.com/okou-ai/okou/compare/core-v8.953.1...core-v8.954.0) (2026-12-13)


### Features

* manage remote computer permissions by service ([#56022](https://github.com/okou-ai/okou/issues/56022)) ([1b07bbd](https://github.com/okou-ai/okou/commit/1b07bbd92f4b16eb43c36ce31899e169fedcab6e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.30.0

## [8.953.1](https://github.com/okou-ai/okou/compare/core-v8.953.0...core-v8.953.1) (2026-12-13)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.29.0

## [8.953.0](https://github.com/okou-ai/okou/compare/core-v8.952.0...core-v8.953.0) (2026-12-13)


### Features

* report and display ably latency for remote computers ([#56009](https://github.com/okou-ai/okou/issues/56009)) ([fa90631](https://github.com/okou-ai/okou/commit/fa906317da0b2c1695bbc3355e44946b5fbc917b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.28.0

## [8.952.0](https://github.com/okou-ai/okou/compare/core-v8.951.2...core-v8.952.0) (2026-12-13)


### Features

* unify desktop and standalone device hosts under okou-node ([#56002](https://github.com/okou-ai/okou/issues/56002)) ([4573129](https://github.com/okou-ai/okou/commit/457312952c85becc4e02f0fba18c29a4ca71ce48))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.27.0

## [8.951.2](https://github.com/okou-ai/okou/compare/core-v8.951.1...core-v8.951.2) (2026-12-13)


### Refactoring

* retire remote-devices feature switch and legacy remote auth ([#55976](https://github.com/okou-ai/okou/issues/55976)) ([bab3b29](https://github.com/okou-ai/okou/commit/bab3b293041e5f39b81201c343b428d9593a3045))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.3

## [8.951.1](https://github.com/okou-ai/okou/compare/core-v8.951.0...core-v8.951.1) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.2

## [8.951.0](https://github.com/okou-ai/okou/compare/core-v8.950.1...core-v8.951.0) (2026-12-13)


### Features

* **core:** roll out browser remote desktop, codex ultrafast and live agent context to beta ([#55968](https://github.com/okou-ai/okou/issues/55968)) ([71d5a34](https://github.com/okou-ai/okou/commit/71d5a34ccd80e5c79f923a3e3e6e386884cb87fe))


### Bug Fixes

* **api:** trim injected prompts and fix stale agent guidance ([#55981](https://github.com/okou-ai/okou/issues/55981)) ([5bc1fb2](https://github.com/okou-ai/okou/commit/5bc1fb204a2af84ea686ab4eb3a7de4052ebf5f8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.1

## [8.950.1](https://github.com/okou-ai/okou/compare/core-v8.950.0...core-v8.950.1) (2026-12-13)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.0

## [8.950.0](https://github.com/okou-ai/okou/compare/core-v8.949.0...core-v8.950.0) (2026-12-12)


### Features

* **app:** add a beta connections sidebar to chat ([#55920](https://github.com/okou-ai/okou/issues/55920)) ([11cc08b](https://github.com/okou-ai/okou/commit/11cc08b6ab7a7a179e9739446689eab187780570))
* show live and recent run diagnostics in chat ([#55928](https://github.com/okou-ai/okou/issues/55928)) ([0234dbf](https://github.com/okou-ai/okou/commit/0234dbf7714ba3df86578f622a44272082f96478))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.25.0

## [8.949.0](https://github.com/okou-ai/okou/compare/core-v8.948.0...core-v8.949.0) (2026-12-12)


### Features

* **app:** show live remote desktop stats and enable input by default ([#55908](https://github.com/okou-ai/okou/issues/55908)) ([312c27f](https://github.com/okou-ai/okou/commit/312c27f41749a4af08d0dceb59808f493b23bad9))
* show live agent context in the chat sidebar ([#55886](https://github.com/okou-ai/okou/issues/55886)) ([ece73dc](https://github.com/okou-ai/okou/commit/ece73dc2a9966621a189d2638b0f6c5e357d180d))


### Bug Fixes

* **core:** start yamux on ready tunnels and close idle sessions cleanly ([#55904](https://github.com/okou-ai/okou/issues/55904)) ([a8f6eb2](https://github.com/okou-ai/okou/commit/a8f6eb25db823b2f833850ea58891515114ae0c7))


### Documentation

* archive completed months of the core changelog ([#55910](https://github.com/okou-ai/okou/issues/55910)) ([61f72b2](https://github.com/okou-ai/okou/commit/61f72b23c2eccb019705a19f82eee7fcfa785cf2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.24.0

## [8.948.0](https://github.com/okou-ai/okou/compare/core-v8.947.1...core-v8.948.0) (2026-12-12)


### Features

* open approved remote desktops in the chat sidebar ([#55881](https://github.com/okou-ai/okou/issues/55881)) ([c1660b9](https://github.com/okou-ai/okou/commit/c1660b91e70afb02bcc3618c3cc0a81cf0de43e6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.23.0

## [8.947.1](https://github.com/okou-ai/okou/compare/core-v8.947.0...core-v8.947.1) (2026-12-12)


### Bug Fixes

* restrict sandbox nodes to outbound registration ([#55839](https://github.com/okou-ai/okou/issues/55839)) ([7e9ed87](https://github.com/okou-ai/okou/commit/7e9ed875174708db3fb29499ea0940a7fc58f808))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.1

## [8.947.0](https://github.com/okou-ai/okou/compare/core-v8.946.0...core-v8.947.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.0

## [8.946.0](https://github.com/okou-ai/okou/compare/core-v8.945.1...core-v8.946.0) (2026-12-12)


### Features

* **core:** enable the node tunnel by default for everyone ([#55814](https://github.com/okou-ai/okou/issues/55814)) ([781a047](https://github.com/okou-ai/okou/commit/781a0471477a5a542dd73752fd28fb3a0baf6b3e))

## [8.945.1](https://github.com/okou-ai/okou/compare/core-v8.945.0...core-v8.945.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.1

## [8.945.0](https://github.com/okou-ai/okou/compare/core-v8.944.3...core-v8.945.0) (2026-12-12)


### Features

* add node tunnel for desktop and gateway access (node tunnel release 1) ([#55727](https://github.com/okou-ai/okou/issues/55727)) ([176b760](https://github.com/okou-ai/okou/commit/176b760605f1e22f5032b51202e9f06937d89716))
* fork a chat from a specific assistant reply ([#55765](https://github.com/okou-ai/okou/issues/55765)) ([058922e](https://github.com/okou-ai/okou/commit/058922e6d1cea0f2dbe942f53281f77b6f3c5fac))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.0

## [8.944.3](https://github.com/okou-ai/okou/compare/core-v8.944.2...core-v8.944.3) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.6

## [8.944.2](https://github.com/okou-ai/okou/compare/core-v8.944.1...core-v8.944.2) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.5

## [8.944.1](https://github.com/okou-ai/okou/compare/core-v8.944.0...core-v8.944.1) (2026-12-11)


### Refactoring

* **api,db:** stop writing agent_runs and drop the active run foreign key ([#55729](https://github.com/okou-ai/okou/issues/55729)) ([14ce147](https://github.com/okou-ai/okou/commit/14ce147305457311c1256ac9d51e6cdf42ed5f1a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.4

## [8.944.0](https://github.com/okou-ai/okou/compare/core-v8.943.1...core-v8.944.0) (2026-12-11)


### Features

* **core:** roll out markdown table reader to all users ([#55716](https://github.com/okou-ai/okou/issues/55716)) ([f70c91e](https://github.com/okou-ai/okou/commit/f70c91ee61081af14bf72cb4cb0f05ab9b8e675b))
* **core:** roll out strict model provider firewall to all users ([#55708](https://github.com/okou-ai/okou/issues/55708)) ([dd68393](https://github.com/okou-ai/okou/commit/dd6839376bf2e87981de9cf92cb122c9d8e0db7f))


### Bug Fixes

* **app:** render markdown footnotes behind a staff rollout ([#55700](https://github.com/okou-ai/okou/issues/55700)) ([aaa14c5](https://github.com/okou-ai/okou/commit/aaa14c5f70b887f0d0d3714bb44b008f1326bbfa))


### Refactoring

* **app:** remove image model descriptions and feature switch ([#55702](https://github.com/okou-ai/okou/issues/55702)) ([224363c](https://github.com/okou-ai/okou/commit/224363c9b0a795715d5c822e300566522807941c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.3

## [8.943.1](https://github.com/okou-ai/okou/compare/core-v8.943.0...core-v8.943.1) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.2

## [8.943.0](https://github.com/okou-ai/okou/compare/core-v8.942.0...core-v8.943.0) (2026-12-11)


### Features

* **platform:** add beta wide markdown table dialog and bullet list view ([#55671](https://github.com/okou-ai/okou/issues/55671)) ([d12fce1](https://github.com/okou-ai/okou/commit/d12fce1424b6265a771cf1bf323396d690204f31))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.1

## [8.942.0](https://github.com/okou-ai/okou/compare/core-v8.941.0...core-v8.942.0) (2026-12-11)


### Features

* **computer-use:** retire legacy desktop shell and command queue (release 2) ([#55677](https://github.com/okou-ai/okou/issues/55677)) ([129060d](https://github.com/okou-ai/okou/commit/129060d1162910a8ad4bf5052f316de6637dcd2f))


### Refactoring

* remove artifact library feature switch ([#55674](https://github.com/okou-ai/okou/issues/55674)) ([a70087c](https://github.com/okou-ai/okou/commit/a70087c3ddd0f2ad126c86161ec66e9eeeeb9126))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.0

## [8.941.0](https://github.com/okou-ai/okou/compare/core-v8.940.0...core-v8.941.0) (2026-12-11)


### Features

* **core:** roll out composer placeholders to all users ([#55678](https://github.com/okou-ai/okou/issues/55678)) ([da02724](https://github.com/okou-ai/okou/commit/da02724cac9cb86814e4794ee7f980c1ed421e21))

## [8.940.0](https://github.com/okou-ai/okou/compare/core-v8.939.0...core-v8.940.0) (2026-12-11)


### Features

* **app:** render html preview blocks in markdown reports ([#55646](https://github.com/okou-ai/okou/issues/55646)) ([7128934](https://github.com/okou-ai/okou/commit/7128934dc927aeb8abddac5429cf94efc30b62cf))


### Refactoring

* remove project artifact mentions feature switch ([#55660](https://github.com/okou-ai/okou/issues/55660)) ([7800fe0](https://github.com/okou-ai/okou/commit/7800fe02e50779a2190f571a69fb075a662fc547))

## [8.939.0](https://github.com/okou-ai/okou/compare/core-v8.938.6...core-v8.939.0) (2026-12-11)


### Features

* roll out drive picker and artifact browsing to everyone ([#55607](https://github.com/okou-ai/okou/issues/55607)) ([6cabad3](https://github.com/okou-ai/okou/commit/6cabad36668eacb5bce8090d80614cfcbecdec47))


### Refactoring

* abandon subscription model availability filtering ([#55602](https://github.com/okou-ai/okou/issues/55602)) ([ed4b034](https://github.com/okou-ai/okou/commit/ed4b03459d3ee0526d87f8a47744bac19da26997))
* remove expanded image models feature switch ([#55620](https://github.com/okou-ai/okou/issues/55620)) ([118206a](https://github.com/okou-ai/okou/commit/118206a6858c58d5e837b2b80b6377340a81faba))
* remove workflow sharing roles feature switch ([#55622](https://github.com/okou-ai/okou/issues/55622)) ([813ba09](https://github.com/okou-ai/okou/commit/813ba09deb4bf4425e1a763157654b67d1b85424))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.19.0

## [8.938.6](https://github.com/okou-ai/okou/compare/core-v8.938.5...core-v8.938.6) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.1

## [8.938.5](https://github.com/okou-ai/okou/compare/core-v8.938.4...core-v8.938.5) (2026-12-11)


### Bug Fixes

* enable google ai subscription linking for staff ([#55596](https://github.com/okou-ai/okou/issues/55596)) ([3817ca9](https://github.com/okou-ai/okou/commit/3817ca90cf38b492781dc56dc6e7b2148875c07d))


### Refactoring

* **api:** retire prefill and check-in capabilities with the web upgrade floor ([#55603](https://github.com/okou-ai/okou/issues/55603)) ([26e0b20](https://github.com/okou-ai/okou/commit/26e0b201956b2098ad7944f9f65bcb85292e2b2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.0

## [8.938.4](https://github.com/okou-ai/okou/compare/core-v8.938.3...core-v8.938.4) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.17.0

## [8.938.3](https://github.com/okou-ai/okou/compare/core-v8.938.2...core-v8.938.3) (2026-12-11)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.16.0

## [8.938.2](https://github.com/okou-ai/okou/compare/core-v8.938.1...core-v8.938.2) (2026-12-10)


### Refactoring

* **api:** decouple billing ledger from agent_runs ([#55487](https://github.com/okou-ai/okou/issues/55487)) ([8d559c7](https://github.com/okou-ai/okou/commit/8d559c769943306c4fd46ce61b5ee11f3e097e90))


### Performance Improvements

* **api:** move per-turn prompt context out of system prompt ([#55444](https://github.com/okou-ai/okou/issues/55444)) ([02dcb5a](https://github.com/okou-ai/okou/commit/02dcb5afc54f6b8fa3e207fbf687a531b5cdf2a5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.1

## [8.938.1](https://github.com/okou-ai/okou/compare/core-v8.938.0...core-v8.938.1) (2026-12-10)


### Refactoring

* remove ios connector app authorization switch ([#55517](https://github.com/okou-ai/okou/issues/55517)) ([fdba7ba](https://github.com/okou-ai/okou/commit/fdba7ba0773cd130ea657888e0b926fbe9912f97))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.0

## [8.938.0](https://github.com/okou-ai/okou/compare/core-v8.937.0...core-v8.938.0) (2026-12-10)


### Features

* add nano banana 3 image generation ([#55473](https://github.com/okou-ai/okou/issues/55473)) ([22f7a6c](https://github.com/okou-ai/okou/commit/22f7a6c27b20c0930d4165128dea0b9535a61a12))


### Bug Fixes

* **app:** align channel app illustrations and enable staff rollout ([#55504](https://github.com/okou-ai/okou/issues/55504)) ([294bc5f](https://github.com/okou-ai/okou/commit/294bc5fd806397b4da011f422c87c35c770737c9))
* show byte progress for parallel publication downloads ([#55489](https://github.com/okou-ai/okou/issues/55489)) ([325caa2](https://github.com/okou-ai/okou/commit/325caa2ba0cdf0e8dc49a39ed1dd98099c87f8e4))


### Refactoring

* remove audience restrictions on feature switch overrides ([#55508](https://github.com/okou-ai/okou/issues/55508)) ([5af30fa](https://github.com/okou-ai/okou/commit/5af30fa33973b37b92c54cc8d24750c83d7c65a0))
* remove daily checkins feature switch ([#55515](https://github.com/okou-ai/okou/issues/55515)) ([2c106c3](https://github.com/okou-ai/okou/commit/2c106c3da1f89c886bd8b1bee90be65cca260bc1))
* remove marketing prefill feature switch ([#55509](https://github.com/okou-ai/okou/issues/55509)) ([4e5a7bd](https://github.com/okou-ai/okou/commit/4e5a7bdaa262fb6f658b0346dbb475675bc5cb3a))
* remove okou admin connector feature switch ([#55503](https://github.com/okou-ai/okou/issues/55503)) ([69d08e1](https://github.com/okou-ai/okou/commit/69d08e19a66117049d87e53162163058d0c7d788))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.14.0

## [8.937.0](https://github.com/okou-ai/okou/compare/core-v8.936.1...core-v8.937.0) (2026-12-10)


### Features

* **app:** add gated app downloads to channels ([#55466](https://github.com/okou-ai/okou/issues/55466)) ([93916bb](https://github.com/okou-ai/okou/commit/93916bb7365d64f7fa5472f180baec98afdf3b8e))

## [8.936.1](https://github.com/okou-ai/okou/compare/core-v8.936.0...core-v8.936.1) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.2

## [8.936.0](https://github.com/okou-ai/okou/compare/core-v8.935.0...core-v8.936.0) (2026-12-10)


### Features

* **core:** roll out chatFollowupV2 to all users ([#55441](https://github.com/okou-ai/okou/issues/55441)) ([c767490](https://github.com/okou-ai/okou/commit/c7674901ce059b4b6737e82f533d6bc3c543e11c))


### Bug Fixes

* **app:** prevent tray close button clipping and enable staff categories ([#55460](https://github.com/okou-ai/okou/issues/55460)) ([0958d38](https://github.com/okou-ai/okou/commit/0958d38fb01e203a8539ebe498ed163c9684a963))


### Refactoring

* **app:** remove the composer report tab and its feature switch ([#55450](https://github.com/okou-ai/okou/issues/55450)) ([6a8c845](https://github.com/okou-ai/okou/commit/6a8c8450f6f4ef58d4daf90c01a2dfc8e4b713fa))
* remove the abandoned composer quick actions feature ([#55457](https://github.com/okou-ai/okou/issues/55457)) ([b385cae](https://github.com/okou-ai/okou/commit/b385caeb6b5f64a5e4ef5867c81b79538b7f38d0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.1

## [8.935.0](https://github.com/okou-ai/okou/compare/core-v8.934.0...core-v8.935.0) (2026-12-10)


### Features

* favorite non-public websites from their site banner ([#55392](https://github.com/okou-ai/okou/issues/55392)) ([ca72f46](https://github.com/okou-ai/okou/commit/ca72f469111c84cd66ea091ff709bd512193d64d))
* **platform:** add template categories and kind tabs to the composer tray ([#55305](https://github.com/okou-ai/okou/issues/55305)) ([ede1e7e](https://github.com/okou-ai/okou/commit/ede1e7e64da704113fd30fbedc1bec60a93228cc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.0

## [8.934.0](https://github.com/okou-ai/okou/compare/core-v8.933.0...core-v8.934.0) (2026-12-10)


### Features

* **api:** check sent gmail threads for bounces ([#55378](https://github.com/okou-ai/okou/issues/55378)) ([f24ca93](https://github.com/okou-ai/okou/commit/f24ca93b5c66944aa21da26600063cb377f41e5f))


### Refactoring

* remove ios chat image stacks feature switch ([#55416](https://github.com/okou-ai/okou/issues/55416)) ([9b644aa](https://github.com/okou-ai/okou/commit/9b644aaf23919dfa67284f2d3ae2b6a40396b4ca))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.12.0

## [8.933.0](https://github.com/okou-ai/okou/compare/core-v8.932.4...core-v8.933.0) (2026-12-10)


### Features

* merge desktop workspace bindings into event-sourced projects ([#55408](https://github.com/okou-ai/okou/issues/55408)) ([e0feb1c](https://github.com/okou-ai/okou/commit/e0feb1ce0c35744ad444810dc0db8e9ff17f2973))


### Bug Fixes

* **api:** filter subscription models by account permissions ([#55390](https://github.com/okou-ai/okou/issues/55390)) ([6bfa3b8](https://github.com/okou-ai/okou/commit/6bfa3b87c43d1dea8a15b5d1710939ae481c4269))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.11.0

## [8.932.4](https://github.com/okou-ai/okou/compare/core-v8.932.3...core-v8.932.4) (2026-12-10)


### Bug Fixes

* **core:** enable workflow sharing roles for staff ([#55414](https://github.com/okou-ai/okou/issues/55414)) ([0477d5c](https://github.com/okou-ai/okou/commit/0477d5ce8730dfbcdbc06335d4f584cd30b8a323))

## [8.932.3](https://github.com/okou-ai/okou/compare/core-v8.932.2...core-v8.932.3) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.10.0

## [8.932.2](https://github.com/okou-ai/okou/compare/core-v8.932.1...core-v8.932.2) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.9.0

## [8.932.1](https://github.com/okou-ai/okou/compare/core-v8.932.0...core-v8.932.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.8.0

## [8.932.0](https://github.com/okou-ai/okou/compare/core-v8.931.0...core-v8.932.0) (2026-12-09)


### Features

* **api:** add beta follow-up v2 extraction, negative cache, and single-flight ([#55324](https://github.com/okou-ai/okou/issues/55324)) ([2bdc9dc](https://github.com/okou-ai/okou/commit/2bdc9dc07b249cbec2cff936764eca422db9fd06))
* **usage:** add gated subscription token usage chart ([#55326](https://github.com/okou-ai/okou/issues/55326)) ([111f836](https://github.com/okou-ai/okou/commit/111f83693b73c56735eb364efc14b432ab82212b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.7.0

## [8.931.0](https://github.com/okou-ai/okou/compare/core-v8.930.0...core-v8.931.0) (2026-12-09)


### Features

* authorize organization-admin mcp member operations ([#55319](https://github.com/okou-ai/okou/issues/55319)) ([f9c955c](https://github.com/okou-ai/okou/commit/f9c955cb7ae813a84c9666afff3f724225383d07))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.6.0

## [8.930.0](https://github.com/okou-ai/okou/compare/core-v8.929.2...core-v8.930.0) (2026-12-09)


### Features

* add owner-managed workflow access ([#55283](https://github.com/okou-ai/okou/issues/55283)) ([2560d54](https://github.com/okou-ai/okou/commit/2560d54fd4cb9a13aa134bdcedca6c4dd781fd35))
* **api:** add unified connector and remote device audit history ([#55299](https://github.com/okou-ai/okou/issues/55299)) ([2768b2d](https://github.com/okou-ai/okou/commit/2768b2dd6d154f94d29e76af6a95d9d2fa81e149))


### Bug Fixes

* **app:** remove the built-in report slash shortcut ([#55303](https://github.com/okou-ai/okou/issues/55303)) ([215e24d](https://github.com/okou-ai/okou/commit/215e24d814b79b4b775551101550e5a5237ba4d1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.5.0

## [8.929.2](https://github.com/okou-ai/okou/compare/core-v8.929.1...core-v8.929.2) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.3

## [8.929.1](https://github.com/okou-ai/okou/compare/core-v8.929.0...core-v8.929.1) (2026-12-09)


### Bug Fixes

* **core:** narrow the quick actions rollout to the pilot account ([#55275](https://github.com/okou-ai/okou/issues/55275)) ([31a7c9d](https://github.com/okou-ai/okou/commit/31a7c9dc133aded697a1e2593c93c24aa2862667))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.2

## [8.929.0](https://github.com/okou-ai/okou/compare/core-v8.928.1...core-v8.929.0) (2026-12-09)


### Features

* **app:** add contextual composer placeholders ([#55250](https://github.com/okou-ai/okou/issues/55250)) ([21996d8](https://github.com/okou-ai/okou/commit/21996d8bbbba6ce59f533db5dfdc081b1e77327a))

## [8.928.1](https://github.com/okou-ai/okou/compare/core-v8.928.0...core-v8.928.1) (2026-12-09)


### Bug Fixes

* **mail:** load batch email cards from one stored batch read ([#55217](https://github.com/okou-ai/okou/issues/55217)) ([2a6070a](https://github.com/okou-ai/okou/commit/2a6070a5d804713c7640a4348c06384915e6e483))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.1

## [8.928.0](https://github.com/okou-ai/okou/compare/core-v8.927.1...core-v8.928.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))


### Bug Fixes

* **wechat:** treat idle qr poll deadline as waiting ([#55190](https://github.com/okou-ai/okou/issues/55190)) ([b0620a9](https://github.com/okou-ai/okou/commit/b0620a975e12b1333bf3abb10242c20c71705a7d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.0

## [8.927.1](https://github.com/okou-ai/okou/compare/core-v8.927.0...core-v8.927.1) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.3.0

## [8.927.0](https://github.com/okou-ai/okou/compare/core-v8.926.4...core-v8.927.0) (2026-12-09)


### Features

* **chat:** store workspace in thread meta and retire legacy remote toggles ([#55164](https://github.com/okou-ai/okou/issues/55164)) ([a0aad8b](https://github.com/okou-ai/okou/commit/a0aad8bf2ec24eee4b588f48156ccf78726e13cc))


### Reverts

* **app:** remove checkbox context from artifact previews ([#55174](https://github.com/okou-ai/okou/issues/55174)) ([d19835e](https://github.com/okou-ai/okou/commit/d19835e526926281d908c7a38baf7935d8c8d12d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.2.0

## [8.926.4](https://github.com/okou-ai/okou/compare/core-v8.926.3...core-v8.926.4) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.1.0

## [8.926.3](https://github.com/okou-ai/okou/compare/core-v8.926.2...core-v8.926.3) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.0.0

## [8.926.2](https://github.com/okou-ai/okou/compare/core-v8.926.1...core-v8.926.2) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.2

## [8.926.1](https://github.com/okou-ai/okou/compare/core-v8.926.0...core-v8.926.1) (2026-12-08)


### Refactoring

* retire direct app state transfer and require desktop 0.61.0 ([#55113](https://github.com/okou-ai/okou/issues/55113)) ([81bab2d](https://github.com/okou-ai/okou/commit/81bab2df1f6d79bfe690063904061dd847292ee1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.1

## [8.926.0](https://github.com/okou-ai/okou/compare/core-v8.925.2...core-v8.926.0) (2026-12-08)


### Features

* **app:** add checkbox context from artifact previews ([#55102](https://github.com/okou-ai/okou/issues/55102)) ([459a0e5](https://github.com/okou-ai/okou/commit/459a0e501ec41024bd362835b6dad9176dda0cc4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.0

## [8.925.2](https://github.com/okou-ai/okou/compare/core-v8.925.1...core-v8.925.2) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.180.0

## [8.925.1](https://github.com/okou-ai/okou/compare/core-v8.925.0...core-v8.925.1) (2026-12-08)


### Refactoring

* remove followup placeholder and thread workspace feature switches ([#55068](https://github.com/okou-ai/okou/issues/55068)) ([3559790](https://github.com/okou-ai/okou/commit/3559790b71e8005d2208f27916ac324f977b516c))

## [8.925.0](https://github.com/okou-ai/okou/compare/core-v8.924.0...core-v8.925.0) (2026-12-08)


### Features

* **app:** simplify private network settings in one dialog ([#55065](https://github.com/okou-ai/okou/issues/55065)) ([304604a](https://github.com/okou-ai/okou/commit/304604ae81bbe7b9af34dbdb536fc39eea742075))

## [8.924.0](https://github.com/okou-ai/okou/compare/core-v8.923.1...core-v8.924.0) (2026-12-08)


### Features

* **app:** simplify private network creation in one dialog ([#55057](https://github.com/okou-ai/okou/issues/55057)) ([d633cd0](https://github.com/okou-ai/okou/commit/d633cd06836523f9cc19b65542fb5b616e52d584))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.179.0

## [8.923.1](https://github.com/okou-ai/okou/compare/core-v8.923.0...core-v8.923.1) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.178.0

## [8.923.0](https://github.com/okou-ai/okou/compare/core-v8.922.6...core-v8.923.0) (2026-12-08)


### Features

* enable thread workspace and remote devices feature switches ([#55045](https://github.com/okou-ai/okou/issues/55045)) ([30f3b8c](https://github.com/okou-ai/okou/commit/30f3b8cfab74284ffad10217b6350f8be9bceae3))

## [8.922.6](https://github.com/okou-ai/okou/compare/core-v8.922.5...core-v8.922.6) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.177.0

## [8.922.5](https://github.com/okou-ai/okou/compare/core-v8.922.4...core-v8.922.5) (2026-12-08)


### Refactoring

* **api,app,db:** retire activity debug views and add last_thread_run_meta ([#54976](https://github.com/okou-ai/okou/issues/54976)) ([b19d80c](https://github.com/okou-ai/okou/commit/b19d80ca752a6dac89cb0c8721c2b95b0441bd63))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.1

## [8.922.4](https://github.com/okou-ai/okou/compare/core-v8.922.3...core-v8.922.4) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.0

## [8.922.3](https://github.com/okou-ai/okou/compare/core-v8.922.2...core-v8.922.3) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.175.0

## [8.922.2](https://github.com/okou-ai/okou/compare/core-v8.922.1...core-v8.922.2) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.174.0

## [8.922.1](https://github.com/okou-ai/okou/compare/core-v8.922.0...core-v8.922.1) (2026-12-07)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.173.0

## [8.922.0](https://github.com/okou-ai/okou/compare/core-v8.921.0...core-v8.922.0) (2026-12-07)


### Features

* load batch email reviews on scroll and send across the full selection ([#54859](https://github.com/okou-ai/okou/issues/54859)) ([a976317](https://github.com/okou-ai/okou/commit/a976317b56120152002c329fc0722b9e1b63400e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.1

## [8.921.0](https://github.com/okou-ai/okou/compare/core-v8.920.0...core-v8.921.0) (2026-12-07)


### Features

* support mcp form elicitation via url-backed chat cards and standalone pages ([#54798](https://github.com/okou-ai/okou/issues/54798)) ([11f534f](https://github.com/okou-ai/okou/commit/11f534fce8f0982b61805f40881248028ff4d2a4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.0

## [8.920.0](https://github.com/okou-ai/okou/compare/core-v8.919.0...core-v8.920.0) (2026-12-07)


### Features

* **app:** show create shortcuts in slash search ([#54839](https://github.com/okou-ai/okou/issues/54839)) ([26fef48](https://github.com/okou-ai/okou/commit/26fef487d839b9eb3f855e18cdf51bbf7d46f450))
* **core:** enable daily check-ins for all users ([#54842](https://github.com/okou-ai/okou/issues/54842)) ([16c38fd](https://github.com/okou-ai/okou/commit/16c38fdedd3eb6d7f500a3b27c4ee07329742bb9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.1

## [8.919.0](https://github.com/okou-ai/okou/compare/core-v8.918.0...core-v8.919.0) (2026-12-07)


### Features

* add composer thread workspace binding ([#54820](https://github.com/okou-ai/okou/issues/54820)) ([058736b](https://github.com/okou-ai/okou/commit/058736b7bcc05cd38a16957e7f2c5ee729bd12b8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.0

## [8.918.0](https://github.com/okou-ai/okou/compare/core-v8.917.3...core-v8.918.0) (2026-12-07)


### Features

* roll out desktop shell and remove its local toggle ([#54806](https://github.com/okou-ai/okou/issues/54806)) ([67b5502](https://github.com/okou-ai/okou/commit/67b55029ef9e88240a0f81b9473beb23fe8e2593))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.4

## [8.917.3](https://github.com/okou-ai/okou/compare/core-v8.917.2...core-v8.917.3) (2026-12-07)


### Refactoring

* retire legacy antigravity dedicated-worker paths and ci env ([#54791](https://github.com/okou-ai/okou/issues/54791)) ([212502b](https://github.com/okou-ai/okou/commit/212502bbc38294a6df38af11afb9ed3d17d6145d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.3

## [8.917.2](https://github.com/okou-ai/okou/compare/core-v8.917.1...core-v8.917.2) (2026-12-07)


### Refactoring

* **billing:** retire app redemption flows ([#54141](https://github.com/okou-ai/okou/issues/54141)) ([090d33a](https://github.com/okou-ai/okou/commit/090d33a6e2aec11a9e44cf129633364a555e92bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.2

## [8.917.1](https://github.com/okou-ai/okou/compare/core-v8.917.0...core-v8.917.1) (2026-12-07)


### Bug Fixes

* **platform:** localize google ai errors and fix reset card, framework label, and dialog races ([#54750](https://github.com/okou-ai/okou/issues/54750)) ([72508b9](https://github.com/okou-ai/okou/commit/72508b9712dfdacffa1c83482b53c99a5f8d6e28))


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.1

## [8.917.0](https://github.com/okou-ai/okou/compare/core-v8.916.3...core-v8.917.0) (2026-12-07)


### Features

* run codex subscriptions on native codex and retire the codex execution switch ([#54685](https://github.com/okou-ai/okou/issues/54685)) ([6d6f676](https://github.com/okou-ai/okou/commit/6d6f676cab42543ff83a46ae5907cf0637c5bb67))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.0

## [8.916.3](https://github.com/okou-ai/okou/compare/core-v8.916.2...core-v8.916.3) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.1

## [8.916.2](https://github.com/okou-ai/okou/compare/core-v8.916.1...core-v8.916.2) (2026-12-06)


### Refactoring

* retire api-side memory mount path persistence ([#54628](https://github.com/okou-ai/okou/issues/54628)) ([4017094](https://github.com/okou-ai/okou/commit/40170946bcd7855fda5795eebf95236e07de8ded))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.0

## [8.916.1](https://github.com/okou-ai/okou/compare/core-v8.916.0...core-v8.916.1) (2026-12-06)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.168.0

## [8.916.0](https://github.com/okou-ai/okou/compare/core-v8.915.6...core-v8.916.0) (2026-12-06)


### Features

* **core:** enable composer quick actions for staff workspaces ([#54492](https://github.com/okou-ai/okou/issues/54492)) ([5014c51](https://github.com/okou-ai/okou/commit/5014c51c33c9618084ebc86cc043c7ea05b94ce1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.3

## [8.915.6](https://github.com/okou-ai/okou/compare/core-v8.915.5...core-v8.915.6) (2026-12-05)


### Refactoring

* **api:** remove unused run list and run detail routes ([#54425](https://github.com/okou-ai/okou/issues/54425)) ([b72b925](https://github.com/okou-ai/okou/commit/b72b92522b05eab38ffeb69e70e0f30a845db652))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.2

## [8.915.5](https://github.com/okou-ai/okou/compare/core-v8.915.4...core-v8.915.5) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.1

## [8.915.4](https://github.com/okou-ai/okou/compare/core-v8.915.3...core-v8.915.4) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.0

## [8.915.3](https://github.com/okou-ai/okou/compare/core-v8.915.2...core-v8.915.3) (2026-12-05)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.3

## [8.915.2](https://github.com/okou-ai/okou/compare/core-v8.915.1...core-v8.915.2) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.2

## [8.915.1](https://github.com/okou-ai/okou/compare/core-v8.915.0...core-v8.915.1) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.1

## [8.915.0](https://github.com/okou-ai/okou/compare/core-v8.914.0...core-v8.915.0) (2026-12-04)


### Features

* **app:** choose the presentation format in the composer ([#54193](https://github.com/okou-ai/okou/issues/54193)) ([85ee723](https://github.com/okou-ai/okou/commit/85ee7231630e1798d3ee873088daceb899ae8d34))


### Performance Improvements

* **app:** serve built-in template catalogs via api ([#54238](https://github.com/okou-ai/okou/issues/54238)) ([3740421](https://github.com/okou-ai/okou/commit/37404210a3bcd62deb7e2ac18e14cfef7457d01c))
* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.0

## [8.914.0](https://github.com/okou-ai/okou/compare/core-v8.913.0...core-v8.914.0) (2026-12-04)


### Features

* **app:** remove zip preview and gate direct download for unsupported chat files ([#54213](https://github.com/okou-ai/okou/issues/54213)) ([d7bb3f3](https://github.com/okou-ai/okou/commit/d7bb3f3b425ffee41840869dc7d606bb600e6f4c))
* roll out free-plan generation limits and remove their switches ([#54212](https://github.com/okou-ai/okou/issues/54212)) ([3206085](https://github.com/okou-ai/okou/commit/3206085a6a32c51e74cd7f404fd73b323e6213bb))

## [8.913.0](https://github.com/okou-ai/okou/compare/core-v8.912.1...core-v8.913.0) (2026-12-04)


### Features

* **app:** add an image model picker to the composer ([#54194](https://github.com/okou-ai/okou/issues/54194)) ([c718469](https://github.com/okou-ai/okou/commit/c7184699b00a80e8c968d5da910b8ced8ca2a270))
* **core:** roll out follow-up placeholder to all users ([#54199](https://github.com/okou-ai/okou/issues/54199)) ([92cdb23](https://github.com/okou-ai/okou/commit/92cdb23aa567917f4e4e0c14b5465877c654e480))
* **platform:** lay out built-in tools as two-column cards ([#54187](https://github.com/okou-ai/okou/issues/54187)) ([5b6b9e9](https://github.com/okou-ai/okou/commit/5b6b9e9daa33dad25688d71ce5b6d1bd3fdd1b18))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.3

## [8.912.1](https://github.com/okou-ai/okou/compare/core-v8.912.0...core-v8.912.1) (2026-12-04)


### Bug Fixes

* **image:** retire gpt image 1 ([#54173](https://github.com/okou-ai/okou/issues/54173)) ([5374092](https://github.com/okou-ai/okou/commit/5374092d81cbbfb287aa9fb6a31ab4e2baf3fc9f))


### Refactoring

* remove chatLatestTurnScrollRoom feature switch ([#54183](https://github.com/okou-ai/okou/issues/54183)) ([76d3c94](https://github.com/okou-ai/okou/commit/76d3c9412000c418a7dde1b0c35ee2f055117d73))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.2

## [8.912.0](https://github.com/okou-ai/okou/compare/core-v8.911.0...core-v8.912.0) (2026-12-04)


### Features

* roll out the email integration and remove its feature switch ([#54165](https://github.com/okou-ai/okou/issues/54165)) ([b1db4ee](https://github.com/okou-ai/okou/commit/b1db4ee1c1732edabb36af5a48c77e8c3c1e5975))


### Refactoring

* remove the artifact sharing roles feature switch ([#54163](https://github.com/okou-ai/okou/issues/54163)) ([2af2b01](https://github.com/okou-ai/okou/commit/2af2b01e3d3af29b56eeae906e5410b104017835))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.1

## [8.911.0](https://github.com/okou-ai/okou/compare/core-v8.910.1...core-v8.911.0) (2026-12-04)


### Features

* enable private marketing prefill review for all browser users ([#54151](https://github.com/okou-ai/okou/issues/54151)) ([36078a7](https://github.com/okou-ai/okou/commit/36078a7df0088bf9dc8521685038a4c1437a76fe))
* expose the free image quota switch in lab beta ([#54145](https://github.com/okou-ai/okou/issues/54145)) ([ae29220](https://github.com/okou-ai/okou/commit/ae29220c2e70f5f6a075914b097c4a07f61ef561))

## [8.910.1](https://github.com/okou-ai/okou/compare/core-v8.910.0...core-v8.910.1) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.0

## [8.910.0](https://github.com/okou-ai/okou/compare/core-v8.909.0...core-v8.910.0) (2026-12-04)


### Features

* **app:** enable google drive picker for staff workspaces ([#54136](https://github.com/okou-ai/okou/issues/54136)) ([ee85e9c](https://github.com/okou-ai/okou/commit/ee85e9c8cc602ccbb6d068c45bbc8f57278f0448))


### Bug Fixes

* allow lab overrides for four beta switches ([#54134](https://github.com/okou-ai/okou/issues/54134)) ([bcbe280](https://github.com/okou-ai/okou/commit/bcbe2800bf0175a8a513c0c7c4924d4524b3ab81))


### Refactoring

* **billing:** retire the gift redemption feature switches ([#54142](https://github.com/okou-ai/okou/issues/54142)) ([ec12d75](https://github.com/okou-ai/okou/commit/ec12d75f965a30b8eda88f1ce71e9bd6e35dfdeb))

## [8.909.0](https://github.com/okou-ai/okou/compare/core-v8.908.0...core-v8.909.0) (2026-12-04)


### Features

* **app:** add upward hover card with unified actions for artifact links ([#53396](https://github.com/okou-ai/okou/issues/53396)) ([13fe90d](https://github.com/okou-ai/okou/commit/13fe90d5c59ea86afa159ed0c81b53b3eb31eca6))
* enforce the free presentation slide limit in chat ([#53384](https://github.com/okou-ai/okou/issues/53384)) ([4b89df8](https://github.com/okou-ai/okou/commit/4b89df8a91d45356d61887fa2f0a82d7b9ea0908))
* **image:** add opt-in paywall and default to gpt image 2 ([#53467](https://github.com/okou-ai/okou/issues/53467)) ([1d49156](https://github.com/okou-ai/okou/commit/1d491568147e99b10cbc47b5f1849e50c4d1e8c8))
* **ios:** follow tasks sent from ios in a live activity ([#53158](https://github.com/okou-ai/okou/issues/53158)) ([a1fa546](https://github.com/okou-ai/okou/commit/a1fa546a078afaad9263dbbe4892577680594e28))
* limit free-plan built-in image generation behind a switch ([#53475](https://github.com/okou-ai/okou/issues/53475)) ([db464b7](https://github.com/okou-ai/okou/commit/db464b7b8c36a0c3772de8af3acac385033eb696))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.164.0

## [8.908.0](https://github.com/okou-ai/okou/compare/core-v8.907.0...core-v8.908.0) (2026-12-03)


### Features

* **billing:** enable gift redemption for all workspaces ([#53398](https://github.com/okou-ai/okou/issues/53398)) ([32b36af](https://github.com/okou-ai/okou/commit/32b36af6b01dc47ed622eb01987e1af2729a42e6))

## [8.907.0](https://github.com/okou-ai/okou/compare/core-v8.906.2...core-v8.907.0) (2026-12-03)


### Features

* record daily check-ins independently of reward delivery ([#52989](https://github.com/okou-ai/okou/issues/52989)) ([ffbbeca](https://github.com/okou-ai/okou/commit/ffbbeca2547db41401a49a5b3763408e9a28d9d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.163.0

## [8.906.2](https://github.com/okou-ai/okou/compare/core-v8.906.1...core-v8.906.2) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.162.0

## [8.906.1](https://github.com/okou-ai/okou/compare/core-v8.906.0...core-v8.906.1) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.1

## [8.906.0](https://github.com/okou-ai/okou/compare/core-v8.905.1...core-v8.906.0) (2026-12-03)


### Features

* add editor roles to artifact sharing ([#52938](https://github.com/okou-ai/okou/issues/52938)) ([f16f570](https://github.com/okou-ai/okou/commit/f16f570c9916945425775c06107b61be6f3a3623))
* **mail:** enable batch draft review for staff workspaces ([#53166](https://github.com/okou-ai/okou/issues/53166)) ([e82273f](https://github.com/okou-ai/okou/commit/e82273f842f45238941091cd6cabadfefd9e47d7))


### Refactoring

* remove the presentation convert feature switch ([#53167](https://github.com/okou-ai/okou/issues/53167)) ([c553383](https://github.com/okou-ai/okou/commit/c55338386f3fa3d72e17eb3ea64cae087aecfb81))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0

## [8.905.1](https://github.com/okou-ai/okou/compare/core-v8.905.0...core-v8.905.1) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.1

## [8.905.0](https://github.com/okou-ai/okou/compare/core-v8.904.0...core-v8.905.0) (2026-12-03)


### Features

* **billing:** redeem standalone member usage packs ([#53116](https://github.com/okou-ai/okou/issues/53116)) ([e60f4f7](https://github.com/okou-ai/okou/commit/e60f4f78bfb84d9cfa4e17593acec6401fa2a812))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.0

## [8.904.0](https://github.com/okou-ai/okou/compare/core-v8.903.0...core-v8.904.0) (2026-12-03)


### Features

* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.159.0

## [8.903.0](https://github.com/okou-ai/okou/compare/core-v8.902.0...core-v8.903.0) (2026-12-02)


### Features

* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))

## [8.902.0](https://github.com/okou-ai/okou/compare/core-v8.901.0...core-v8.902.0) (2026-12-02)


### Features

* enable slash actions for staff orgs ([#53034](https://github.com/okou-ai/okou/issues/53034)) ([1af2aed](https://github.com/okou-ai/okou/commit/1af2aed66880ff900e61485f207dd58cbaf27f1c))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.158.0

## [8.901.0](https://github.com/okou-ai/okou/compare/core-v8.900.0...core-v8.901.0) (2026-12-02)


### Features

* **ios:** stack consecutive chat images and swipe through attachments ([#52933](https://github.com/okou-ai/okou/issues/52933)) ([fe78bca](https://github.com/okou-ai/okou/commit/fe78bcab34ff360338e804b204b7192e1f133348))
* **platform:** add quick actions composer shell behind a feature switch ([#52932](https://github.com/okou-ai/okou/issues/52932)) ([039c35e](https://github.com/okou-ai/okou/commit/039c35e25637fa759525fd7e0c8a00b1d872b69f))


### Bug Fixes

* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.1

## [8.900.0](https://github.com/okou-ai/okou/compare/core-v8.899.1...core-v8.900.0) (2026-12-02)


### Features

* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.0

## [8.899.1](https://github.com/okou-ai/okou/compare/core-v8.899.0...core-v8.899.1) (2026-12-02)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.1

## [8.899.0](https://github.com/okou-ai/okou/compare/core-v8.898.0...core-v8.899.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.0

## [8.898.0](https://github.com/okou-ai/okou/compare/core-v8.897.2...core-v8.898.0) (2026-12-02)


### Features

* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.155.0

## [8.897.2](https://github.com/okou-ai/okou/compare/core-v8.897.1...core-v8.897.2) (2026-12-02)


### Bug Fixes

* close the dns provider tab after domain setup ([#52831](https://github.com/okou-ai/okou/issues/52831)) ([fb037db](https://github.com/okou-ai/okou/commit/fb037db2c2d85c8aaaba301b05b9ccaf00f976bc))
* limit okou debug to entry points and default it off ([#52817](https://github.com/okou-ai/okou/issues/52817)) ([931eeb3](https://github.com/okou-ai/okou/commit/931eeb3061c871f5c308d0d44271c2365119c61d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.2

## [8.897.1](https://github.com/okou-ai/okou/compare/core-v8.897.0...core-v8.897.1) (2026-12-02)


### Bug Fixes

* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))


### Refactoring

* **api:** retire incremental storage prepare ([#52808](https://github.com/okou-ai/okou/issues/52808)) ([5832726](https://github.com/okou-ai/okou/commit/5832726c386c948b2dac9f7efecc1bead8c085f5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.1

## [8.897.0](https://github.com/okou-ai/okou/compare/core-v8.896.0...core-v8.897.0) (2026-12-02)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.0

## [8.896.0](https://github.com/okou-ai/okou/compare/core-v8.895.1...core-v8.896.0) (2026-12-01)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))


### Refactoring

* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.153.0

## [8.895.1](https://github.com/okou-ai/okou/compare/core-v8.895.0...core-v8.895.1) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.152.0

## [8.895.0](https://github.com/okou-ai/okou/compare/core-v8.894.0...core-v8.895.0) (2026-12-01)


### Features

* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.1

## [8.894.0](https://github.com/okou-ai/okou/compare/core-v8.893.1...core-v8.894.0) (2026-12-01)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.0

## [8.893.1](https://github.com/okou-ai/okou/compare/core-v8.893.0...core-v8.893.1) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.150.0

## [8.893.0](https://github.com/okou-ai/okou/compare/core-v8.892.6...core-v8.893.0) (2026-12-01)


### Features

* **app:** roll out zip artifact previews and retire the feature switch ([#52307](https://github.com/okou-ai/okou/issues/52307)) ([0785766](https://github.com/okou-ai/okou/commit/0785766a120f1d2a710fbad0cca1c5d92791d828))
* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.4

## [8.892.6](https://github.com/okou-ai/okou/compare/core-v8.892.5...core-v8.892.6) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.3

## [8.892.5](https://github.com/okou-ai/okou/compare/core-v8.892.4...core-v8.892.5) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.2

## [8.892.4](https://github.com/okou-ai/okou/compare/core-v8.892.3...core-v8.892.4) (2026-12-01)


### Refactoring

* remove tiktok oauth connector feature switch ([#52229](https://github.com/okou-ai/okou/issues/52229)) ([b2a9ccc](https://github.com/okou-ai/okou/commit/b2a9ccca11a564fec1a586f41b998c161c824671))

## [8.892.3](https://github.com/okou-ai/okou/compare/core-v8.892.2...core-v8.892.3) (2026-12-01)


### Performance Improvements

* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.1

## [8.892.2](https://github.com/okou-ai/okou/compare/core-v8.892.1...core-v8.892.2) (2026-12-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.0
