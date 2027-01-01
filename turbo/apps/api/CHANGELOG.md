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

## [4.5.6](https://github.com/okou-ai/okou/compare/api-v4.5.5...api-v4.5.6) (2027-01-01)


### Bug Fixes

* **api:** log redacted worker request exceptions ([#62031](https://github.com/okou-ai/okou/issues/62031)) ([0ce6c98](https://github.com/okou-ai/okou/commit/0ce6c98639477b32a26a2ac1436cdd3eecb9021a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1083.6
    * @okouai/db bumped to 3.66.17
    * @okouai/pi-agent-runtime bumped to 1.59.135

## [4.5.5](https://github.com/okou-ai/okou/compare/api-v4.5.4...api-v4.5.5) (2027-01-01)


### Refactoring

* **devices:** render owned devices from event sourcing and decouple shared and presence ([#62023](https://github.com/okou-ai/okou/issues/62023)) ([6c65397](https://github.com/okou-ai/okou/commit/6c653972525c9d1730288640c4e3500feff67df2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.6
    * @okouai/core bumped to 8.1083.5
    * @okouai/db bumped to 3.66.16
    * @okouai/pi-agent-runtime bumped to 1.59.134

## [4.5.4](https://github.com/okou-ai/okou/compare/api-v4.5.3...api-v4.5.4) (2027-01-01)


### Bug Fixes

* exclude firebase test lab from android feedback and template analytics ([#62024](https://github.com/okou-ai/okou/issues/62024)) ([e28b4cb](https://github.com/okou-ai/okou/commit/e28b4cb0f2f6e5778af5dc1aa61ed71182176073))


### Performance Improvements

* **api:** isolate worker, bootstrap, admission, and test typecheck boundaries ([#62026](https://github.com/okou-ai/okou/issues/62026)) ([9385816](https://github.com/okou-ai/okou/commit/9385816d6a59585c2755c492b4e228094c53efc6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.5
    * @okouai/connectors bumped to 3.43.1
    * @okouai/core bumped to 8.1083.4
    * @okouai/db bumped to 3.66.15
    * @okouai/pi-agent-runtime bumped to 1.59.133

## [4.5.3](https://github.com/okou-ai/okou/compare/api-v4.5.2...api-v4.5.3) (2027-01-01)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.4
    * @okouai/core bumped to 8.1083.3
    * @okouai/db bumped to 3.66.14
    * @okouai/pi-agent-runtime bumped to 1.59.132

## [4.5.2](https://github.com/okou-ai/okou/compare/api-v4.5.1...api-v4.5.2) (2027-01-01)


### Refactoring

* **app:** unify device presence and resource stream loops ([#61991](https://github.com/okou-ai/okou/issues/61991)) ([af70e94](https://github.com/okou-ai/okou/commit/af70e945f4511f335e443370606fd274664601ba))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.3
    * @okouai/core bumped to 8.1083.2
    * @okouai/db bumped to 3.66.13
    * @okouai/pi-agent-runtime bumped to 1.59.131

## [4.5.1](https://github.com/okou-ai/okou/compare/api-v4.5.0...api-v4.5.1) (2027-01-01)


### Refactoring

* **api:** drop unused MODEL_PROVIDER_PI_APIS export and restore NormalizedWireRequest typing ([#61982](https://github.com/okou-ai/okou/issues/61982)) ([325115f](https://github.com/okou-ai/okou/commit/325115ff95972e683fed87b5d54955e3d2693543))
* **api:** prune dead m-z service branches, unused inputs, and duplicate predicates ([#61977](https://github.com/okou-ai/okou/issues/61977)) ([48472d2](https://github.com/okou-ai/okou/commit/48472d28fe2fd3812544c92eb24ca2191aa3346a))
* **api:** remove redundant auth and multipart checks in m-z routes ([#61978](https://github.com/okou-ai/okou/issues/61978)) ([5757da4](https://github.com/okou-ai/okou/commit/5757da4b474414b864e15962026bc134250a1997))
* remove expired deployment compatibility ([#61988](https://github.com/okou-ai/okou/issues/61988)) ([274cfec](https://github.com/okou-ai/okou/commit/274cfec84332bcc70f3c7cbf257e88846ff89950))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.2
    * @okouai/core bumped to 8.1083.1
    * @okouai/db bumped to 3.66.12
    * @okouai/pi-agent-runtime bumped to 1.59.130

## [4.5.0](https://github.com/okou-ai/okou/compare/api-v4.4.0...api-v4.5.0) (2026-12-31)


### Features

* **api:** renew grok credentials for run-bound firewall requests ([#61904](https://github.com/okou-ai/okou/issues/61904)) ([499f5a2](https://github.com/okou-ai/okou/commit/499f5a2cbc0bd1e533c3965cef5c8712062e757c))
* **core:** release realtime drafts and sandbox peer services ([#61949](https://github.com/okou-ai/okou/issues/61949)) ([d4563f2](https://github.com/okou-ai/okou/commit/d4563f2b59e481131094c1f6387bf40017394b62))


### Bug Fixes

* **api:** preserve strong etags on uncompressed connector proxy responses ([#61911](https://github.com/okou-ai/okou/issues/61911)) ([f34f840](https://github.com/okou-ai/okou/commit/f34f840a876ef926d05a89d21c8cfcc54822f6a1))


### Refactoring

* **api:** internalize intra-file-only m-z service exports ([#61951](https://github.com/okou-ai/okou/issues/61951)) ([33dc059](https://github.com/okou-ai/okou/commit/33dc0590a7830727dfc4036adcc763172f77c017))
* **api:** narrow connector and credential runtime interfaces ([#61918](https://github.com/okou-ai/okou/issues/61918)) ([66010e4](https://github.com/okou-ai/okou/commit/66010e4a242844ab4ce5733911f96b4e34803c33))
* **api:** narrow internal artifact, chat, and hosted service exports ([#61944](https://github.com/okou-ai/okou/issues/61944)) ([396c961](https://github.com/okou-ai/okou/commit/396c961cb70e69be3ca9c27ea620e67a63c9832c))
* **api:** prune dead oauth callback guard, unreachable uuid check, and obsolete route assertions ([#61948](https://github.com/okou-ai/okou/issues/61948)) ([1ee6f32](https://github.com/okou-ai/okou/commit/1ee6f323a9e8043e87c0d029469863a347a32b50))
* **api:** prune dead route fallbacks and unreachable auth guards ([#61965](https://github.com/okou-ai/okou/issues/61965)) ([829c7a4](https://github.com/okou-ai/okou/commit/829c7a401092cbab4e9cef6f793f156dfca4e60f))
* **api:** prune dead snapshot copy paths and unused service inputs ([#61940](https://github.com/okou-ai/okou/issues/61940)) ([fa23ec2](https://github.com/okou-ai/okou/commit/fa23ec29a6a9b1fcc0f41d0367284a19a0ec6b58))
* **api:** remove obsolete stripe invoice settlement branches ([#61928](https://github.com/okou-ai/okou/issues/61928)) ([961d3ac](https://github.com/okou-ai/okou/commit/961d3ac5b497c218c3b9e4cbf89b22521ceaf572))
* **api:** remove obsolete Telegram bot service branches ([#61915](https://github.com/okou-ai/okou/issues/61915)) ([84eebf0](https://github.com/okou-ai/okou/commit/84eebf0c5110aad3f23f8a015f1d6108adedb978))
* **api:** remove orphaned legacy seed and narrow internal lib surface ([#61942](https://github.com/okou-ai/okou/issues/61942)) ([e74a60b](https://github.com/okou-ai/okou/commit/e74a60bef95bb3aa476907c3e3970e605e65599e))
* **api:** remove unused discord, calendar watch, and email service inputs ([#61956](https://github.com/okou-ai/okou/issues/61956)) ([9d225e9](https://github.com/okou-ai/okou/commit/9d225e972a1473962de8e64fbb818dcf60fa1a85))
* **api:** remove unused m-z service inputs and private collector type export ([#61962](https://github.com/okou-ai/okou/issues/61962)) ([021867e](https://github.com/okou-ai/okou/commit/021867e8881ae8b3f27b09441706fdc57e0af33c))
* **api:** remove unused route observation, gateway, and lib branches ([#61969](https://github.com/okou-ai/okou/issues/61969)) ([b7797de](https://github.com/okou-ai/okou/commit/b7797ded58c05819833c491bfb75f09e0bcd6661))
* **api:** remove unused telegram link status service inputs ([#61936](https://github.com/okou-ai/okou/issues/61936)) ([8187c88](https://github.com/okou-ai/okou/commit/8187c88bbac30cd61180288f0812e9e8699562c7))
* **api:** retire the unused teams connection post ([#61920](https://github.com/okou-ai/okou/issues/61920)) ([5225912](https://github.com/okou-ai/okou/commit/52259127d43df0b11fbc52ff019d336e55cccee0))
* **api:** trim retired workflow data and integration inputs ([#61930](https://github.com/okou-ai/okou/issues/61930)) ([d64ac5d](https://github.com/okou-ai/okou/commit/d64ac5d15d44c7db79c34b565695f69c6158a2d4))
* **api:** trim unused SDK methods and adapter exports ([#61929](https://github.com/okou-ai/okou/issues/61929)) ([7313bc8](https://github.com/okou-ai/okou/commit/7313bc853abda7aa9e53ec84276475c2e72fc22d))
* **app:** follow device presence for agent list subscriptions ([#61909](https://github.com/okou-ai/okou/issues/61909)) ([43f8fa4](https://github.com/okou-ai/okou/commit/43f8fa4350c0d82e299d0932298ecc4ba3ebc6e1))
* **contracts:** remove dead helpers, redundant wrappers, and deprecated refresh query ([#61943](https://github.com/okou-ai/okou/issues/61943)) ([2660b3e](https://github.com/okou-ai/okou/commit/2660b3e778a90ca70672b452503078a8480f385e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.1
    * @okouai/connectors bumped to 3.43.0
    * @okouai/core bumped to 8.1083.0
    * @okouai/db bumped to 3.66.11
    * @okouai/pi-agent-runtime bumped to 1.59.129

## [4.4.0](https://github.com/okou-ai/okou/compare/api-v4.3.0...api-v4.4.0) (2026-12-31)


### Features

* connect active sandboxes for files, commands and loopback ports ([#61900](https://github.com/okou-ai/okou/issues/61900)) ([0ecd0d5](https://github.com/okou-ai/okou/commit/0ecd0d5f22663dc78edcaf688bbeb4afef0407c0))
* manage local agents directly through herdr core ([#61881](https://github.com/okou-ai/okou/issues/61881)) ([08c3b6e](https://github.com/okou-ai/okou/commit/08c3b6e21aea0f4ba450cf374f91d7e94dbb0e71))


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.4.0
    * @okouai/core bumped to 8.1082.0
    * @okouai/db bumped to 3.66.10
    * @okouai/pi-agent-runtime bumped to 1.59.128

## [4.3.0](https://github.com/okou-ai/okou/compare/api-v4.2.0...api-v4.3.0) (2026-12-31)


### Features

* connect personal grok accounts with oauth device code behind a feature switch ([#61793](https://github.com/okou-ai/okou/issues/61793)) ([58d06c4](https://github.com/okou-ai/okou/commit/58d06c4930808b5e17f67f1f769a9d280c829b93))


### Bug Fixes

* open chat links without retired approval routing rules ([#61873](https://github.com/okou-ai/okou/issues/61873)) ([3448363](https://github.com/okou-ai/okou/commit/344836325344fd9a236d563e6ef10ffb3f6d373c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.3.0
    * @okouai/core bumped to 8.1081.0
    * @okouai/db bumped to 3.66.9
    * @okouai/pi-agent-runtime bumped to 1.59.127

## [4.2.0](https://github.com/okou-ai/okou/compare/api-v4.1.0...api-v4.2.0) (2026-12-31)


### Features

* review batch drive uploads in a chat card ([#61759](https://github.com/okou-ai/okou/issues/61759)) ([ab2eb95](https://github.com/okou-ai/okou/commit/ab2eb958d5c7852b996990d5468f13384c4910d2))


### Bug Fixes

* **app:** show device access and controls on local agent mentions ([#61815](https://github.com/okou-ai/okou/issues/61815)) ([ff9d980](https://github.com/okou-ai/okou/commit/ff9d980232942511d5a6c7ddc85cb77d98d38bd3))
* **chat:** keep action links in new windows and route approvals through the server ([#61813](https://github.com/okou-ai/okou/issues/61813)) ([c150b77](https://github.com/okou-ai/okou/commit/c150b773ec8ee170b1e045b05048939ccdc2b4fe))


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))
* retire composer voice dictation ([#61862](https://github.com/okou-ai/okou/issues/61862)) ([899e6c7](https://github.com/okou-ai/okou/commit/899e6c7ec46906c0e834594d104fa503d1c6cbd9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.2.0
    * @okouai/core bumped to 8.1080.0
    * @okouai/db bumped to 3.66.8
    * @okouai/pi-agent-runtime bumped to 1.59.126

## [4.1.0](https://github.com/okou-ai/okou/compare/api-v4.0.0...api-v4.1.0) (2026-12-31)


### Features

* review google workspace actions missing from official mcp tools ([#61810](https://github.com/okou-ai/okou/issues/61810)) ([4ab3a19](https://github.com/okou-ai/okou/commit/4ab3a19c0f374afcddc3c5a9f2825731c662e4ac))


### Bug Fixes

* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))
* scope platform actions and drafts to their owners ([#61144](https://github.com/okou-ai/okou/issues/61144)) ([6be973c](https://github.com/okou-ai/okou/commit/6be973c1bdbe56b74e27cf7cc641fb96a720b00b))


### Refactoring

* retire the built-in connector sync feature switch ([#61811](https://github.com/okou-ai/okou/issues/61811)) ([8d694bb](https://github.com/okou-ai/okou/commit/8d694bb63d65a36580516d3064a6f910cebabd1d))


### Performance Improvements

* stream drive mcp uploads and raise the agent limit to 8 mib ([#61745](https://github.com/okou-ai/okou/issues/61745)) ([2804ed3](https://github.com/okou-ai/okou/commit/2804ed341961af6feea38b01e0404f697997f473))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.1.0
    * @okouai/core bumped to 8.1079.2
    * @okouai/db bumped to 3.66.7
    * @okouai/pi-agent-runtime bumped to 1.59.125

## [4.0.0](https://github.com/okou-ai/okou/compare/api-v3.145.0...api-v4.0.0) (2026-12-31)


### ⚠ BREAKING CHANGES

* **api:** Clients must use upload_voice_chunk instead of prepare_voice_upload and complete_voice_upload. Use the returned fileId with send_chat_message.

### Features

* **api:** replace mcp voice uploads with opus chunks ([#61797](https://github.com/okou-ai/okou/issues/61797)) ([d9122cc](https://github.com/okou-ai/okou/commit/d9122ccfe3eb28b70f02fd39f0f6c7441d915134))


### Refactoring

* retire the personal device sync feature switch ([#61796](https://github.com/okou-ai/okou/issues/61796)) ([96ea30a](https://github.com/okou-ai/okou/commit/96ea30ad8e96457e3e8025944427d1cb6e56209b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 4.0.0
    * @okouai/core bumped to 8.1079.1
    * @okouai/db bumped to 3.66.6
    * @okouai/pi-agent-runtime bumped to 1.59.124

## [3.145.0](https://github.com/okou-ai/okou/compare/api-v3.144.1...api-v3.145.0) (2026-12-31)


### Features

* enable built-in connector sync and notify members after account changes ([#61773](https://github.com/okou-ai/okou/issues/61773)) ([4c656a0](https://github.com/okou-ai/okou/commit/4c656a025a90e96cf08668c6613b54f8d2992a07))


### Bug Fixes

* **app:** apply image preview preferences when opening chat images ([#61770](https://github.com/okou-ai/okou/issues/61770)) ([6ee250a](https://github.com/okou-ai/okou/commit/6ee250a54cb22416f8d178a61dfd08346f2f8af5))
* show verified approval scope and decision receipts across chat clients ([#61772](https://github.com/okou-ai/okou/issues/61772)) ([42acb04](https://github.com/okou-ai/okou/commit/42acb0434cc15fb177bab3254b8b29422fae1859))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.2
    * @okouai/core bumped to 8.1079.0
    * @okouai/db bumped to 3.66.5
    * @okouai/pi-agent-runtime bumped to 1.59.123

## [3.144.1](https://github.com/okou-ai/okou/compare/api-v3.144.0...api-v3.144.1) (2026-12-31)


### Bug Fixes

* **app:** show device approval receipts in chat ([#61778](https://github.com/okou-ai/okou/issues/61778)) ([271e10a](https://github.com/okou-ai/okou/commit/271e10a7812f7356e465b99f05c67073eb091037))


### Refactoring

* **chat:** roll out media galleries and retire the feature switch ([#61182](https://github.com/okou-ai/okou/issues/61182)) ([35b4f98](https://github.com/okou-ai/okou/commit/35b4f98260e577dc490ff593c7a21dd7583213aa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.1
    * @okouai/core bumped to 8.1078.1
    * @okouai/db bumped to 3.66.4
    * @okouai/pi-agent-runtime bumped to 1.59.122

## [3.144.0](https://github.com/okou-ai/okou/compare/api-v3.143.0...api-v3.144.0) (2026-12-31)


### Features

* **api:** proxy permitted http requests for connected accounts ([#61501](https://github.com/okou-ai/okou/issues/61501)) ([ed81a9a](https://github.com/okou-ai/okou/commit/ed81a9a46334fc77d0dee144196ad43b22612957))


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))
* use the existing iroh agent stream for session discovery ([#61761](https://github.com/okou-ai/okou/issues/61761)) ([095cc82](https://github.com/okou-ai/okou/commit/095cc8285d8d01d916e69d12e47948bd16c04568))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.138.0
    * @okouai/connectors bumped to 3.42.0
    * @okouai/core bumped to 8.1078.0
    * @okouai/db bumped to 3.66.3
    * @okouai/pi-agent-runtime bumped to 1.59.121

## [3.143.0](https://github.com/okou-ai/okou/compare/api-v3.142.0...api-v3.143.0) (2026-12-31)


### Features

* enable personal device sync and rank shared computers alongside owned devices ([#61764](https://github.com/okou-ai/okou/issues/61764)) ([169b5c6](https://github.com/okou-ai/okou/commit/169b5c62b75c13fdaa2acea934c7587154af1e2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1077.0
    * @okouai/db bumped to 3.66.2
    * @okouai/pi-agent-runtime bumped to 1.59.120

## [3.142.0](https://github.com/okou-ai/okou/compare/api-v3.141.0...api-v3.142.0) (2026-12-31)


### Features

* enable member favorite replay and snapshots after writer cutover ([#61751](https://github.com/okou-ai/okou/issues/61751)) ([8f39f8a](https://github.com/okou-ai/okou/commit/8f39f8ad10b75b68b274dc55807bd6199f025e8f))


### Bug Fixes

* **api:** log expected slack oauth code rejections as warnings ([#61752](https://github.com/okou-ai/okou/issues/61752)) ([a214832](https://github.com/okou-ai/okou/commit/a214832909bb509792630903d490043cab1adde6))

## [3.141.0](https://github.com/okou-ai/okou/compare/api-v3.140.0...api-v3.141.0) (2026-12-31)


### Features

* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.137.0
    * @okouai/connectors bumped to 3.41.0
    * @okouai/core bumped to 8.1076.0
    * @okouai/db bumped to 3.66.1
    * @okouai/pi-agent-runtime bumped to 1.59.119

## [3.140.0](https://github.com/okou-ai/okou/compare/api-v3.139.0...api-v3.140.0) (2026-12-31)


### Features

* sync artifact favorites per workspace member across clients ([#61671](https://github.com/okou-ai/okou/issues/61671)) ([45be131](https://github.com/okou-ai/okou/commit/45be1318d1806d53b12d9dc61618cd4080b5f9b6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.136.0
    * @okouai/core bumped to 8.1075.0
    * @okouai/db bumped to 3.66.0
    * @okouai/pi-agent-runtime bumped to 1.59.118

## [3.139.0](https://github.com/okou-ai/okou/compare/api-v3.138.1...api-v3.139.0) (2026-12-31)


### Features

* **app:** show live local agent sessions in the workspace sidebar ([#61698](https://github.com/okou-ai/okou/issues/61698)) ([add1344](https://github.com/okou-ai/okou/commit/add13443c75efa5810d1e5f532dbb950e46d99f2))
* attribute new signups to the first authorized mcp client ([#61720](https://github.com/okou-ai/okou/issues/61720)) ([89088d2](https://github.com/okou-ai/okou/commit/89088d2074385d83f79a442f6d1effafc1654925))


### Bug Fixes

* **api:** verify flattened apex domains and reactivate moved hostnames ([#61705](https://github.com/okou-ai/okou/issues/61705)) ([4dcc0e5](https://github.com/okou-ai/okou/commit/4dcc0e5c11cf41062a9726874b2079a6bf43ef4e))
* **slack:** request group dm history in bot install oauth ([#61732](https://github.com/okou-ai/okou/issues/61732)) ([f19badd](https://github.com/okou-ai/okou/commit/f19badde25d36b8dcd92e5106b6a5358f52808d4))


### Refactoring

* remove zoom connector feature switch ([#61731](https://github.com/okou-ai/okou/issues/61731)) ([320f580](https://github.com/okou-ai/okou/commit/320f580af350f988baccc4e4523e5c805cace146))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.135.0
    * @okouai/core bumped to 8.1074.1
    * @okouai/db bumped to 3.65.0
    * @okouai/pi-agent-runtime bumped to 1.59.117

## [3.138.1](https://github.com/okou-ai/okou/compare/api-v3.138.0...api-v3.138.1) (2026-12-31)


### Bug Fixes

* **app:** open skill details in the workspace panel ([#61702](https://github.com/okou-ai/okou/issues/61702)) ([0c06e3c](https://github.com/okou-ai/okou/commit/0c06e3c2ff30637ea74018d4ca5bedc37038f7aa))
* **app:** wait for pending ably attachments before detaching run output ([#61701](https://github.com/okou-ai/okou/issues/61701)) ([15ee325](https://github.com/okou-ai/okou/commit/15ee325d8a754cf15ceb0d3d16d739bd371f6610))


### Refactoring

* join personal device checkpoints with live access across clients ([#61655](https://github.com/okou-ai/okou/issues/61655)) ([d7aca89](https://github.com/okou-ai/okou/commit/d7aca89889e1e930afed6d9643517201852e736a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.1
    * @okouai/core bumped to 8.1074.0
    * @okouai/db bumped to 3.64.1
    * @okouai/pi-agent-runtime bumped to 1.59.116

## [3.138.0](https://github.com/okou-ai/okou/compare/api-v3.137.0...api-v3.138.0) (2026-12-31)


### Features

* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))
* steer active runs to wrap up on low subscription quota ([#61669](https://github.com/okou-ai/okou/issues/61669)) ([b19d54b](https://github.com/okou-ai/okou/commit/b19d54b051bee9051844f384345a83839a64a4c5))


### Bug Fixes

* **api:** avoid duplicate warnings for rejected fal callbacks ([#61647](https://github.com/okou-ai/okou/issues/61647)) ([c985877](https://github.com/okou-ai/okou/commit/c9858774059895e43bb96cd5d50861edfe9b4e1d))
* **api:** distinguish interrupted browser window checks on lease and reuse ([#61652](https://github.com/okou-ai/okou/issues/61652)) ([68577a3](https://github.com/okou-ai/okou/commit/68577a39a5fe0a94f2cccfd3a66cce4ee3322863))
* **api:** preserve push registrations on ambiguous fcm errors and quiet token expiry ([#61640](https://github.com/okou-ai/okou/issues/61640)) ([cfb7a60](https://github.com/okou-ai/okou/commit/cfb7a605ed8b1fc914d8431b57a4018c02a26edb))


### Refactoring

* unify the google rollout for gmail, drive and slides ([#61150](https://github.com/okou-ai/okou/issues/61150)) ([9eb6acb](https://github.com/okou-ai/okou/commit/9eb6acbb4c9427d21adfff0459774e1763c38a42))
* use the personal artifact directory on all clients ([#61629](https://github.com/okou-ai/okou/issues/61629)) ([9d49d67](https://github.com/okou-ai/okou/commit/9d49d67de77a5aa1ce5fc9dc359b849b55c46572))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.134.0
    * @okouai/core bumped to 8.1073.0
    * @okouai/db bumped to 3.64.0
    * @okouai/pi-agent-runtime bumped to 1.59.115

## [3.137.0](https://github.com/okou-ai/okou/compare/api-v3.136.2...api-v3.137.0) (2026-12-31)


### Features

* **browser:** make grouped cloud browser inputs available to everyone ([#61632](https://github.com/okou-ai/okou/issues/61632)) ([466bdb8](https://github.com/okou-ai/okou/commit/466bdb8ca94b7f6ee29c144a91b71f41e2086df2))
* **image:** enable qwen image 3.5 for everyone ([#61642](https://github.com/okou-ai/okou/issues/61642)) ([3a70d67](https://github.com/okou-ai/okou/commit/3a70d678babacf32961d29732671a8842d21bc4b))
* sync built-in connector accounts and permissions from member event streams ([#61589](https://github.com/okou-ai/okou/issues/61589)) ([25308cb](https://github.com/okou-ai/okou/commit/25308cbed82a46608e0c0706d9b74cd867c3f120))
* sync personal remote devices across web, ios and android ([#61588](https://github.com/okou-ai/okou/issues/61588)) ([ae3fb69](https://github.com/okou-ai/okou/commit/ae3fb69504b780083d6b20b0b43502ddaf4e7ebe))


### Bug Fixes

* **api:** prompt old desktop hosts to upgrade before tunnel validation ([#61637](https://github.com/okou-ai/okou/issues/61637)) ([ffea982](https://github.com/okou-ai/okou/commit/ffea98245b6561c74c9ebe5d0a6c44f2b07baf86))
* **api:** require reconnect for expired codex oauth refresh grants ([#61639](https://github.com/okou-ai/okou/issues/61639)) ([24bd9b4](https://github.com/okou-ai/okou/commit/24bd9b4bd99ca74623dfa88de5f6ea16b97d497d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.133.0
    * @okouai/connectors bumped to 3.40.1
    * @okouai/core bumped to 8.1072.0
    * @okouai/db bumped to 3.63.0
    * @okouai/pi-agent-runtime bumped to 1.59.114

## [3.136.2](https://github.com/okou-ai/okou/compare/api-v3.136.1...api-v3.136.2) (2026-12-31)


### Refactoring

* remove standalone remote agent sessions ([#61584](https://github.com/okou-ai/okou/issues/61584)) ([7cdf5a3](https://github.com/okou-ai/okou/commit/7cdf5a33ebe1fa1195d49e2bab49bda6c631cf44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.1
    * @okouai/core bumped to 8.1071.1
    * @okouai/db bumped to 3.62.1
    * @okouai/pi-agent-runtime bumped to 1.59.113

## [3.136.1](https://github.com/okou-ai/okou/compare/api-v3.136.0...api-v3.136.1) (2026-12-31)


### Bug Fixes

* **api:** always issue unified chat approval requests ([#61581](https://github.com/okou-ai/okou/issues/61581)) ([cc68e7e](https://github.com/okou-ai/okou/commit/cc68e7ed10415dcc309a793fb2c8fdae0b36ddd8))

## [3.136.0](https://github.com/okou-ai/okou/compare/api-v3.135.1...api-v3.136.0) (2026-12-30)


### Features

* sync personal artifact lists across web, ios and android ([#61505](https://github.com/okou-ai/okou/issues/61505)) ([83eb526](https://github.com/okou-ai/okou/commit/83eb5260fae09f5cf79828e34debcd25bca24fa0))
* unify chat approval requests across clients ([#61503](https://github.com/okou-ai/okou/issues/61503)) ([f296456](https://github.com/okou-ai/okou/commit/f296456cdace080f9b03033093639b647bd74c79))
* use skill commands in agent instructions and clients with new web links ([#61540](https://github.com/okou-ai/okou/issues/61540)) ([304c674](https://github.com/okou-ai/okou/commit/304c674374192f4d1949373a20f61ddf94785276))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.132.0
    * @okouai/core bumped to 8.1071.0
    * @okouai/db bumped to 3.62.0
    * @okouai/pi-agent-runtime bumped to 1.59.112

## [3.135.1](https://github.com/okou-ai/okou/compare/api-v3.135.0...api-v3.135.1) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1070.1
    * @okouai/db bumped to 3.61.1
    * @okouai/pi-agent-runtime bumped to 1.59.111

## [3.135.0](https://github.com/okou-ai/okou/compare/api-v3.134.0...api-v3.135.0) (2026-12-30)


### Features

* **app:** save image preview mode in workspace member preferences ([#61510](https://github.com/okou-ai/okou/issues/61510)) ([917753d](https://github.com/okou-ai/okou/commit/917753d828cd5513775680fa40919ec4d49e3e02))
* **browser:** fill multiple single-character inputs from one field ([#61500](https://github.com/okou-ai/okou/issues/61500)) ([ea4bfc6](https://github.com/okou-ai/okou/commit/ea4bfc6bf55d34036bbb80f1aa661384fe062a9f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.131.0
    * @okouai/core bumped to 8.1070.0
    * @okouai/db bumped to 3.61.0
    * @okouai/pi-agent-runtime bumped to 1.59.110

## [3.134.0](https://github.com/okou-ai/okou/compare/api-v3.133.2...api-v3.134.0) (2026-12-30)


### Features

* **core:** enable skill terminology for staff workspaces ([#61516](https://github.com/okou-ai/okou/issues/61516)) ([4cbaa6a](https://github.com/okou-ai/okou/commit/4cbaa6a836fc3456facef7bc9f7dfee4c88cce27))
* update selected devices from the workspace sidebar ([#61514](https://github.com/okou-ai/okou/issues/61514)) ([e0636f5](https://github.com/okou-ai/okou/commit/e0636f5e2e21f51c76ec3854d033f2b6f59db97b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.130.0
    * @okouai/core bumped to 8.1069.0
    * @okouai/db bumped to 3.60.2
    * @okouai/pi-agent-runtime bumped to 1.59.109

## [3.133.2](https://github.com/okou-ai/okou/compare/api-v3.133.1...api-v3.133.2) (2026-12-30)


### Bug Fixes

* **cli:** use Skill terminology when workflowAsSkills is enabled ([#61506](https://github.com/okou-ai/okou/issues/61506)) ([5d1ad4f](https://github.com/okou-ai/okou/commit/5d1ad4f940551395fa66de2ac1771fa5e93fe9e3))

## [3.133.1](https://github.com/okou-ai/okou/compare/api-v3.133.0...api-v3.133.1) (2026-12-30)


### Refactoring

* retire nine fully rolled out feature switches ([#61433](https://github.com/okou-ai/okou/issues/61433)) ([7fbaef3](https://github.com/okou-ai/okou/commit/7fbaef3009b8f13a1f52335e321a19936b413709))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1068.1
    * @okouai/db bumped to 3.60.1
    * @okouai/pi-agent-runtime bumped to 1.59.108

## [3.133.0](https://github.com/okou-ai/okou/compare/api-v3.132.0...api-v3.133.0) (2026-12-30)


### Features

* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.129.0
    * @okouai/core bumped to 8.1068.0
    * @okouai/db bumped to 3.60.0
    * @okouai/pi-agent-runtime bumped to 1.59.107

## [3.132.0](https://github.com/okou-ai/okou/compare/api-v3.131.1...api-v3.132.0) (2026-12-30)


### Features

* **app:** customize keyboard shortcuts by installed desktop platform ([#61462](https://github.com/okou-ai/okou/issues/61462)) ([996c324](https://github.com/okou-ai/okou/commit/996c32476607f306c38cd0ac1267b3c997c6cb7f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.128.0
    * @okouai/core bumped to 8.1067.0
    * @okouai/db bumped to 3.59.0
    * @okouai/pi-agent-runtime bumped to 1.59.106

## [3.131.1](https://github.com/okou-ai/okou/compare/api-v3.131.0...api-v3.131.1) (2026-12-30)


### Bug Fixes

* **api:** keep converted drive uploads stable across approvals ([#61187](https://github.com/okou-ai/okou/issues/61187)) ([513d5b9](https://github.com/okou-ai/okou/commit/513d5b9cf6a9b4b154b1b7de0763f96e4e9c0cd7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1066.0
    * @okouai/db bumped to 3.58.6
    * @okouai/pi-agent-runtime bumped to 1.59.105

## [3.131.0](https://github.com/okou-ai/okou/compare/api-v3.130.4...api-v3.131.0) (2026-12-30)


### Features

* render subscription sign-in with ghostty and release google ai ([#61400](https://github.com/okou-ai/okou/issues/61400)) ([17c4182](https://github.com/okou-ai/okou/commit/17c41824e801514dede69be069af40104d004720))


### Bug Fixes

* **core:** return chat forms to beta ([#61422](https://github.com/okou-ai/okou/issues/61422)) ([66c67b9](https://github.com/okou-ai/okou/commit/66c67b9d7a84563e183969086592bfabe327e3f1))
* **node-tunnel:** correlate live diagnostics dial failures with sandbox relay state ([#61424](https://github.com/okou-ai/okou/issues/61424)) ([0e55aba](https://github.com/okou-ai/okou/commit/0e55aba3b047f9e31cb2ce1580ed63217b378ee9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.127.0
    * @okouai/core bumped to 8.1065.0
    * @okouai/db bumped to 3.58.5
    * @okouai/pi-agent-runtime bumped to 1.59.104

## [3.130.4](https://github.com/okou-ai/okou/compare/api-v3.130.3...api-v3.130.4) (2026-12-30)


### Refactoring

* **app:** retire the composer website categories switch ([#61416](https://github.com/okou-ai/okou/issues/61416)) ([574ded2](https://github.com/okou-ai/okou/commit/574ded20f3ac3d8a3f757130265cf0a5475baee2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.126.0
    * @okouai/core bumped to 8.1064.1
    * @okouai/db bumped to 3.58.4
    * @okouai/pi-agent-runtime bumped to 1.59.103

## [3.130.3](https://github.com/okou-ai/okou/compare/api-v3.130.2...api-v3.130.3) (2026-12-30)


### Bug Fixes

* **api:** send queue notices in wechat and email ([#61104](https://github.com/okou-ai/okou/issues/61104)) ([f8ea7b4](https://github.com/okou-ai/okou/commit/f8ea7b4feff5fdd536d09d8bca32d4286c65df01))


### Refactoring

* **api:** route auxiliary generation through openrouter presets ([#61366](https://github.com/okou-ai/okou/issues/61366)) ([750bedf](https://github.com/okou-ai/okou/commit/750bedf1186546d92f3cbe52d3ba787b7da1d62f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1064.0
    * @okouai/db bumped to 3.58.3
    * @okouai/pi-agent-runtime bumped to 1.59.102

## [3.130.2](https://github.com/okou-ai/okou/compare/api-v3.130.1...api-v3.130.2) (2026-12-30)


### Bug Fixes

* explain regional restrictions when linking a codex subscription ([#61340](https://github.com/okou-ai/okou/issues/61340)) ([460ca13](https://github.com/okou-ai/okou/commit/460ca13c2f1818cd9ecee64a7250e463e2715a03))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.2
    * @okouai/core bumped to 8.1063.0
    * @okouai/db bumped to 3.58.2
    * @okouai/pi-agent-runtime bumped to 1.59.101

## [3.130.1](https://github.com/okou-ai/okou/compare/api-v3.130.0...api-v3.130.1) (2026-12-30)


### Bug Fixes

* **api:** preserve runner terminal cancellation grace after guest-reported run.failed ([#61319](https://github.com/okou-ai/okou/issues/61319)) ([3083e56](https://github.com/okou-ai/okou/commit/3083e566db55ae57f051afbe958e9bd4fc1a15b1))
* **runner,api:** prevent stale parked sandboxes and caches from skipping a completed turn ([#61325](https://github.com/okou-ai/okou/issues/61325)) ([c8bbc4c](https://github.com/okou-ai/okou/commit/c8bbc4c8801c48d684caa888c6e163e7f965271a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.1
    * @okouai/core bumped to 8.1062.2
    * @okouai/db bumped to 3.58.1
    * @okouai/pi-agent-runtime bumped to 1.59.100

## [3.130.0](https://github.com/okou-ai/okou/compare/api-v3.129.3...api-v3.130.0) (2026-12-30)


### Features

* **app:** remember sidebar recents per workspace member ([#61296](https://github.com/okou-ai/okou/issues/61296)) ([32a7a7e](https://github.com/okou-ai/okou/commit/32a7a7e4f2c0703da55fd4221cda83a4c2f2edd7))


### Bug Fixes

* **android:** expose range step base for cloud browser ranges without min ([#61317](https://github.com/okou-ai/okou/issues/61317)) ([c4d8741](https://github.com/okou-ai/okou/commit/c4d87414f639c40f51363c60eb02ea0b2084349c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.125.0
    * @okouai/core bumped to 8.1062.1
    * @okouai/db bumped to 3.58.0
    * @okouai/pi-agent-runtime bumped to 1.59.99

## [3.129.3](https://github.com/okou-ai/okou/compare/api-v3.129.2...api-v3.129.3) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1062.0
    * @okouai/db bumped to 3.57.3
    * @okouai/pi-agent-runtime bumped to 1.59.98

## [3.129.2](https://github.com/okou-ai/okou/compare/api-v3.129.1...api-v3.129.2) (2026-12-30)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1061.0
    * @okouai/db bumped to 3.57.2
    * @okouai/pi-agent-runtime bumped to 1.59.97

## [3.129.1](https://github.com/okou-ai/okou/compare/api-v3.129.0...api-v3.129.1) (2026-12-30)


### Refactoring

* **node:** require endpoint registration for device hosts ([#61197](https://github.com/okou-ai/okou/issues/61197)) ([707a651](https://github.com/okou-ai/okou/commit/707a6511cbe4a1032c5220d7a9fe38b73e7fa6b5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.124.0
    * @okouai/core bumped to 8.1060.0
    * @okouai/db bumped to 3.57.1
    * @okouai/pi-agent-runtime bumped to 1.59.96

## [3.129.0](https://github.com/okou-ai/okou/compare/api-v3.128.0...api-v3.129.0) (2026-12-29)


### Features

* **app:** show paired agent sessions above the home composer ([#60981](https://github.com/okou-ai/okou/issues/60981)) ([00c6802](https://github.com/okou-ai/okou/commit/00c6802eb88d2f0ee6152eb3c98d5777a3e38b1d))
* **connectors:** support google postmaster tools oauth ([#61108](https://github.com/okou-ai/okou/issues/61108)) ([ecee44b](https://github.com/okou-ai/okou/commit/ecee44b242b3786789476350dfb5d0b1f31c8fed))
* **node:** bind device registrations to the live iroh endpoint ([#61164](https://github.com/okou-ai/okou/issues/61164)) ([b697908](https://github.com/okou-ai/okou/commit/b697908e163b89ad35be51c463e8edd7bdd44d17))
* order sidebar recents by latest run end ([#61181](https://github.com/okou-ai/okou/issues/61181)) ([2fdb528](https://github.com/okou-ai/okou/commit/2fdb5286c94423eeba848659ef570202288962a9))


### Bug Fixes

* **api:** limit table guidance to comparisons and lookups with short cells ([#61121](https://github.com/okou-ai/okou/issues/61121)) ([ac93f08](https://github.com/okou-ai/okou/commit/ac93f08c513625d5babfaa2ae0f4445f02c63ad7))
* **api:** use delegated access for teams file references ([#61173](https://github.com/okou-ai/okou/issues/61173)) ([0717168](https://github.com/okou-ai/okou/commit/0717168af6a7d95788f16659bd736df1ac10f0cf))
* **runner:** preserve home continuity across rolling upgrades ([#61128](https://github.com/okou-ai/okou/issues/61128)) ([f9e2608](https://github.com/okou-ai/okou/commit/f9e260803bd695c8d37a55e986cc3ded3284ed1a))


### Refactoring

* **android:** require service policies for computer card approvals ([#61112](https://github.com/okou-ai/okou/issues/61112)) ([940b2e1](https://github.com/okou-ai/okou/commit/940b2e1c8d550a0e52029a0907ca0ab34b75227b))


### Performance Improvements

* **api:** rotate chat search orphan cleanup across uuid ranges ([#61148](https://github.com/okou-ai/okou/issues/61148)) ([f1db3db](https://github.com/okou-ai/okou/commit/f1db3db70dbaa61ae0a4638e662da726be672daf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.123.0
    * @okouai/connectors bumped to 3.40.0
    * @okouai/core bumped to 8.1059.0
    * @okouai/db bumped to 3.57.0
    * @okouai/pi-agent-runtime bumped to 1.59.95

## [3.128.0](https://github.com/okou-ai/okou/compare/api-v3.127.1...api-v3.128.0) (2026-12-29)


### Features

* **mcp:** guide new hosts through okou-node login and install ([#61010](https://github.com/okou-ai/okou/issues/61010)) ([9824bba](https://github.com/okou-ai/okou/commit/9824bba0abd3b281dbc08f1642353c1693eb7dab))


### Bug Fixes

* **api:** guide inline html previews by how much they clarify the answer ([#61083](https://github.com/okou-ai/okou/issues/61083)) ([2f79752](https://github.com/okou-ai/okou/commit/2f797526ee59b8b0e462609d9f217e377c5cb438))
* **api:** link busy computer notices to the queue panel ([#61091](https://github.com/okou-ai/okou/issues/61091)) ([dceee68](https://github.com/okou-ai/okou/commit/dceee686138ae419b9234f81b028f9ee282be452))
* **api:** use one connector catalog snapshot per sync ([#61115](https://github.com/okou-ai/okou/issues/61115)) ([e1c02e8](https://github.com/okou-ai/okou/commit/e1c02e847935cd6c67a3fa6fc34fd0024bbe21ac))
* **app:** reflect codex quota resets and available subscription actions in models ([#61118](https://github.com/okou-ai/okou/issues/61118)) ([85ab10f](https://github.com/okou-ai/okou/commit/85ab10fbcf2869a4829e8174d19d185dd698d4aa))
* **desktop:** open connector oauth in the default browser ([#61006](https://github.com/okou-ai/okou/issues/61006)) ([9156a00](https://github.com/okou-ai/okou/commit/9156a003ab1d4441936b07dcda431404f64ee3cd))


### Refactoring

* **api:** retire project-scoped artifact lookups after the ios upgrade ([#61033](https://github.com/okou-ai/okou/issues/61033)) ([dcc3cfe](https://github.com/okou-ai/okou/commit/dcc3cfe3594a3ddaf40fdebeeaf7b2c98ac15fd7))
* **api:** retire the runner group realtime token endpoint ([#60861](https://github.com/okou-ai/okou/issues/60861)) ([114f3ac](https://github.com/okou-ai/okou/commit/114f3ac37fef8409866d7aa157ff20be0d837327))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.122.0
    * @okouai/core bumped to 8.1058.0
    * @okouai/db bumped to 3.56.4
    * @okouai/pi-agent-runtime bumped to 1.59.94

## [3.127.1](https://github.com/okou-ai/okou/compare/api-v3.127.0...api-v3.127.1) (2026-12-29)


### Bug Fixes

* open uploaded artifacts in google drive from the download menu ([#61061](https://github.com/okou-ai/okou/issues/61061)) ([b3de2c1](https://github.com/okou-ai/okou/commit/b3de2c1c192bdaa38bdc59ced7f39505cce81c52))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.1
    * @okouai/core bumped to 8.1057.1
    * @okouai/db bumped to 3.56.3
    * @okouai/pi-agent-runtime bumped to 1.59.93

## [3.127.0](https://github.com/okou-ai/okou/compare/api-v3.126.1...api-v3.127.0) (2026-12-29)


### Features

* connect messaging integrations from chat and resume the task ([#60833](https://github.com/okou-ai/okou/issues/60833)) ([80a755c](https://github.com/okou-ai/okou/commit/80a755cb1485bf0af1d502fe17f8865caf23d8fe))
* reward users for creating presentations and websites ([#60896](https://github.com/okou-ai/okou/issues/60896)) ([4cdef8c](https://github.com/okou-ai/okou/commit/4cdef8c8c457116d29a559255b93f6558e7c3105))


### Bug Fixes

* align connector authorization and permission reviews across clients ([#60909](https://github.com/okou-ai/okou/issues/60909)) ([b6abcf7](https://github.com/okou-ai/okou/commit/b6abcf7da3239482d52b58840d1fc6b561c26e36)) [#60754](https://github.com/okou-ai/okou/issues/60754)
* **api:** require ios 0.139.0 for testflight clients ([#61001](https://github.com/okou-ai/okou/issues/61001)) ([61dde4c](https://github.com/okou-ai/okou/commit/61dde4ceb06f6e0eb6d6ae7e8142f1b6891f8c57))


### Refactoring

* remove the for you reflection feature switch ([#61004](https://github.com/okou-ai/okou/issues/61004)) ([f15eaaa](https://github.com/okou-ai/okou/commit/f15eaaa1718aa20e40c50f4d8b09c84c1c36ea35))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.121.0
    * @okouai/core bumped to 8.1057.0
    * @okouai/db bumped to 3.56.2
    * @okouai/pi-agent-runtime bumped to 1.59.92

## [3.126.1](https://github.com/okou-ai/okou/compare/api-v3.126.0...api-v3.126.1) (2026-12-29)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1056.0
    * @okouai/db bumped to 3.56.1
    * @okouai/pi-agent-runtime bumped to 1.59.91

## [3.126.0](https://github.com/okou-ai/okou/compare/api-v3.125.6...api-v3.126.0) (2026-12-29)


### Features

* remove remote device and workspace member caps ([#60969](https://github.com/okou-ai/okou/issues/60969)) ([9d64d60](https://github.com/okou-ai/okou/commit/9d64d600f022debed7a1abd5cd7713f43419b0bb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.120.0
    * @okouai/core bumped to 8.1055.0
    * @okouai/db bumped to 3.56.0
    * @okouai/pi-agent-runtime bumped to 1.59.90

## [3.125.6](https://github.com/okou-ai/okou/compare/api-v3.125.5...api-v3.125.6) (2026-12-29)


### Bug Fixes

* **mail:** keep confirmed sends visible during gmail preview failures ([#60890](https://github.com/okou-ai/okou/issues/60890)) ([5a981b0](https://github.com/okou-ai/okou/commit/5a981b0a6f18d331885580326930492d818d5613))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1054.0
    * @okouai/db bumped to 3.55.6
    * @okouai/pi-agent-runtime bumped to 1.59.89

## [3.125.5](https://github.com/okou-ai/okou/compare/api-v3.125.4...api-v3.125.5) (2026-12-29)


### Performance Improvements

* **api:** move completed chat push delivery off the response path ([#60683](https://github.com/okou-ai/okou/issues/60683)) ([af4a5cb](https://github.com/okou-ai/okou/commit/af4a5cb597828ea819cb45e32efbd96c2459759f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.3
    * @okouai/core bumped to 8.1053.1
    * @okouai/db bumped to 3.55.5
    * @okouai/pi-agent-runtime bumped to 1.59.88

## [3.125.4](https://github.com/okou-ai/okou/compare/api-v3.125.3...api-v3.125.4) (2026-12-29)


### Bug Fixes

* **mail:** hide attachment lookup for confirmed body-only gmail drafts ([#60857](https://github.com/okou-ai/okou/issues/60857)) ([4522bcc](https://github.com/okou-ai/okou/commit/4522bcce693f3f0b31a323f50e99c6b2ab21a5c5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1053.0
    * @okouai/db bumped to 3.55.4
    * @okouai/pi-agent-runtime bumped to 1.59.87

## [3.125.3](https://github.com/okou-ai/okou/compare/api-v3.125.2...api-v3.125.3) (2026-12-29)


### Bug Fixes

* separate drive mcp file actions from member oauth ([#60689](https://github.com/okou-ai/okou/issues/60689)) ([bbdab9f](https://github.com/okou-ai/okou/commit/bbdab9f5b30ebc12748d33c4359167f9c7735d2a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.2
    * @okouai/core bumped to 8.1052.0
    * @okouai/db bumped to 3.55.3
    * @okouai/pi-agent-runtime bumped to 1.59.86

## [3.125.2](https://github.com/okou-ai/okou/compare/api-v3.125.1...api-v3.125.2) (2026-12-29)


### Bug Fixes

* **billing:** correct unpaid, late and unreadable invoices ([#60799](https://github.com/okou-ai/okou/issues/60799)) ([e48c6d3](https://github.com/okou-ai/okou/commit/e48c6d31b9de430a9980a837c4db739cea89bead))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.1
    * @okouai/core bumped to 8.1051.1
    * @okouai/db bumped to 3.55.2
    * @okouai/pi-agent-runtime bumped to 1.59.85

## [3.125.1](https://github.com/okou-ai/okou/compare/api-v3.125.0...api-v3.125.1) (2026-12-29)


### Refactoring

* **api:** remove expired sandbox token compatibility ([#60798](https://github.com/okou-ai/okou/issues/60798)) ([bfd14f9](https://github.com/okou-ai/okou/commit/bfd14f94056dc03724b3f32a8ca0ccc88f7656dd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1051.0
    * @okouai/db bumped to 3.55.1
    * @okouai/pi-agent-runtime bumped to 1.59.84

## [3.125.0](https://github.com/okou-ai/okou/compare/api-v3.124.0...api-v3.125.0) (2026-12-28)


### Features

* connect mcp agents to approved devices and connector apis ([#60711](https://github.com/okou-ai/okou/issues/60711)) ([1db3620](https://github.com/okou-ai/okou/commit/1db3620bb67fb2f8c3689cdef587913e809c7d80))
* decouple remote agent access from chat runs ([#60703](https://github.com/okou-ai/okou/issues/60703)) ([f033bb2](https://github.com/okou-ai/okou/commit/f033bb2904aac3c4b4a8a3da3acb551dbbe102cd))


### Bug Fixes

* **api:** batch runner control over http and recover missed input notifications ([#60645](https://github.com/okou-ai/okou/issues/60645)) ([e35ed72](https://github.com/okou-ai/okou/commit/e35ed72590e2ba7f28e344c4ad361edd9005e8d5))
* **api:** unarchive chats on integration replies for all users ([#60721](https://github.com/okou-ai/okou/issues/60721)) ([3570f9a](https://github.com/okou-ai/okou/commit/3570f9a724c4849712649d07ae94cb6bbfce81ce))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.119.0
    * @okouai/core bumped to 8.1050.0
    * @okouai/db bumped to 3.55.0
    * @okouai/pi-agent-runtime bumped to 1.59.83

## [3.124.0](https://github.com/okou-ai/okou/compare/api-v3.123.0...api-v3.124.0) (2026-12-28)


### Features

* **api:** stage Clerk MCP authentication and analytics behind one switch ([#60671](https://github.com/okou-ai/okou/issues/60671)) ([2c8a914](https://github.com/okou-ai/okou/commit/2c8a9144ca6a7984eb8d5319d45e89a3417d7ed9)) [#60652](https://github.com/okou-ai/okou/issues/60652)

## [3.123.0](https://github.com/okou-ai/okou/compare/api-v3.122.0...api-v3.123.0) (2026-12-28)


### Features

* **connectors:** switch drive and slides agent access independently ([#60530](https://github.com/okou-ai/okou/issues/60530)) ([6a9a15d](https://github.com/okou-ai/okou/commit/6a9a15d02c7b30d5681564f8b7054fcf4fc62369))
* **gmail:** use the login oauth client for new gmail grants during mcp rollout ([#60651](https://github.com/okou-ai/okou/issues/60651)) ([5bdb62b](https://github.com/okou-ai/okou/commit/5bdb62b34c840e399eaa3c1bd13b09bb1bafae7c))


### Bug Fixes

* **api:** prevent outlook oauth alone from linking inbound email senders ([#60630](https://github.com/okou-ai/okou/issues/60630)) ([fe7d462](https://github.com/okou-ai/okou/commit/fe7d4622c1a5e38a42fc6be9487ab62b77167eea))
* **mail:** show how to recover a blocked gmail trash review ([#60639](https://github.com/okou-ai/okou/issues/60639)) ([f3a540f](https://github.com/okou-ai/okou/commit/f3a540f7176ca3c4587bb2f1a4859f4ba18e5117))


### Performance Improvements

* **node:** start sandbox relays on the first remote dial ([#60637](https://github.com/okou-ai/okou/issues/60637)) ([a54ef21](https://github.com/okou-ai/okou/commit/a54ef21fa5a073c0bad801bcf7203acf54b6c368))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.118.0
    * @okouai/core bumped to 8.1049.1
    * @okouai/db bumped to 3.54.0
    * @okouai/pi-agent-runtime bumped to 1.59.82

## [3.122.0](https://github.com/okou-ai/okou/compare/api-v3.121.0...api-v3.122.0) (2026-12-28)


### Features

* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))


### Bug Fixes

* **api:** align phone connections with workspace membership ([#60605](https://github.com/okou-ai/okou/issues/60605)) ([7d131fd](https://github.com/okou-ai/okou/commit/7d131fd76c71f3026cfef24f4b5af0d7693b8eea))
* **api:** batch browser invalidations by runner over http ([#60599](https://github.com/okou-ai/okou/issues/60599)) ([1be2caf](https://github.com/okou-ai/okou/commit/1be2caf394122235071dfab210e3085a176a23f6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.117.0
    * @okouai/connectors bumped to 3.39.0
    * @okouai/core bumped to 8.1049.0
    * @okouai/db bumped to 3.53.25
    * @okouai/pi-agent-runtime bumped to 1.59.81

## [3.121.0](https://github.com/okou-ai/okou/compare/api-v3.120.1...api-v3.121.0) (2026-12-28)


### Features

* **core:** enable chatForms for everyone ([#60581](https://github.com/okou-ai/okou/issues/60581)) ([841e1c0](https://github.com/okou-ai/okou/commit/841e1c0f709aa7decd13be074acd7254511ffb0f))
* **core:** enable composer image categories for everyone ([#60579](https://github.com/okou-ai/okou/issues/60579)) ([16226e0](https://github.com/okou-ai/okou/commit/16226e0a04ccd75e0c5f88b1bc19a45973583f0d))


### Bug Fixes

* **api:** scope Teams file downloads to their delivery method ([#60606](https://github.com/okou-ai/okou/issues/60606)) ([2a7d55c](https://github.com/okou-ai/okou/commit/2a7d55cc35335cd156a811c813174681e6b0cc81))
* restore private video posters for chat uploads and agent files ([#60514](https://github.com/okou-ai/okou/issues/60514)) ([6f483e9](https://github.com/okou-ai/okou/commit/6f483e94b1b9937cd565e852cb6cd5f8257bb26f))
* **runner:** preserve home handoffs and distinguish session backup failures ([#60486](https://github.com/okou-ai/okou/issues/60486)) ([0be1d78](https://github.com/okou-ai/okou/commit/0be1d7871fed80b2acc6614ad6fb8f8c8acb45f9))


### Refactoring

* **api:** remove legacy direct openai responses image generation and cron ([#60565](https://github.com/okou-ai/okou/issues/60565)) ([29cc907](https://github.com/okou-ai/okou/commit/29cc907eb04f2945dc0c7c2b87b2e67ece5e1efc))
* remove markdown html preview feature switch ([#60592](https://github.com/okou-ai/okou/issues/60592)) ([bd29e06](https://github.com/okou-ai/okou/commit/bd29e06a95a07e232beb11d91da97ab305778fa1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.1
    * @okouai/core bumped to 8.1048.0
    * @okouai/db bumped to 3.53.24
    * @okouai/pi-agent-runtime bumped to 1.59.80

## [3.120.1](https://github.com/okou-ai/okou/compare/api-v3.120.0...api-v3.120.1) (2026-12-28)


### Bug Fixes

* **mail:** expose batch-send in cli help and web prompts ([#60533](https://github.com/okou-ai/okou/issues/60533)) ([16e7cf8](https://github.com/okou-ai/okou/commit/16e7cf8378287719d557c449c59a31f7c7352694))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1047.1
    * @okouai/db bumped to 3.53.23
    * @okouai/pi-agent-runtime bumped to 1.59.79

## [3.120.0](https://github.com/okou-ai/okou/compare/api-v3.119.2...api-v3.120.0) (2026-12-28)


### Features

* **presentation:** lock html-only built-in templates to web slides and verify pptx conversion ([#60543](https://github.com/okou-ai/okou/issues/60543)) ([b6b923f](https://github.com/okou-ai/okou/commit/b6b923fadb97823c87702dc8d25ea59cbcb4f0eb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.116.0
    * @okouai/core bumped to 8.1047.0
    * @okouai/db bumped to 3.53.22
    * @okouai/pi-agent-runtime bumped to 1.59.78

## [3.119.2](https://github.com/okou-ai/okou/compare/api-v3.119.1...api-v3.119.2) (2026-12-28)


### Bug Fixes

* **api:** recover google drive chat uploads after lost responses ([#60517](https://github.com/okou-ai/okou/issues/60517)) ([7a7d4de](https://github.com/okou-ai/okou/commit/7a7d4ded65a7b237068835f8f89c7453673c1c75))
* **node:** refresh stale run diagnostics publications once ([#60489](https://github.com/okou-ai/okou/issues/60489)) ([6e0c406](https://github.com/okou-ai/okou/commit/6e0c4062c2101a9eab2b9a8ec20531dc4abff619))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.115.0
    * @okouai/core bumped to 8.1046.0
    * @okouai/db bumped to 3.53.21
    * @okouai/pi-agent-runtime bumped to 1.59.77

## [3.119.1](https://github.com/okou-ai/okou/compare/api-v3.119.0...api-v3.119.1) (2026-12-28)


### Refactoring

* **platform:** clean up batch mail signals and compat docs ([#60519](https://github.com/okou-ai/okou/issues/60519)) ([949828a](https://github.com/okou-ai/okou/commit/949828a501a4b0b67f60fbeb154085dcc5051780))
* **platform:** unify website preview by artifact id and simplify panel ownership ([#60461](https://github.com/okou-ai/okou/issues/60461)) ([d427405](https://github.com/okou-ai/okou/commit/d4274050fa88af27abd8c30b390ac245a7ae491b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.2
    * @okouai/core bumped to 8.1045.0
    * @okouai/db bumped to 3.53.20
    * @okouai/pi-agent-runtime bumped to 1.59.76

## [3.119.0](https://github.com/okou-ai/okou/compare/api-v3.118.1...api-v3.119.0) (2026-12-28)


### Features

* **preview:** use the shared api gateway for pull requests and staging ([#60395](https://github.com/okou-ai/okou/issues/60395)) ([561fd48](https://github.com/okou-ai/okou/commit/561fd4824d95173e72d2218f9da847bf3f84b985))


### Bug Fixes

* **api:** bound ordered voice transcription by audio duration ([#60480](https://github.com/okou-ai/okou/issues/60480)) ([df92d0e](https://github.com/okou-ai/okou/commit/df92d0ecec297ad16d4578c40dfe944669202256)) [#60414](https://github.com/okou-ai/okou/issues/60414)
* **api:** classify native r2 chat snapshot read failures ([#60482](https://github.com/okou-ai/okou/issues/60482)) ([2ba80e1](https://github.com/okou-ai/okou/commit/2ba80e1f657a216ba210819ba00c8c68aca4207f)) [#60422](https://github.com/okou-ai/okou/issues/60422)
* **api:** distinguish browser lease failures before renewal ([#60465](https://github.com/okou-ai/okou/issues/60465)) ([1640160](https://github.com/okou-ai/okou/commit/16401609cb1d33ba63eb3a4a82dd414cd0bf11cf))
* **api:** preserve run output with characters unsupported by jsonb ([#60481](https://github.com/okou-ai/okou/issues/60481)) ([2fda998](https://github.com/okou-ai/okou/commit/2fda998787d844e0a846339d7661493a10177d6b)) [#60401](https://github.com/okou-ai/okou/issues/60401)
* **api:** stream chat event snapshot archives ([#60484](https://github.com/okou-ai/okou/issues/60484)) ([ab08825](https://github.com/okou-ai/okou/commit/ab08825f3402a34e656dae5b6d8f1a09ef6570a7))
* **api:** suppress unsupported model warnings for member subscriptions ([#60470](https://github.com/okou-ai/okou/issues/60470)) ([9a2cabb](https://github.com/okou-ai/okou/commit/9a2cabbfd042d9472f5065421603559e7fe87bd4))
* **connectors:** classify github oauth token failures after http success ([#60468](https://github.com/okou-ai/okou/issues/60468)) ([35e5f0c](https://github.com/okou-ai/okou/commit/35e5f0c60ce0ddd8d735524ee0d2ef44976adf80))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.1
    * @okouai/connectors bumped to 3.38.4
    * @okouai/core bumped to 8.1044.0
    * @okouai/db bumped to 3.53.19
    * @okouai/pi-agent-runtime bumped to 1.59.75

## [3.118.1](https://github.com/okou-ai/okou/compare/api-v3.118.0...api-v3.118.1) (2026-12-28)


### Bug Fixes

* **api:** keep throttled Link spend creation unconfirmed ([#60459](https://github.com/okou-ai/okou/issues/60459)) ([7508391](https://github.com/okou-ai/okou/commit/7508391af49d3171d1e37c207f59e35d271d01d9))
* **wechat:** retain provider error messages for delivery diagnostics ([#60460](https://github.com/okou-ai/okou/issues/60460)) ([127b20c](https://github.com/okou-ai/okou/commit/127b20c47a900fc51c67e7f9efc8c76a097a01ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1043.0
    * @okouai/db bumped to 3.53.18
    * @okouai/pi-agent-runtime bumped to 1.59.74

## [3.118.0](https://github.com/okou-ai/okou/compare/api-v3.117.0...api-v3.118.0) (2026-12-28)


### Features

* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))


### Refactoring

* **api:** remove expired workflow schedule compatibility ([#60394](https://github.com/okou-ai/okou/issues/60394)) ([20a584f](https://github.com/okou-ai/okou/commit/20a584f90ba61a614b20322eedc8014ac0d020d5))
* **platform:** simplify artifact reads, sharing and import sessions ([#60327](https://github.com/okou-ai/okou/issues/60327)) ([e42da46](https://github.com/okou-ai/okou/commit/e42da466f4f1be5d6d075ef0e72284014570ecb9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.114.0
    * @okouai/core bumped to 8.1042.0
    * @okouai/db bumped to 3.53.17
    * @okouai/pi-agent-runtime bumped to 1.59.73

## [3.117.0](https://github.com/okou-ai/okou/compare/api-v3.116.1...api-v3.117.0) (2026-12-27)


### Features

* **chat:** upload compressed voice messages while recording ([#60277](https://github.com/okou-ai/okou/issues/60277)) ([00a714c](https://github.com/okou-ai/okou/commit/00a714c487b0d290b92b5b7e359d322972c73905))
* **mobile:** choose a computer folder when creating a project ([#60155](https://github.com/okou-ai/okou/issues/60155)) ([4dae77f](https://github.com/okou-ai/okou/commit/4dae77f33d5c228d8b1636914ae4d0d8cf86725b))


### Bug Fixes

* **android:** preserve concurrent drafts when autosaving after a rejected send ([#60180](https://github.com/okou-ai/okou/issues/60180)) ([8138874](https://github.com/okou-ai/okou/commit/81388746a3b19881a0ed331d34b0ed4c07d4c9eb))
* **api:** bind connector oauth completion to the initiating user and client ([#60271](https://github.com/okou-ai/okou/issues/60271)) ([157a17e](https://github.com/okou-ai/okou/commit/157a17ecc628283a3b3c4c354631802300dcb35a))
* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))
* isolate hosted site delivery for each preview environment ([#60328](https://github.com/okou-ai/okou/issues/60328)) ([54dcc83](https://github.com/okou-ai/okou/commit/54dcc836b21e60fbf78228278e47167b4072ddd0))


### Refactoring

* **platform:** keep api clients out of query state ([#60216](https://github.com/okou-ai/okou/issues/60216)) ([eb82d92](https://github.com/okou-ai/okou/commit/eb82d92ec14c0226780586176cea88afbf57fd10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.113.0
    * @okouai/connectors bumped to 3.38.3
    * @okouai/core bumped to 8.1041.1
    * @okouai/db bumped to 3.53.16
    * @okouai/pi-agent-runtime bumped to 1.59.72

## [3.116.1](https://github.com/okou-ai/okou/compare/api-v3.116.0...api-v3.116.1) (2026-12-27)


### Bug Fixes

* **api:** stream original artifact uploads to google drive ([#60240](https://github.com/okou-ai/okou/issues/60240)) ([da9330e](https://github.com/okou-ai/okou/commit/da9330e64a013df49a03259c62b78f0c835530ab))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1041.0
    * @okouai/db bumped to 3.53.15
    * @okouai/pi-agent-runtime bumped to 1.59.71

## [3.116.0](https://github.com/okou-ai/okou/compare/api-v3.115.17...api-v3.116.0) (2026-12-27)


### Features

* show sandbox cli versions in the model picker on web, ios and android ([#60217](https://github.com/okou-ai/okou/issues/60217)) ([8c1cfcd](https://github.com/okou-ai/okou/commit/8c1cfcd2a2d807fb2dd1fc5ee5943fc66d7a36df))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.112.0
    * @okouai/core bumped to 8.1040.0
    * @okouai/db bumped to 3.53.14
    * @okouai/pi-agent-runtime bumped to 1.59.70

## [3.115.17](https://github.com/okou-ai/okou/compare/api-v3.115.16...api-v3.115.17) (2026-12-26)


### Bug Fixes

* **api:** share observed subscription plan type across bindings ([#60072](https://github.com/okou-ai/okou/issues/60072)) ([4472fb4](https://github.com/okou-ai/okou/commit/4472fb40c94d4c511c4b99ebbdfcb7d94b692f72))
* **api:** split long attributed slack messages into safe sections ([#59953](https://github.com/okou-ai/okou/issues/59953)) ([fc45645](https://github.com/okou-ai/okou/commit/fc456455240cd3700da35a164d6cdc9814869ebd))
* **app:** show 100% remaining after a subscription window resets ([#59997](https://github.com/okou-ai/okou/issues/59997)) ([8293698](https://github.com/okou-ai/okou/commit/8293698d4c6f48805ad3d68f15140fb244d65dd6))


### Refactoring

* **api:** decouple mcp realtime tokens from the legacy platform post ([#60099](https://github.com/okou-ai/okou/issues/60099)) ([b0e3eda](https://github.com/okou-ai/okou/commit/b0e3edabfc098f241721d88a296bed42db2fc54f))
* **api:** serve ordered credit expiry cards in for you ([#60110](https://github.com/okou-ai/okou/issues/60110)) ([2b88603](https://github.com/okou-ai/okou/commit/2b8860310118af6bc50a6fa2e1ec85afeee71218))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.3
    * @okouai/core bumped to 8.1039.2
    * @okouai/db bumped to 3.53.13
    * @okouai/pi-agent-runtime bumped to 1.59.69

## [3.115.16](https://github.com/okou-ai/okou/compare/api-v3.115.15...api-v3.115.16) (2026-12-26)


### Refactoring

* **local-agent:** remove legacy hook-based local-agent stack ([#59744](https://github.com/okou-ai/okou/issues/59744)) ([585b8cd](https://github.com/okou-ai/okou/commit/585b8cd4b28e52eb8fa80f13b2d99f548057ac44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.2
    * @okouai/core bumped to 8.1039.1
    * @okouai/db bumped to 3.53.12
    * @okouai/pi-agent-runtime bumped to 1.59.68

## [3.115.15](https://github.com/okou-ai/okou/compare/api-v3.115.14...api-v3.115.15) (2026-12-26)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1039.0
    * @okouai/db bumped to 3.53.11
    * @okouai/pi-agent-runtime bumped to 1.59.67

## [3.115.14](https://github.com/okou-ai/okou/compare/api-v3.115.13...api-v3.115.14) (2026-12-25)


### Bug Fixes

* request enabled feishu minutes scopes and allow read endpoints ([#59692](https://github.com/okou-ai/okou/issues/59692)) ([cad8c3d](https://github.com/okou-ai/okou/commit/cad8c3d8d3f4f50f9f7de65baba1f5f0e2a0f9ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.1
    * @okouai/core bumped to 8.1038.0
    * @okouai/db bumped to 3.53.10
    * @okouai/pi-agent-runtime bumped to 1.59.66

## [3.115.13](https://github.com/okou-ai/okou/compare/api-v3.115.12...api-v3.115.13) (2026-12-25)


### Bug Fixes

* **api:** refresh stale codex oauth bindings on runtime 401 and scope cron ([#59766](https://github.com/okou-ai/okou/issues/59766)) ([03d65bd](https://github.com/okou-ai/okou/commit/03d65bd1f3ae6b74e84c7aeacfc9357a0367905c))
* **connectors:** route managed feishu/lark reconnects to custom connector landing pages ([#59686](https://github.com/okou-ai/okou/issues/59686)) ([6667fac](https://github.com/okou-ai/okou/commit/6667faca215cd2198f6d46a6f15f40d44ce4a7bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.111.0
    * @okouai/core bumped to 8.1037.0
    * @okouai/db bumped to 3.53.9
    * @okouai/pi-agent-runtime bumped to 1.59.65

## [3.115.12](https://github.com/okou-ai/okou/compare/api-v3.115.11...api-v3.115.12) (2026-12-25)


### Performance Improvements

* **api:** reduce browser open cdp churn, failure cleanup amplification, and reconcile overhead ([#59757](https://github.com/okou-ai/okou/issues/59757)) ([bec925e](https://github.com/okou-ai/okou/commit/bec925eae5283ceaeb3ee1d136aa6ae5e0aa7d59))

## [3.115.11](https://github.com/okou-ai/okou/compare/api-v3.115.10...api-v3.115.11) (2026-12-25)


### Bug Fixes

* **browser:** honor explicit computer use for foreground chrome on mac ([#59747](https://github.com/okou-ai/okou/issues/59747)) ([6d13e66](https://github.com/okou-ai/okou/commit/6d13e66f66d951e65c907505e3684f6c674bd867))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1036.0
    * @okouai/db bumped to 3.53.8
    * @okouai/pi-agent-runtime bumped to 1.59.64

## [3.115.10](https://github.com/okou-ai/okou/compare/api-v3.115.9...api-v3.115.10) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1035.0
    * @okouai/db bumped to 3.53.7
    * @okouai/pi-agent-runtime bumped to 1.59.63

## [3.115.9](https://github.com/okou-ai/okou/compare/api-v3.115.8...api-v3.115.9) (2026-12-25)


### Bug Fixes

* **api:** bound browser reconcile concurrency and deduplicate transient probe logs ([#59640](https://github.com/okou-ai/okou/issues/59640)) ([a7c388d](https://github.com/okou-ai/okou/commit/a7c388d82685b12fcee36913e72177c2676cd1a7))
* **api:** preserve chat notifications during concurrent project restores ([#59662](https://github.com/okou-ai/okou/issues/59662)) ([bbfd320](https://github.com/okou-ai/okou/commit/bbfd3206523699e52f91fd8a9f2e407fd609718b))

## [3.115.8](https://github.com/okou-ai/okou/compare/api-v3.115.7...api-v3.115.8) (2026-12-25)


### Performance Improvements

* **api:** index connector environment name lookups ([#59634](https://github.com/okou-ai/okou/issues/59634)) ([b16980c](https://github.com/okou-ai/okou/commit/b16980c05264c701820dc9f0157e6e74c1769d18))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1034.0
    * @okouai/db bumped to 3.53.6
    * @okouai/pi-agent-runtime bumped to 1.59.62

## [3.115.7](https://github.com/okou-ai/okou/compare/api-v3.115.6...api-v3.115.7) (2026-12-25)


### Bug Fixes

* **api:** distinguish loop triggers from actual runs ([#59614](https://github.com/okou-ai/okou/issues/59614)) ([a95f3ad](https://github.com/okou-ai/okou/commit/a95f3ada148e43f459db07c339bcd08bb77a79bd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.3
    * @okouai/core bumped to 8.1033.5
    * @okouai/db bumped to 3.53.5
    * @okouai/pi-agent-runtime bumped to 1.59.61

## [3.115.6](https://github.com/okou-ai/okou/compare/api-v3.115.5...api-v3.115.6) (2026-12-25)


### Bug Fixes

* **api:** defer chat titles for prompts under 30 characters ([#59606](https://github.com/okou-ai/okou/issues/59606)) ([5abd60e](https://github.com/okou-ai/okou/commit/5abd60e21009e9c9421218dbdef3a14a6fac5488))

## [3.115.5](https://github.com/okou-ai/okou/compare/api-v3.115.4...api-v3.115.5) (2026-12-25)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.2
    * @okouai/core bumped to 8.1033.4
    * @okouai/db bumped to 3.53.4
    * @okouai/pi-agent-runtime bumped to 1.59.60

## [3.115.4](https://github.com/okou-ai/okou/compare/api-v3.115.3...api-v3.115.4) (2026-12-25)


### Bug Fixes

* **platform:** refine local panel agent lifecycle, subscriptions, and ui primitives ([#59468](https://github.com/okou-ai/okou/issues/59468)) ([8c43267](https://github.com/okou-ai/okou/commit/8c4326756c2ae5c5e90367e6c1c9c13aad624254))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1033.3
    * @okouai/db bumped to 3.53.3
    * @okouai/pi-agent-runtime bumped to 1.59.59

## [3.115.3](https://github.com/okou-ai/okou/compare/api-v3.115.2...api-v3.115.3) (2026-12-25)


### Bug Fixes

* **api:** limit the google workspace mcp requirement to gmail ([#59543](https://github.com/okou-ai/okou/issues/59543)) ([3bbfbbd](https://github.com/okou-ai/okou/commit/3bbfbbdb9526e1a4bb336c8e454c4054c7fc4b10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1033.2
    * @okouai/db bumped to 3.53.2
    * @okouai/pi-agent-runtime bumped to 1.59.58

## [3.115.2](https://github.com/okou-ai/okou/compare/api-v3.115.1...api-v3.115.2) (2026-12-25)


### Refactoring

* **api:** remove expired onboarding checkpoint compatibility ([#59540](https://github.com/okou-ai/okou/issues/59540)) ([cf59579](https://github.com/okou-ai/okou/commit/cf595790c20d7e923a8409f36138df61840d04c5))

## [3.115.1](https://github.com/okou-ai/okou/compare/api-v3.115.0...api-v3.115.1) (2026-12-24)


### Bug Fixes

* **api:** exclude archived project replies from ios badges ([#59477](https://github.com/okou-ai/okou/issues/59477)) ([b5dc5d6](https://github.com/okou-ai/okou/commit/b5dc5d6530ad83c4151fec339319763cae62aae8))
* **api:** pin codex member identity on active runs ([#59503](https://github.com/okou-ai/okou/issues/59503)) ([d081afd](https://github.com/okou-ai/okou/commit/d081afd16e1184497e4a84d56f9d9fe77156cf1a))
* **api:** preserve workflow schedule edits across queued and running tasks ([#59486](https://github.com/okou-ai/okou/issues/59486)) ([d166ba0](https://github.com/okou-ai/okou/commit/d166ba0912ee9877b93fffa867c94e7b7c0aa654))
* **api:** record the host kind in remote device audit events ([#59353](https://github.com/okou-ai/okou/issues/59353)) ([c87fea7](https://github.com/okou-ai/okou/commit/c87fea7c52d00cef557e5c3a1b2fd7747e26e029))
* **ios:** keep submitted drafts out of the composer during delivery recovery ([#59483](https://github.com/okou-ai/okou/issues/59483)) ([dc3e9f9](https://github.com/okou-ai/okou/commit/dc3e9f9223e5a4151e25b6c9eea9b8e4404bb69e))


### Refactoring

* **api:** remove redundant remote device audit and rollback checks ([#59519](https://github.com/okou-ai/okou/issues/59519)) ([8d80b3f](https://github.com/okou-ai/okou/commit/8d80b3f214df5d99f5c900f0b51ad6b21c724cf8))


### Performance Improvements

* **api:** load github webhook rules and installation in one query ([#59485](https://github.com/okou-ai/okou/issues/59485)) ([42d2782](https://github.com/okou-ai/okou/commit/42d27827751d7bafe4daffe68a72a3a0111fa329))
* **ci:** merge prepare into preflight and trim deploy-api overhead ([#59484](https://github.com/okou-ai/okou/issues/59484)) ([a1a5074](https://github.com/okou-ai/okou/commit/a1a5074059f0ee9e17a560c60776c8fbe8d73910))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.1
    * @okouai/core bumped to 8.1033.1
    * @okouai/db bumped to 3.53.1
    * @okouai/pi-agent-runtime bumped to 1.59.57

## [3.115.0](https://github.com/okou-ai/okou/compare/api-v3.114.5...api-v3.115.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))
* **core:** enable google oauth remediation by default for staff ([#59299](https://github.com/okou-ai/okou/issues/59299)) ([7ab5544](https://github.com/okou-ai/okou/commit/7ab55443324af910f55a8d68db618a5f49c02faa))
* sort computers by recent personal access on web, ios and android ([#59347](https://github.com/okou-ai/okou/issues/59347)) ([f9b2694](https://github.com/okou-ai/okou/commit/f9b2694aa01582d64884694ea2eba8fd04e4841d))


### Bug Fixes

* **api:** drop redirect error option and ban it via eslint ([#59363](https://github.com/okou-ai/okou/issues/59363)) ([304d6dd](https://github.com/okou-ai/okou/commit/304d6dd662a0a5ccde39368dd8c4b63abe92580d))
* **api:** exclude archived project replies before limiting unread chats ([#59446](https://github.com/okou-ai/okou/issues/59446)) ([75f1c48](https://github.com/okou-ai/okou/commit/75f1c483aa3694753a10b871ca97bca8fcd35c84))
* **api:** expire old chat cursors before retention can skip replies ([#59463](https://github.com/okou-ai/okou/issues/59463)) ([22280db](https://github.com/okou-ai/okou/commit/22280db100dca0716ab7e4decedbc1d9281710cf))
* **api:** isolate codex subscription usage by workspace and email ([#59360](https://github.com/okou-ai/okou/issues/59360)) ([5e4d1c3](https://github.com/okou-ai/okou/commit/5e4d1c38315412035d241ae4c132fc4c500b8981))
* **api:** keep cancelled runs from disabling recurring workflows ([#59335](https://github.com/okou-ai/okou/issues/59335)) ([b43487c](https://github.com/okou-ai/okou/commit/b43487c636ca1e1b273b14c28eaeb59323468a89))
* **api:** let the original runner finish after successful completion ([#59331](https://github.com/okou-ai/okou/issues/59331)) ([5ebe3c9](https://github.com/okou-ai/okou/commit/5ebe3c9878ed889fb16bd97f782e099aee9b9087))
* **api:** make workflow schedule toggles idempotent ([#59387](https://github.com/okou-ai/okou/issues/59387)) ([210f799](https://github.com/okou-ai/okou/commit/210f799278aee8bc34f5a71e6d347c0674a3a5af))
* **api:** preserve rescheduled one-time workflows while queued ([#59424](https://github.com/okou-ai/okou/issues/59424)) ([1a8846e](https://github.com/okou-ai/okou/commit/1a8846e5fe11513c30a2c555eb324ae942df72ab))
* **api:** preserve the next run when retrying a recurring schedule edit ([#59445](https://github.com/okou-ai/okou/issues/59445)) ([01c9bcd](https://github.com/okou-ai/okou/commit/01c9bcd3f86d3442229bdf42c9b643fc79b2fd57))
* **api:** require a compatible web client before recording audit host kinds ([#59399](https://github.com/okou-ai/okou/issues/59399)) ([5925f78](https://github.com/okou-ai/okou/commit/5925f787dcbdaa9cffe04ce261ec6a01c77a19c9))
* **api:** title short chats from the first completed reply ([#59392](https://github.com/okou-ai/okou/issues/59392)) ([cf2a82d](https://github.com/okou-ai/okou/commit/cf2a82dc4ea264bc673d9f5fbbc7000a0cfcfa55))
* **ccstate:** bind lazy reads to their owners and restrict api store creation ([#59332](https://github.com/okou-ai/okou/issues/59332)) ([1687e06](https://github.com/okou-ai/okou/commit/1687e06b1be43eb4a96f6d5e81f59a223fb18643))
* **chat:** scope unread indicators to the requested project ([#59342](https://github.com/okou-ai/okou/issues/59342)) ([0a27ac0](https://github.com/okou-ai/okou/commit/0a27ac0a34b55f97d03b3ab8360741407e8d5e64))
* **mail:** offer gmail access for remaining recipients after a partial bounce ([#59280](https://github.com/okou-ai/okou/issues/59280)) ([88bae31](https://github.com/okou-ai/okou/commit/88bae319a8fa4d00de0f157f01d3b1a2d0ae6165))
* **workflows:** restore recap cards when creating workflows in chat ([#59341](https://github.com/okou-ai/okou/issues/59341)) ([d864106](https://github.com/okou-ai/okou/commit/d864106d51c44c0759d942db7ec9b130fb617b32))


### Refactoring

* remove redundant timeouts and make mcp deadline tests deterministic ([#59431](https://github.com/okou-ai/okou/issues/59431)) ([77708c9](https://github.com/okou-ai/okou/commit/77708c92ab62662bf7d06b39b9b82e141c0f5047))


### Performance Improvements

* **android:** right-size message artifact covers and computer drawables ([#59383](https://github.com/okou-ai/okou/issues/59383)) ([d2e6b0f](https://github.com/okou-ai/okou/commit/d2e6b0fa95e5032de3e219f54a3111071838434a))
* **platform:** refresh run estimates and data exports over ably ([#59354](https://github.com/okou-ai/okou/issues/59354)) ([0b0efec](https://github.com/okou-ai/okou/commit/0b0efecbecb2f771e2f27a583cc1bb65fb039646))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.110.0
    * @okouai/core bumped to 8.1033.0
    * @okouai/db bumped to 3.53.0
    * @okouai/pi-agent-runtime bumped to 1.59.56

## [3.114.5](https://github.com/okou-ai/okou/compare/api-v3.114.4...api-v3.114.5) (2026-12-24)


### Bug Fixes

* **app:** clarify which gmail inbox a workflow will watch ([#59290](https://github.com/okou-ai/okou/issues/59290)) ([fa334a6](https://github.com/okou-ai/okou/commit/fa334a6aea6f9c8cc19d09226733b84de63b6964))
* **cli:** prefer official gmail mcp tools in connector discovery ([#59287](https://github.com/okou-ai/okou/issues/59287)) ([a6d5a17](https://github.com/okou-ai/okou/commit/a6d5a1712db87758ece862a649ccf21149e39d1a))
* **mail:** distinguish empty and unknown gmail attachments per message ([#59281](https://github.com/okou-ai/okou/issues/59281)) ([1b0156e](https://github.com/okou-ai/okou/commit/1b0156e63732eb1a75e6af0a49bdfd84ae02ef4f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.4
    * @okouai/core bumped to 8.1032.5
    * @okouai/db bumped to 3.52.20
    * @okouai/pi-agent-runtime bumped to 1.59.55

## [3.114.4](https://github.com/okou-ai/okou/compare/api-v3.114.3...api-v3.114.4) (2026-12-24)


### Bug Fixes

* **api:** ignore json key order in google calendar change detection ([#59291](https://github.com/okou-ai/okou/issues/59291)) ([a67ca47](https://github.com/okou-ai/okou/commit/a67ca474390d1f3cb0e3c7ced2d1315246df4795))
* **platform:** refresh service notices over ably without browser polling ([#59181](https://github.com/okou-ai/okou/issues/59181)) ([d6ef0ca](https://github.com/okou-ai/okou/commit/d6ef0ca9e4d61669bbff75b1cf02494dfd378c79))


### Refactoring

* **api:** retire network capture storage and obsolete preference fields ([#59279](https://github.com/okou-ai/okou/issues/59279)) ([9585cc4](https://github.com/okou-ai/okou/commit/9585cc4ee6bce7a36872d1b66145d8639df3f48b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.3
    * @okouai/core bumped to 8.1032.4
    * @okouai/db bumped to 3.52.19
    * @okouai/pi-agent-runtime bumped to 1.59.54

## [3.114.3](https://github.com/okou-ai/okou/compare/api-v3.114.2...api-v3.114.3) (2026-12-24)


### Bug Fixes

* **api:** match standalone cjk characters in mixed chat searches ([#59261](https://github.com/okou-ai/okou/issues/59261)) ([9454faa](https://github.com/okou-ai/okou/commit/9454faac50480079508aca8f77936a05b8ad1c05))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.2
    * @okouai/core bumped to 8.1032.3
    * @okouai/db bumped to 3.52.18
    * @okouai/pi-agent-runtime bumped to 1.59.53

## [3.114.2](https://github.com/okou-ai/okou/compare/api-v3.114.1...api-v3.114.2) (2026-12-24)


### Bug Fixes

* restrict run context snapshots to debug runs ([#59233](https://github.com/okou-ai/okou/issues/59233)) ([0333362](https://github.com/okou-ai/okou/commit/033336277faeafcdde31ab44cfe0b24472aa30f5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.1
    * @okouai/core bumped to 8.1032.2
    * @okouai/db bumped to 3.52.17
    * @okouai/pi-agent-runtime bumped to 1.59.52

## [3.114.1](https://github.com/okou-ai/okou/compare/api-v3.114.0...api-v3.114.1) (2026-12-24)


### Bug Fixes

* **mcp:** stream initial chat thread snapshots and encode replies in batches ([#59180](https://github.com/okou-ai/okou/issues/59180)) ([fc5f0de](https://github.com/okou-ai/okou/commit/fc5f0ded8258036cd863a9b84ee7db4025492362))


### Refactoring

* **db:** prepare subscription usage for codex account emails ([#59226](https://github.com/okou-ai/okou/issues/59226)) ([5d6481c](https://github.com/okou-ai/okou/commit/5d6481cbdbd42a1205871ac03c00243e30f56f97))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.109.0
    * @okouai/core bumped to 8.1032.1
    * @okouai/db bumped to 3.52.16
    * @okouai/pi-agent-runtime bumped to 1.59.51

## [3.114.0](https://github.com/okou-ai/okou/compare/api-v3.113.0...api-v3.114.0) (2026-12-24)


### Features

* **lint:** prevent writable ccstate from escaping through return values ([#59202](https://github.com/okou-ai/okou/issues/59202)) ([bc37507](https://github.com/okou-ai/okou/commit/bc37507e0de42ce890f8d4b9adb38c8f4933cb74))


### Bug Fixes

* **api:** keep valid onboarding tasks when display text is invalid ([#59187](https://github.com/okou-ai/okou/issues/59187)) ([c43b7f8](https://github.com/okou-ai/okou/commit/c43b7f8a3f66a7bc8bad40ab94755b873e8af888))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.1
    * @okouai/core bumped to 8.1032.0
    * @okouai/db bumped to 3.52.15
    * @okouai/pi-agent-runtime bumped to 1.59.50

## [3.113.0](https://github.com/okou-ai/okou/compare/api-v3.112.5...api-v3.113.0) (2026-12-24)


### Features

* **app:** shorten onboarding for developer landing page visitors ([#58962](https://github.com/okou-ai/okou/issues/58962)) ([26c5ed0](https://github.com/okou-ai/okou/commit/26c5ed026e621d97d10e69d384db63d7c4125e62))
* **mail:** offer optional gmail bounce checks after sending ([#58823](https://github.com/okou-ai/okou/issues/58823)) ([304a1b6](https://github.com/okou-ai/okou/commit/304a1b6395448cf3d3ad041cf643946676bfe3fa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.108.0
    * @okouai/core bumped to 8.1031.0
    * @okouai/db bumped to 3.52.14
    * @okouai/pi-agent-runtime bumped to 1.59.49

## [3.112.5](https://github.com/okou-ai/okou/compare/api-v3.112.4...api-v3.112.5) (2026-12-24)


### Refactoring

* **db:** retire legacy subscription usage fields on account bindings ([#59062](https://github.com/okou-ai/okou/issues/59062)) ([133d25f](https://github.com/okou-ai/okou/commit/133d25f1953607d93f14fa8eacac62340da4a378))


### Performance Improvements

* **api:** move Web chat titles and Auto estimates to a Tail Worker ([#59140](https://github.com/okou-ai/okou/issues/59140)) ([2929eb9](https://github.com/okou-ai/okou/commit/2929eb9d63d5806df5ff19a0df5189d3e33a8617))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.107.0
    * @okouai/core bumped to 8.1030.2
    * @okouai/db bumped to 3.52.13
    * @okouai/pi-agent-runtime bumped to 1.59.48

## [3.112.4](https://github.com/okou-ai/okou/compare/api-v3.112.3...api-v3.112.4) (2026-12-24)


### Bug Fixes

* omit sender attribution in integration dms to yourself ([#59093](https://github.com/okou-ai/okou/issues/59093)) ([123dd51](https://github.com/okou-ai/okou/commit/123dd51325caea8d4ea9d0ff7c803c348781c4de))

## [3.112.3](https://github.com/okou-ai/okou/compare/api-v3.112.2...api-v3.112.3) (2026-12-24)


### Bug Fixes

* **api:** reject computer reference names that cannot be saved in drafts ([#59071](https://github.com/okou-ai/okou/issues/59071)) ([797eebe](https://github.com/okou-ai/okou/commit/797eebe141e92984585bdc6611c2a5c533bb2640))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.1
    * @okouai/core bumped to 8.1030.1
    * @okouai/db bumped to 3.52.12
    * @okouai/pi-agent-runtime bumped to 1.59.47

## [3.112.2](https://github.com/okou-ai/okou/compare/api-v3.112.1...api-v3.112.2) (2026-12-23)


### Bug Fixes

* **android:** count draft reference names and paths in unicode code points ([#59058](https://github.com/okou-ai/okou/issues/59058)) ([032b8b0](https://github.com/okou-ai/okou/commit/032b8b0144176d9fe04be79b6261b14e399d72d4))
* **chat:** refresh git and cached events when a run finishes ([#59073](https://github.com/okou-ai/okou/issues/59073)) ([126f7ef](https://github.com/okou-ai/okou/commit/126f7ef6ecf6f1bf611615112dfb6177bf2994a6))


### Refactoring

* remove expired deployment compatibility ([#59090](https://github.com/okou-ai/okou/issues/59090)) ([732a7f1](https://github.com/okou-ai/okou/commit/732a7f1ef26804d8007be679d50ead27814c14ff))
* retire the vm6.ai preview domain ([#59067](https://github.com/okou-ai/okou/issues/59067)) ([525723d](https://github.com/okou-ai/okou/commit/525723d518938fcd6b2bdefaa4a9bf374f9f8358))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.106.0
    * @okouai/connectors bumped to 3.38.2
    * @okouai/core bumped to 8.1030.0
    * @okouai/db bumped to 3.52.11
    * @okouai/pi-agent-runtime bumped to 1.59.46

## [3.112.1](https://github.com/okou-ai/okou/compare/api-v3.112.0...api-v3.112.1) (2026-12-23)


### Refactoring

* **api:** return actual host kinds in remote device directories ([#59009](https://github.com/okou-ai/okou/issues/59009)) ([1788b50](https://github.com/okou-ai/okou/commit/1788b50f1092d35d6ef9ba37b002e96d32056943))
* **runner:** remove http header and body capture from network logs ([#58978](https://github.com/okou-ai/okou/issues/58978)) ([371bd82](https://github.com/okou-ai/okou/commit/371bd82682bd6faf4f44267b83af02f34b3250d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.1
    * @okouai/core bumped to 8.1029.1
    * @okouai/db bumped to 3.52.10
    * @okouai/pi-agent-runtime bumped to 1.59.45

## [3.112.0](https://github.com/okou-ai/okou/compare/api-v3.111.0...api-v3.112.0) (2026-12-23)


### Features

* review local project git changes over the node filesystem ([#58816](https://github.com/okou-ai/okou/issues/58816)) ([b3c9e6a](https://github.com/okou-ai/okou/commit/b3c9e6a4d6cef3a53cfcd215710d1a8f9fc3bbf3))


### Refactoring

* **api:** retire five legacy remote device routes ([#58937](https://github.com/okou-ai/okou/issues/58937)) ([0a9efb9](https://github.com/okou-ai/okou/commit/0a9efb93828282bc914e37834f66e908f325c044))
* **api:** share subscription usage by provider account ([#58967](https://github.com/okou-ai/okou/issues/58967)) ([e80b03a](https://github.com/okou-ai/okou/commit/e80b03a117aea5fad92f157b3f8cf2bff61e0686))
* **chat:** remove composer image annotation ([#58964](https://github.com/okou-ai/okou/issues/58964)) ([1f729c5](https://github.com/okou-ai/okou/commit/1f729c59278a9bb25692cf4e91a583c41b36e720))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.105.0
    * @okouai/core bumped to 8.1029.0
    * @okouai/db bumped to 3.52.9
    * @okouai/pi-agent-runtime bumped to 1.59.44

## [3.111.0](https://github.com/okou-ai/okou/compare/api-v3.110.1...api-v3.111.0) (2026-12-23)


### Features

* **website:** list the new website templates first ([#58977](https://github.com/okou-ai/okou/issues/58977)) ([24b508f](https://github.com/okou-ai/okou/commit/24b508f1a90cbb3f0fd8388201c58edc246f3847))


### Refactoring

* **api:** run API tasks synchronously and remove Cloudflare Workflows ([#58909](https://github.com/okou-ai/okou/issues/58909)) ([68b73b8](https://github.com/okou-ai/okou/commit/68b73b86360c241f8b7615b62281c05ac72630de))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.104.0
    * @okouai/core bumped to 8.1028.0
    * @okouai/db bumped to 3.52.8
    * @okouai/pi-agent-runtime bumped to 1.59.43

## [3.110.1](https://github.com/okou-ai/okou/compare/api-v3.110.0...api-v3.110.1) (2026-12-23)


### Bug Fixes

* **android:** preserve cross-device references in chat drafts ([#58501](https://github.com/okou-ai/okou/issues/58501)) ([1f7a30a](https://github.com/okou-ai/okou/commit/1f7a30af79a8ed4ac4315480fadc8d93f1fc4e69))
* **api:** count iOS unread notifications and badges over the last seven days ([#58924](https://github.com/okou-ai/okou/issues/58924)) ([d4bfd97](https://github.com/okou-ai/okou/commit/d4bfd9798681af7102f9c9edcb0574de85f55d31)) [#58890](https://github.com/okou-ai/okou/issues/58890)
* **api:** notify the delivery chat after workflow automation edits ([#58963](https://github.com/okou-ai/okou/issues/58963)) ([cac91ed](https://github.com/okou-ai/okou/commit/cac91edf95e755357f5bc8c488f70ee22bbc7b4d))
* **api:** persist continuations on the owning invocation store ([#58932](https://github.com/okou-ai/okou/issues/58932)) ([a857df2](https://github.com/okou-ai/okou/commit/a857df23adbb1c5bac4161c699cb5eb311eab7ee))
* **app:** recover expired session reads without replaying mutations ([#58923](https://github.com/okou-ai/okou/issues/58923)) ([8f0d904](https://github.com/okou-ai/okou/commit/8f0d9046a5d9508cff224c9a8663af2e9c48421b))
* **runner:** recover antigravity inference after an upstream 401 ([#58854](https://github.com/okou-ai/okou/issues/58854)) ([906a2ea](https://github.com/okou-ai/okou/commit/906a2eaa4078624d996757ac4b8013a7c83d7c3b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.1
    * @okouai/core bumped to 8.1027.1
    * @okouai/db bumped to 3.52.7
    * @okouai/pi-agent-runtime bumped to 1.59.42

## [3.110.0](https://github.com/okou-ai/okou/compare/api-v3.109.0...api-v3.110.0) (2026-12-23)


### Features

* **ios:** release computers in add to chat and retire both composer switches ([#58915](https://github.com/okou-ai/okou/issues/58915)) ([30fc6f8](https://github.com/okou-ai/okou/commit/30fc6f8faabae2b18f79871c5463d7a4280ce4a0))


### Bug Fixes

* explain rejected workspace logo uploads in a localized toast ([#58919](https://github.com/okou-ai/okou/issues/58919)) ([06dae09](https://github.com/okou-ai/okou/commit/06dae0931d475ae4e2e106359f729813f9f7ecfd))
* **workflows:** confirm the gmail mailbox before activating triggers ([#58821](https://github.com/okou-ai/okou/issues/58821)) ([4399804](https://github.com/okou-ai/okou/commit/43998043b0735c0a3bb562db5a2b58aec3d931ce))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.103.0
    * @okouai/core bumped to 8.1027.0
    * @okouai/db bumped to 3.52.6
    * @okouai/pi-agent-runtime bumped to 1.59.41

## [3.109.0](https://github.com/okou-ai/okou/compare/api-v3.108.0...api-v3.109.0) (2026-12-23)


### Features

* **browser:** run chrome profile commands through agent-browser ([#58899](https://github.com/okou-ai/okou/issues/58899)) ([484a72d](https://github.com/okou-ai/okou/commit/484a72d62f56a4417515a81db849bd3217475928))


### Bug Fixes

* **platform:** treat telegram link conflicts as expected ([#58910](https://github.com/okou-ai/okou/issues/58910)) ([23607bf](https://github.com/okou-ai/okou/commit/23607bf2f3db00ee9bde8cea4fcb0f7a2e8c5185))

## [3.108.0](https://github.com/okou-ai/okou/compare/api-v3.107.0...api-v3.108.0) (2026-12-23)


### Features

* **api:** support optional openrouter egress proxy configuration ([#58814](https://github.com/okou-ai/okou/issues/58814)) ([40276af](https://github.com/okou-ai/okou/commit/40276af0f8cca78ea495590478767ebeac945501))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.102.0
    * @okouai/core bumped to 8.1026.1
    * @okouai/db bumped to 3.52.5
    * @okouai/pi-agent-runtime bumped to 1.59.40

## [3.107.0](https://github.com/okou-ai/okou/compare/api-v3.106.5...api-v3.107.0) (2026-12-23)


### Features

* **browser:** unify cloud and chrome page controls on upstream agent-browser ([#58766](https://github.com/okou-ai/okou/issues/58766)) ([54dbc57](https://github.com/okou-ai/okou/commit/54dbc57415efddfa4d91d05da7770c9bc9b4a35d))


### Refactoring

* retire the lark official bot integration ([#58868](https://github.com/okou-ai/okou/issues/58868)) ([f04f452](https://github.com/okou-ai/okou/commit/f04f452fe25e64725afaf908bc87daf33023f939))


### Performance Improvements

* **api:** await web chat dispatch before responding ([#58857](https://github.com/okou-ai/okou/issues/58857)) ([07ce0db](https://github.com/okou-ai/okou/commit/07ce0db53fb982a8919fea6a6c318d4c50560409))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.1
    * @okouai/core bumped to 8.1026.0
    * @okouai/db bumped to 3.52.4
    * @okouai/pi-agent-runtime bumped to 1.59.39

## [3.106.5](https://github.com/okou-ai/okou/compare/api-v3.106.4...api-v3.106.5) (2026-12-23)


### Bug Fixes

* **api:** redact database errors in shared logs ([#58833](https://github.com/okou-ai/okou/issues/58833)) ([4d5171c](https://github.com/okou-ai/okou/commit/4d5171c750d6b8fcf2e77278b520ce92b320d5b3))
* **api:** reuse the winning APNs token and measure push latency ([#58838](https://github.com/okou-ai/okou/issues/58838)) ([7763d40](https://github.com/okou-ai/okou/commit/7763d40e750d4e762c0779e66bb7c18d98a2fe97))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.101.0
    * @okouai/core bumped to 8.1025.3
    * @okouai/db bumped to 3.52.3
    * @okouai/pi-agent-runtime bumped to 1.59.38

## [3.106.4](https://github.com/okou-ai/okou/compare/api-v3.106.3...api-v3.106.4) (2026-12-23)


### Bug Fixes

* **api:** hand off run delivery and settlement to cloudflare workflows ([#58802](https://github.com/okou-ai/okou/issues/58802)) ([f3812e4](https://github.com/okou-ai/okou/commit/f3812e44e859085133611a9223a49f2a06ef48b5))
* **api:** record postgres failure phases on worker requests ([#58822](https://github.com/okou-ai/okou/issues/58822)) ([158e6d4](https://github.com/okou-ai/okou/commit/158e6d445d79108b426d91c4d2dffda7dd5982f3))
* **api:** restore scheduled workflow progress refreshes ([#58785](https://github.com/okou-ai/okou/issues/58785)) ([50434fa](https://github.com/okou-ai/okou/commit/50434fad0b2a90fd7520e6335572c90a4b605123)) [#58524](https://github.com/okou-ai/okou/issues/58524)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.100.0
    * @okouai/core bumped to 8.1025.2
    * @okouai/db bumped to 3.52.2
    * @okouai/pi-agent-runtime bumped to 1.59.37

## [3.106.3](https://github.com/okou-ai/okou/compare/api-v3.106.2...api-v3.106.3) (2026-12-23)


### Bug Fixes

* **api:** classify fal image download errors by type and input location ([#58804](https://github.com/okou-ai/okou/issues/58804)) ([5b6c635](https://github.com/okou-ai/okou/commit/5b6c6358c0698a65dfa40b5d6011ccf9dad92293))
* **api:** preserve account timestamp precision when saving subscription usage ([#58811](https://github.com/okou-ai/okou/issues/58811)) ([96d2aa3](https://github.com/okou-ai/okou/commit/96d2aa32c6af085396875788e664944fb07eba61))

## [3.106.2](https://github.com/okou-ai/okou/compare/api-v3.106.1...api-v3.106.2) (2026-12-23)


### Bug Fixes

* **core:** preserve bundle file modes on cloudflare workers ([#58767](https://github.com/okou-ai/okou/issues/58767)) ([4043a8e](https://github.com/okou-ai/okou/commit/4043a8e3ead0bf80bc22fd59054f799c97a6e7e5))
* **mail:** align gmail mcp previews with existing draft card states ([#58787](https://github.com/okou-ai/okou/issues/58787)) ([4dab6be](https://github.com/okou-ai/okou/commit/4dab6befe76c659598dd96ad6986918d7780f7d7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1025.1
    * @okouai/db bumped to 3.52.1
    * @okouai/pi-agent-runtime bumped to 1.59.36

## [3.106.1](https://github.com/okou-ai/okou/compare/api-v3.106.0...api-v3.106.1) (2026-12-23)


### Bug Fixes

* **api:** restore wechat attachment uploads on cloudflare workers ([#58728](https://github.com/okou-ai/okou/issues/58728)) ([5047786](https://github.com/okou-ai/okou/commit/50477867701f055e3845d7a089b5877dcc6ff38d))
* **deps:** resolve production pnpm audit findings for domutils, axios and hono ([#58760](https://github.com/okou-ai/okou/issues/58760)) ([5c79606](https://github.com/okou-ai/okou/commit/5c79606f7eff2087375e2b06cc0475b2dba5af75))

## [3.106.0](https://github.com/okou-ai/okou/compare/api-v3.105.0...api-v3.106.0) (2026-12-22)


### Features

* **eslint:** prevent new API waitUntil usage ([#58690](https://github.com/okou-ai/okou/issues/58690)) ([e57a639](https://github.com/okou-ai/okou/commit/e57a63980dca26a5cb35bc75a0994c05fc71e6af)) [#58524](https://github.com/okou-ai/okou/issues/58524)
* **subscriptions:** collect usage during runs and report codex credit expiry ([#58597](https://github.com/okou-ai/okou/issues/58597)) ([fdb6294](https://github.com/okou-ai/okou/commit/fdb62946143731b195b7423f51ec597e0b08d8eb))


### Bug Fixes

* **api:** restore bounded decompression on cloudflare workers ([#58689](https://github.com/okou-ai/okou/issues/58689)) ([8b745a2](https://github.com/okou-ai/okou/commit/8b745a28d70d3f1c6e8b4c8fea1a5e0c5fc3e812))
* **api:** retain safe openrouter 403 diagnostics for auxiliary text requests ([#58700](https://github.com/okou-ai/okou/issues/58700)) ([dc121af](https://github.com/okou-ai/okou/commit/dc121af6afc9b5d14206618b60751f4a1fbaaf28))


### Refactoring

* **api:** join request reads and transient notifications before returning ([#58710](https://github.com/okou-ai/okou/issues/58710)) ([26fd233](https://github.com/okou-ai/okou/commit/26fd2330d409bf86a191298f0324b0bbe6dfa666))
* **api:** persist get started progress refreshes with their source facts ([#58703](https://github.com/okou-ai/okou/issues/58703)) ([c83e391](https://github.com/okou-ai/okou/commit/c83e391326b3ac04ba1790c2e8fb4434a15ab7f3))
* **api:** retire waituntil with postgres tasks and cloudflare workflows ([#58725](https://github.com/okou-ai/okou/issues/58725)) ([5ba7a55](https://github.com/okou-ai/okou/commit/5ba7a559c21747cc0a7b539742610aec02bd2c3b))
* remove expired deployment compatibility ([#58731](https://github.com/okou-ai/okou/issues/58731)) ([e4c47bf](https://github.com/okou-ai/okou/commit/e4c47bf5141f75e12d828adf842e26029063e3bf))


### Performance Improvements

* **api:** reduce file copies in r2 and s3 reads and provider uploads ([#58709](https://github.com/okou-ai/okou/issues/58709)) ([e4e1e0c](https://github.com/okou-ai/okou/commit/e4e1e0c224f87d40f63054cf5eca40d1987090ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.99.0
    * @okouai/core bumped to 8.1025.0
    * @okouai/db bumped to 3.52.0
    * @okouai/pi-agent-runtime bumped to 1.59.35

## [3.105.0](https://github.com/okou-ai/okou/compare/api-v3.104.1...api-v3.105.0) (2026-12-22)


### Features

* **api:** authorize android hosts through standard control and network grants ([#58535](https://github.com/okou-ai/okou/issues/58535)) ([21a263d](https://github.com/okou-ai/okou/commit/21a263dd97f6236c44071b24b2663266c1731472))
* **api:** capture committed template usage in posthog ([#58644](https://github.com/okou-ai/okou/issues/58644)) ([fc67bfb](https://github.com/okou-ai/okou/commit/fc67bfbb493daca9e06d39a82ca391e162c04484))
* **api:** record artifact format on upload completion requests ([#58621](https://github.com/okou-ai/okou/issues/58621)) ([3ec3287](https://github.com/okou-ai/okou/commit/3ec328724618d98ec4732fd4464f7631f5b42918))
* **chat:** continue with approved gmail attachments in a new run ([#58507](https://github.com/okou-ai/okou/issues/58507)) ([1fa85d0](https://github.com/okou-ai/okou/commit/1fa85d0db374f8f271e348b770ca903b3398c0ea))


### Bug Fixes

* **api:** honor packed worker settings for vercel and mercury oauth ([#58664](https://github.com/okou-ai/okou/issues/58664)) ([d0d1739](https://github.com/okou-ai/okou/commit/d0d1739780ecd349e36b1c2b5d04b4809ca768f2))
* **api:** persist workflow progress refreshes on enqueue and run admission ([#58684](https://github.com/okou-ai/okou/issues/58684)) ([06243b6](https://github.com/okou-ai/okou/commit/06243b60b04842a552eae4fb1f22e8c6fb58c714)) [#58524](https://github.com/okou-ai/okou/issues/58524)
* **billing:** make usage packs optional for team subscriptions ([#58626](https://github.com/okou-ai/okou/issues/58626)) ([2a0adc6](https://github.com/okou-ai/okou/commit/2a0adc692a13b5d4978bdfcf317428c4d5bd38a5))
* **desktop:** reuse computer control for all chrome extension actions ([#58667](https://github.com/okou-ai/okou/issues/58667)) ([213c8dc](https://github.com/okou-ai/okou/commit/213c8dcf520bd79071dfaa0b4b9e6527397e612d))


### Refactoring

* **api:** keep worker logs and traces in cloudflare only ([#58595](https://github.com/okou-ai/okou/issues/58595)) ([6a65ae3](https://github.com/okou-ai/okou/commit/6a65ae3606586dc1cc0f2f8ba54872dbaa3e3648))


### Performance Improvements

* **api:** inline empty initial project snapshots ([#58666](https://github.com/okou-ai/okou/issues/58666)) ([22bf253](https://github.com/okou-ai/okou/commit/22bf25348c754b07fc808c06bd1fd12e62bcf4e4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.98.0
    * @okouai/connectors bumped to 3.38.1
    * @okouai/core bumped to 8.1024.0
    * @okouai/db bumped to 3.51.0
    * @okouai/pi-agent-runtime bumped to 1.59.34

## [3.104.1](https://github.com/okou-ai/okou/compare/api-v3.104.0...api-v3.104.1) (2026-12-22)


### Bug Fixes

* **api:** commit run outcomes with slot release and queue workflow progress refreshes ([#58611](https://github.com/okou-ai/okou/issues/58611)) ([2740b13](https://github.com/okou-ai/okou/commit/2740b1388a17a762a27390d2f9fb6d5bdb4c2d07)) [#58524](https://github.com/okou-ai/okou/issues/58524)
* **billing:** settle data router usage by signed request receipt ([#58562](https://github.com/okou-ai/okou/issues/58562)) ([bc54c77](https://github.com/okou-ai/okou/commit/bc54c776f29d9ca6687498e5654cd36034a64cae))
* **ios:** preserve artifact references in cross-device drafts ([#58598](https://github.com/okou-ai/okou/issues/58598)) ([59ffa35](https://github.com/okou-ai/okou/commit/59ffa35c659e119b840976f8031ece368ae94d74))


### Refactoring

* **api:** decouple email run context from connector snapshots ([#58570](https://github.com/okou-ai/okou/issues/58570)) ([d8ee440](https://github.com/okou-ai/okou/commit/d8ee440b0b6de7e775f4a60105139f04fb5e07b1))


### Performance Improvements

* **api:** serialize chat event snapshot processing ([#58607](https://github.com/okou-ai/okou/issues/58607)) ([519836c](https://github.com/okou-ai/okou/commit/519836cb4ef5b6708f6ba3b6370e00090ffc710e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.5
    * @okouai/core bumped to 8.1023.0
    * @okouai/db bumped to 3.50.5
    * @okouai/pi-agent-runtime bumped to 1.59.33

## [3.104.0](https://github.com/okou-ai/okou/compare/api-v3.103.1...api-v3.104.0) (2026-12-22)


### Features

* **connectors:** support google oauth for the chrome web store ([#58542](https://github.com/okou-ai/okou/issues/58542)) ([06c109e](https://github.com/okou-ai/okou/commit/06c109e1c980bae7e3cca69a398bd06da93078e6))


### Bug Fixes

* **api:** restore gmail mcp forwarding on cloudflare workers ([#58554](https://github.com/okou-ai/okou/issues/58554)) ([25645b0](https://github.com/okou-ai/okou/commit/25645b074c7826fe601d766ff744b66c747bbe4e))
* **api:** suppress repeated credit notices for Gmail and Calendar automations ([#58560](https://github.com/okou-ai/okou/issues/58560)) ([17606a1](https://github.com/okou-ai/okou/commit/17606a18fee1080810c1cc844212e7be1410444b))


### Performance Improvements

* **api:** reuse run ownership read for first reply metrics ([#58576](https://github.com/okou-ai/okou/issues/58576)) ([61cb4af](https://github.com/okou-ai/okou/commit/61cb4af8895e81c9c10034f43545a58fdecc6b8f))
* fetch chat indicators in one database round trip ([#58577](https://github.com/okou-ai/okou/issues/58577)) ([52862a6](https://github.com/okou-ai/okou/commit/52862a6fd23d6102c3180aa0136d80cbda63c3c0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.4
    * @okouai/connectors bumped to 3.38.0
    * @okouai/core bumped to 8.1022.0
    * @okouai/db bumped to 3.50.4
    * @okouai/pi-agent-runtime bumped to 1.59.32

## [3.103.1](https://github.com/okou-ai/okou/compare/api-v3.103.0...api-v3.103.1) (2026-12-22)


### Bug Fixes

* **api:** diagnose openai image response validation failures during recovery ([#58558](https://github.com/okou-ai/okou/issues/58558)) ([a307de2](https://github.com/okou-ai/okou/commit/a307de2496d19589dccfb03d5198c13d270208d0))
* **billing:** show discounts and accept promotion codes on credit purchases ([#58541](https://github.com/okou-ai/okou/issues/58541)) ([8d21437](https://github.com/okou-ai/okou/commit/8d21437526947d6c722415b8261c19108f982987))
* skip unfunded auto cron slots and show the last trigger outcome ([#58493](https://github.com/okou-ai/okou/issues/58493)) ([5fac48d](https://github.com/okou-ai/okou/commit/5fac48dbff8f42e3136470cbcacc553f5adb5965))


### Refactoring

* **node:** share v3 host handlers and retire exact tcp grants ([#58516](https://github.com/okou-ai/okou/issues/58516)) ([ff793af](https://github.com/okou-ai/okou/commit/ff793af32b67b44b2054fcf2c6e203ce2fbd8f77))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.3
    * @okouai/core bumped to 8.1021.0
    * @okouai/db bumped to 3.50.3
    * @okouai/pi-agent-runtime bumped to 1.59.31

## [3.103.0](https://github.com/okou-ai/okou/compare/api-v3.102.1...api-v3.103.0) (2026-12-22)


### Features

* **desktop:** name new chrome tab groups after the task ([#58544](https://github.com/okou-ai/okou/issues/58544)) ([8bf6592](https://github.com/okou-ai/okou/commit/8bf6592b68ddb792d1b0c1b59321a9708e02c79a))


### Bug Fixes

* **api:** return 400 for invalid morning brief updates ([#58538](https://github.com/okou-ai/okou/issues/58538)) ([c4df7f9](https://github.com/okou-ai/okou/commit/c4df7f9f84f80661bd7a798829d6fef0a7da48dd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.2
    * @okouai/core bumped to 8.1020.0
    * @okouai/db bumped to 3.50.2
    * @okouai/pi-agent-runtime bumped to 1.59.30

## [3.102.1](https://github.com/okou-ai/okou/compare/api-v3.102.0...api-v3.102.1) (2026-12-22)


### Bug Fixes

* **api:** send a user-agent on github rest requests from workers ([#58517](https://github.com/okou-ai/okou/issues/58517)) ([a153d4c](https://github.com/okou-ai/okou/commit/a153d4c8c7bc88afc0d305f3e16b16cd8fdaccce))


### Refactoring

* **api:** remove cross-request memory caches ([#58440](https://github.com/okou-ai/okou/issues/58440)) ([3417fa4](https://github.com/okou-ai/okou/commit/3417fa4d35779161d5e2d179549d88d00c030f97))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.1
    * @okouai/connectors bumped to 3.37.3
    * @okouai/core bumped to 8.1019.2
    * @okouai/db bumped to 3.50.1
    * @okouai/pi-agent-runtime bumped to 1.59.29

## [3.102.0](https://github.com/okou-ai/okou/compare/api-v3.101.0...api-v3.102.0) (2026-12-22)


### Features

* **mail:** preview emails and move drafts to trash through gmail mcp ([#58489](https://github.com/okou-ai/okou/issues/58489)) ([c3b5bd4](https://github.com/okou-ai/okou/commit/c3b5bd4687fc9b6036c24d3fc61a9893391d4993))


### Bug Fixes

* **api:** keep one follow-up result per thread on the latest run ([#58491](https://github.com/okou-ai/okou/issues/58491)) ([22a7bc3](https://github.com/okou-ai/okou/commit/22a7bc3b64c67da049c45b7f1c2838c8625d219d))
* **api:** route proactive runs through their dedicated OpenRouter preset ([#58530](https://github.com/okou-ai/okou/issues/58530)) ([aa78c10](https://github.com/okou-ai/okou/commit/aa78c10ab1a1c422ea9ba75f895541d91709753f))


### Refactoring

* **auth:** keep only conditional permissions in run tokens ([#58481](https://github.com/okou-ai/okou/issues/58481)) ([f7c1a21](https://github.com/okou-ai/okou/commit/f7c1a2191a937a2ae5641cdcfac0f18a4212c72f))


### Performance Improvements

* **chat:** replay thread snapshots from events and freeze visibility at creation ([#58480](https://github.com/okou-ai/okou/issues/58480)) ([29212fc](https://github.com/okou-ai/okou/commit/29212fc39209928d531f88d82e6e8b43e44655e9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.97.0
    * @okouai/core bumped to 8.1019.1
    * @okouai/db bumped to 3.50.0
    * @okouai/pi-agent-runtime bumped to 1.59.28

## [3.101.0](https://github.com/okou-ai/okou/compare/api-v3.100.0...api-v3.101.0) (2026-12-22)


### Features

* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))
* refresh personal subscription usage from run heartbeats ([#58360](https://github.com/okou-ai/okou/issues/58360)) ([2add2c6](https://github.com/okou-ai/okou/commit/2add2c6fc8093a119b5a26d9998e97cf2f61441e))


### Bug Fixes

* **api:** keep recurring workflows scheduled after skips and missed callbacks ([#58474](https://github.com/okou-ai/okou/issues/58474)) ([06c36c3](https://github.com/okou-ai/okou/commit/06c36c34f26039349643ad2d7648f288e7dae702))
* **api:** settle timed-out onboarding recommendations before the worker deadline ([#58513](https://github.com/okou-ai/okou/issues/58513)) ([6ff6e2b](https://github.com/okou-ai/okou/commit/6ff6e2b4f32c6f8b91e17f0b9e107207a58d9c84))
* **app:** align connector and tool permission reviews ([#58443](https://github.com/okou-ai/okou/issues/58443)) ([3d209c5](https://github.com/okou-ai/okou/commit/3d209c5da89d2a52fa0b34e6babc2a79f5b1126c))


### Refactoring

* **api:** use worker invocation logs and simplify dispatch telemetry ([#58463](https://github.com/okou-ai/okou/issues/58463)) ([d935c3a](https://github.com/okou-ai/okou/commit/d935c3a837297d91aafbb56e5b1fa38431c8dfd7))


### Performance Improvements

* **api:** load chat ownership and snapshot metadata in one query ([#58487](https://github.com/okou-ai/okou/issues/58487)) ([cdb7e5c](https://github.com/okou-ai/okou/commit/cdb7e5c93d7bf5fc29e4575a56135ca180019248))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.96.0
    * @okouai/connectors bumped to 3.37.2
    * @okouai/core bumped to 8.1019.0
    * @okouai/db bumped to 3.49.0
    * @okouai/pi-agent-runtime bumped to 1.59.27

## [3.100.0](https://github.com/okou-ai/okou/compare/api-v3.99.0...api-v3.100.0) (2026-12-22)


### Features

* **api:** report background task durations and pending work after five seconds ([#58450](https://github.com/okou-ai/okou/issues/58450)) ([9940ca9](https://github.com/okou-ai/okou/commit/9940ca9a788203c2fada6745c23763e0b7cdd901))
* **desktop:** add scoped chrome actions and file transfers ([#58434](https://github.com/okou-ai/okou/issues/58434)) ([83126ff](https://github.com/okou-ai/okou/commit/83126ff52616ae1a35e4669333304a2c9176ce91))


### Bug Fixes

* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)
* use catalog routes for native models and reasoning efforts ([#58452](https://github.com/okou-ai/okou/issues/58452)) ([1953480](https://github.com/okou-ai/okou/commit/19534805fc5f4b77682624d2e6ac7f90a73901ca))


### Performance Improvements

* **api:** stream discord and wechat attachments from providers ([#58447](https://github.com/okou-ai/okou/issues/58447)) ([e132dc9](https://github.com/okou-ai/okou/commit/e132dc9004758230e590f6b3cacae25baa2ee67e))
* **api:** stream integration attachments into private storage ([#58445](https://github.com/okou-ai/okou/issues/58445)) ([645db57](https://github.com/okou-ai/okou/commit/645db57737701441f3ecd2a677dd821eecf2cf8c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.95.0
    * @okouai/core bumped to 8.1018.1
    * @okouai/db bumped to 3.48.1
    * @okouai/pi-agent-runtime bumped to 1.59.26

## [3.99.0](https://github.com/okou-ai/okou/compare/api-v3.98.0...api-v3.99.0) (2026-12-22)


### Features

* **api:** collect complexity labels for auto run estimates ([#58283](https://github.com/okou-ai/okou/issues/58283)) ([fbbd2d8](https://github.com/okou-ai/okou/commit/fbbd2d8e0a742719286a2679641da3429dcc4a77))


### Bug Fixes

* **api:** retain safe diagnostics for codex reset credit expiry failures ([#58418](https://github.com/okou-ai/okou/issues/58418)) ([07d1634](https://github.com/okou-ai/okou/commit/07d1634bac1297a72e7cc8bec39a8b99514a552b))


### Refactoring

* **api:** keep credit expiration sql inside transaction owners ([#58398](https://github.com/okou-ai/okou/issues/58398)) ([82c2661](https://github.com/okou-ai/okou/commit/82c266124176d0f64f1d97cc4fdad696741371fb))
* **node:** share the host runtime and prepare v3 network grants ([#58373](https://github.com/okou-ai/okou/issues/58373)) ([60c4cb4](https://github.com/okou-ai/okou/commit/60c4cb40e7b4109ffee3f9e0b03e8ae20a9cce7a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.94.0
    * @okouai/core bumped to 8.1018.0
    * @okouai/db bumped to 3.48.0
    * @okouai/pi-agent-runtime bumped to 1.59.25

## [3.98.0](https://github.com/okou-ai/okou/compare/api-v3.97.0...api-v3.98.0) (2026-12-22)


### Features

* **runner:** stage sessions on home eviction and upload asynchronously ([#58075](https://github.com/okou-ai/okou/issues/58075)) ([85d4f8e](https://github.com/okou-ai/okou/commit/85d4f8e115b47114932850e4ea211bda32da9349))


### Bug Fixes

* **api:** preserve signed content length on streamed prefill uploads ([#58363](https://github.com/okou-ai/okou/issues/58363)) ([e74cf0f](https://github.com/okou-ai/okou/commit/e74cf0f69bcac131e9b075faa814853bc7f386c7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.93.0
    * @okouai/core bumped to 8.1017.1
    * @okouai/db bumped to 3.47.11
    * @okouai/pi-agent-runtime bumped to 1.59.24

## [3.97.0](https://github.com/okou-ai/okou/compare/api-v3.96.1...api-v3.97.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))
* passively report claude code oauth usage through the runner ([#58261](https://github.com/okou-ai/okou/issues/58261)) ([3d4f23d](https://github.com/okou-ai/okou/commit/3d4f23d785390f2e664781aaef4dff15a509e022))


### Bug Fixes

* **runner:** upgrade claude code to 2.1.354 for opus and sonnet 5.6 ([#58361](https://github.com/okou-ai/okou/issues/58361)) ([3a15a3e](https://github.com/okou-ai/okou/commit/3a15a3e303cd690c4b3a7a9f5e48ec99b34696ca))


### Refactoring

* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))


### Performance Improvements

* **cli:** reduce round trips for connector checks ([#58328](https://github.com/okou-ai/okou/issues/58328)) ([f0e07c0](https://github.com/okou-ai/okou/commit/f0e07c014ca8a3b9850ba89417f687fcfdb8211f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.92.0
    * @okouai/core bumped to 8.1017.0
    * @okouai/db bumped to 3.47.10
    * @okouai/pi-agent-runtime bumped to 1.59.23

## [3.96.1](https://github.com/okou-ai/okou/compare/api-v3.96.0...api-v3.96.1) (2026-12-21)


### Bug Fixes

* **api:** keep run completion alive when the guest disconnects ([#58262](https://github.com/okou-ai/okou/issues/58262)) ([771d8be](https://github.com/okou-ai/okou/commit/771d8bef986cd9db73dab418546715670d61f0e0))
* **api:** register a rejecting fetch handler for the private APNs Worker ([#58326](https://github.com/okou-ai/okou/issues/58326)) ([6f170dc](https://github.com/okou-ai/okou/commit/6f170dc6cef2c35a130f6211260cc36d597e0bce))


### Performance Improvements

* **api:** reuse connector diagnostic reads and narrow environment checks ([#58270](https://github.com/okou-ai/okou/issues/58270)) ([238f752](https://github.com/okou-ai/okou/commit/238f7522f6c5655e05bd4d18c192aace2176844f)) [#58264](https://github.com/okou-ai/okou/issues/58264)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.1
    * @okouai/connectors bumped to 3.37.1
    * @okouai/core bumped to 8.1016.1
    * @okouai/db bumped to 3.47.9
    * @okouai/pi-agent-runtime bumped to 1.59.22

## [3.96.0](https://github.com/okou-ai/okou/compare/api-v3.95.3...api-v3.96.0) (2026-12-21)


### Features

* **api:** use google per-call approval for gmail mcp trash actions ([#58103](https://github.com/okou-ai/okou/issues/58103)) ([e886cac](https://github.com/okou-ai/okou/commit/e886cac046ba309e942b046009c209ce86b3430c)) [#57292](https://github.com/okou-ai/okou/issues/57292)
* support per-question skipping and write-in answers in web chat ([#58218](https://github.com/okou-ai/okou/issues/58218)) ([1f65c6e](https://github.com/okou-ai/okou/commit/1f65c6e46c4d54ef1cbc2a33e51f0a864aea61bc))


### Bug Fixes

* **api:** keep native codex questions in chat as text ([#58268](https://github.com/okou-ai/okou/issues/58268)) ([4821f7a](https://github.com/okou-ai/okou/commit/4821f7af76e42af236d5cbfcf732957ffb71fbc4))
* **api:** restore ios push delivery on cloudflare workers ([#58302](https://github.com/okou-ai/okou/issues/58302)) ([26b828c](https://github.com/okou-ai/okou/commit/26b828c26b080e29c03d2b8f71c2a0166341c561))
* **api:** send required gmail mcp headers and explain draft link failures ([#58271](https://github.com/okou-ai/okou/issues/58271)) ([c399ad4](https://github.com/okou-ai/okou/commit/c399ad4567b0212b89c2c62291b9cded6fbdc201)) [#57292](https://github.com/okou-ai/okou/issues/57292)
* isolate thread host failures and defer background diagnostics ([#58287](https://github.com/okou-ai/okou/issues/58287)) ([6cd696c](https://github.com/okou-ai/okou/commit/6cd696c5f7da752b169db462c53169dfc2ee35c6))


### Refactoring

* **api:** bind r2 storage and rely on the worker deployment script ([#58291](https://github.com/okou-ai/okou/issues/58291)) ([526bd80](https://github.com/okou-ai/okou/commit/526bd80f6a87a2fbd44c40b7c41b7454b26b33bb))
* **api:** make cloudflare workers the sole deployment and rollback target ([#58232](https://github.com/okou-ai/okou/issues/58232)) ([370a604](https://github.com/okou-ai/okou/commit/370a6040023eb2b0876713f95815048a40359b6d))
* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Performance Improvements

* **api:** batch hosted upload checks and speed up preview publication ([#58190](https://github.com/okou-ai/okou/issues/58190)) ([19229e4](https://github.com/okou-ai/okou/commit/19229e4c90ec61f9fb35f233ffb5358d6acc8a51))
* skip redundant realtime draft reads after saves ([#58186](https://github.com/okou-ai/okou/issues/58186)) ([8714c70](https://github.com/okou-ai/okou/commit/8714c70e84e9b0419325d9e8fef68adccda6aec0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.91.0
    * @okouai/core bumped to 8.1016.0
    * @okouai/db bumped to 3.47.8
    * @okouai/pi-agent-runtime bumped to 1.59.21

## [3.95.3](https://github.com/okou-ai/okou/compare/api-v3.95.2...api-v3.95.3) (2026-12-21)


### Bug Fixes

* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.90.0
    * @okouai/core bumped to 8.1015.2
    * @okouai/db bumped to 3.47.7
    * @okouai/pi-agent-runtime bumped to 1.59.20

## [3.95.2](https://github.com/okou-ai/okou/compare/api-v3.95.1...api-v3.95.2) (2026-12-21)


### Bug Fixes

* **api:** stop querying claude subscription usage ([#58236](https://github.com/okou-ai/okou/issues/58236)) ([220b7ea](https://github.com/okou-ai/okou/commit/220b7eafff9eeae77220f80d959f2f92e1a97dfe))

## [3.95.1](https://github.com/okou-ai/okou/compare/api-v3.95.0...api-v3.95.1) (2026-12-21)


### Bug Fixes

* **api:** separate middleware requests from route telemetry ([#58155](https://github.com/okou-ai/okou/issues/58155)) ([301f9f5](https://github.com/okou-ai/okou/commit/301f9f51f0bfd0a6d9f05c61a0ef33af33d88e35))
* **api:** stage and rotate notion webhook signing keys safely ([#58158](https://github.com/okou-ai/okou/issues/58158)) ([0373f46](https://github.com/okou-ai/okou/commit/0373f4658bec293a227ecb5360a27b6848f772e6))
* **api:** verify Google Pub/Sub push tokens on Cloudflare Workers ([#58154](https://github.com/okou-ai/okou/issues/58154)) ([c53954a](https://github.com/okou-ai/okou/commit/c53954aa0079384450423cba898f127a14242b6c))


### Refactoring

* retire sandbox leases in favor of thread nodes (release 3) ([#58031](https://github.com/okou-ai/okou/issues/58031)) ([61248bf](https://github.com/okou-ai/okou/commit/61248bfc57630dee400d2b10203dc68bf62e9ce0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.89.0
    * @okouai/core bumped to 8.1015.1
    * @okouai/db bumped to 3.47.6
    * @okouai/pi-agent-runtime bumped to 1.59.19

## [3.95.0](https://github.com/okou-ai/okou/compare/api-v3.94.1...api-v3.95.0) (2026-12-21)


### Features

* **api:** support native gmail mcp forwarding with google approvals ([#58111](https://github.com/okou-ai/okou/issues/58111)) ([3db77d6](https://github.com/okou-ai/okou/commit/3db77d68dfb6d0f65493f5c745652b92304804a2))


### Bug Fixes

* **api:** support legacy ios composer saves during realtime sync ([#58141](https://github.com/okou-ai/okou/issues/58141)) ([38622b7](https://github.com/okou-ai/okou/commit/38622b74f87a3f3aa0144e5d0121bbe26291bfa3))
* remove global chat form guidance and preserve native codex choices ([#57926](https://github.com/okou-ai/okou/issues/57926)) ([f08113b](https://github.com/okou-ai/okou/commit/f08113bced7fa9992c0da53215c445aa9ae5367a))


### Refactoring

* **api:** move cron jobs to cloudflare and retire the traffic split ([#58085](https://github.com/okou-ai/okou/issues/58085)) ([98203bd](https://github.com/okou-ai/okou/commit/98203bd8ffb0e4378f7ffded94e15d34bad58a72))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.88.0
    * @okouai/connectors bumped to 3.37.0
    * @okouai/core bumped to 8.1015.0
    * @okouai/db bumped to 3.47.5
    * @okouai/pi-agent-runtime bumped to 1.59.18

## [3.94.1](https://github.com/okou-ai/okou/compare/api-v3.94.0...api-v3.94.1) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1014.0
    * @okouai/db bumped to 3.47.4
    * @okouai/pi-agent-runtime bumped to 1.59.17

## [3.94.0](https://github.com/okou-ai/okou/compare/api-v3.93.2...api-v3.94.0) (2026-12-21)


### Features

* **core:** enable thread nodes by default for eligible runs ([#58077](https://github.com/okou-ai/okou/issues/58077)) ([5b7449d](https://github.com/okou-ai/okou/commit/5b7449d990e001cc2e8537008c612844aa88bf64))


### Bug Fixes

* explain full google drive storage and keep uploads retryable ([#58091](https://github.com/okou-ai/okou/issues/58091)) ([664a6ac](https://github.com/okou-ai/okou/commit/664a6acc78ae7fdf275d21a9d94d931e1441026a))


### Refactoring

* **api:** export cloudflare worker telemetry directly to axiom ([#58010](https://github.com/okou-ai/okou/issues/58010)) ([2db2f1a](https://github.com/okou-ai/okou/commit/2db2f1ae9656f1bbaf840e43b8c816b0a7174bdf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.87.0
    * @okouai/core bumped to 8.1013.0
    * @okouai/db bumped to 3.47.3
    * @okouai/pi-agent-runtime bumped to 1.59.16

## [3.93.2](https://github.com/okou-ai/okou/compare/api-v3.93.1...api-v3.93.2) (2026-12-21)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1012.0
    * @okouai/db bumped to 3.47.2
    * @okouai/pi-agent-runtime bumped to 1.59.15

## [3.93.1](https://github.com/okou-ai/okou/compare/api-v3.93.0...api-v3.93.1) (2026-12-21)


### Bug Fixes

* **api:** notify model subscribers after repairing the default on disconnect ([#58026](https://github.com/okou-ai/okou/issues/58026)) ([7e61869](https://github.com/okou-ai/okou/commit/7e618692ab30adeb883077f69c700cc20eb25574))

## [3.93.0](https://github.com/okou-ai/okou/compare/api-v3.92.0...api-v3.93.0) (2026-12-20)


### Features

* connect sandbox services through run-owned thread nodes ([#58002](https://github.com/okou-ai/okou/issues/58002)) ([99e338e](https://github.com/okou-ai/okou/commit/99e338ebcffa77a1daaa6a29f7ff26d1d6743abe))
* **runner:** restore the previous session in a fresh guest after local reuse misses ([#57998](https://github.com/okou-ai/okou/issues/57998)) ([cfa43e5](https://github.com/okou-ai/okou/commit/cfa43e5f8e08c591248425673d04e647f5532181))


### Bug Fixes

* **api:** let workers and hyperdrive clean up request connections ([#58004](https://github.com/okou-ai/okou/issues/58004)) ([e675515](https://github.com/okou-ai/okou/commit/e675515356b49e081ea5c12ad357334d3e9df3bb))


### Refactoring

* remove expired deployment compatibility ([#58030](https://github.com/okou-ai/okou/issues/58030)) ([2b97965](https://github.com/okou-ai/okou/commit/2b979651514a06376aaba25140e7d3ba3c044046))
* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))


### Performance Improvements

* **api:** defer nested zod fields and connector schemas in the worker build ([#57939](https://github.com/okou-ai/okou/issues/57939)) ([a6991ef](https://github.com/okou-ai/okou/commit/a6991effc28f7f3a12e20397da56e0f04b56a67d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.86.0
    * @okouai/browser-extension-client bumped to 0.4.7
    * @okouai/core bumped to 8.1011.0
    * @okouai/db bumped to 3.47.1
    * @okouai/pi-agent-runtime bumped to 1.59.14

## [3.92.0](https://github.com/okou-ai/okou/compare/api-v3.91.0...api-v3.92.0) (2026-12-20)


### Features

* **api:** prepare thread-addressed sandbox nodes and instance-bound tickets ([#57948](https://github.com/okou-ai/okou/issues/57948)) ([3be330e](https://github.com/okou-ai/okou/commit/3be330e69a3fb2c9d02af56ce511a9e72bfaa356))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.85.0
    * @okouai/core bumped to 8.1010.0
    * @okouai/db bumped to 3.47.0
    * @okouai/pi-agent-runtime bumped to 1.59.13

## [3.91.0](https://github.com/okou-ai/okou/compare/api-v3.90.0...api-v3.91.0) (2026-12-20)


### Features

* **api:** use workers for previews, add lab routing and fix app store connect signing ([#57936](https://github.com/okou-ai/okou/issues/57936)) ([2f15667](https://github.com/okou-ai/okou/commit/2f15667d817dff79edd7cf024f76602ddd297c07))
* **app:** preview image templates and create six-page brand guides ([#57972](https://github.com/okou-ai/okou/issues/57972)) ([6224934](https://github.com/okou-ai/okou/commit/6224934d27fd429feda49168037b42e06a664774))


### Bug Fixes

* load shared website covers in favorites with viewer access ([#57974](https://github.com/okou-ai/okou/issues/57974)) ([42a495e](https://github.com/okou-ai/okou/commit/42a495ea7330a007776d7fc8ea1d9ab98f75df58))


### Performance Improvements

* load system guides on demand instead of mounting startup skills ([#57967](https://github.com/okou-ai/okou/issues/57967)) ([a85b883](https://github.com/okou-ai/okou/commit/a85b883f6be35516bf40996d1e388b88ca7f8701))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.84.0
    * @okouai/connectors bumped to 3.36.0
    * @okouai/core bumped to 8.1009.0
    * @okouai/db bumped to 3.46.1
    * @okouai/pi-agent-runtime bumped to 1.59.12

## [3.90.0](https://github.com/okou-ai/okou/compare/api-v3.89.0...api-v3.90.0) (2026-12-20)


### Features

* localize relay regions from the authorized tunnel directory ([#57951](https://github.com/okou-ai/okou/issues/57951)) ([0c2a90b](https://github.com/okou-ai/okou/commit/0c2a90b8257b5396ae1910f17e6f571aa70613b7))


### Performance Improvements

* **api:** defer mcp wire schemas and reuse static tool descriptions ([#57933](https://github.com/okou-ai/okou/issues/57933)) ([3f2927b](https://github.com/okou-ai/okou/commit/3f2927b8f04346932ed9408cf969d31377ee9460))
* **api:** load worker sdk modules on first use ([#57953](https://github.com/okou-ai/okou/issues/57953)) ([8562bbe](https://github.com/okou-ai/okou/commit/8562bbeaa3d739721c01af06abb3a3ead4ccc623))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.83.0
    * @okouai/core bumped to 8.1008.0
    * @okouai/db bumped to 3.46.0
    * @okouai/pi-agent-runtime bumped to 1.59.11

## [3.89.0](https://github.com/okou-ai/okou/compare/api-v3.88.1...api-v3.89.0) (2026-12-20)


### Features

* **cli:** show personal subscription token usage ([#57927](https://github.com/okou-ai/okou/issues/57927)) ([87f905c](https://github.com/okou-ai/okou/commit/87f905cc8b28b0015f9646b4ede031365fb5a4a2))
* enable session output RPC by default for everyone ([#57930](https://github.com/okou-ai/okou/issues/57930)) ([84b25e1](https://github.com/okou-ai/okou/commit/84b25e14fa1b476ee08aca43c461712d38408d6d))
* keep for you suggestions current with passive inner voice ([#57924](https://github.com/okou-ai/okou/issues/57924)) ([1c37c14](https://github.com/okou-ai/okou/commit/1c37c14d5df627f8deb041bcca8e20d164f0d574))
* support public ipv4 relays and add the scoped beijing node ([#57918](https://github.com/okou-ai/okou/issues/57918)) ([a6ea65c](https://github.com/okou-ai/okou/commit/a6ea65c5216b4493709c32e7da51d1d07435f0b9))


### Bug Fixes

* **api:** remove okou chat options from global web run prompt ([#57923](https://github.com/okou-ai/okou/issues/57923)) ([4f93ea5](https://github.com/okou-ai/okou/commit/4f93ea54c0815a9fee3340f5dc0bc7e7a7501a1c))


### Refactoring

* **api:** rename home-backups endpoint to session-backups and drop backup-kind ([#57899](https://github.com/okou-ai/okou/issues/57899)) ([744f82e](https://github.com/okou-ai/okou/commit/744f82e3f1b51b6abd8c1970c02263ce28831ecd))


### Performance Improvements

* **api:** defer Worker schema fields and prefer ESM at startup ([#57921](https://github.com/okou-ai/okou/issues/57921)) ([e6b26fc](https://github.com/okou-ai/okou/commit/e6b26fc095347dea2565ce0edd5d6be2742211c1))
* **api:** reuse bootstrap feature switches and prefetch new chat environments unconditionally ([#57904](https://github.com/okou-ai/okou/issues/57904)) ([d9d1852](https://github.com/okou-ai/okou/commit/d9d1852bb2cb8ed5cba0c9edca10555ea0b507b2))
* **cli:** batch whoami permission metadata in the run account inventory ([#57932](https://github.com/okou-ai/okou/issues/57932)) ([9bf09cc](https://github.com/okou-ai/okou/commit/9bf09cc697c370ead39659fed66459aa91d68784))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.82.0
    * @okouai/connectors bumped to 3.35.0
    * @okouai/core bumped to 8.1007.0
    * @okouai/db bumped to 3.45.0
    * @okouai/pi-agent-runtime bumped to 1.59.10

## [3.88.1](https://github.com/okou-ai/okou/compare/api-v3.88.0...api-v3.88.1) (2026-12-20)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.1006.1
    * @okouai/db bumped to 3.44.1
    * @okouai/pi-agent-runtime bumped to 1.59.9

## [3.88.0](https://github.com/okou-ai/okou/compare/api-v3.87.0...api-v3.88.0) (2026-12-20)


### Features

* authorize custom iroh relay domains through Stripe subscription scopes ([#57894](https://github.com/okou-ai/okou/issues/57894)) ([7aaaea1](https://github.com/okou-ai/okou/commit/7aaaea151b3ef3d4e48986d325e445732020e00f))


### Bug Fixes

* **api:** use fetch defaults for outbound redirects across runtimes ([#57888](https://github.com/okou-ai/okou/issues/57888)) ([b0a4835](https://github.com/okou-ai/okou/commit/b0a483515ab5f585ca4fc216804d6557c5165415))


### Refactoring

* remove iroh relay priority from candidate selection ([#57891](https://github.com/okou-ai/okou/issues/57891)) ([d6774f8](https://github.com/okou-ai/okou/commit/d6774f80097651ff32c48d90e6584d1e8506546d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.81.0
    * @okouai/connectors bumped to 3.34.2
    * @okouai/core bumped to 8.1006.0
    * @okouai/db bumped to 3.44.0
    * @okouai/pi-agent-runtime bumped to 1.59.8

## [3.87.0](https://github.com/okou-ai/okou/compare/api-v3.86.0...api-v3.87.0) (2026-12-20)


### Features

* resolve iroh relay nodes by organization scope ([#57881](https://github.com/okou-ai/okou/issues/57881)) ([61553f2](https://github.com/okou-ai/okou/commit/61553f2bf4ac73070de93c80b5ffd3eb85c64bd2))


### Refactoring

* **runner:** remove obsolete telemetry webhook schemas and error handling ([#57874](https://github.com/okou-ai/okou/issues/57874)) ([a62e1de](https://github.com/okou-ai/okou/commit/a62e1def5ef5754f6c42a7f239b5974106057896))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.1
    * @okouai/core bumped to 8.1005.1
    * @okouai/db bumped to 3.43.0
    * @okouai/pi-agent-runtime bumped to 1.59.7

## [3.86.0](https://github.com/okou-ai/okou/compare/api-v3.85.1...api-v3.86.0) (2026-12-19)


### Features

* **android,api:** support native app authorization for strava ([#57834](https://github.com/okou-ai/okou/issues/57834)) ([2033ba3](https://github.com/okou-ai/okou/commit/2033ba340f97fc01d38e2f3355a2ea0f8f5f5e9a))
* enable connector inner voice hints for everyone ([#57810](https://github.com/okou-ai/okou/issues/57810)) ([17fcdae](https://github.com/okou-ai/okou/commit/17fcdae594c4add8c907222c177f3d36ff936fab))


### Bug Fixes

* stop repeated tunnel renewals and simplify v3 session handling ([#57817](https://github.com/okou-ai/okou/issues/57817)) ([1d80bb8](https://github.com/okou-ai/okou/commit/1d80bb8d5d0e56ca0de4636280e19bcd6e38af9c))


### Refactoring

* **chat:** remove instant mode and its stored data ([#57793](https://github.com/okou-ai/okou/issues/57793)) ([e0653a8](https://github.com/okou-ai/okou/commit/e0653a8bc2198d1ba017d8a23f9562c7c2fe1ddb))
* **chat:** resolve selected run resources on demand through the cli ([#57815](https://github.com/okou-ai/okou/issues/57815)) ([12e4cc7](https://github.com/okou-ai/okou/commit/12e4cc78b3dfd19c84cc19ab95cde27e8ad39663))
* **node:** make tunnel v3 the only transport ([#57767](https://github.com/okou-ai/okou/issues/57767)) ([48c9af8](https://github.com/okou-ai/okou/commit/48c9af8ece6abbfaae13172686da0d2495260c80))
* remove expired deployment compatibility ([#57872](https://github.com/okou-ai/okou/issues/57872)) ([3bedc5d](https://github.com/okou-ai/okou/commit/3bedc5d776f7a9c689bcf2781fe61279833d568e))
* **runner:** send dispatch timings to axiom and remove the legacy telemetry webhook ([#57813](https://github.com/okou-ai/okou/issues/57813)) ([bea99cd](https://github.com/okou-ai/okou/commit/bea99cdc155f06db9cb9d10f79393942671d6343))


### Performance Improvements

* publish session output from the runner behind a beta switch ([#57816](https://github.com/okou-ai/okou/issues/57816)) ([33b4284](https://github.com/okou-ai/okou/commit/33b4284076d20b76c8f59562f237eef9b14cab17))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.80.0
    * @okouai/core bumped to 8.1005.0
    * @okouai/db bumped to 3.42.3
    * @okouai/pi-agent-runtime bumped to 1.59.6

## [3.85.1](https://github.com/okou-ai/okou/compare/api-v3.85.0...api-v3.85.1) (2026-12-19)


### Refactoring

* unify connector, budget and web image reminders under inner voice ([#57794](https://github.com/okou-ai/okou/issues/57794)) ([4102b98](https://github.com/okou-ai/okou/commit/4102b983fa404f1beea8dd09463305e03b13094b))


### Performance Improvements

* **runner:** deliver guest and runner telemetry directly to axiom ([#57792](https://github.com/okou-ai/okou/issues/57792)) ([5716c0c](https://github.com/okou-ai/okou/commit/5716c0c47eeeb119f6572c2333a6e5fb75fc9409))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.1
    * @okouai/core bumped to 8.1004.2
    * @okouai/db bumped to 3.42.2
    * @okouai/pi-agent-runtime bumped to 1.59.5

## [3.85.0](https://github.com/okou-ai/okou/compare/api-v3.84.1...api-v3.85.0) (2026-12-19)


### Features

* **android,api:** support google authorizationclient native oauth ([#57669](https://github.com/okou-ai/okou/issues/57669)) ([d13aa42](https://github.com/okou-ai/okou/commit/d13aa42c92977235446b1b90687ba1d0e5a82871))


### Bug Fixes

* **api:** pin ios review build 325 and require testflight 0.105.0 ([#57774](https://github.com/okou-ai/okou/issues/57774)) ([60c2045](https://github.com/okou-ai/okou/commit/60c20450b3eb1c670f1fc3adcc36c288167279a7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.79.0
    * @okouai/core bumped to 8.1004.1
    * @okouai/db bumped to 3.42.1
    * @okouai/pi-agent-runtime bumped to 1.59.4

## [3.84.1](https://github.com/okou-ai/okou/compare/api-v3.84.0...api-v3.84.1) (2026-12-19)


### Refactoring

* **api:** use cloudflare native otlp for worker telemetry ([#57753](https://github.com/okou-ai/okou/issues/57753)) ([8f3eda8](https://github.com/okou-ai/okou/commit/8f3eda8b8eda67e2756ab1f3067f778e3b91683a))

## [3.84.0](https://github.com/okou-ai/okou/compare/api-v3.83.0...api-v3.84.0) (2026-12-19)


### Features

* **api:** require desktop 1.36.3 and okou node 1.32.2 ([#57722](https://github.com/okou-ai/okou/issues/57722)) ([5e276fe](https://github.com/okou-ai/okou/commit/5e276fe691a95ecc73fdfc2675a6e449ce6c58ac))
* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))
* **tunnel:** bridge chrome v3 control sessions through local iroh ([#57739](https://github.com/okou-ai/okou/issues/57739)) ([216ae76](https://github.com/okou-ai/okou/commit/216ae76f69468b8772dc95b300482b659e3e96a1))


### Performance Improvements

* **api:** split worker sdks into static modules and defer zod schema construction ([#57737](https://github.com/okou-ai/okou/issues/57737)) ([8d4de51](https://github.com/okou-ai/okou/commit/8d4de51699e42cb00041ac02aff503c2ecd0f084))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.78.0
    * @okouai/core bumped to 8.1004.0
    * @okouai/db bumped to 3.42.0
    * @okouai/pi-agent-runtime bumped to 1.59.3

## [3.83.0](https://github.com/okou-ai/okou/compare/api-v3.82.1...api-v3.83.0) (2026-12-19)


### Features

* **api:** activate on-demand connector skills for beta members in production ([#57716](https://github.com/okou-ai/okou/issues/57716)) ([7d8d990](https://github.com/okou-ai/okou/commit/7d8d990aef715a2c78c1c2a1edb6ff88ed17cf28))


### Bug Fixes

* restore live plan updates and scope member events by workspace ([#57697](https://github.com/okou-ai/okou/issues/57697)) ([fedf570](https://github.com/okou-ai/okou/commit/fedf570f6bc9b2e8c5143425a95daa35cd2f0c5d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.77.0
    * @okouai/core bumped to 8.1003.0
    * @okouai/db bumped to 3.41.2
    * @okouai/pi-agent-runtime bumped to 1.59.2

## [3.82.1](https://github.com/okou-ai/okou/compare/api-v3.82.0...api-v3.82.1) (2026-12-19)


### Bug Fixes

* **api:** advance the draft epoch on send despite racing autosaves ([#57696](https://github.com/okou-ai/okou/issues/57696)) ([dd6ce26](https://github.com/okou-ai/okou/commit/dd6ce26ba05cb84240e73957ab2b10da5b77c3e3))
* **api:** gate cn2 relay candidates and scopes by org entitlement alone ([#57675](https://github.com/okou-ai/okou/issues/57675)) ([7940bdd](https://github.com/okou-ai/okou/commit/7940bdda87adf1a01d35788dc9b6405be3071957))
* **chat:** show instant status only after optimistic send ([#57695](https://github.com/okou-ai/okou/issues/57695)) ([4b5ca8d](https://github.com/okou-ai/okou/commit/4b5ca8d71b2219cee5d518c1d9b584bc12c51296))
* use ably only to notify clients of draft changes ([#57686](https://github.com/okou-ai/okou/issues/57686)) ([fffa65d](https://github.com/okou-ai/okou/commit/fffa65df4afd026322d0d0e99be9526d79b2bdb5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.1
    * @okouai/core bumped to 8.1002.0
    * @okouai/db bumped to 3.41.1
    * @okouai/pi-agent-runtime bumped to 1.59.1

## [3.82.0](https://github.com/okou-ai/okou/compare/api-v3.81.0...api-v3.82.0) (2026-12-18)


### Features

* allow multiple projects to use the same local folder ([#57656](https://github.com/okou-ai/okou/issues/57656)) ([a3943b1](https://github.com/okou-ai/okou/commit/a3943b12d5158f24b6450be83156fb3c91753fdd))
* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### Bug Fixes

* **node:** close revoked v3 sessions by member and service ([#57662](https://github.com/okou-ai/okou/issues/57662)) ([316f6da](https://github.com/okou-ai/okou/commit/316f6da1b14313bd44a784540792c43fa250e65d))


### Refactoring

* remove expired deployment compatibility ([#57684](https://github.com/okou-ai/okou/issues/57684)) ([0951954](https://github.com/okou-ai/okou/commit/09519549657e64c4b7313621e9f2a96aa6dba7fb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.76.0
    * @okouai/core bumped to 8.1001.0
    * @okouai/db bumped to 3.41.0
    * @okouai/pi-agent-runtime bumped to 1.59.0

## [3.81.0](https://github.com/okou-ai/okou/compare/api-v3.80.0...api-v3.81.0) (2026-12-18)


### Features

* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))


### Refactoring

* **node:** decouple tunnel v3 from pipe and yamux ([#57627](https://github.com/okou-ai/okou/issues/57627)) ([8f32be3](https://github.com/okou-ai/okou/commit/8f32be354493e67bea3b78d2df3ce0a635824ae4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.75.0
    * @okouai/core bumped to 8.1000.0
    * @okouai/db bumped to 3.40.2
    * @okouai/pi-agent-runtime bumped to 1.58.15

## [3.80.0](https://github.com/okou-ai/okou/compare/api-v3.79.0...api-v3.80.0) (2026-12-18)


### Features

* load connector skills on demand for beta runs ([#57622](https://github.com/okou-ai/okou/issues/57622)) ([c99e05f](https://github.com/okou-ai/okou/commit/c99e05fcfe7c761e8ae2d14f868a46a8621cbe28))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.74.0
    * @okouai/core bumped to 8.999.0
    * @okouai/db bumped to 3.40.1
    * @okouai/pi-agent-runtime bumped to 1.58.14

## [3.79.0](https://github.com/okou-ai/okou/compare/api-v3.78.1...api-v3.79.0) (2026-12-18)


### Features

* **node:** use ably presence and api pairing for tunnel v3 ([#57625](https://github.com/okou-ai/okou/issues/57625)) ([04ead47](https://github.com/okou-ai/okou/commit/04ead47fb8c277a4093b50eceef914dd53b7dfcf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.73.0
    * @okouai/core bumped to 8.998.2
    * @okouai/db bumped to 3.40.0
    * @okouai/pi-agent-runtime bumped to 1.58.13

## [3.78.1](https://github.com/okou-ai/okou/compare/api-v3.78.0...api-v3.78.1) (2026-12-18)


### Bug Fixes

* **mail:** bind gmail mcp draft reviews to the original connection ([#57583](https://github.com/okou-ai/okou/issues/57583)) ([5fd885b](https://github.com/okou-ai/okou/commit/5fd885bda1f5554063280aff45c7421d90503a7d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.1
    * @okouai/core bumped to 8.998.1
    * @okouai/db bumped to 3.39.1
    * @okouai/pi-agent-runtime bumped to 1.58.12

## [3.78.0](https://github.com/okou-ai/okou/compare/api-v3.77.0...api-v3.78.0) (2026-12-18)


### Features

* **app:** add social image templates and a size picker to the composer ([#57567](https://github.com/okou-ai/okou/issues/57567)) ([192f9cf](https://github.com/okou-ai/okou/commit/192f9cf5da19bc845cdec6f18805a24ec3abde5a))
* **chat:** retain the latest run activity per thread ([#57577](https://github.com/okou-ai/okou/issues/57577)) ([35745e9](https://github.com/okou-ai/okou/commit/35745e976b6170cf4837aabd0cccff9f22392109))


### Bug Fixes

* preserve hosted site favorites after shared edits ([#57589](https://github.com/okou-ai/okou/issues/57589)) ([0318d84](https://github.com/okou-ai/okou/commit/0318d843299b36efebe9877d7b4baf83217e1c5b))


### Refactoring

* **api:** generate for you reflections during nightly learning ([#57596](https://github.com/okou-ai/okou/issues/57596)) ([4ccdc9e](https://github.com/okou-ai/okou/commit/4ccdc9e77efa496a83688f0d3269c570ef334882))
* retire computer access limit and remote computer update feature switches ([#57579](https://github.com/okou-ai/okou/issues/57579)) ([35443ed](https://github.com/okou-ai/okou/commit/35443edb4a1b57e874ba653f22c1962652939646))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.72.0
    * @okouai/core bumped to 8.998.0
    * @okouai/db bumped to 3.39.0
    * @okouai/pi-agent-runtime bumped to 1.58.11

## [3.77.0](https://github.com/okou-ai/okou/compare/api-v3.76.1...api-v3.77.0) (2026-12-18)


### Features

* add inline chat options preview and selection card ([#57568](https://github.com/okou-ai/okou/issues/57568)) ([2a15166](https://github.com/okou-ai/okou/commit/2a15166c0436f3e05a41d98d9b9ccb8c4a3cc3a9))


### Bug Fixes

* **connectors:** fix custom connector manual oauth follow-up issues ([#57573](https://github.com/okou-ai/okou/issues/57573)) ([4b782c3](https://github.com/okou-ai/okou/commit/4b782c311e8b1d6f822c06b84e47706c48a2c95b))


### Refactoring

* remove abandoned pi delegation feature switch and control stream ([#57576](https://github.com/okou-ai/okou/issues/57576)) ([2613fc1](https://github.com/okou-ai/okou/commit/2613fc1275a5ade276bcc127565ae8a96e801589))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.71.0
    * @okouai/core bumped to 8.997.1
    * @okouai/db bumped to 3.38.3
    * @okouai/pi-agent-runtime bumped to 1.58.10

## [3.76.1](https://github.com/okou-ai/okou/compare/api-v3.76.0...api-v3.76.1) (2026-12-18)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.997.0
    * @okouai/db bumped to 3.38.2
    * @okouai/pi-agent-runtime bumped to 1.58.9

## [3.76.0](https://github.com/okou-ai/okou/compare/api-v3.75.0...api-v3.76.0) (2026-12-18)


### Features

* **api:** diversify For You reflection lenses, locale, and dedupe ([#57557](https://github.com/okou-ai/okou/issues/57557)) ([d249f3f](https://github.com/okou-ai/okou/commit/d249f3f9a4db0974e3c49614a24683dec09d03a8))
* **api:** keep one private r2 home backup per thread ([#57331](https://github.com/okou-ai/okou/issues/57331)) ([2cb6190](https://github.com/okou-ai/okou/commit/2cb6190fe420ffb42b822c7a90d674f16fc41f35))
* **runner:** measure latency to the first llm request ([#57540](https://github.com/okou-ai/okou/issues/57540)) ([317ff6f](https://github.com/okou-ai/okou/commit/317ff6f6e9c012ad0d92a55e1fc50b9008d65d57))


### Bug Fixes

* **api:** attribute google drive 403 upload reasons and scope recovery ([#57554](https://github.com/okou-ai/okou/issues/57554)) ([69dc5f9](https://github.com/okou-ai/okou/commit/69dc5f92e461c1104d0e17e27165d6a3e3e23699)) [#57444](https://github.com/okou-ai/okou/issues/57444) [#57443](https://github.com/okou-ai/okou/issues/57443)
* **connectors:** fix custom http mcp static oauth, public pkce clients, and runtime refresh ([#57489](https://github.com/okou-ai/okou/issues/57489)) ([a2e2a54](https://github.com/okou-ai/okou/commit/a2e2a544fe285ed57d984db3434249548a198178))


### Refactoring

* remove workflow recap feature switch ([#57514](https://github.com/okou-ai/okou/issues/57514)) ([0640887](https://github.com/okou-ai/okou/commit/06408875b8da467d19a51ed3fcf4d8eb66469a0f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.70.0
    * @okouai/core bumped to 8.996.0
    * @okouai/db bumped to 3.38.1
    * @okouai/pi-agent-runtime bumped to 1.58.8

## [3.75.0](https://github.com/okou-ai/okou/compare/api-v3.74.0...api-v3.75.0) (2026-12-18)


### Features

* **api,db:** add cn2 relay entitlement, okr1 scopes, and regional routing ([#57537](https://github.com/okou-ai/okou/issues/57537)) ([e19567c](https://github.com/okou-ai/okou/commit/e19567cd19796e21c181c02f082e6071c3dd7bf5))
* **api:** append model, effort, and speed footer to feishu replies ([#57521](https://github.com/okou-ai/okou/issues/57521)) ([7e46a50](https://github.com/okou-ai/okou/commit/7e46a506a5cdbc7c9df128a8784295ec3e139ba8))
* **node-tunnel:** roll out tunnel v3 beta with bounded quic receive windows ([#57535](https://github.com/okou-ai/okou/issues/57535)) ([cd35707](https://github.com/okou-ai/okou/commit/cd357076dacd029443e1ee174c483858b7813463))


### Bug Fixes

* **api:** fix automatic mcp oauth discovery, dcr, refresh, and safe-fetch ([#57486](https://github.com/okou-ai/okou/issues/57486)) ([f1bb86b](https://github.com/okou-ai/okou/commit/f1bb86b5f93a2d1a3cc8eaad7ca5f2c52b4f6e0b))
* **api:** preserve nested error causes and claude dual-failure context in logs ([#57477](https://github.com/okou-ai/okou/issues/57477)) ([384518c](https://github.com/okou-ai/okou/commit/384518c10f2c7492cbb199e837bfe9b81947e6c8))
* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))


### Performance Improvements

* **api:** speed up connector catalog sync and split cron-connector-catalog-013 ([#57491](https://github.com/okou-ai/okou/issues/57491)) ([7bb691d](https://github.com/okou-ai/okou/commit/7bb691dff8472d94a9720ccd0e25057f1e5aec51))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.69.0
    * @okouai/connectors bumped to 3.34.1
    * @okouai/core bumped to 8.995.0
    * @okouai/db bumped to 3.38.0
    * @okouai/pi-agent-runtime bumped to 1.58.7

## [3.74.0](https://github.com/okou-ai/okou/compare/api-v3.73.0...api-v3.74.0) (2026-12-18)


### Features

* **connectors:** gate managed gmail mcp oauth for staff ([#57500](https://github.com/okou-ai/okou/issues/57500)) ([18883cf](https://github.com/okou-ai/okou/commit/18883cfec48b61630955344b74873ff7eee90823))
* **ios:** align bulk email sending and batch review with web ([#57451](https://github.com/okou-ai/okou/issues/57451)) ([e544504](https://github.com/okou-ai/okou/commit/e54450449bd654773c766bd84e24c714bf30284d))


### Bug Fixes

* **api:** link to the Okou task when Telegram rejects a completed reply ([#57501](https://github.com/okou-ai/okou/issues/57501)) ([0b3ab8a](https://github.com/okou-ai/okou/commit/0b3ab8ac6471011ebabcd5b21382ae0926b3a134))


### Performance Improvements

* **api:** project chat event search solely via the scheduled cron ([#57494](https://github.com/okou-ai/okou/issues/57494)) ([dec9ba5](https://github.com/okou-ai/okou/commit/dec9ba5a9c8a784f9a4bd0bb4bfc01f6ca94b1c5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.68.0
    * @okouai/connectors bumped to 3.34.0
    * @okouai/core bumped to 8.994.0
    * @okouai/db bumped to 3.37.2
    * @okouai/pi-agent-runtime bumped to 1.58.6

## [3.73.0](https://github.com/okou-ai/okou/compare/api-v3.72.0...api-v3.73.0) (2026-12-18)


### Features

* enable mail batch send and bounce status by default for all workspaces ([#57381](https://github.com/okou-ai/okou/issues/57381)) ([5b9da70](https://github.com/okou-ai/okou/commit/5b9da7045b01caf60b1ce80e98c03c10b5dc756c))
* **okou-node:** switch downloads and manifests to static.okou.io ([#57459](https://github.com/okou-ai/okou/issues/57459)) ([49fdbd5](https://github.com/okou-ai/okou/commit/49fdbd587dc750e65bcf77b4bd1e813aedd47b96))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.993.0
    * @okouai/db bumped to 3.37.1
    * @okouai/pi-agent-runtime bumped to 1.58.5

## [3.72.0](https://github.com/okou-ai/okou/compare/api-v3.71.0...api-v3.72.0) (2026-12-18)


### Features

* **api,db,guest-agent:** gate session reuse by framework-connection hash and reset session dirs ([#57423](https://github.com/okou-ai/okou/issues/57423)) ([104e020](https://github.com/okou-ai/okou/commit/104e020d9c71b24013bd201398b14912cb2a9e95))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.37.0

## [3.71.0](https://github.com/okou-ai/okou/compare/api-v3.70.2...api-v3.71.0) (2026-12-17)


### Features

* **node-tunnel:** add native iroh quic v3 transport and pure-browser iroh-wasm ([#57192](https://github.com/okou-ai/okou/issues/57192)) ([4e12160](https://github.com/okou-ai/okou/commit/4e121600cb6083f4cbd4b861ce2c432003045939))


### Bug Fixes

* **api:** enforce the r2 single-request size limit on direct uploads ([#57413](https://github.com/okou-ai/okou/issues/57413)) ([dbaac48](https://github.com/okou-ai/okou/commit/dbaac48f5cf1b84f15711de3791daed78f68715e))
* **connectors:** resume catalog sync with a single v5 reader ([#57389](https://github.com/okou-ai/okou/issues/57389)) ([1d10f8a](https://github.com/okou-ai/okou/commit/1d10f8a9ddf07deb69c465e5bcc23f53bd98f713))


### Refactoring

* remove expired deployment compatibility ([#57422](https://github.com/okou-ai/okou/issues/57422)) ([4a75395](https://github.com/okou-ai/okou/commit/4a75395690131780298aecae33520a853c8a1e44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.67.0
    * @okouai/connectors bumped to 3.33.1
    * @okouai/core bumped to 8.992.0
    * @okouai/db bumped to 3.36.0
    * @okouai/pi-agent-runtime bumped to 1.58.4

## [3.70.2](https://github.com/okou-ai/okou/compare/api-v3.70.1...api-v3.70.2) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.35.2

## [3.70.1](https://github.com/okou-ai/okou/compare/api-v3.70.0...api-v3.70.1) (2026-12-17)


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.1
    * @okouai/core bumped to 8.991.1
    * @okouai/db bumped to 3.35.1
    * @okouai/pi-agent-runtime bumped to 1.58.3

## [3.70.0](https://github.com/okou-ai/okou/compare/api-v3.69.0...api-v3.70.0) (2026-12-17)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* **api:** extend the team reverification window to 60 minutes ([#57374](https://github.com/okou-ai/okou/issues/57374)) ([eebcc4b](https://github.com/okou-ai/okou/commit/eebcc4b7b5b9f09252176f234941d305987675ea))
* support inline chat forms and Codex async questions ([#57375](https://github.com/okou-ai/okou/issues/57375)) ([446062e](https://github.com/okou-ai/okou/commit/446062e5fd806d69d3f023373cf49eb481b25ef2))


### Bug Fixes

* clarify connector permission approval guidance in prompt and cli ([#57337](https://github.com/okou-ai/okou/issues/57337)) ([7075909](https://github.com/okou-ai/okou/commit/7075909598b36d56be9755ad5c005712f3f11f9c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.66.0
    * @okouai/core bumped to 8.991.0
    * @okouai/db bumped to 3.35.0
    * @okouai/pi-agent-runtime bumped to 1.58.2

## [3.69.0](https://github.com/okou-ai/okou/compare/api-v3.68.0...api-v3.69.0) (2026-12-17)


### Features

* **api:** resume gmail verification and send approvals independently ([#57336](https://github.com/okou-ai/okou/issues/57336)) ([9362cc9](https://github.com/okou-ai/okou/commit/9362cc9b721b5a2e2904185aff1a0471b5a74798))
* **desktop:** add antigravity subscription sync in settings ([#57351](https://github.com/okou-ai/okou/issues/57351)) ([ae881b8](https://github.com/okou-ai/okou/commit/ae881b8468a292a949da9f8e36a8fcb24b418ec6))
* **platform:** hand off unavailable gmail attachments to the chat file picker ([#57329](https://github.com/okou-ai/okou/issues/57329)) ([17d9111](https://github.com/okou-ai/okou/commit/17d9111038393d9d0043fcbb83e5e55369fe9de3))


### Bug Fixes

* **api:** prevent generic gmail draft edits from dropping attachments ([#57338](https://github.com/okou-ai/okou/issues/57338)) ([1eb0f44](https://github.com/okou-ai/okou/commit/1eb0f44d8ec133045c071169c6a4e662e2c55546))


### Reverts

* **campaign:** remove campaign api endpoints and okou campaign cli ([#57367](https://github.com/okou-ai/okou/issues/57367)) ([fa53d5a](https://github.com/okou-ai/okou/commit/fa53d5a6ad15c20865b15497161af5b2d3efd36e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.65.0
    * @okouai/core bumped to 8.990.1
    * @okouai/db bumped to 3.34.1
    * @okouai/pi-agent-runtime bumped to 1.58.1

## [3.68.0](https://github.com/okou-ai/okou/compare/api-v3.67.1...api-v3.68.0) (2026-12-17)


### Features

* **api:** restrict workspace agent credentials and background reads ([#57326](https://github.com/okou-ai/okou/issues/57326)) ([c84df7b](https://github.com/okou-ai/okou/commit/c84df7b2e888d48e1c677a717a22d321fbd07157))
* **api:** verify gmail draft links through mcp under remediation ([#57327](https://github.com/okou-ai/okou/issues/57327)) ([6b881a1](https://github.com/okou-ai/okou/commit/6b881a1f0f265e60075367581a680293af5a47d2))
* **campaign:** add campaign api endpoints and okou campaign cli ([#57310](https://github.com/okou-ai/okou/issues/57310)) ([2603e5e](https://github.com/okou-ai/okou/commit/2603e5e073534d1da823179e844ef916a3cdab08))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.64.0
    * @okouai/core bumped to 8.990.0
    * @okouai/db bumped to 3.34.0
    * @okouai/pi-agent-runtime bumped to 1.58.0

## [3.67.1](https://github.com/okou-ai/okou/compare/api-v3.67.0...api-v3.67.1) (2026-12-17)


### Bug Fixes

* **antigravity:** gate native image generation and allow experiment polling ([#57314](https://github.com/okou-ai/okou/issues/57314)) ([c769440](https://github.com/okou-ai/okou/commit/c769440ec479381aac3580e78e5a1a8cd62f5879))
* **api:** skip Antigravity quota summary and back off when loadCodeAssist reports ineligible account ([#57312](https://github.com/okou-ai/okou/issues/57312)) ([e32fa3a](https://github.com/okou-ai/okou/commit/e32fa3aac278b773f8a4f69df49828dd0b1dbee8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.989.0
    * @okouai/db bumped to 3.33.0
    * @okouai/pi-agent-runtime bumped to 1.57.27

## [3.67.0](https://github.com/okou-ai/okou/compare/api-v3.66.1...api-v3.67.0) (2026-12-17)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))


### Bug Fixes

* **api:** load custom oauth adapter when listing run mcp connectors ([#57297](https://github.com/okou-ai/okou/issues/57297)) ([c6dd6d1](https://github.com/okou-ai/okou/commit/c6dd6d17c49c49db8e35dc49659e3e764ed418de))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.63.0
    * @okouai/connectors bumped to 3.33.0
    * @okouai/core bumped to 8.988.1
    * @okouai/db bumped to 3.32.0
    * @okouai/pi-agent-runtime bumped to 1.57.26

## [3.66.1](https://github.com/okou-ai/okou/compare/api-v3.66.0...api-v3.66.1) (2026-12-17)


### Bug Fixes

* **api:** allow codex native image generation through chatgpt firewall ([#57293](https://github.com/okou-ai/okou/issues/57293)) ([5fe4bce](https://github.com/okou-ai/okou/commit/5fe4bce3bf8f1675e150603ad6c15975975b2c42))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.988.0
    * @okouai/db bumped to 3.31.6
    * @okouai/pi-agent-runtime bumped to 1.57.25

## [3.66.0](https://github.com/okou-ai/okou/compare/api-v3.65.5...api-v3.66.0) (2026-12-17)


### Features

* version pro cloud computer limits by stripe price ([#57246](https://github.com/okou-ai/okou/issues/57246)) ([79e6e07](https://github.com/okou-ai/okou/commit/79e6e07dca566fe0741ced8cb3cf82aae319b760))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.62.0
    * @okouai/core bumped to 8.987.1
    * @okouai/db bumped to 3.31.5
    * @okouai/pi-agent-runtime bumped to 1.57.24

## [3.65.5](https://github.com/okou-ai/okou/compare/api-v3.65.4...api-v3.65.5) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.987.0
    * @okouai/db bumped to 3.31.4
    * @okouai/pi-agent-runtime bumped to 1.57.23

## [3.65.4](https://github.com/okou-ai/okou/compare/api-v3.65.3...api-v3.65.4) (2026-12-17)


### Bug Fixes

* **api:** read computer presence per host instead of in the host list ([#57240](https://github.com/okou-ai/okou/issues/57240)) ([c99f7d9](https://github.com/okou-ai/okou/commit/c99f7d9819843ca5fb8a729f7a05958ededfcf68))


### Refactoring

* **dev:** always start the full development stack ([#57268](https://github.com/okou-ai/okou/issues/57268)) ([22966b8](https://github.com/okou-ai/okou/commit/22966b83ad1a4a3cbdd23aeaf25ceb50da76ecb8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.4
    * @okouai/core bumped to 8.986.4
    * @okouai/db bumped to 3.31.3
    * @okouai/pi-agent-runtime bumped to 1.57.22

## [3.65.3](https://github.com/okou-ai/okou/compare/api-v3.65.2...api-v3.65.3) (2026-12-17)


### Bug Fixes

* **api:** drop per-run version discovery from connector catalog prune ([#57250](https://github.com/okou-ai/okou/issues/57250)) ([345b91d](https://github.com/okou-ai/okou/commit/345b91d449c3e184429499c4718e573bbaa79f53))

## [3.65.2](https://github.com/okou-ai/okou/compare/api-v3.65.1...api-v3.65.2) (2026-12-17)


### Bug Fixes

* **api:** align subscription usage requests with shipped clis and add bounded 429 backoff ([#57199](https://github.com/okou-ai/okou/issues/57199)) ([c920835](https://github.com/okou-ai/okou/commit/c92083529ee094456e6f7d93ca4db454bc6690a3))
* apply org overdrafts directly to the grant that pays them off ([#57156](https://github.com/okou-ai/okou/issues/57156)) ([3f9ed3c](https://github.com/okou-ai/okou/commit/3f9ed3c5f07a32a0edf2490e14385b2561cce039))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.3
    * @okouai/core bumped to 8.986.3
    * @okouai/db bumped to 3.31.2
    * @okouai/pi-agent-runtime bumped to 1.57.21

## [3.65.1](https://github.com/okou-ai/okou/compare/api-v3.65.0...api-v3.65.1) (2026-12-17)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.2
    * @okouai/core bumped to 8.986.2
    * @okouai/db bumped to 3.31.1
    * @okouai/pi-agent-runtime bumped to 1.57.20

## [3.65.0](https://github.com/okou-ai/okou/compare/api-v3.64.0...api-v3.65.0) (2026-12-17)


### Features

* gate workspace security controls on team entitlements and highlight team on upgrade ([#57160](https://github.com/okou-ai/okou/issues/57160)) ([6a7506a](https://github.com/okou-ai/okou/commit/6a7506a2496792fcd2515de230cc80e2fec1b489))


### Refactoring

* **subscription-usage:** clean up retired ephemeral-task and feature-switch leftovers ([#57179](https://github.com/okou-ai/okou/issues/57179)) ([ccb11ee](https://github.com/okou-ai/okou/commit/ccb11eeaf235356525f8e2b851a26e48690098fc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.1
    * @okouai/core bumped to 8.986.1
    * @okouai/db bumped to 3.31.0
    * @okouai/pi-agent-runtime bumped to 1.57.19

## [3.64.0](https://github.com/okou-ai/okou/compare/api-v3.63.1...api-v3.64.0) (2026-12-16)


### Features

* release computer access limits and move pi delegation to alpha ([#57159](https://github.com/okou-ai/okou/issues/57159)) ([889e11a](https://github.com/okou-ai/okou/commit/889e11a4e39d7875c05cb65af5643e6290c4dd7f))
* **remote:** update owned computers on request and automate only required upgrades ([#57155](https://github.com/okou-ai/okou/issues/57155)) ([ad3d776](https://github.com/okou-ai/okou/commit/ad3d77677f84009d8ddf94e8c3394b03875dc924))
* show a private memory reflection after finishing for you ([#57163](https://github.com/okou-ai/okou/issues/57163)) ([6fd36da](https://github.com/okou-ai/okou/commit/6fd36dac204a37809f3ccb34f0e53b1912b2da2a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.61.0
    * @okouai/core bumped to 8.986.0
    * @okouai/db bumped to 3.30.0
    * @okouai/pi-agent-runtime bumped to 1.57.18

## [3.63.1](https://github.com/okou-ai/okou/compare/api-v3.63.0...api-v3.63.1) (2026-12-16)


### Refactoring

* remove legacy local development entry points ([#57126](https://github.com/okou-ai/okou/issues/57126)) ([555e71d](https://github.com/okou-ai/okou/commit/555e71dee598801802e72f57b74953a84e41f9cd))
* retire framework session compatibility and contract chat threads ([#57068](https://github.com/okou-ai/okou/issues/57068)) ([252daa7](https://github.com/okou-ai/okou/commit/252daa79035bc141df66a03a7bb932704fd27aeb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.1
    * @okouai/core bumped to 8.985.1
    * @okouai/db bumped to 3.29.2
    * @okouai/pi-agent-runtime bumped to 1.57.17

## [3.63.0](https://github.com/okou-ai/okou/compare/api-v3.62.1...api-v3.63.0) (2026-12-16)


### Features

* graduate composer image controls and align chat activity and pi delegation betas ([#57123](https://github.com/okou-ai/okou/issues/57123)) ([c7cdcf4](https://github.com/okou-ai/okou/commit/c7cdcf46d85acfac3608c264f67c1154b873185d))


### Refactoring

* **runner:** remove sandbox usage probes and ephemeral task runtime ([#57019](https://github.com/okou-ai/okou/issues/57019)) ([f0d8a13](https://github.com/okou-ai/okou/commit/f0d8a13b8266be7dc9bc756a59d0b67435057026))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.60.0
    * @okouai/core bumped to 8.985.0
    * @okouai/db bumped to 3.29.1
    * @okouai/pi-agent-runtime bumped to 1.57.16

## [3.62.1](https://github.com/okou-ai/okou/compare/api-v3.62.0...api-v3.62.1) (2026-12-16)


### Bug Fixes

* **api:** keep admins onboarded with unlimited computer access ([#57130](https://github.com/okou-ai/okou/issues/57130)) ([463c461](https://github.com/okou-ai/okou/commit/463c4612b924796f052a6f903d94ef5d67756e2d))

## [3.62.0](https://github.com/okou-ai/okou/compare/api-v3.61.0...api-v3.62.0) (2026-12-16)


### Features

* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.59.0
    * @okouai/core bumped to 8.984.0
    * @okouai/db bumped to 3.29.0
    * @okouai/pi-agent-runtime bumped to 1.57.15

## [3.61.0](https://github.com/okou-ai/okou/compare/api-v3.60.0...api-v3.61.0) (2026-12-16)


### Features

* let team admins limit computer access duration ([#57059](https://github.com/okou-ai/okou/issues/57059)) ([f24e630](https://github.com/okou-ai/okou/commit/f24e63078d4887d8a0d211f7e6cd7ec554fd54c0))
* run core services in the development container ([#57089](https://github.com/okou-ai/okou/issues/57089)) ([e446e33](https://github.com/okou-ai/okou/commit/e446e33f489ad6b394acc96da0fc61219e118449))


### Bug Fixes

* **api:** accept storage-only Guest completions and emit shared Memory paths ([#57102](https://github.com/okou-ai/okou/issues/57102)) ([cf3fc97](https://github.com/okou-ai/okou/commit/cf3fc97f32c91dd11e4705324a43d8b933c6b88d))
* commit thread events atomically and compact sidebar snapshots incrementally ([#57025](https://github.com/okou-ai/okou/issues/57025)) ([4e8ccd3](https://github.com/okou-ai/okou/commit/4e8ccd37fc06f88a6426b8e94fca391c9e411132))
* **guest-agent:** recover thread history when native continuation starts fresh ([#57106](https://github.com/okou-ai/okou/issues/57106)) ([2731e6c](https://github.com/okou-ai/okou/commit/2731e6c3e6a6db81aa5697c0aec4430f08619f28))
* show connectors and computers visited during the active run ([#57067](https://github.com/okou-ai/okou/issues/57067)) ([7eac140](https://github.com/okou-ai/okou/commit/7eac140a41668d062f38a16e1d02e2a90fb81971))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.58.0
    * @okouai/core bumped to 8.983.0
    * @okouai/db bumped to 3.28.0
    * @okouai/pi-agent-runtime bumped to 1.57.14

## [3.60.0](https://github.com/okou-ai/okou/compare/api-v3.59.1...api-v3.60.0) (2026-12-16)


### Features

* roll out custom connector sharing to all workspaces ([#57069](https://github.com/okou-ai/okou/issues/57069)) ([45fcecb](https://github.com/okou-ai/okou/commit/45fcecb05c1c8885ac43d91bced600a01a290f4b))


### Bug Fixes

* **api:** commit cancelled chat history before releasing queued work ([#57046](https://github.com/okou-ai/okou/issues/57046)) ([2fc81c9](https://github.com/okou-ai/okou/commit/2fc81c973a228ce59b57423f5ae4fe7e9d79351b))


### Performance Improvements

* **api:** index invitation observer lookups by claim and invitation ([#57012](https://github.com/okou-ai/okou/issues/57012)) ([0f994d1](https://github.com/okou-ai/okou/commit/0f994d1783d2c950ad7931565aeab650cfaf8ef7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.57.0
    * @okouai/core bumped to 8.982.0
    * @okouai/db bumped to 3.27.2
    * @okouai/pi-agent-runtime bumped to 1.57.13

## [3.59.1](https://github.com/okou-ai/okou/compare/api-v3.59.0...api-v3.59.1) (2026-12-16)


### Bug Fixes

* share connector account signals per thread and refresh cards from ably ([#57002](https://github.com/okou-ai/okou/issues/57002)) ([e42e180](https://github.com/okou-ai/okou/commit/e42e180879aa772252009d48ecaa603a823d8190))


### Refactoring

* remove chat response feedback feature switch ([#57028](https://github.com/okou-ai/okou/issues/57028)) ([7619b7b](https://github.com/okou-ai/okou/commit/7619b7b7e5e3b318cd1f36c6c57642c84f82a775))
* remove presentationDeliveryActions feature switch ([#57027](https://github.com/okou-ai/okou/issues/57027)) ([92b5b91](https://github.com/okou-ai/okou/commit/92b5b91bf055d1c6044ec39d68134bb1aa92a1e3))
* share member memory and let each agent continue its latest session ([#56988](https://github.com/okou-ai/okou/issues/56988)) ([cd11eb8](https://github.com/okou-ai/okou/commit/cd11eb83e464394dae23d49699a0dcdd5fb03b46))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.56.0
    * @okouai/core bumped to 8.981.0
    * @okouai/db bumped to 3.27.1
    * @okouai/pi-agent-runtime bumped to 1.57.12

## [3.59.0](https://github.com/okou-ai/okou/compare/api-v3.58.2...api-v3.59.0) (2026-12-16)


### Features

* add a themed sidebar guide and an owner-only workflow picker api ([#56989](https://github.com/okou-ai/okou/issues/56989)) ([7fd9f3d](https://github.com/okou-ai/okou/commit/7fd9f3d2806fadf0b7591dac42a11644f943d9a5))
* **api:** prune retired connector catalog versions within a day ([#57005](https://github.com/okou-ai/okou/issues/57005)) ([4eac36e](https://github.com/okou-ai/okou/commit/4eac36e7bc2267cb8ef4f932d66be9a7684fc104))
* show computer versions and let owners update desktop and node remotely ([#56966](https://github.com/okou-ai/okou/issues/56966)) ([b47d563](https://github.com/okou-ai/okou/commit/b47d56344deaba10c628d6d98b5587774a315afa))


### Bug Fixes

* **api:** batch artifact access and preview queries by request ([#56976](https://github.com/okou-ai/okou/issues/56976)) ([32b6774](https://github.com/okou-ai/okou/commit/32b6774e356ccb26edc83f834e06a0f9b29c3c8d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.55.0
    * @okouai/core bumped to 8.980.0
    * @okouai/db bumped to 3.27.0
    * @okouai/pi-agent-runtime bumped to 1.57.11

## [3.58.2](https://github.com/okou-ai/okou/compare/api-v3.58.1...api-v3.58.2) (2026-12-16)


### Bug Fixes

* **api:** scope inline html preview guidance to web and agent runs ([#56985](https://github.com/okou-ai/okou/issues/56985)) ([2bd8deb](https://github.com/okou-ai/okou/commit/2bd8deb491cb88531d195f8db68a50d3008c5ca1))


### Refactoring

* remove auditEvents feature switch ([#56987](https://github.com/okou-ai/okou/issues/56987)) ([d522ad0](https://github.com/okou-ai/okou/commit/d522ad0d9969084d99a23eddd1c66788b94cd789))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.54.0
    * @okouai/core bumped to 8.979.0
    * @okouai/db bumped to 3.26.3
    * @okouai/pi-agent-runtime bumped to 1.57.10

## [3.58.1](https://github.com/okou-ai/okou/compare/api-v3.58.0...api-v3.58.1) (2026-12-16)


### Bug Fixes

* recover unbound stripe workspace customers before provisioning ([#56916](https://github.com/okou-ai/okou/issues/56916)) ([45c8f3b](https://github.com/okou-ai/okou/commit/45c8f3bece023e4d87939b28c1620a3e82e58aff))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.978.1
    * @okouai/db bumped to 3.26.2
    * @okouai/pi-agent-runtime bumped to 1.57.9

## [3.58.0](https://github.com/okou-ai/okou/compare/api-v3.57.0...api-v3.58.0) (2026-12-16)


### Features

* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))


### Refactoring

* simplify running-sandbox subscription usage collection and shared guest probes ([#56900](https://github.com/okou-ai/okou/issues/56900)) ([e11e666](https://github.com/okou-ai/okou/commit/e11e6667c3abab3e3edb925e361557f9cbbd4d26))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.978.0
    * @okouai/db bumped to 3.26.1
    * @okouai/pi-agent-runtime bumped to 1.57.8

## [3.57.0](https://github.com/okou-ai/okou/compare/api-v3.56.0...api-v3.57.0) (2026-12-16)


### Features

* **api:** steer runs on all plans to wrap up as credits run low ([#56905](https://github.com/okou-ai/okou/issues/56905)) ([86e93b7](https://github.com/okou-ai/okou/commit/86e93b75784d7a7b70fc19642e0895515baaea35))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.26.0

## [3.56.0](https://github.com/okou-ai/okou/compare/api-v3.55.0...api-v3.56.0) (2026-12-16)


### Features

* **api:** use current message attachments for multimodal chat titles ([#56902](https://github.com/okou-ai/okou/issues/56902)) ([327b3fe](https://github.com/okou-ai/okou/commit/327b3fe4d6c60a648d341bb63ef5a9836f36664a))
* let members create and share custom connectors ([#56883](https://github.com/okou-ai/okou/issues/56883)) ([6e3d7a4](https://github.com/okou-ai/okou/commit/6e3d7a4fc6629e50444620a95366f9a45bf07377))


### Bug Fixes

* **api:** disable managed paid tools for runs without spendable credits ([#56909](https://github.com/okou-ai/okou/issues/56909)) ([7f2bdeb](https://github.com/okou-ai/okou/commit/7f2bdebfe2bbd9b70782b032abb0533167755877))
* **api:** migrate image orchestration to gpt-6 luna ([#56596](https://github.com/okou-ai/okou/issues/56596)) ([3157c69](https://github.com/okou-ai/okou/commit/3157c6945f6a2d024bee8d09eda3e2609ed7a350))


### Refactoring

* remove whatsapp integration feature switch ([#56903](https://github.com/okou-ai/okou/issues/56903)) ([c4abd57](https://github.com/okou-ai/okou/commit/c4abd5704e48d605308a57971388ade18314bab4))
* rename the live progress switch for all agents ([#56893](https://github.com/okou-ai/okou/issues/56893)) ([2f03766](https://github.com/okou-ai/okou/commit/2f037668b6b78f1b6ec751ee8ad5049beda3254e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.53.0
    * @okouai/core bumped to 8.977.0
    * @okouai/db bumped to 3.25.0
    * @okouai/pi-agent-runtime bumped to 1.57.7

## [3.55.0](https://github.com/okou-ai/okou/compare/api-v3.54.2...api-v3.55.0) (2026-12-16)


### Features

* collect claude code subscription usage in sandbox ([#56803](https://github.com/okou-ai/okou/issues/56803)) ([46b48aa](https://github.com/okou-ai/okou/commit/46b48aa8afe28d209206aa19a5b0ddfc9ff38437))


### Bug Fixes

* **api:** report Slack read transport failures without retrying ([#56855](https://github.com/okou-ai/okou/issues/56855)) ([1911a34](https://github.com/okou-ai/okou/commit/1911a34383e2bcfda8ad297a885da9a4e04387f8))


### Refactoring

* eliminate redundant signal wrappers, forwarding layers, and fix G03 connector card refetch ([#56858](https://github.com/okou-ai/okou/issues/56858)) ([39f4c2f](https://github.com/okou-ai/okou/commit/39f4c2f5feac1eb2d15db1e94ca7c1839ea4f41f))


### Performance Improvements

* **api:** fold agent environment reads into chat input publication ([#56810](https://github.com/okou-ai/okou/issues/56810)) ([3bb533f](https://github.com/okou-ai/okou/commit/3bb533fd36c1384a1d074c195c11232a034fa30c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.52.0
    * @okouai/core bumped to 8.976.0
    * @okouai/db bumped to 3.24.8
    * @okouai/pi-agent-runtime bumped to 1.57.6

## [3.54.2](https://github.com/okou-ai/okou/compare/api-v3.54.1...api-v3.54.2) (2026-12-16)


### Performance Improvements

* **app:** reduce worker startup prefetches from eight to four ([#56842](https://github.com/okou-ai/okou/issues/56842)) ([2283abb](https://github.com/okou-ai/okou/commit/2283abb34ef610a9f0e30ee1809c3b86df9a4bd6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.2
    * @okouai/core bumped to 8.975.2
    * @okouai/db bumped to 3.24.7
    * @okouai/pi-agent-runtime bumped to 1.57.5

## [3.54.1](https://github.com/okou-ai/okou/compare/api-v3.54.0...api-v3.54.1) (2026-12-16)


### Refactoring

* eliminate forwarding adapters and single-caller wrappers across api, platform, cli, and connectors ([#56829](https://github.com/okou-ai/okou/issues/56829)) ([437fa43](https://github.com/okou-ai/okou/commit/437fa43dc14d9d4fc7be9f3bb643615c27a21999))
* retire five released computer and workspace feature switches ([#56825](https://github.com/okou-ai/okou/issues/56825)) ([3277263](https://github.com/okou-ai/okou/commit/3277263857da0384e04aa86f14194eab1a378b2b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.1
    * @okouai/connectors bumped to 3.32.9
    * @okouai/core bumped to 8.975.1
    * @okouai/db bumped to 3.24.6
    * @okouai/pi-agent-runtime bumped to 1.57.4

## [3.54.0](https://github.com/okou-ai/okou/compare/api-v3.53.2...api-v3.54.0) (2026-12-16)


### Features

* move node presence, wakes and signaling to pipe durable objects ([#56820](https://github.com/okou-ai/okou/issues/56820)) ([ad4793b](https://github.com/okou-ai/okou/commit/ad4793b06a1b48fc3092b90fd1b74d81337d6bf7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.51.0
    * @okouai/core bumped to 8.975.0
    * @okouai/db bumped to 3.24.5
    * @okouai/pi-agent-runtime bumped to 1.57.3

## [3.53.2](https://github.com/okou-ai/okou/compare/api-v3.53.1...api-v3.53.2) (2026-12-16)


### Refactoring

* eliminate dead fields, passthrough wrappers, and unused branches ([#56816](https://github.com/okou-ai/okou/issues/56816)) ([85c2562](https://github.com/okou-ai/okou/commit/85c256264e7a3599d74772edf9a6018147a57ffe))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.2
    * @okouai/connectors bumped to 3.32.8
    * @okouai/core bumped to 8.974.2
    * @okouai/db bumped to 3.24.4
    * @okouai/pi-agent-runtime bumped to 1.57.2

## [3.53.1](https://github.com/okou-ai/okou/compare/api-v3.53.0...api-v3.53.1) (2026-12-15)


### Bug Fixes

* keep agent access open and group device permissions by control and network ([#56799](https://github.com/okou-ai/okou/issues/56799)) ([6328047](https://github.com/okou-ai/okou/commit/6328047b6934606e4e21de715fefa8a7b9efd974))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.1
    * @okouai/core bumped to 8.974.1
    * @okouai/db bumped to 3.24.3
    * @okouai/pi-agent-runtime bumped to 1.57.1

## [3.53.0](https://github.com/okou-ai/okou/compare/api-v3.52.0...api-v3.53.0) (2026-12-15)


### Features

* authorize peer sandbox agent pipes with chat-event:write ([#56798](https://github.com/okou-ai/okou/issues/56798)) ([81f42cd](https://github.com/okou-ai/okou/commit/81f42cdb262495f9d6a9a4407d65d900a5ff897a))
* **cli:** support pi delegation and subagent results over svc:agent ([#56795](https://github.com/okou-ai/okou/issues/56795)) ([75984c5](https://github.com/okou-ai/okou/commit/75984c5fcd83257cc0f3d4f7f29d73dd6ca01620))
* release sandbox peer pipes to all users ([#56793](https://github.com/okou-ai/okou/issues/56793)) ([ff1202b](https://github.com/okou-ai/okou/commit/ff1202b74194018fc9efe9b87d26446052fc6b67))
* report live claude code subagents and plans in the thinking popover ([#56773](https://github.com/okou-ai/okou/issues/56773)) ([5d7bb6e](https://github.com/okou-ai/okou/commit/5d7bb6e079cf4734fbad15c15b6bfaa69595a78f))


### Refactoring

* eliminate dead parameters, branches, and unused metadata fields across app and api ([#56812](https://github.com/okou-ai/okou/issues/56812)) ([ea16d2c](https://github.com/okou-ai/okou/commit/ea16d2c95ca88b710cc5b297a72cd83fa02b10c9))
* eliminate redundant queries, action-block fan-out and dead exports ([#56805](https://github.com/okou-ai/okou/issues/56805)) ([0f8983a](https://github.com/okou-ai/okou/commit/0f8983a3c4dbc81f7e8d33d6d87a82879045437c))
* eliminate unused sql returning projections and dead logic across api, app, and packages ([#56814](https://github.com/okou-ai/okou/issues/56814)) ([62a7c3d](https://github.com/okou-ai/okou/commit/62a7c3d8eb34a6d11b061da3fa4b965596738aca))
* remove expired deployment compatibility ([#56813](https://github.com/okou-ai/okou/issues/56813)) ([f850477](https://github.com/okou-ai/okou/commit/f8504777f252b31ad1888667322b02c807f42ddf))


### Performance Improvements

* **api:** lower dispatch gzip threshold to 16 kib and retire chunked preconnection ([#56785](https://github.com/okou-ai/okou/issues/56785)) ([e91a4d3](https://github.com/okou-ai/okou/commit/e91a4d38158f8ca8a5c4b4d32a7430da1bd5cc52))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.50.0
    * @okouai/browser-extension-client bumped to 0.4.6
    * @okouai/connectors bumped to 3.32.7
    * @okouai/core bumped to 8.974.0
    * @okouai/db bumped to 3.24.2
    * @okouai/pi-agent-runtime bumped to 1.57.0

## [3.52.0](https://github.com/okou-ai/okou/compare/api-v3.51.0...api-v3.52.0) (2026-12-15)


### Features

* collect antigravity subscription quota and plan in both sandbox paths ([#56744](https://github.com/okou-ai/okou/issues/56744)) ([ef88132](https://github.com/okou-ai/okou/commit/ef88132b65929bae7287a692543bc8d271123eea))


### Bug Fixes

* **api:** keep final replies below late-confirmed follow-ups in shared threads ([#56758](https://github.com/okou-ai/okou/issues/56758)) ([95eda76](https://github.com/okou-ai/okou/commit/95eda765feb705a1926230c223482d821d138341))


### Refactoring

* **api,platform:** eliminate dead connector timing, account selection, composer, callback, and hosted site logic ([#56749](https://github.com/okou-ai/okou/issues/56749)) ([862c1f3](https://github.com/okou-ai/okou/commit/862c1f3e6095cf0562199fd9d043173a21a76c5c))
* eliminate redundant sql queries, banking polling fanout, and dead code ([#56788](https://github.com/okou-ai/okou/issues/56788)) ([44b8745](https://github.com/okou-ai/okou/commit/44b8745be0e7f417067a623c733daa4a1ccb5e19))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.49.0
    * @okouai/connectors bumped to 3.32.6
    * @okouai/core bumped to 8.973.0
    * @okouai/db bumped to 3.24.1
    * @okouai/pi-agent-runtime bumped to 1.56.0

## [3.51.0](https://github.com/okou-ai/okou/compare/api-v3.50.0...api-v3.51.0) (2026-12-15)


### Features

* **api:** verify staff identity for debug mcp grants ([#56674](https://github.com/okou-ai/okou/issues/56674)) ([e57c7d2](https://github.com/okou-ai/okou/commit/e57c7d236a1f26901fc1da6d24d602f980fdc692))
* forward published loopback ports between active sandbox runs ([#56679](https://github.com/okou-ai/okou/issues/56679)) ([785cae6](https://github.com/okou-ai/okou/commit/785cae6a88dbb9dea4845dd3cce36f4509d1bd42))


### Bug Fixes

* **api:** hide proactive threads and exclude their runs from workspace concurrency ([#56441](https://github.com/okou-ai/okou/issues/56441)) ([23173f2](https://github.com/okou-ai/okou/commit/23173f21b42607c63b8b5c2a64a7adb36e500cca))
* **api:** prepare model-aware image orchestration billing ([#56595](https://github.com/okou-ai/okou/issues/56595)) ([c27abd2](https://github.com/okou-ai/okou/commit/c27abd2ebdbd92e0e4f1047a6fe069cd06c4d859))
* **api:** skip ably chat broadcasts for hidden runs ([#56759](https://github.com/okou-ai/okou/issues/56759)) ([26f92c8](https://github.com/okou-ai/okou/commit/26f92c8e2debabf0ca4ad07f48f826c68f8ffd6d))
* prioritize home reuse during runner drain and dispatch handoff ([#56680](https://github.com/okou-ai/okou/issues/56680)) ([e92f707](https://github.com/okou-ai/okou/commit/e92f707b0f74fbdfc17982293b9d1f42ebf810f3))


### Refactoring

* remove subscription promotion codes feature switch ([#56753](https://github.com/okou-ai/okou/issues/56753)) ([f1d7c01](https://github.com/okou-ai/okou/commit/f1d7c0139613dd55d50e438535a7af2b85ae0a93))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.48.0
    * @okouai/core bumped to 8.972.0
    * @okouai/db bumped to 3.24.0
    * @okouai/pi-agent-runtime bumped to 1.55.34

## [3.50.0](https://github.com/okou-ai/okou/compare/api-v3.49.0...api-v3.50.0) (2026-12-15)


### Features

* collect codex quota and plan in the running sandbox ([#56281](https://github.com/okou-ai/okou/issues/56281)) ([0c7d3c7](https://github.com/okou-ai/okou/commit/0c7d3c78bb08cfa6ae9509993aa8cca7848d85d6))


### Bug Fixes

* **api:** handle built-in account deletion during chat connector selection ([#56620](https://github.com/okou-ai/okou/issues/56620)) ([08f2ab1](https://github.com/okou-ai/okou/commit/08f2ab1ac1669eeb063e079f5d6f94a585baa910))
* **cli:** require next steps for web chat device and connector approvals ([#56677](https://github.com/okou-ai/okou/issues/56677)) ([416b8c3](https://github.com/okou-ai/okou/commit/416b8c3dd673898e8f66168508b20fb73cdb924f))
* remove ably history polling from webrtc tunnel setup ([#56647](https://github.com/okou-ai/okou/issues/56647)) ([232006e](https://github.com/okou-ai/okou/commit/232006e1392e60dc92f778fc45d01fa87711b18f))


### Refactoring

* **api:** simplify wallet, model, clerk, service and route logic ([#56622](https://github.com/okou-ai/okou/issues/56622)) ([0757ee1](https://github.com/okou-ai/okou/commit/0757ee1a796cca4affa78150f71ac46275023b6e))
* **platform:** reuse active chat indicators on the computers page ([#56644](https://github.com/okou-ai/okou/issues/56644)) ([4cedf24](https://github.com/okou-ai/okou/commit/4cedf24291082934abb1aa550fb7d15c8136c1bd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.47.0
    * @okouai/core bumped to 8.971.0
    * @okouai/db bumped to 3.23.1
    * @okouai/pi-agent-runtime bumped to 1.55.33

## [3.49.0](https://github.com/okou-ai/okou/compare/api-v3.48.0...api-v3.49.0) (2026-12-15)


### Features

* reverify sensitive grants and audit web terminal and desktop access ([#56554](https://github.com/okou-ai/okou/issues/56554)) ([1d86393](https://github.com/okou-ai/okou/commit/1d863930f12a16bac46893eb9fde3fc80c307529))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.46.0
    * @okouai/core bumped to 8.970.0
    * @okouai/db bumped to 3.23.0
    * @okouai/pi-agent-runtime bumped to 1.55.32

## [3.48.0](https://github.com/okou-ai/okou/compare/api-v3.47.0...api-v3.48.0) (2026-12-15)


### Features

* limit audit history to three recent events outside team plans ([#56569](https://github.com/okou-ai/okou/issues/56569)) ([cd24ee1](https://github.com/okou-ai/okou/commit/cd24ee123087bb67d26b098b1077eff1007a269b))
* replace novnc with paired remote desktop video streaming ([#56568](https://github.com/okou-ai/okou/issues/56568)) ([7d1bf44](https://github.com/okou-ai/okou/commit/7d1bf445310c04f3c7b948b705977f872e484c4c))


### Refactoring

* **api:** consolidate chat event and run lifecycle pipelines ([#56564](https://github.com/okou-ai/okou/issues/56564)) ([8378eba](https://github.com/okou-ai/okou/commit/8378eba09d3cde9ab2210b12654a40c5bbdcadfe))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.45.0
    * @okouai/core bumped to 8.969.0
    * @okouai/db bumped to 3.22.7
    * @okouai/pi-agent-runtime bumped to 1.55.31

## [3.47.0](https://github.com/okou-ai/okou/compare/api-v3.46.0...api-v3.47.0) (2026-12-15)


### Features

* **app:** show direct and relay connections in computer network details ([#56552](https://github.com/okou-ai/okou/issues/56552)) ([1d67337](https://github.com/okou-ai/okou/commit/1d67337ff0a4accc9399ead1941251cc687380ab))
* bound appended prompts and expose run context on demand ([#56440](https://github.com/okou-ai/okou/issues/56440)) ([a237411](https://github.com/okou-ai/okou/commit/a237411e5e0071ab2ed3fd6aed53cf63d153b10a))


### Bug Fixes

* **mail:** stream draft reviews by batch id ([#56442](https://github.com/okou-ai/okou/issues/56442)) ([4b2b29e](https://github.com/okou-ai/okou/commit/4b2b29ec44d4d5d6a10f97b8142f506b4ed5f230))


### Refactoring

* **api:** deduplicate browser cdp, action, and contract runtime ([#56443](https://github.com/okou-ai/okou/issues/56443)) ([be8a979](https://github.com/okou-ai/okou/commit/be8a979314cb81f70476506d86ed0c37dc9d560f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.44.0
    * @okouai/core bumped to 8.968.0
    * @okouai/db bumped to 3.22.6
    * @okouai/pi-agent-runtime bumped to 1.55.30

## [3.46.0](https://github.com/okou-ai/okou/compare/api-v3.45.3...api-v3.46.0) (2026-12-15)


### Features

* **app:** render static html previews in chat replies under the markdown switch ([#56327](https://github.com/okou-ai/okou/issues/56327)) ([d77f705](https://github.com/okou-ai/okou/commit/d77f70565a82c7131786d9a3b38391cbf34863b0))


### Bug Fixes

* **api:** show inherited coupon names in plan change previews ([#56435](https://github.com/okou-ai/okou/issues/56435)) ([ffaaf12](https://github.com/okou-ai/okou/commit/ffaaf128f04246692bbb36729987ed8e55f29f5f))
* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.1
    * @okouai/core bumped to 8.967.0
    * @okouai/db bumped to 3.22.5
    * @okouai/pi-agent-runtime bumped to 1.55.29

## [3.45.3](https://github.com/okou-ai/okou/compare/api-v3.45.2...api-v3.45.3) (2026-12-15)


### Refactoring

* **api:** deduplicate multi-channel integration runtime logic ([#56413](https://github.com/okou-ai/okou/issues/56413)) ([d40d4b5](https://github.com/okou-ai/okou/commit/d40d4b55c46b1432c6ab7d253f05b24eb4dc97d1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.966.0
    * @okouai/db bumped to 3.22.4
    * @okouai/pi-agent-runtime bumped to 1.55.28

## [3.45.2](https://github.com/okou-ai/okou/compare/api-v3.45.1...api-v3.45.2) (2026-12-15)


### Refactoring

* **api:** consolidate workflow automation and external trigger pipelines ([#56407](https://github.com/okou-ai/okou/issues/56407)) ([e61f13f](https://github.com/okou-ai/okou/commit/e61f13f9552dc60a352b4086e9fd9aad3657cde5))
* **api:** deduplicate artifact delivery, sharing, hosting, and drive sync ([#56408](https://github.com/okou-ai/okou/issues/56408)) ([47f2d98](https://github.com/okou-ai/okou/commit/47f2d9827e59fe0f236de4a08637f36d7ad55727))
* **api:** deduplicate billing, Stripe entitlement, and usage-pack lifecycle logic ([#56402](https://github.com/okou-ai/okou/issues/56402)) ([2067e65](https://github.com/okou-ai/okou/commit/2067e65dda92d707cd55185292733f0b46ff0916))
* **api:** deduplicate channel ingress, oauth, and client orchestration ([#56403](https://github.com/okou-ai/okou/issues/56403)) ([3611537](https://github.com/okou-ai/okou/commit/3611537f0bfb6868ee434c34f8f4ad4bca009d24))
* **api:** unify connector firewall auth and account publication ([#56406](https://github.com/okou-ai/okou/issues/56406)) ([e218606](https://github.com/okou-ai/okou/commit/e2186061fe2bf495e098492885cd513b5ea63e14))
* remove expired deployment compatibility ([#56405](https://github.com/okou-ai/okou/issues/56405)) ([e89de76](https://github.com/okou-ai/okou/commit/e89de7640759aaa9e10f1d52e5d0b6ec8688ec07))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.43.0
    * @okouai/core bumped to 8.965.2
    * @okouai/db bumped to 3.22.3
    * @okouai/pi-agent-runtime bumped to 1.55.27

## [3.45.1](https://github.com/okou-ai/okou/compare/api-v3.45.0...api-v3.45.1) (2026-12-14)


### Bug Fixes

* serve mac desktop downloads from the okou cdn ([#56373](https://github.com/okou-ai/okou/issues/56373)) ([24eb192](https://github.com/okou-ai/okou/commit/24eb192fbfe2b22a83810c736f18605d300d53c3))


### Refactoring

* **api:** unify integration ingress, billing, and template workflows ([#56347](https://github.com/okou-ai/okou/issues/56347)) ([e5182f4](https://github.com/okou-ai/okou/commit/e5182f411b49eef88be28e1930e69a93f8ad7add))


### Performance Improvements

* speed up resource cold starts with realtime signaling and trickle ice ([#56360](https://github.com/okou-ai/okou/issues/56360)) ([24b9d13](https://github.com/okou-ai/okou/commit/24b9d132d5475258c36676377a9215ee0108bc9b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.1
    * @okouai/core bumped to 8.965.1
    * @okouai/db bumped to 3.22.2
    * @okouai/pi-agent-runtime bumped to 1.55.26

## [3.45.0](https://github.com/okou-ai/okou/compare/api-v3.44.0...api-v3.45.0) (2026-12-14)


### Features

* bring active tasks and shared devices together behind the computers beta ([#56349](https://github.com/okou-ai/okou/issues/56349)) ([9fda1d3](https://github.com/okou-ai/okou/commit/9fda1d33c5f3765d739eb0f35998324187cd3c2f))
* use native remote desktop for owners and shared users without vnc fallback ([#56352](https://github.com/okou-ai/okou/issues/56352)) ([448cf03](https://github.com/okou-ai/okou/commit/448cf034a644116b449869c4ea0074b4369cc76a))


### Refactoring

* move run instructions into decision-specific cli help ([#56356](https://github.com/okou-ai/okou/issues/56356)) ([6eba6ef](https://github.com/okou-ai/okou/commit/6eba6ef9361ade8b8082a936d7da6cc8bb5b5487))


### Performance Improvements

* **api:** skip catalog probes for verified snapshot misses ([#56354](https://github.com/okou-ai/okou/issues/56354)) ([7bb5d8f](https://github.com/okou-ai/okou/commit/7bb5d8f1c19bfdc0340cbe51382781686280d4ec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.42.0
    * @okouai/core bumped to 8.965.0
    * @okouai/db bumped to 3.22.1
    * @okouai/pi-agent-runtime bumped to 1.55.25

## [3.44.0](https://github.com/okou-ai/okou/compare/api-v3.43.0...api-v3.44.0) (2026-12-14)


### Features

* add the culture stickerbomb website template to the picker ([#56237](https://github.com/okou-ai/okou/issues/56237)) ([6281c32](https://github.com/okou-ai/okou/commit/6281c3267425b886debcdcde1fc8c8aedc32ed18))
* show stripe discounts and accept promotion codes for plans and cloud computers ([#56320](https://github.com/okou-ai/okou/issues/56320)) ([c6f7070](https://github.com/okou-ai/okou/commit/c6f7070610f7e701e1017056369c6d61723f6335))


### Bug Fixes

* **api:** acknowledge failed gmail pushes without requesting redelivery ([#56336](https://github.com/okou-ai/okou/issues/56336)) ([92e6902](https://github.com/okou-ai/okou/commit/92e6902fa1371491180393a7dfb4e33a621c067e))
* **api:** estimate image credits by model and calibrate the per-run base ([#56341](https://github.com/okou-ai/okou/issues/56341)) ([9e11165](https://github.com/okou-ai/okou/commit/9e11165d5d4153552ad5af2f22bfe5e2c96aaca8))
* **api:** restore run estimates for resumed artifact requests ([#56333](https://github.com/okou-ai/okou/issues/56333)) ([f906ebb](https://github.com/okou-ai/okou/commit/f906ebb89bd8d124b43582100b30d8b778f75616))


### Refactoring

* **api:** unify connector OAuth callbacks, auth sessions, and SQL credential publication ([#56328](https://github.com/okou-ai/okou/issues/56328)) ([c1e01f6](https://github.com/okou-ai/okou/commit/c1e01f611a359c4b8fe09e6831256107baed5116))


### Performance Improvements

* **api:** sign content bundle urls without an sdk seed request ([#56285](https://github.com/okou-ai/okou/issues/56285)) ([f44e4ff](https://github.com/okou-ai/okou/commit/f44e4ff45e4a0fadd5bb1919bbeea6f6d8ce48dd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.41.0
    * @okouai/core bumped to 8.964.0
    * @okouai/db bumped to 3.22.0
    * @okouai/pi-agent-runtime bumped to 1.55.24

## [3.43.0](https://github.com/okou-ai/okou/compare/api-v3.42.1...api-v3.43.0) (2026-12-14)


### Features

* **billing:** price team from stripe and preserve existing subscription fees ([#56314](https://github.com/okou-ai/okou/issues/56314)) ([1e59f6d](https://github.com/okou-ai/okou/commit/1e59f6d989d50d45f4950d847efcb4f6d138700e))
* parse and display claude model-scoped weekly subscription usage ([#56286](https://github.com/okou-ai/okou/issues/56286)) ([3101410](https://github.com/okou-ai/okou/commit/31014100a8e8974885de46bb94495c190e2034de))
* stream native mac and linux desktops over paired node sessions ([#56283](https://github.com/okou-ai/okou/issues/56283)) ([1ac527c](https://github.com/okou-ai/okou/commit/1ac527c7961a08ca243c030cf1a30800d9ecc47e))


### Bug Fixes

* **billing:** settle same-tier grant checkouts before the stripe webhook arrives ([#56312](https://github.com/okou-ai/okou/issues/56312)) ([10876ce](https://github.com/okou-ai/okou/commit/10876ce2363682c71d6fd37ea6306a16160d4b6c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.40.0
    * @okouai/core bumped to 8.963.0
    * @okouai/db bumped to 3.21.2
    * @okouai/pi-agent-runtime bumped to 1.55.23

## [3.42.1](https://github.com/okou-ai/okou/compare/api-v3.42.0...api-v3.42.1) (2026-12-14)


### Refactoring

* **api:** use task and attribution names for scheduled work and billing ([#56276](https://github.com/okou-ai/okou/issues/56276)) ([09342f2](https://github.com/okou-ai/okou/commit/09342f2d43f4732686697ee11bab331b2dacb459))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.39.0
    * @okouai/core bumped to 8.962.1
    * @okouai/db bumped to 3.21.1
    * @okouai/pi-agent-runtime bumped to 1.55.22

## [3.42.0](https://github.com/okou-ai/okou/compare/api-v3.41.0...api-v3.42.0) (2026-12-14)


### Features

* show workflow recap cards in chat and workflow details ([#56200](https://github.com/okou-ai/okou/issues/56200)) ([8ff091b](https://github.com/okou-ai/okou/commit/8ff091bc2a193344b141b06f4c6f679ea6aec8b5))


### Refactoring

* **api:** name daily check-ins and get started events by product behavior ([#56242](https://github.com/okou-ai/okou/issues/56242)) ([875ae60](https://github.com/okou-ai/okou/commit/875ae60112d02acc550a15e9b859d837076ce4ec))
* **api:** scope scheduled maintenance to get started tasks ([#56243](https://github.com/okou-ai/okou/issues/56243)) ([bdb2222](https://github.com/okou-ai/okou/commit/bdb22221e894932e8a6c99984099f310dfe19e83))
* retire the node tunnel loopback transport ([#56235](https://github.com/okou-ai/okou/issues/56235)) ([a5b4b3f](https://github.com/okou-ai/okou/commit/a5b4b3f1e7af106a7b1d621c974162d1187d1e99))


### Performance Improvements

* **api:** warm the predecessor runner origin during chat publication ([#56265](https://github.com/okou-ai/okou/issues/56265)) ([59ed44b](https://github.com/okou-ai/okou/commit/59ed44be305a01b0e9772b01d96fb249490fc436))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.38.0
    * @okouai/core bumped to 8.962.0
    * @okouai/db bumped to 3.21.0
    * @okouai/pi-agent-runtime bumped to 1.55.21

## [3.41.0](https://github.com/okou-ai/okou/compare/api-v3.40.1...api-v3.41.0) (2026-12-14)


### Features

* **api:** calibrate future run estimates from settled usage ([#56202](https://github.com/okou-ai/okou/issues/56202)) ([9bae237](https://github.com/okou-ai/okou/commit/9bae237279ff5f36361a6229e8a52fdeef653734))


### Refactoring

* **api:** simplify usage pack subscription and change services ([#56238](https://github.com/okou-ai/okou/issues/56238)) ([aee586b](https://github.com/okou-ai/okou/commit/aee586b00157b0ef16c8c8868ea53c8b1765131d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.37.0
    * @okouai/core bumped to 8.961.0
    * @okouai/db bumped to 3.20.0
    * @okouai/pi-agent-runtime bumped to 1.55.20

## [3.40.1](https://github.com/okou-ai/okou/compare/api-v3.40.0...api-v3.40.1) (2026-12-14)


### Refactoring

* **api:** read task limits from the reward catalog ([#56186](https://github.com/okou-ai/okou/issues/56186)) ([f500e6d](https://github.com/okou-ai/okou/commit/f500e6d3d2591a4f28646ba1e009453f20c3a094))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.960.0
    * @okouai/db bumped to 3.19.1
    * @okouai/pi-agent-runtime bumped to 1.55.19

## [3.40.0](https://github.com/okou-ai/okou/compare/api-v3.39.0...api-v3.40.0) (2026-12-14)


### Features

* simplify activity history and group permission grants by request ([#56201](https://github.com/okou-ai/okou/issues/56201)) ([8acc391](https://github.com/okou-ai/okou/commit/8acc391b685816c90edb8e066f0f175351ac7cc1))


### Bug Fixes

* **api:** extend antigravity 403 usage backoff to 60 minutes ([#56195](https://github.com/okou-ai/okou/issues/56195)) ([9ac9603](https://github.com/okou-ai/okou/commit/9ac96037a105eb4fa9f2f56a3b13cfa35902b934))
* **browser:** retain live session on revalidation and simplify frame diagnostics ([#56174](https://github.com/okou-ai/okou/issues/56174)) ([46b85c4](https://github.com/okou-ai/okou/commit/46b85c48a5f39de4ae53bc79aedd3574e5328395))


### Refactoring

* **api:** simplify mail and workflow automation services ([#56210](https://github.com/okou-ai/okou/issues/56210)) ([839ce0d](https://github.com/okou-ai/okou/commit/839ce0d30ee1fe8782f1bee702f9dca3049ac53c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.36.0
    * @okouai/core bumped to 8.959.1
    * @okouai/db bumped to 3.19.0
    * @okouai/pi-agent-runtime bumped to 1.55.18

## [3.39.0](https://github.com/okou-ai/okou/compare/api-v3.38.1...api-v3.39.0) (2026-12-14)


### Features

* **app:** show an estimated duration while an okou auto artifact run works ([#55714](https://github.com/okou-ai/okou/issues/55714)) ([372239c](https://github.com/okou-ai/okou/commit/372239cdaaa877b52b08f787cae5f532bc501483))
* batch mac access changes while enforcing individual service grants ([#56187](https://github.com/okou-ai/okou/issues/56187)) ([20081dc](https://github.com/okou-ai/okou/commit/20081dcd4b965dadbd0cfeb4237125c000637617))


### Bug Fixes

* **api:** recover early-invalidated codex tokens and back off 401 reads ([#56173](https://github.com/okou-ai/okou/issues/56173)) ([b4ab208](https://github.com/okou-ai/okou/commit/b4ab208d5d6fd26745428d6d16801bd8a4f46886))
* separate shared device web access from agent permissions ([#56184](https://github.com/okou-ai/okou/issues/56184)) ([593e68e](https://github.com/okou-ai/okou/commit/593e68e3dbe47f6705cbb4c5cdbfc18346cb275e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.35.0
    * @okouai/core bumped to 8.959.0
    * @okouai/db bumped to 3.18.0
    * @okouai/pi-agent-runtime bumped to 1.55.17

## [3.38.1](https://github.com/okou-ai/okou/compare/api-v3.38.0...api-v3.38.1) (2026-12-14)


### Bug Fixes

* restore external artifact email invitations ([#56176](https://github.com/okou-ai/okou/issues/56176)) ([415a00e](https://github.com/okou-ai/okou/commit/415a00e3e237f3305e39f127cfca5b070e79b2a1))
* show custom connector icons on oauth completion ([#55711](https://github.com/okou-ai/okou/issues/55711)) ([d195d98](https://github.com/okou-ai/okou/commit/d195d9816d30f736da0256e6c439906cc966e2a2))


### Refactoring

* **api:** retire legacy file selection capability ([#56172](https://github.com/okou-ai/okou/issues/56172)) ([50dcf76](https://github.com/okou-ai/okou/commit/50dcf761114d82eaf29d77810571686577a810c3)) [#55680](https://github.com/okou-ai/okou/issues/55680)
* **api:** stop writing legacy workflow reward jobs ([#55721](https://github.com/okou-ai/okou/issues/55721)) ([b38b1a2](https://github.com/okou-ai/okou/commit/b38b1a229539e43e930e4beae18276887cd79cb9))
* remove composer image model picker feature switch ([#56178](https://github.com/okou-ai/okou/issues/56178)) ([172ac45](https://github.com/okou-ai/okou/commit/172ac459bc259e5c4546952983c233860b9054cf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.1
    * @okouai/connectors bumped to 3.32.5
    * @okouai/core bumped to 8.958.1
    * @okouai/db bumped to 3.17.5
    * @okouai/pi-agent-runtime bumped to 1.55.16

## [3.38.0](https://github.com/okou-ai/okou/compare/api-v3.37.2...api-v3.38.0) (2026-12-14)


### Features

* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))


### Refactoring

* **api:** retire task migration tools and prepare native workflow readers ([#55720](https://github.com/okou-ai/okou/issues/55720)) ([11590d9](https://github.com/okou-ai/okou/commit/11590d9419b7ed3dcbe51eed542d6d86b48f5a57))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.34.0
    * @okouai/core bumped to 8.958.0
    * @okouai/db bumped to 3.17.4
    * @okouai/pi-agent-runtime bumped to 1.55.15

## [3.37.2](https://github.com/okou-ai/okou/compare/api-v3.37.1...api-v3.37.2) (2026-12-14)


### Bug Fixes

* **api:** restore one-hour computer approvals for installed ios clients ([#56148](https://github.com/okou-ai/okou/issues/56148)) ([e3a0eff](https://github.com/okou-ai/okou/commit/e3a0eff90fdda571a756eb80f4ecc669a42736b2))


### Refactoring

* **api:** unify message selection for live and archived shares ([#56129](https://github.com/okou-ai/okou/issues/56129)) ([7e687dd](https://github.com/okou-ai/okou/commit/7e687dd5f499f17f760a20195c4cda6a277467c7))
* remove the node webrtc feature switch ([#56147](https://github.com/okou-ai/okou/issues/56147)) ([fde1216](https://github.com/okou-ai/okou/commit/fde1216a2b93f4b3d1233e82f760ed07a4ab1679))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.957.2
    * @okouai/db bumped to 3.17.3
    * @okouai/pi-agent-runtime bumped to 1.55.14

## [3.37.1](https://github.com/okou-ai/okou/compare/api-v3.37.0...api-v3.37.1) (2026-12-13)


### Refactoring

* **api:** unify channel delivery callbacks, Feishu client context, and connector default projection ([#56128](https://github.com/okou-ai/okou/issues/56128)) ([db48dff](https://github.com/okou-ai/okou/commit/db48dff3622c329bcaf8e4950b339b180e0fdfe8))
* make 17 chat, model and remote features permanent ([#56097](https://github.com/okou-ai/okou/issues/56097)) ([759a6a7](https://github.com/okou-ai/okou/commit/759a6a74f5960e8663214832346cce9d9b83b458))
* remove expired deployment compatibility ([#56146](https://github.com/okou-ai/okou/issues/56146)) ([d05d19f](https://github.com/okou-ai/okou/commit/d05d19f420b854cef3db8d0b7f3bef2b66f84bb0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.1
    * @okouai/core bumped to 8.957.1
    * @okouai/db bumped to 3.17.2
    * @okouai/pi-agent-runtime bumped to 1.55.13

## [3.37.0](https://github.com/okou-ai/okou/compare/api-v3.36.0...api-v3.37.0) (2026-12-13)


### Features

* add shared web terminals and direct node tunnels ([#56095](https://github.com/okou-ai/okou/issues/56095)) ([db12e6e](https://github.com/okou-ai/okou/commit/db12e6e25526725623acc09a1d9fed33a8e7960d))
* **cli:** show remote host status, latency and sharing details ([#56102](https://github.com/okou-ai/okou/issues/56102)) ([fbcf2bb](https://github.com/okou-ai/okou/commit/fbcf2bb53b06dfd44f0a04ede12f155ff5ed24d0))
* delegate revocable service-scoped node pipes and enable webrtc in beta ([#56085](https://github.com/okou-ai/okou/issues/56085)) ([26cf15b](https://github.com/okou-ai/okou/commit/26cf15bf054c2ea904d8734c84633cf69b219382))
* unify agent access on mac desktop across chats and device settings ([#56098](https://github.com/okou-ai/okou/issues/56098)) ([228e2fa](https://github.com/okou-ai/okou/commit/228e2fa8e485ec794a726713b30bea7d373abb33))


### Refactoring

* **api:** simplify workflow event activation and delivery ([#56101](https://github.com/okou-ai/okou/issues/56101)) ([2cab51c](https://github.com/okou-ai/okou/commit/2cab51c923ee83fe3de26892ab6ae4b00f5ccc3f))
* **api:** streamline workflow sharing, copying and connector account updates ([#56111](https://github.com/okou-ai/okou/issues/56111)) ([ce8f7cf](https://github.com/okou-ai/okou/commit/ce8f7cf4967680875b58a30377b6d66330aacb5f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.33.0
    * @okouai/core bumped to 8.957.0
    * @okouai/db bumped to 3.17.1
    * @okouai/pi-agent-runtime bumped to 1.55.12

## [3.36.0](https://github.com/okou-ai/okou/compare/api-v3.35.0...api-v3.36.0) (2026-12-13)


### Features

* separate owner tunnels from agent grants and stream node resources ([#56069](https://github.com/okou-ai/okou/issues/56069)) ([e6f5e05](https://github.com/okou-ai/okou/commit/e6f5e05318c30c060e8d73069726f1e6b0fd10b0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.32.0
    * @okouai/core bumped to 8.956.0
    * @okouai/db bumped to 3.17.0
    * @okouai/pi-agent-runtime bumped to 1.55.11

## [3.35.0](https://github.com/okou-ai/okou/compare/api-v3.34.0...api-v3.35.0) (2026-12-13)


### Features

* **api:** coordinate subscription usage refreshes per account ([#55815](https://github.com/okou-ai/okou/issues/55815)) ([442801a](https://github.com/okou-ai/okou/commit/442801a9d3979ecff41cca7eb6ef509fb358694f))
* race direct webrtc node tunnels with pipe fallback ([#56059](https://github.com/okou-ai/okou/issues/56059)) ([fc92397](https://github.com/okou-ai/okou/commit/fc92397e6083c8d6df2def2ad299cdeb46b6d9e6))
* share remote nodes with scoped relay access and run-owned sandbox nodes ([#56055](https://github.com/okou-ai/okou/issues/56055)) ([ba2669a](https://github.com/okou-ai/okou/commit/ba2669a9b1089778fa76cb57c244370e584d07f2))


### Bug Fixes

* **android:** align built-in tool settings with web ([#56024](https://github.com/okou-ai/okou/issues/56024)) ([c06a789](https://github.com/okou-ai/okou/commit/c06a789eec889c71662313acc66f44dead371e80))
* **api:** require official runner auth on all runner endpoints ([#56053](https://github.com/okou-ai/okou/issues/56053)) ([e73e59b](https://github.com/okou-ai/okou/commit/e73e59b08b757a8cbf9ca8587f30a28ff118813f))


### Refactoring

* **api:** retire legacy chat connector access compatibility ([#56027](https://github.com/okou-ai/okou/issues/56027)) ([1719958](https://github.com/okou-ai/okou/commit/1719958719f6ff1d9da821c8f70b943ad9249a7b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.31.0
    * @okouai/core bumped to 8.955.0
    * @okouai/db bumped to 3.16.0
    * @okouai/pi-agent-runtime bumped to 1.55.10

## [3.34.0](https://github.com/okou-ai/okou/compare/api-v3.33.1...api-v3.34.0) (2026-12-13)


### Features

* manage remote computer permissions by service ([#56022](https://github.com/okou-ai/okou/issues/56022)) ([1b07bbd](https://github.com/okou-ai/okou/commit/1b07bbd92f4b16eb43c36ce31899e169fedcab6e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.30.0
    * @okouai/core bumped to 8.954.0
    * @okouai/db bumped to 3.15.0
    * @okouai/pi-agent-runtime bumped to 1.55.9

## [3.33.1](https://github.com/okou-ai/okou/compare/api-v3.33.0...api-v3.33.1) (2026-12-13)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.29.0
    * @okouai/core bumped to 8.953.1
    * @okouai/db bumped to 3.14.2
    * @okouai/pi-agent-runtime bumped to 1.55.8

## [3.33.0](https://github.com/okou-ai/okou/compare/api-v3.32.0...api-v3.33.0) (2026-12-13)


### Features

* report and display ably latency for remote computers ([#56009](https://github.com/okou-ai/okou/issues/56009)) ([fa90631](https://github.com/okou-ai/okou/commit/fa906317da0b2c1695bbc3355e44946b5fbc917b))


### Bug Fixes

* **api:** return 400 for invalid claude code authorization grants ([#56010](https://github.com/okou-ai/okou/issues/56010)) ([1e16fbc](https://github.com/okou-ai/okou/commit/1e16fbca98148d9aa1e443f094af810d9a6316aa))


### Performance Improvements

* **api:** warm the run connector catalog after the first successful vercel response ([#56004](https://github.com/okou-ai/okou/issues/56004)) ([a49d19e](https://github.com/okou-ai/okou/commit/a49d19ef9eaac112110fc7f4d04f0de44207cac3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.28.0
    * @okouai/core bumped to 8.953.0
    * @okouai/db bumped to 3.14.1
    * @okouai/pi-agent-runtime bumped to 1.55.7

## [3.32.0](https://github.com/okou-ai/okou/compare/api-v3.31.2...api-v3.32.0) (2026-12-13)


### Features

* unify desktop and standalone device hosts under okou-node ([#56002](https://github.com/okou-ai/okou/issues/56002)) ([4573129](https://github.com/okou-ai/okou/commit/457312952c85becc4e02f0fba18c29a4ca71ce48))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.27.0
    * @okouai/core bumped to 8.952.0
    * @okouai/db bumped to 3.14.0
    * @okouai/pi-agent-runtime bumped to 1.55.6

## [3.31.2](https://github.com/okou-ai/okou/compare/api-v3.31.1...api-v3.31.2) (2026-12-13)


### Refactoring

* **api:** share model provider sign-in sessions ([#55999](https://github.com/okou-ai/okou/issues/55999)) ([4716a82](https://github.com/okou-ai/okou/commit/4716a821fe54dfbf326b7659c90187390c2b7d86))
* retire remote-devices feature switch and legacy remote auth ([#55976](https://github.com/okou-ai/okou/issues/55976)) ([bab3b29](https://github.com/okou-ai/okou/commit/bab3b293041e5f39b81201c343b428d9593a3045))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.3
    * @okouai/core bumped to 8.951.2
    * @okouai/db bumped to 3.13.3
    * @okouai/pi-agent-runtime bumped to 1.55.5

## [3.31.1](https://github.com/okou-ai/okou/compare/api-v3.31.0...api-v3.31.1) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.2
    * @okouai/connectors bumped to 3.32.4
    * @okouai/core bumped to 8.951.1
    * @okouai/db bumped to 3.13.2
    * @okouai/pi-agent-runtime bumped to 1.55.4

## [3.31.0](https://github.com/okou-ai/okou/compare/api-v3.30.0...api-v3.31.0) (2026-12-13)


### Features

* **core:** roll out browser remote desktop, codex ultrafast and live agent context to beta ([#55968](https://github.com/okou-ai/okou/issues/55968)) ([71d5a34](https://github.com/okou-ai/okou/commit/71d5a34ccd80e5c79f923a3e3e6e386884cb87fe))


### Bug Fixes

* **api:** read full unicode code points after url punctuation ([#55959](https://github.com/okou-ai/okou/issues/55959)) ([afb7efb](https://github.com/okou-ai/okou/commit/afb7efbf30a81bfc4ed66e7335a950e228ba9a4e))
* **api:** trim injected prompts and fix stale agent guidance ([#55981](https://github.com/okou-ai/okou/issues/55981)) ([5bc1fb2](https://github.com/okou-ai/okou/commit/5bc1fb204a2af84ea686ab4eb3a7de4052ebf5f8))


### Performance Improvements

* **api:** defer chat prefetch when publication lacks idle connections ([#55931](https://github.com/okou-ai/okou/issues/55931)) ([1df1123](https://github.com/okou-ai/okou/commit/1df112382d10f995e7522aec20e6b30c33f256c3)) [#55176](https://github.com/okou-ai/okou/issues/55176)
* group workflow history in the get started query ([#55966](https://github.com/okou-ai/okou/issues/55966)) ([c944bc3](https://github.com/okou-ai/okou/commit/c944bc30e011a5d7e3766342daf5a74571c9802f))
* load get started details only when the menu opens ([#55957](https://github.com/okou-ai/okou/issues/55957)) ([82e8360](https://github.com/okou-ai/okou/commit/82e8360f9aab327a67170672ddc366ce6cb764dd))


### Reverts

* restore app translation selectors and explicit api route policies ([#55964](https://github.com/okou-ai/okou/issues/55964)) ([219a686](https://github.com/okou-ai/okou/commit/219a686b9813f5c68de20ad110678ed034fdf9bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.1
    * @okouai/core bumped to 8.951.0
    * @okouai/db bumped to 3.13.1
    * @okouai/pi-agent-runtime bumped to 1.55.3

## [3.30.0](https://github.com/okou-ai/okou/compare/api-v3.29.0...api-v3.30.0) (2026-12-13)


### Features

* scope gateway access to registered connections and retire standalone remote hosts ([#55955](https://github.com/okou-ai/okou/issues/55955)) ([2066090](https://github.com/okou-ai/okou/commit/20660909a345b88f641fc6f0b76910e3fa99da3b))
* send voice messages directly to gpt-6.3 astra in codex ([#55832](https://github.com/okou-ai/okou/issues/55832)) ([6e98602](https://github.com/okou-ai/okou/commit/6e98602e930eb9fa51ce8f0491afc8b3038fcc1a))


### Refactoring

* **api:** share the thread event projection across sidebar pages ([#55946](https://github.com/okou-ai/okou/issues/55946)) ([654ce4c](https://github.com/okou-ai/okou/commit/654ce4c0ad8a0720ae4289a58ead5c0ceb452a6c))
* bind api route policies and use typed app translation keys ([#55950](https://github.com/okou-ai/okou/issues/55950)) ([bc95289](https://github.com/okou-ai/okou/commit/bc9528961dda594a13dd31dee574426a84eefd3d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.26.0
    * @okouai/core bumped to 8.950.1
    * @okouai/db bumped to 3.13.0
    * @okouai/pi-agent-runtime bumped to 1.55.2

## [3.29.0](https://github.com/okou-ai/okou/compare/api-v3.28.0...api-v3.29.0) (2026-12-12)


### Features

* show live and recent run diagnostics in chat ([#55928](https://github.com/okou-ai/okou/issues/55928)) ([0234dbf](https://github.com/okou-ai/okou/commit/0234dbf7714ba3df86578f622a44272082f96478))


### Bug Fixes

* **api:** keep external urls intact during artifact discovery ([#55896](https://github.com/okou-ai/okou/issues/55896)) ([b13fb4e](https://github.com/okou-ai/okou/commit/b13fb4e94a08ac39570dc4435ac7f08996cec49f))


### Refactoring

* **api:** derive workflow automation creation from the request contract ([#55930](https://github.com/okou-ai/okou/issues/55930)) ([e8b9dc0](https://github.com/okou-ai/okou/commit/e8b9dc0d67257bd53c4bbccc61d2a47dd939def1))
* **api:** dispatch run callbacks with the terminal status ([#55935](https://github.com/okou-ai/okou/issues/55935)) ([78fa6df](https://github.com/okou-ai/okou/commit/78fa6df184343bbadd7b7ecee00b5215ae9a1906))
* **api:** select queued prompt delivery once during claim ([#55933](https://github.com/okou-ai/okou/issues/55933)) ([03fb527](https://github.com/okou-ai/okou/commit/03fb52753c041d0cf760a98824c4c6127e11b328))
* **api:** share archive and mute handling for chat threads ([#55937](https://github.com/okou-ai/okou/issues/55937)) ([e4375b8](https://github.com/okou-ai/okou/commit/e4375b8a52d9f91ea6030ee7e17805e9260eedb2))
* **api:** share the owned chat thread read cursor lookup ([#55936](https://github.com/okou-ai/okou/issues/55936)) ([903ff5c](https://github.com/okou-ai/okou/commit/903ff5ce9f905d03bbe3c9f1cf9acf744710f533))
* **api:** trim integration prompts for active run inputs ([#55934](https://github.com/okou-ai/okou/issues/55934)) ([d71631b](https://github.com/okou-ai/okou/commit/d71631bbbce837955c6192074bba7cc6429353b3))
* remove expired deployment compatibility ([#55941](https://github.com/okou-ai/okou/issues/55941)) ([53f8e94](https://github.com/okou-ai/okou/commit/53f8e94e1e5e916fe31ab82ee7437dc1fa9cc561))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.25.0
    * @okouai/core bumped to 8.950.0
    * @okouai/db bumped to 3.12.0
    * @okouai/pi-agent-runtime bumped to 1.55.1

## [3.28.0](https://github.com/okou-ai/okou/compare/api-v3.27.0...api-v3.28.0) (2026-12-12)


### Features

* show live agent context in the chat sidebar ([#55886](https://github.com/okou-ai/okou/issues/55886)) ([ece73dc](https://github.com/okou-ai/okou/commit/ece73dc2a9966621a189d2638b0f6c5e357d180d))


### Bug Fixes

* **api:** capture run packages before attachment verification ([#55874](https://github.com/okou-ai/okou/issues/55874)) ([dcf76a5](https://github.com/okou-ai/okou/commit/dcf76a57be263c570f65146cdb532c1337b47dc9))
* **api:** keep workspace labels literal in conversation shares ([#55877](https://github.com/okou-ai/okou/issues/55877)) ([2810ef1](https://github.com/okou-ai/okou/commit/2810ef1dba8f6e21bc21a62281644b8684231e55))
* **api:** read billing and webhook plans consistently during workspace bootstrap ([#55875](https://github.com/okou-ai/okou/issues/55875)) ([1b20604](https://github.com/okou-ai/okou/commit/1b20604eedfdf0b61bfa12b3ad15238f0c3448c9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.24.0
    * @okouai/core bumped to 8.949.0
    * @okouai/db bumped to 3.11.3
    * @okouai/pi-agent-runtime bumped to 1.55.0

## [3.27.0](https://github.com/okou-ai/okou/compare/api-v3.26.1...api-v3.27.0) (2026-12-12)


### Features

* open approved remote desktops in the chat sidebar ([#55881](https://github.com/okou-ai/okou/issues/55881)) ([c1660b9](https://github.com/okou-ai/okou/commit/c1660b91e70afb02bcc3618c3cc0a81cf0de43e6))


### Bug Fixes

* **api:** return 400 for malformed logo and transcription uploads ([#55867](https://github.com/okou-ai/okou/issues/55867)) ([d824b4a](https://github.com/okou-ai/okou/commit/d824b4a6e26c724a38b806eeb7b76c963a96236d))
* **runtime:** distinguish openrouter authentication rejections from unknown failures ([#55857](https://github.com/okou-ai/okou/issues/55857)) ([30444cb](https://github.com/okou-ai/okou/commit/30444cb037d3f66c20b7ca1481c3da795699ec6b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.23.0
    * @okouai/core bumped to 8.948.0
    * @okouai/db bumped to 3.11.2
    * @okouai/pi-agent-runtime bumped to 1.54.40

## [3.26.1](https://github.com/okou-ai/okou/compare/api-v3.26.0...api-v3.26.1) (2026-12-12)


### Bug Fixes

* **api:** read plan capabilities in one snapshot during workspace bootstrap ([#55844](https://github.com/okou-ai/okou/issues/55844)) ([f692c75](https://github.com/okou-ai/okou/commit/f692c756f6cf4e7f89928a6e0948a5726ed44f76))
* **api:** reject stale artifact visibility updates ([#55838](https://github.com/okou-ai/okou/issues/55838)) ([1297b2a](https://github.com/okou-ai/okou/commit/1297b2a519a69b9671d4dc4dae7295c96424fe83))
* restrict sandbox nodes to outbound registration ([#55839](https://github.com/okou-ai/okou/issues/55839)) ([7e9ed87](https://github.com/okou-ai/okou/commit/7e9ed875174708db3fb29499ea0940a7fc58f808))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.1
    * @okouai/connectors bumped to 3.32.3
    * @okouai/core bumped to 8.947.1
    * @okouai/db bumped to 3.11.1
    * @okouai/pi-agent-runtime bumped to 1.54.39

## [3.26.0](https://github.com/okou-ai/okou/compare/api-v3.25.2...api-v3.26.0) (2026-12-12)


### Features

* unify node tunnels and publish sandbox services ([#55809](https://github.com/okou-ai/okou/issues/55809)) ([816fe57](https://github.com/okou-ai/okou/commit/816fe57a55e84dbe1c191de8484815197c4270d9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.22.0
    * @okouai/core bumped to 8.947.0
    * @okouai/db bumped to 3.11.0
    * @okouai/pi-agent-runtime bumped to 1.54.38

## [3.25.2](https://github.com/okou-ai/okou/compare/api-v3.25.1...api-v3.25.2) (2026-12-12)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.946.0
    * @okouai/db bumped to 3.10.16
    * @okouai/pi-agent-runtime bumped to 1.54.37

## [3.25.1](https://github.com/okou-ai/okou/compare/api-v3.25.0...api-v3.25.1) (2026-12-12)


### Refactoring

* replace custom node tunnel multiplexing with yamux ([#55770](https://github.com/okou-ai/okou/issues/55770)) ([78c028b](https://github.com/okou-ai/okou/commit/78c028b6c9bc53244f9900f352a2b8b4d511d2e4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.1
    * @okouai/core bumped to 8.945.1
    * @okouai/db bumped to 3.10.15
    * @okouai/pi-agent-runtime bumped to 1.54.36

## [3.25.0](https://github.com/okou-ai/okou/compare/api-v3.24.8...api-v3.25.0) (2026-12-12)


### Features

* add node tunnel for desktop and gateway access (node tunnel release 1) ([#55727](https://github.com/okou-ai/okou/issues/55727)) ([176b760](https://github.com/okou-ai/okou/commit/176b760605f1e22f5032b51202e9f06937d89716))
* fork a chat from a specific assistant reply ([#55765](https://github.com/okou-ai/okou/issues/55765)) ([058922e](https://github.com/okou-ai/okou/commit/058922e6d1cea0f2dbe942f53281f77b6f3c5fac))


### Bug Fixes

* **api:** only capture run dispatch snapshots in debug mode ([#55764](https://github.com/okou-ai/okou/issues/55764)) ([7968fd1](https://github.com/okou-ai/okou/commit/7968fd1c1829ba3eebe5f6eeca276a453069d7f7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.21.0
    * @okouai/core bumped to 8.945.0
    * @okouai/db bumped to 3.10.14
    * @okouai/pi-agent-runtime bumped to 1.54.35

## [3.24.8](https://github.com/okou-ai/okou/compare/api-v3.24.7...api-v3.24.8) (2026-12-12)


### Bug Fixes

* **api:** expire cli tokens when clerk bans a user ([#55757](https://github.com/okou-ai/okou/issues/55757)) ([0044a80](https://github.com/okou-ai/okou/commit/0044a80fe0d82d04789d2cd52c3b5b06d5e4f407))

## [3.24.7](https://github.com/okou-ai/okou/compare/api-v3.24.6...api-v3.24.7) (2026-12-12)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.10.13

## [3.24.6](https://github.com/okou-ai/okou/compare/api-v3.24.5...api-v3.24.6) (2026-12-11)


### Refactoring

* remove expired deployment compatibility ([#55750](https://github.com/okou-ai/okou/issues/55750)) ([9bc5a02](https://github.com/okou-ai/okou/commit/9bc5a023a8d1300f6a3692607a26f031af4d54d9))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.6
    * @okouai/core bumped to 8.944.3
    * @okouai/db bumped to 3.10.12
    * @okouai/pi-agent-runtime bumped to 1.54.34

## [3.24.5](https://github.com/okou-ai/okou/compare/api-v3.24.4...api-v3.24.5) (2026-12-11)


### Refactoring

* **api,db:** retire the completion result fallback and seven active run columns ([#55743](https://github.com/okou-ai/okou/issues/55743)) ([378ccd5](https://github.com/okou-ai/okou/commit/378ccd5344dc8ece6fff872bf86dd46b137698f0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.10.11

## [3.24.4](https://github.com/okou-ai/okou/compare/api-v3.24.3...api-v3.24.4) (2026-12-11)


### Refactoring

* **antigravity:** retire the guest auth environment handoff ([#55737](https://github.com/okou-ai/okou/issues/55737)) ([04061b8](https://github.com/okou-ai/okou/commit/04061b8eabe4aa6746e65ce65d7fa6faebaaa532))
* **api,db:** drop agent_runs and uncompactable usage_event leftovers ([#55733](https://github.com/okou-ai/okou/issues/55733)) ([711cf80](https://github.com/okou-ai/okou/commit/711cf8066d0050927c1a37b39d8fdf34246ccdfa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.5
    * @okouai/core bumped to 8.944.2
    * @okouai/db bumped to 3.10.10
    * @okouai/pi-agent-runtime bumped to 1.54.33

## [3.24.3](https://github.com/okou-ai/okou/compare/api-v3.24.2...api-v3.24.3) (2026-12-11)


### Refactoring

* **api,db:** keep the latest run result on the active run row ([#55734](https://github.com/okou-ai/okou/issues/55734)) ([27253c5](https://github.com/okou-ai/okou/commit/27253c5039dd0a78e6a96b445a7a5e9eba673b0d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.10.9

## [3.24.2](https://github.com/okou-ai/okou/compare/api-v3.24.1...api-v3.24.2) (2026-12-11)


### Refactoring

* **api,db:** stop writing agent_runs and drop the active run foreign key ([#55729](https://github.com/okou-ai/okou/issues/55729)) ([14ce147](https://github.com/okou-ai/okou/commit/14ce147305457311c1256ac9d51e6cdf42ed5f1a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.4
    * @okouai/core bumped to 8.944.1
    * @okouai/db bumped to 3.10.8
    * @okouai/pi-agent-runtime bumped to 1.54.32

## [3.24.1](https://github.com/okou-ai/okou/compare/api-v3.24.0...api-v3.24.1) (2026-12-11)


### Refactoring

* **api,db:** move remaining run reads to active_agent_runs ([#55691](https://github.com/okou-ai/okou/issues/55691)) ([8f7b845](https://github.com/okou-ai/okou/commit/8f7b845b5e202b5669b411e7c12b09d881793d44))
* **db:** drop retired desktop command tables (remote shell release 3b) ([#55722](https://github.com/okou-ai/okou/issues/55722)) ([4d83c18](https://github.com/okou-ai/okou/commit/4d83c18c1b5daef422d718cf206ec6450064cc80))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.10.7

## [3.24.0](https://github.com/okou-ai/okou/compare/api-v3.23.2...api-v3.24.0) (2026-12-11)


### Features

* **core:** roll out strict model provider firewall to all users ([#55708](https://github.com/okou-ai/okou/issues/55708)) ([dd68393](https://github.com/okou-ai/okou/commit/dd6839376bf2e87981de9cf92cb122c9d8e0db7f))


### Bug Fixes

* **api:** simplify mail admission and resolve forward sources from agent_runs ([#55699](https://github.com/okou-ai/okou/issues/55699)) ([39bda32](https://github.com/okou-ai/okou/commit/39bda3244d9e45729498daf4e2ebc4fdc96e8fb4))


### Refactoring

* **api:** stop using retired desktop command tables (remote shell release 3a) ([#55698](https://github.com/okou-ai/okou/issues/55698)) ([f444ea4](https://github.com/okou-ai/okou/commit/f444ea40d1ad0d535ce3a74c58fa016e02d143b8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.3
    * @okouai/core bumped to 8.944.0
    * @okouai/db bumped to 3.10.6
    * @okouai/pi-agent-runtime bumped to 1.54.31

## [3.23.2](https://github.com/okou-ai/okou/compare/api-v3.23.1...api-v3.23.2) (2026-12-11)


### Bug Fixes

* **api:** resolve forwarded source runs after they finish ([#55705](https://github.com/okou-ai/okou/issues/55705)) ([96ecdd4](https://github.com/okou-ai/okou/commit/96ecdd499da7d41f56d6582415d8a11eddcd0225))


### Refactoring

* retire remote audit receipts and require deletion audit ([#55693](https://github.com/okou-ai/okou/issues/55693)) ([37dc699](https://github.com/okou-ai/okou/commit/37dc699b9958865a63d40992a40df001757713e3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.2
    * @okouai/core bumped to 8.943.1
    * @okouai/db bumped to 3.10.5
    * @okouai/pi-agent-runtime bumped to 1.54.30

## [3.23.1](https://github.com/okou-ai/okou/compare/api-v3.23.0...api-v3.23.1) (2026-12-11)


### Refactoring

* **guest-agent:** synthesize antigravity placeholder auth locally ([#55690](https://github.com/okou-ai/okou/issues/55690)) ([76dd57f](https://github.com/okou-ai/okou/commit/76dd57f4db4b3f89cb54c4d3d7db21e3e7842def))
* require stripe reward catalog amounts ([#55689](https://github.com/okou-ai/okou/issues/55689)) ([7a9b56d](https://github.com/okou-ai/okou/commit/7a9b56deb7ec41af885f156919d35373f9852384))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.1
    * @okouai/core bumped to 8.943.0
    * @okouai/db bumped to 3.10.4
    * @okouai/pi-agent-runtime bumped to 1.54.29

## [3.23.0](https://github.com/okou-ai/okou/compare/api-v3.22.1...api-v3.23.0) (2026-12-11)


### Features

* **computer-use:** retire legacy desktop shell and command queue (release 2) ([#55677](https://github.com/okou-ai/okou/issues/55677)) ([129060d](https://github.com/okou-ai/okou/commit/129060d1162910a8ad4bf5052f316de6637dcd2f))


### Refactoring

* remove artifact library feature switch ([#55674](https://github.com/okou-ai/okou/issues/55674)) ([a70087c](https://github.com/okou-ai/okou/commit/a70087c3ddd0f2ad126c86161ec66e9eeeeb9126))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.20.0
    * @okouai/core bumped to 8.942.0
    * @okouai/db bumped to 3.10.3
    * @okouai/pi-agent-runtime bumped to 1.54.28

## [3.22.1](https://github.com/okou-ai/okou/compare/api-v3.22.0...api-v3.22.1) (2026-12-11)


### Performance Improvements

* **projects:** make project deletion optimistic and index thread detach ([#55662](https://github.com/okou-ai/okou/issues/55662)) ([a5767b1](https://github.com/okou-ai/okou/commit/a5767b109cc405b6d1d8afc1aac25180bd8d83cd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.941.0
    * @okouai/db bumped to 3.10.2
    * @okouai/pi-agent-runtime bumped to 1.54.27

## [3.22.0](https://github.com/okou-ai/okou/compare/api-v3.21.0...api-v3.22.0) (2026-12-11)


### Features

* **app:** render html preview blocks in markdown reports ([#55646](https://github.com/okou-ai/okou/issues/55646)) ([7128934](https://github.com/okou-ai/okou/commit/7128934dc927aeb8abddac5429cf94efc30b62cf))


### Refactoring

* remove project artifact mentions feature switch ([#55660](https://github.com/okou-ai/okou/issues/55660)) ([7800fe0](https://github.com/okou-ai/okou/commit/7800fe02e50779a2190f571a69fb075a662fc547))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.940.0
    * @okouai/db bumped to 3.10.1
    * @okouai/pi-agent-runtime bumped to 1.54.26

## [3.21.0](https://github.com/okou-ai/okou/compare/api-v3.20.3...api-v3.21.0) (2026-12-11)


### Features

* add remote direct pipe wake and directories over pipe (release 1) ([#55631](https://github.com/okou-ai/okou/issues/55631)) ([c15804d](https://github.com/okou-ai/okou/commit/c15804d4daf619da7422f163c9642ee9a22844ef))
* **api:** record model request and network summary telemetry ([#55623](https://github.com/okou-ai/okou/issues/55623)) ([d76982b](https://github.com/okou-ai/okou/commit/d76982baf1550c19eabaef58fde8b134784fee37))
* roll out drive picker and artifact browsing to everyone ([#55607](https://github.com/okou-ai/okou/issues/55607)) ([6cabad3](https://github.com/okou-ai/okou/commit/6cabad36668eacb5bce8090d80614cfcbecdec47))
* support custom connector icon uploads ([#55519](https://github.com/okou-ai/okou/issues/55519)) ([e5eb0cb](https://github.com/okou-ai/okou/commit/e5eb0cbd99fdd7acf2ba9e6f501a29e1a839971d))


### Bug Fixes

* **api:** log successful collision-free nul replacements at info ([#55637](https://github.com/okou-ai/okou/issues/55637)) ([f485e0d](https://github.com/okou-ai/okou/commit/f485e0d317e5e930008fe05c303a0041462ce93e))


### Refactoring

* abandon subscription model availability filtering ([#55602](https://github.com/okou-ai/okou/issues/55602)) ([ed4b034](https://github.com/okou-ai/okou/commit/ed4b03459d3ee0526d87f8a47744bac19da26997))
* remove expanded image models feature switch ([#55620](https://github.com/okou-ai/okou/issues/55620)) ([118206a](https://github.com/okou-ai/okou/commit/118206a6858c58d5e837b2b80b6377340a81faba))
* remove workflow sharing roles feature switch ([#55622](https://github.com/okou-ai/okou/issues/55622)) ([813ba09](https://github.com/okou-ai/okou/commit/813ba09deb4bf4425e1a763157654b67d1b85424))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.19.0
    * @okouai/core bumped to 8.939.0
    * @okouai/db bumped to 3.10.0
    * @okouai/pi-agent-runtime bumped to 1.54.25

## [3.20.3](https://github.com/okou-ai/okou/compare/api-v3.20.2...api-v3.20.3) (2026-12-11)


### Refactoring

* **app:** retire hosted download api compatibility ([#55604](https://github.com/okou-ai/okou/issues/55604)) ([f0b7800](https://github.com/okou-ai/okou/commit/f0b78002e4cafc753d9a3068b7597c6731648c16))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.1
    * @okouai/core bumped to 8.938.6
    * @okouai/db bumped to 3.9.5
    * @okouai/pi-agent-runtime bumped to 1.54.24

## [3.20.2](https://github.com/okou-ai/okou/compare/api-v3.20.1...api-v3.20.2) (2026-12-11)


### Bug Fixes

* align audit history scope and use page sidebar ([#55605](https://github.com/okou-ai/okou/issues/55605)) ([22c8321](https://github.com/okou-ai/okou/commit/22c83210750bdd86e85d862994d4f04ccc3e78bf))
* **api:** back off repeated antigravity quota reads ([#55587](https://github.com/okou-ai/okou/issues/55587)) ([ce1697d](https://github.com/okou-ai/okou/commit/ce1697dfc4d2ca35e0408d57ed4c99e742ea7b49))
* enable google ai subscription linking for staff ([#55596](https://github.com/okou-ai/okou/issues/55596)) ([3817ca9](https://github.com/okou-ai/okou/commit/3817ca90cf38b492781dc56dc6e7b2148875c07d))


### Refactoring

* **api:** retire legacy feishu connection ownership ([#55609](https://github.com/okou-ai/okou/issues/55609)) ([04f420e](https://github.com/okou-ai/okou/commit/04f420e20c46bf784cb85ce6796e2bfb12c03741))
* **api:** retire prefill and check-in capabilities with the web upgrade floor ([#55603](https://github.com/okou-ai/okou/issues/55603)) ([26e0b20](https://github.com/okou-ai/okou/commit/26e0b201956b2098ad7944f9f65bcb85292e2b2c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.18.0
    * @okouai/core bumped to 8.938.5
    * @okouai/db bumped to 3.9.4
    * @okouai/pi-agent-runtime bumped to 1.54.23

## [3.20.1](https://github.com/okou-ai/okou/compare/api-v3.20.0...api-v3.20.1) (2026-12-11)


### Refactoring

* **api:** retire task invoice draft projections ([#55530](https://github.com/okou-ai/okou/issues/55530)) ([078dd9e](https://github.com/okou-ai/okou/commit/078dd9e61dc774709ef52cf51ea4f1eee6dcef34))
* **billing:** drop retired billing attribution storage and legacy jwt fallback ([#55583](https://github.com/okou-ai/okou/issues/55583)) ([30c769c](https://github.com/okou-ai/okou/commit/30c769ce90d0b8c3eb5cd4d77f4515bf9fbd1886))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.17.0
    * @okouai/connectors bumped to 3.32.2
    * @okouai/core bumped to 8.938.4
    * @okouai/db bumped to 3.9.3
    * @okouai/pi-agent-runtime bumped to 1.54.22

## [3.20.0](https://github.com/okou-ai/okou/compare/api-v3.19.1...api-v3.20.0) (2026-12-11)


### Features

* **desktop:** show remote access indicator and extend controls ([#55540](https://github.com/okou-ai/okou/issues/55540)) ([026698c](https://github.com/okou-ai/okou/commit/026698c8f87837c2ceb71b1f533a3f57d101ee85))


### Refactoring

* **db,api:** cut over runtime readers to active_agent_runs and drop runtime foreign keys ([#55543](https://github.com/okou-ai/okou/issues/55543)) ([5a0a3da](https://github.com/okou-ai/okou/commit/5a0a3da2f1c77d8623914522b4da4ca37bcaf5a2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.16.0
    * @okouai/core bumped to 8.938.3
    * @okouai/db bumped to 3.9.2
    * @okouai/pi-agent-runtime bumped to 1.54.21

## [3.19.1](https://github.com/okou-ai/okou/compare/api-v3.19.0...api-v3.19.1) (2026-12-10)


### Refactoring

* **api:** decouple billing ledger from agent_runs ([#55487](https://github.com/okou-ai/okou/issues/55487)) ([8d559c7](https://github.com/okou-ai/okou/commit/8d559c769943306c4fd46ce61b5ee11f3e097e90))
* **remote:** remove legacy okou pipe and dead computer-use cli paths ([#55548](https://github.com/okou-ai/okou/issues/55548)) ([ec0ce81](https://github.com/okou-ai/okou/commit/ec0ce812b34956da4dad5e995a788af49885eda6))


### Performance Improvements

* **api:** move per-turn prompt context out of system prompt ([#55444](https://github.com/okou-ai/okou/issues/55444)) ([02dcb5a](https://github.com/okou-ai/okou/commit/02dcb5afc54f6b8fa3e207fbf687a531b5cdf2a5))
* **api:** sign bundle urls locally and reuse runner candidate snapshots ([#55563](https://github.com/okou-ai/okou/issues/55563)) ([26d0d7d](https://github.com/okou-ai/okou/commit/26d0d7dfd0e6a84f867f3d75be4349b14eafbd89))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.1
    * @okouai/core bumped to 8.938.2
    * @okouai/db bumped to 3.9.1
    * @okouai/pi-agent-runtime bumped to 1.54.20

## [3.19.0](https://github.com/okou-ai/okou/compare/api-v3.18.0...api-v3.19.0) (2026-12-10)


### Features

* **db,api:** expand active_agent_runs and dual-write runtime run state ([#55525](https://github.com/okou-ai/okou/issues/55525)) ([cfec2e0](https://github.com/okou-ai/okou/commit/cfec2e01b035a26e9a4834d33ab64954fc9d3953))
* **desktop:** redesign logs with thread sidebar, table, and bottom detail panel ([#55516](https://github.com/okou-ai/okou/issues/55516)) ([3c56d6f](https://github.com/okou-ai/okou/commit/3c56d6f1c90b2a4a338fb93700a2f1a779fb3df6))


### Refactoring

* remove ios connector app authorization switch ([#55517](https://github.com/okou-ai/okou/issues/55517)) ([fdba7ba](https://github.com/okou-ai/okou/commit/fdba7ba0773cd130ea657888e0b926fbe9912f97))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.15.0
    * @okouai/core bumped to 8.938.1
    * @okouai/db bumped to 3.9.0
    * @okouai/pi-agent-runtime bumped to 1.54.19

## [3.18.0](https://github.com/okou-ai/okou/compare/api-v3.17.1...api-v3.18.0) (2026-12-10)


### Features

* add nano banana 3 image generation ([#55473](https://github.com/okou-ai/okou/issues/55473)) ([22f7a6c](https://github.com/okou-ai/okou/commit/22f7a6c27b20c0930d4165128dea0b9535a61a12))
* **remote:** switch prompts to okou remote, fix expired access, add --stdin ([#55499](https://github.com/okou-ai/okou/issues/55499)) ([038129c](https://github.com/okou-ai/okou/commit/038129cb0e535fd0cdafb14b59bacaca9028dbce))


### Bug Fixes

* allow artifact references across projects ([#55481](https://github.com/okou-ai/okou/issues/55481)) ([7fdd95b](https://github.com/okou-ai/okou/commit/7fdd95b0bfa0819823929ac523c5050515c366cb))
* **db:** drop projects.connection_id foreign key ([#55523](https://github.com/okou-ai/okou/issues/55523)) ([6563a1d](https://github.com/okou-ai/okou/commit/6563a1ddd4ad1ed6036eb8b148db81580b04f3c1))
* preserve authorized hosted publication downloads ([#55496](https://github.com/okou-ai/okou/issues/55496)) ([2b76c69](https://github.com/okou-ai/okou/commit/2b76c69756161b1d6edafe9d18356eaeaefa7965))


### Refactoring

* **browser:** retire the legacy agent cdp proxy ([#55506](https://github.com/okou-ai/okou/issues/55506)) ([e46fa2f](https://github.com/okou-ai/okou/commit/e46fa2fb49b84bd0fb14638ea9e460af8e981316))
* remove audience restrictions on feature switch overrides ([#55508](https://github.com/okou-ai/okou/issues/55508)) ([5af30fa](https://github.com/okou-ai/okou/commit/5af30fa33973b37b92c54cc8d24750c83d7c65a0))
* remove daily checkins feature switch ([#55515](https://github.com/okou-ai/okou/issues/55515)) ([2c106c3](https://github.com/okou-ai/okou/commit/2c106c3da1f89c886bd8b1bee90be65cca260bc1))
* remove marketing prefill feature switch ([#55509](https://github.com/okou-ai/okou/issues/55509)) ([4e5a7bd](https://github.com/okou-ai/okou/commit/4e5a7bdaa262fb6f658b0346dbb475675bc5cb3a))
* remove okou admin connector feature switch ([#55503](https://github.com/okou-ai/okou/issues/55503)) ([69d08e1](https://github.com/okou-ai/okou/commit/69d08e19a66117049d87e53162163058d0c7d788))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.14.0
    * @okouai/core bumped to 8.938.0
    * @okouai/db bumped to 3.8.0
    * @okouai/pi-agent-runtime bumped to 1.54.18

## [3.17.1](https://github.com/okou-ai/okou/compare/api-v3.17.0...api-v3.17.1) (2026-12-10)


### Bug Fixes

* **api:** detect gmail bounces in nested mime parts ([#55472](https://github.com/okou-ai/okou/issues/55472)) ([d97950c](https://github.com/okou-ai/okou/commit/d97950c5bbe5def723722f05e1d2a940e56f80f2))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.937.0
    * @okouai/db bumped to 3.7.4
    * @okouai/pi-agent-runtime bumped to 1.54.17

## [3.17.0](https://github.com/okou-ai/okou/compare/api-v3.16.0...api-v3.17.0) (2026-12-10)


### Features

* **api:** disable proactive data router access and cap limited-free-1 run spend ([#55463](https://github.com/okou-ai/okou/issues/55463)) ([d1e9ec4](https://github.com/okou-ai/okou/commit/d1e9ec47bd8bc0c2733e729e21287f0305b49825))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.2
    * @okouai/connectors bumped to 3.32.1
    * @okouai/core bumped to 8.936.1
    * @okouai/db bumped to 3.7.3
    * @okouai/pi-agent-runtime bumped to 1.54.16

## [3.16.0](https://github.com/okou-ai/okou/compare/api-v3.15.0...api-v3.16.0) (2026-12-10)


### Features

* **core:** roll out chatFollowupV2 to all users ([#55441](https://github.com/okou-ai/okou/issues/55441)) ([c767490](https://github.com/okou-ai/okou/commit/c7674901ce059b4b6737e82f533d6bc3c543e11c))


### Bug Fixes

* **api:** audit account additions, deletions and explicit allow changes ([#55447](https://github.com/okou-ai/okou/issues/55447)) ([eb1c9f3](https://github.com/okou-ai/okou/commit/eb1c9f36c4e730ba6500ab5a95922cb9f199e523))


### Refactoring

* **api:** retire advance-offer display rollout switch ([#55445](https://github.com/okou-ai/okou/issues/55445)) ([abf280b](https://github.com/okou-ai/okou/commit/abf280bc0a14866246afab8ff4f0872c8d45dcae))
* **db:** drop retired agent_run_callbacks table ([#55446](https://github.com/okou-ai/okou/issues/55446)) ([b77d71b](https://github.com/okou-ai/okou/commit/b77d71b0997b3f13b6ccbeb2dd4119d54fd2668d))
* remove the abandoned composer quick actions feature ([#55457](https://github.com/okou-ai/okou/issues/55457)) ([b385cae](https://github.com/okou-ai/okou/commit/b385caeb6b5f64a5e4ef5867c81b79538b7f38d0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.1
    * @okouai/core bumped to 8.936.0
    * @okouai/db bumped to 3.7.2
    * @okouai/pi-agent-runtime bumped to 1.54.15

## [3.15.0](https://github.com/okou-ai/okou/compare/api-v3.14.0...api-v3.15.0) (2026-12-10)


### Features

* favorite non-public websites from their site banner ([#55392](https://github.com/okou-ai/okou/issues/55392)) ([ca72f46](https://github.com/okou-ai/okou/commit/ca72f469111c84cd66ea091ff709bd512193d64d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.13.0
    * @okouai/core bumped to 8.935.0
    * @okouai/db bumped to 3.7.1
    * @okouai/pi-agent-runtime bumped to 1.54.14

## [3.14.0](https://github.com/okou-ai/okou/compare/api-v3.13.0...api-v3.14.0) (2026-12-10)


### Features

* **api:** check sent gmail threads for bounces ([#55378](https://github.com/okou-ai/okou/issues/55378)) ([f24ca93](https://github.com/okou-ai/okou/commit/f24ca93b5c66944aa21da26600063cb377f41e5f))
* support expensify partner oauth with local connector accounts ([#55379](https://github.com/okou-ai/okou/issues/55379)) ([8876ecc](https://github.com/okou-ai/okou/commit/8876eccb0c9df5993f3eb7e64b52ee991521e159))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.12.0
    * @okouai/connectors bumped to 3.32.0
    * @okouai/core bumped to 8.934.0
    * @okouai/db bumped to 3.7.0
    * @okouai/pi-agent-runtime bumped to 1.54.13

## [3.13.0](https://github.com/okou-ai/okou/compare/api-v3.12.1...api-v3.13.0) (2026-12-10)


### Features

* merge desktop workspace bindings into event-sourced projects ([#55408](https://github.com/okou-ai/okou/issues/55408)) ([e0feb1c](https://github.com/okou-ai/okou/commit/e0feb1ce0c35744ad444810dc0db8e9ff17f2973))


### Bug Fixes

* **api:** filter subscription models by account permissions ([#55390](https://github.com/okou-ai/okou/issues/55390)) ([6bfa3b8](https://github.com/okou-ai/okou/commit/6bfa3b87c43d1dea8a15b5d1710939ae481c4269))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.11.0
    * @okouai/core bumped to 8.933.0
    * @okouai/db bumped to 3.6.0
    * @okouai/pi-agent-runtime bumped to 1.54.12

## [3.12.1](https://github.com/okou-ai/okou/compare/api-v3.12.0...api-v3.12.1) (2026-12-10)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.932.4
    * @okouai/db bumped to 3.5.5
    * @okouai/pi-agent-runtime bumped to 1.54.11

## [3.12.0](https://github.com/okou-ai/okou/compare/api-v3.11.0...api-v3.12.0) (2026-12-10)


### Features

* **api:** authorize slack reads in the run source conversation ([#55383](https://github.com/okou-ai/okou/issues/55383)) ([94047ed](https://github.com/okou-ai/okou/commit/94047eda4257feceb319f92d2d8a2fa9f29b9df0))
* **api:** record debugRun in run-dispatch Axiom context snapshot ([#55398](https://github.com/okou-ai/okou/issues/55398)) ([1c4c1b6](https://github.com/okou-ai/okou/commit/1c4c1b6e15db18cd836b8258cf64da1b2d619816))


### Bug Fixes

* **api:** allow clerk oauth tokens without aud claim ([#55406](https://github.com/okou-ai/okou/issues/55406)) ([0a0a678](https://github.com/okou-ai/okou/commit/0a0a67831f424798878500c276627d98d8972461))
* **api:** avoid pinning lark installs to a full unique index ([#55393](https://github.com/okou-ai/okou/issues/55393)) ([fdfb50b](https://github.com/okou-ai/okou/commit/fdfb50b0891b38e2f260ee9517d5b4fc2c4bf5a0))

## [3.11.0](https://github.com/okou-ai/okou/compare/api-v3.10.2...api-v3.11.0) (2026-12-10)


### Features

* **app:** add audit history page with task journey and split views ([#55327](https://github.com/okou-ai/okou/issues/55327)) ([dd2919f](https://github.com/okou-ai/okou/commit/dd2919f6020606f38159655ab27aa4f786a19e73))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.10.0
    * @okouai/core bumped to 8.932.3
    * @okouai/db bumped to 3.5.4
    * @okouai/pi-agent-runtime bumped to 1.54.10

## [3.10.2](https://github.com/okou-ai/okou/compare/api-v3.10.1...api-v3.10.2) (2026-12-10)


### Refactoring

* **chat-events:** complete chat event v9 transition cleanup ([#55366](https://github.com/okou-ai/okou/issues/55366)) ([2fd4b84](https://github.com/okou-ai/okou/commit/2fd4b84deb48851db13cf5de4d3da5360baf0a90))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.5.3

## [3.10.1](https://github.com/okou-ai/okou/compare/api-v3.10.0...api-v3.10.1) (2026-12-09)


### Refactoring

* remove expired deployment compatibility ([#55354](https://github.com/okou-ai/okou/issues/55354)) ([09e0088](https://github.com/okou-ai/okou/commit/09e0088ad8d5391ad8a7fbecbfcf841295b36dde))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 3.5.2

## [3.10.0](https://github.com/okou-ai/okou/compare/api-v3.9.0...api-v3.10.0) (2026-12-09)


### Features

* **api:** add owner and summary fields to run telemetry snapshots ([#55345](https://github.com/okou-ai/okou/issues/55345)) ([48f385a](https://github.com/okou-ai/okou/commit/48f385a842460b871dd587506eba256c5ae32135))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.9.0
    * @okouai/core bumped to 8.932.2
    * @okouai/db bumped to 3.5.1
    * @okouai/pi-agent-runtime bumped to 1.54.9

## [3.9.0](https://github.com/okou-ai/okou/compare/api-v3.8.0...api-v3.9.0) (2026-12-09)


### Features

* add workspaces entity, skills indexing, and loopback file search ([#55318](https://github.com/okou-ai/okou/issues/55318)) ([533b5fb](https://github.com/okou-ai/okou/commit/533b5fb7652bf5758aeafc75f5b8acce380922d8))


### Bug Fixes

* **api:** pass AXIOM_USAGE_QUERY_TOKEN from Doppler to API deployments ([#55341](https://github.com/okou-ai/okou/issues/55341)) ([b5ee1cc](https://github.com/okou-ai/okou/commit/b5ee1cc1e2bd260f952737111da3853304365220))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.8.0
    * @okouai/core bumped to 8.932.1
    * @okouai/db bumped to 3.5.0
    * @okouai/pi-agent-runtime bumped to 1.54.8

## [3.8.0](https://github.com/okou-ai/okou/compare/api-v3.7.0...api-v3.8.0) (2026-12-09)


### Features

* **api:** add beta follow-up v2 extraction, negative cache, and single-flight ([#55324](https://github.com/okou-ai/okou/issues/55324)) ([2bdc9dc](https://github.com/okou-ai/okou/commit/2bdc9dc07b249cbec2cff936764eca422db9fd06))
* **mail:** add server-side batch send and minute gmail send queue ([#55320](https://github.com/okou-ai/okou/issues/55320)) ([59692e1](https://github.com/okou-ai/okou/commit/59692e1a4a0eaea619e937766aab6cb56fdb1f50))
* **usage:** add gated subscription token usage chart ([#55326](https://github.com/okou-ai/okou/issues/55326)) ([111f836](https://github.com/okou-ai/okou/commit/111f83693b73c56735eb364efc14b432ab82212b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.7.0
    * @okouai/core bumped to 8.932.0
    * @okouai/db bumped to 3.4.0
    * @okouai/pi-agent-runtime bumped to 1.54.7

## [3.7.0](https://github.com/okou-ai/okou/compare/api-v3.6.0...api-v3.7.0) (2026-12-09)


### Features

* authorize organization-admin mcp member operations ([#55319](https://github.com/okou-ai/okou/issues/55319)) ([f9c955c](https://github.com/okou-ai/okou/commit/f9c955cb7ae813a84c9666afff3f724225383d07))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.6.0
    * @okouai/core bumped to 8.931.0
    * @okouai/db bumped to 3.3.1
    * @okouai/pi-agent-runtime bumped to 1.54.6

## [3.6.0](https://github.com/okou-ai/okou/compare/api-v3.5.2...api-v3.6.0) (2026-12-09)


### Features

* add owner-managed workflow access ([#55283](https://github.com/okou-ai/okou/issues/55283)) ([2560d54](https://github.com/okou-ai/okou/commit/2560d54fd4cb9a13aa134bdcedca6c4dd781fd35))
* **api:** add official runner browser authority ([#55297](https://github.com/okou-ai/okou/issues/55297)) ([822e650](https://github.com/okou-ai/okou/commit/822e6503ff786df31eaa6e33e3157826a255473c))
* **api:** add unified connector and remote device audit history ([#55299](https://github.com/okou-ai/okou/issues/55299)) ([2768b2d](https://github.com/okou-ai/okou/commit/2768b2dd6d154f94d29e76af6a95d9d2fa81e149))
* **api:** read task reward amounts from stripe catalog ([#55306](https://github.com/okou-ai/okou/issues/55306)) ([26a55ae](https://github.com/okou-ai/okou/commit/26a55ae1cacf944afff463bb8c20f2b690dea721))
* **desktop:** raise shell session limit with idle lru eviction ([#55309](https://github.com/okou-ai/okou/issues/55309)) ([2cca4e9](https://github.com/okou-ai/okou/commit/2cca4e99dff19ef0dc283a383cc9874515f5aaef))


### Bug Fixes

* **mail:** retry transient gmail send declines and send batches two at a time ([#55293](https://github.com/okou-ai/okou/issues/55293)) ([bbdb558](https://github.com/okou-ai/okou/commit/bbdb558f151d166f531f9d9f7d730cad9c2f54bf))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.5.0
    * @okouai/core bumped to 8.930.0
    * @okouai/db bumped to 3.3.0
    * @okouai/pi-agent-runtime bumped to 1.54.5

## [3.5.2](https://github.com/okou-ai/okou/compare/api-v3.5.1...api-v3.5.2) (2026-12-09)


### Refactoring

* **api:** retire atom subscription credential grants ([#55292](https://github.com/okou-ai/okou/issues/55292)) ([2def4c2](https://github.com/okou-ai/okou/commit/2def4c27ba1ade0cc636654c5250acd462be4e8c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.3
    * @okouai/core bumped to 8.929.2
    * @okouai/db bumped to 3.2.4
    * @okouai/pi-agent-runtime bumped to 1.54.4

## [3.5.1](https://github.com/okou-ai/okou/compare/api-v3.5.0...api-v3.5.1) (2026-12-09)


### Refactoring

* **api:** retire the legacy gift page response field ([#54143](https://github.com/okou-ai/okou/issues/54143)) ([b3f9c6d](https://github.com/okou-ai/okou/commit/b3f9c6d0a23ab6e412e12d636735a85a846d8eac))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.2
    * @okouai/core bumped to 8.929.1
    * @okouai/db bumped to 3.2.3
    * @okouai/pi-agent-runtime bumped to 1.54.3

## [3.5.0](https://github.com/okou-ai/okou/compare/api-v3.4.4...api-v3.5.0) (2026-12-09)


### Features

* **api,app:** enrich run debug snapshots and restore chat links ([#55259](https://github.com/okou-ai/okou/issues/55259)) ([1672727](https://github.com/okou-ai/okou/commit/1672727090b48bac1da819957339d00ae7859047))

## [3.4.4](https://github.com/okou-ai/okou/compare/api-v3.4.3...api-v3.4.4) (2026-12-09)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.929.0
    * @okouai/db bumped to 3.2.2
    * @okouai/pi-agent-runtime bumped to 1.54.2

## [3.4.3](https://github.com/okou-ai/okou/compare/api-v3.4.2...api-v3.4.3) (2026-12-09)


### Bug Fixes

* **mail:** load batch email cards from one stored batch read ([#55217](https://github.com/okou-ai/okou/issues/55217)) ([2a6070a](https://github.com/okou-ai/okou/commit/2a6070a5d804713c7640a4348c06384915e6e483))
* **telemetry:** attribute Antigravity subscription LLM usage via run identity ([#55251](https://github.com/okou-ai/okou/issues/55251)) ([a3483c6](https://github.com/okou-ai/okou/commit/a3483c6adc5d6769768192040339045c7c703b3c))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.1
    * @okouai/core bumped to 8.928.1
    * @okouai/db bumped to 3.2.1
    * @okouai/pi-agent-runtime bumped to 1.54.1

## [3.4.2](https://github.com/okou-ai/okou/compare/api-v3.4.1...api-v3.4.2) (2026-12-09)


### Performance Improvements

* **api:** fold execution package reads into normal send environment ([#55219](https://github.com/okou-ai/okou/issues/55219)) ([ba530a1](https://github.com/okou-ai/okou/commit/ba530a19b302ed07b0da8d3c0b5814e2e9a3f635))

## [3.4.1](https://github.com/okou-ai/okou/compare/api-v3.4.0...api-v3.4.1) (2026-12-09)


### Performance Improvements

* **api:** prewarm Run connector catalog from immutable snapshots ([#55184](https://github.com/okou-ai/okou/issues/55184)) ([0476afe](https://github.com/okou-ai/okou/commit/0476afec24f1fbc31777a009fbe2586b7d58111a))

## [3.4.0](https://github.com/okou-ai/okou/compare/api-v3.3.0...api-v3.4.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))


### Bug Fixes

* **wechat:** treat idle qr poll deadline as waiting ([#55190](https://github.com/okou-ai/okou/issues/55190)) ([b0620a9](https://github.com/okou-ai/okou/commit/b0620a975e12b1333bf3abb10242c20c71705a7d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.4.0
    * @okouai/connectors bumped to 3.31.0
    * @okouai/core bumped to 8.928.0
    * @okouai/db bumped to 3.2.0
    * @okouai/pi-agent-runtime bumped to 1.54.0

## [3.3.0](https://github.com/okou-ai/okou/compare/api-v3.2.0...api-v3.3.0) (2026-12-09)


### Features

* **runner:** report subscription llm usage to axiom ([#55166](https://github.com/okou-ai/okou/issues/55166)) ([f255e7f](https://github.com/okou-ai/okou/commit/f255e7fef886bd93a79d805087e1c534f3f87bb5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.3.0
    * @okouai/core bumped to 8.927.1
    * @okouai/db bumped to 3.1.1
    * @okouai/pi-agent-runtime bumped to 1.53.27

## [3.2.0](https://github.com/okou-ai/okou/compare/api-v3.1.0...api-v3.2.0) (2026-12-09)


### Features

* **chat:** store workspace in thread meta and retire legacy remote toggles ([#55164](https://github.com/okou-ai/okou/issues/55164)) ([a0aad8b](https://github.com/okou-ai/okou/commit/a0aad8bf2ec24eee4b588f48156ccf78726e13cc))


### Bug Fixes

* **api:** diagnose Antigravity Cloud Code 403 responses ([#55171](https://github.com/okou-ai/okou/issues/55171)) ([e35677d](https://github.com/okou-ai/okou/commit/e35677d2172e10a6e59e2a171d62d15e8428e326))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.2.0
    * @okouai/core bumped to 8.927.0
    * @okouai/db bumped to 3.1.0
    * @okouai/pi-agent-runtime bumped to 1.53.26

## [3.1.0](https://github.com/okou-ai/okou/compare/api-v3.0.1...api-v3.1.0) (2026-12-09)


### Features

* **api:** reconcile advance task invoices and scope invoice-only reward display ([#55103](https://github.com/okou-ai/okou/issues/55103)) ([bd698ce](https://github.com/okou-ai/okou/commit/bd698ceb527e9c85830aadd5a5ab9f8fef4599ea))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.1.0
    * @okouai/core bumped to 8.926.4
    * @okouai/db bumped to 3.0.1
    * @okouai/pi-agent-runtime bumped to 1.53.25

## [3.0.1](https://github.com/okou-ai/okou/compare/api-v3.0.0...api-v3.0.1) (2026-12-09)


### Bug Fixes

* **api:** publish remote devices changed on ssh and vnc connection mutations ([#55161](https://github.com/okou-ai/okou/issues/55161)) ([0169c5d](https://github.com/okou-ai/okou/commit/0169c5d2da7966084d9dbb1bce4c20f8776a3007))

## [3.0.0](https://github.com/okou-ai/okou/compare/api-v2.190.3...api-v3.0.0) (2026-12-09)


### ⚠ BREAKING CHANGES

* **gateway:** Existing `okou-gateway` logins must upgrade and re-run `okou-gateway login` to enroll a per-host credential. `POST /api/computer-use/shell/pipes` and `pipe-worker` require v3 role- and port-bound grants (`port`, `clientSig`, `hostSig`) with a 1-hour maximum lifetime, and `pipe-host` reads the signed URL from stdin instead of argv.

### Features

* **gateway:** enforce per-host credentials, active revocation, and hardened pipe grants ([#55135](https://github.com/okou-ai/okou/issues/55135)) ([4cbd34e](https://github.com/okou-ai/okou/commit/4cbd34edb99ea62e0badc0d681244dc0a52c4c6e))


### Refactoring

* remove expired deployment compatibility ([#55146](https://github.com/okou-ai/okou/issues/55146)) ([77a6bc4](https://github.com/okou-ai/okou/commit/77a6bc403adc539718b2ec93aba682b90761afa4))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 3.0.0
    * @okouai/core bumped to 8.926.3
    * @okouai/db bumped to 3.0.0
    * @okouai/pi-agent-runtime bumped to 1.53.24

## [2.190.3](https://github.com/okou-ai/okou/compare/api-v2.190.2...api-v2.190.3) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.2
    * @okouai/core bumped to 8.926.2
    * @okouai/db bumped to 2.87.7
    * @okouai/pi-agent-runtime bumped to 1.53.23

## [2.190.2](https://github.com/okou-ai/okou/compare/api-v2.190.1...api-v2.190.2) (2026-12-08)


### Refactoring

* retire direct app state transfer and require desktop 0.61.0 ([#55113](https://github.com/okou-ai/okou/issues/55113)) ([81bab2d](https://github.com/okou-ai/okou/commit/81bab2df1f6d79bfe690063904061dd847292ee1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.1
    * @okouai/core bumped to 8.926.1
    * @okouai/db bumped to 2.87.6
    * @okouai/pi-agent-runtime bumped to 1.53.22

## [2.190.1](https://github.com/okou-ai/okou/compare/api-v2.190.0...api-v2.190.1) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.181.0
    * @okouai/core bumped to 8.926.0
    * @okouai/db bumped to 2.87.5
    * @okouai/pi-agent-runtime bumped to 1.53.21

## [2.190.0](https://github.com/okou-ai/okou/compare/api-v2.189.3...api-v2.190.0) (2026-12-08)


### Features

* add okou-gateway device host for linux and macos ([#55073](https://github.com/okou-ai/okou/issues/55073)) ([d0aa00b](https://github.com/okou-ai/okou/commit/d0aa00b012b53e26f9f98652c16e271785f6f38f))
* **pipe-worker:** add subject-bound grants and observability summary logs ([#55100](https://github.com/okou-ai/okou/issues/55100)) ([b8e855f](https://github.com/okou-ai/okou/commit/b8e855f9d502f189e42db023d7cf5e817ad7b50b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.180.0
    * @okouai/core bumped to 8.925.2
    * @okouai/db bumped to 2.87.4
    * @okouai/pi-agent-runtime bumped to 1.53.20

## [2.189.3](https://github.com/okou-ai/okou/compare/api-v2.189.2...api-v2.189.3) (2026-12-08)


### Bug Fixes

* **api:** acknowledge historical progress from native task facts ([#55088](https://github.com/okou-ai/okou/issues/55088)) ([3389455](https://github.com/okou-ai/okou/commit/33894558515ae554591b2d249a7c102b9c3d6f09))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.925.1
    * @okouai/db bumped to 2.87.3
    * @okouai/pi-agent-runtime bumped to 1.53.19

## [2.189.2](https://github.com/okou-ai/okou/compare/api-v2.189.1...api-v2.189.2) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.925.0
    * @okouai/db bumped to 2.87.2
    * @okouai/pi-agent-runtime bumped to 1.53.18

## [2.189.1](https://github.com/okou-ai/okou/compare/api-v2.189.0...api-v2.189.1) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.179.0
    * @okouai/core bumped to 8.924.0
    * @okouai/db bumped to 2.87.1
    * @okouai/pi-agent-runtime bumped to 1.53.17

## [2.189.0](https://github.com/okou-ai/okou/compare/api-v2.188.0...api-v2.189.0) (2026-12-08)


### Features

* **billing:** settle grants by stripe price and protect paid subscriptions ([#55049](https://github.com/okou-ai/okou/issues/55049)) ([91f9a74](https://github.com/okou-ai/okou/commit/91f9a74faeaf1d51264a5f2e0b2ebc3615115444))
* **mail:** send confirmed mail batches with rolling concurrency of 3 ([#55050](https://github.com/okou-ai/okou/issues/55050)) ([309bc0d](https://github.com/okou-ai/okou/commit/309bc0dccf185110bf69ff0a991ef4d09145cc70))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.178.0
    * @okouai/core bumped to 8.923.1
    * @okouai/db bumped to 2.87.0
    * @okouai/pi-agent-runtime bumped to 1.53.16

## [2.188.0](https://github.com/okou-ai/okou/compare/api-v2.187.7...api-v2.188.0) (2026-12-08)


### Features

* enable thread workspace and remote devices feature switches ([#55045](https://github.com/okou-ai/okou/issues/55045)) ([30f3b8c](https://github.com/okou-ai/okou/commit/30f3b8cfab74284ffad10217b6350f8be9bceae3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.923.0
    * @okouai/db bumped to 2.86.4
    * @okouai/pi-agent-runtime bumped to 1.53.15

## [2.187.7](https://github.com/okou-ai/okou/compare/api-v2.187.6...api-v2.187.7) (2026-12-08)


### Refactoring

* **api:** retire zero100 checkout fulfillment ([#55037](https://github.com/okou-ai/okou/issues/55037)) ([26c5058](https://github.com/okou-ai/okou/commit/26c50583ae7e746dab6b5fe0be0c56e20652c20b))

## [2.187.6](https://github.com/okou-ai/okou/compare/api-v2.187.5...api-v2.187.6) (2026-12-08)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.177.0
    * @okouai/core bumped to 8.922.6
    * @okouai/db bumped to 2.86.3
    * @okouai/pi-agent-runtime bumped to 1.53.14

## [2.187.5](https://github.com/okou-ai/okou/compare/api-v2.187.4...api-v2.187.5) (2026-12-08)


### Bug Fixes

* keep ios sends working in chats bound to a direct host ([#54997](https://github.com/okou-ai/okou/issues/54997)) ([6266ace](https://github.com/okou-ai/okou/commit/6266ace96d311f23311d587740d6f95e56f43b04))

## [2.187.4](https://github.com/okou-ai/okou/compare/api-v2.187.3...api-v2.187.4) (2026-12-08)


### Performance Improvements

* **api:** remove automatic outbound http tracing ([#55004](https://github.com/okou-ai/okou/issues/55004)) ([fec1b3a](https://github.com/okou-ai/okou/commit/fec1b3a4390c4c9299ee5ac712b72dee3ba9c6b3))

## [2.187.3](https://github.com/okou-ai/okou/compare/api-v2.187.2...api-v2.187.3) (2026-12-08)


### Refactoring

* **api,app,db:** retire activity debug views and add last_thread_run_meta ([#54976](https://github.com/okou-ai/okou/issues/54976)) ([b19d80c](https://github.com/okou-ai/okou/commit/b19d80ca752a6dac89cb0c8721c2b95b0441bd63))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.1
    * @okouai/core bumped to 8.922.5
    * @okouai/db bumped to 2.86.2
    * @okouai/pi-agent-runtime bumped to 1.53.13

## [2.187.2](https://github.com/okou-ai/okou/compare/api-v2.187.1...api-v2.187.2) (2026-12-08)


### Bug Fixes

* **api:** retain connector credential refresh diagnostics ([#54978](https://github.com/okou-ai/okou/issues/54978)) ([c5cb9ba](https://github.com/okou-ai/okou/commit/c5cb9ba2e2df3cf8dea09dcc112a4eed65c00a3f))
* **api:** retain telegram callback delivery failure stages ([#54979](https://github.com/okou-ai/okou/issues/54979)) ([6e3009d](https://github.com/okou-ai/okou/commit/6e3009d198236ee906617161f8087c89d786fba7))


### Refactoring

* **api:** dispatch terminal run delivery by chat_events context_type ([#54975](https://github.com/okou-ai/okou/issues/54975)) ([81e108a](https://github.com/okou-ai/okou/commit/81e108a4cf02f1ca9b74bacd50f71a59365d4186))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.176.0
    * @okouai/core bumped to 8.922.4
    * @okouai/db bumped to 2.86.1
    * @okouai/pi-agent-runtime bumped to 1.53.12

## [2.187.1](https://github.com/okou-ai/okou/compare/api-v2.187.0...api-v2.187.1) (2026-12-08)


### Performance Improvements

* **api:** measure direct-dispatch bundle url signing ([#54923](https://github.com/okou-ai/okou/issues/54923)) ([ec02a9a](https://github.com/okou-ai/okou/commit/ec02a9a12db0002938de0c9b760de100ac6137fb))

## [2.187.0](https://github.com/okou-ai/okou/compare/api-v2.186.1...api-v2.187.0) (2026-12-08)


### Features

* **chat-events:** add v9 expand columns, retire followup writes, and backfill cron ([#54953](https://github.com/okou-ai/okou/issues/54953)) ([7bed221](https://github.com/okou-ai/okou/commit/7bed2219c7836ac8d7080307cb9eb3c5fe0288ce))


### Refactoring

* **api:** read terminal chat events for incomplete round recovery ([#54949](https://github.com/okou-ai/okou/issues/54949)) ([06b837d](https://github.com/okou-ai/okou/commit/06b837d79b3dbddd3d3d7a5b87cd94408966546e))
* **db:** drop retired callback and billing attribution columns ([#54944](https://github.com/okou-ai/okou/issues/54944)) ([226bdab](https://github.com/okou-ai/okou/commit/226bdab99c6c6343fe634221f7bccbdae54d8448))
* remove expired deployment compatibility ([#54937](https://github.com/okou-ai/okou/issues/54937)) ([3be1599](https://github.com/okou-ai/okou/commit/3be159977e9afe21ae14bfa4f937f8dc60a2401f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.175.0
    * @okouai/core bumped to 8.922.3
    * @okouai/db bumped to 2.86.0
    * @okouai/pi-agent-runtime bumped to 1.53.11

## [2.186.1](https://github.com/okou-ai/okou/compare/api-v2.186.0...api-v2.186.1) (2026-12-07)


### Bug Fixes

* persist mcp form continuations across runs ([#54906](https://github.com/okou-ai/okou/issues/54906)) ([19cffc5](https://github.com/okou-ai/okou/commit/19cffc5f7b16d44012a396671140213eda984d98))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.174.0
    * @okouai/core bumped to 8.922.2
    * @okouai/db bumped to 2.85.5
    * @okouai/pi-agent-runtime bumped to 1.53.10

## [2.186.0](https://github.com/okou-ai/okou/compare/api-v2.185.1...api-v2.186.0) (2026-12-07)


### Features

* **desktop:** replace computer-use-helper with bundled agent-desktop ([#54880](https://github.com/okou-ai/okou/issues/54880)) ([c36df66](https://github.com/okou-ai/okou/commit/c36df66dca9a20be7296e9d9c13779b3e26e7710))


### Bug Fixes

* **api:** redact credentials from outbound telemetry ([#54879](https://github.com/okou-ai/okou/issues/54879)) ([89b5e16](https://github.com/okou-ai/okou/commit/89b5e168b51b2bcf150bcaa94c550f0d3ed7efff))


### Performance Improvements

* **api:** attribute runner dispatch warm-origin outcomes ([#54901](https://github.com/okou-ai/okou/issues/54901)) ([bd777ff](https://github.com/okou-ai/okou/commit/bd777ff77b16e79515b3f946672c42b929922c91))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.173.0
    * @okouai/core bumped to 8.922.1
    * @okouai/db bumped to 2.85.4
    * @okouai/pi-agent-runtime bumped to 1.53.9

## [2.185.1](https://github.com/okou-ai/okou/compare/api-v2.185.0...api-v2.185.1) (2026-12-07)


### Refactoring

* **db:** retire run built-in admissions, cascade fks, and write-only columns ([#54862](https://github.com/okou-ai/okou/issues/54862)) ([ffb999d](https://github.com/okou-ai/okou/commit/ffb999dd0663a2249778b8e76bf6658b197ee6cf))
* **runner:** share control ingress routing and request framing ([#54874](https://github.com/okou-ai/okou/issues/54874)) ([468ad14](https://github.com/okou-ai/okou/commit/468ad14582d4b008a2c8c356da392722ca037e73))


### Performance Improvements

* **runner:** prewarm committed memory on peer runners ([#54832](https://github.com/okou-ai/okou/issues/54832)) ([cc9cc21](https://github.com/okou-ai/okou/commit/cc9cc21c51e38bedc1188afbbcc640b55c579afa))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.1
    * @okouai/core bumped to 8.922.0
    * @okouai/db bumped to 2.85.3
    * @okouai/pi-agent-runtime bumped to 1.53.8

## [2.185.0](https://github.com/okou-ai/okou/compare/api-v2.184.1...api-v2.185.0) (2026-12-07)


### Features

* add workspace folder browser in composer popover ([#54850](https://github.com/okou-ai/okou/issues/54850)) ([3865511](https://github.com/okou-ai/okou/commit/3865511bdb6664e4f1e8242034688098b2f5a1b7))
* **api:** accept antigravity subscription grants from atom ([#54852](https://github.com/okou-ai/okou/issues/54852)) ([5713a1c](https://github.com/okou-ai/okou/commit/5713a1c6b289a9b8847ea93a390d0f159d5145d2))
* persist antigravity plan_type and align framework telemetry, dns pre-warm, and cli help ([#54828](https://github.com/okou-ai/okou/issues/54828)) ([c3c0d07](https://github.com/okou-ai/okou/commit/c3c0d07a27ba866fec3b5359de2c7e94974bbd58))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.172.0
    * @okouai/core bumped to 8.921.0
    * @okouai/db bumped to 2.85.2
    * @okouai/pi-agent-runtime bumped to 1.53.7

## [2.184.1](https://github.com/okou-ai/okou/compare/api-v2.184.0...api-v2.184.1) (2026-12-07)


### Refactoring

* **chat:** retire the cancellation recovery pending thread state ([#54814](https://github.com/okou-ai/okou/issues/54814)) ([c33142b](https://github.com/okou-ai/okou/commit/c33142b1603a2ba04986ebb4a92b5b37a5741eba))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.1
    * @okouai/core bumped to 8.920.0
    * @okouai/db bumped to 2.85.1
    * @okouai/pi-agent-runtime bumped to 1.53.6

## [2.184.0](https://github.com/okou-ai/okou/compare/api-v2.183.1...api-v2.184.0) (2026-12-07)


### Features

* add composer thread workspace binding ([#54820](https://github.com/okou-ai/okou/issues/54820)) ([058736b](https://github.com/okou-ai/okou/commit/058736b7bcc05cd38a16957e7f2c5ee729bd12b8))
* authenticate okou pipe relay connections ([#54822](https://github.com/okou-ai/okou/issues/54822)) ([c08a62a](https://github.com/okou-ai/okou/commit/c08a62a1c0952f5620b912dab0015fe57be7b905))


### Bug Fixes

* **guest-agent:** refresh the image model on codex resume ([#54826](https://github.com/okou-ai/okou/issues/54826)) ([c0288ab](https://github.com/okou-ai/okou/commit/c0288abf3800f2b7aa875f9d06cc6b96e3d302a8))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.171.0
    * @okouai/core bumped to 8.919.0
    * @okouai/db bumped to 2.85.0
    * @okouai/pi-agent-runtime bumped to 1.53.5

## [2.183.1](https://github.com/okou-ai/okou/compare/api-v2.183.0...api-v2.183.1) (2026-12-07)


### Refactoring

* **api:** retire the email availability response field ([#54767](https://github.com/okou-ai/okou/issues/54767)) ([4522be3](https://github.com/okou-ai/okou/commit/4522be32bac4152bc2934ebdef355757e148f4af))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 2.84.7

## [2.183.0](https://github.com/okou-ai/okou/compare/api-v2.182.3...api-v2.183.0) (2026-12-07)


### Features

* **api:** force app.vm0.ai clients to upgrade to v0.1225.0 ([#54765](https://github.com/okou-ai/okou/issues/54765)) ([b41281d](https://github.com/okou-ai/okou/commit/b41281d50fc24bce16073df606c3b081ab3871ca))
* roll out desktop shell and remove its local toggle ([#54806](https://github.com/okou-ai/okou/issues/54806)) ([67b5502](https://github.com/okou-ai/okou/commit/67b55029ef9e88240a0f81b9473beb23fe8e2593))


### Bug Fixes

* **api:** preserve lark history rejection reasons after fallback ([#54768](https://github.com/okou-ai/okou/issues/54768)) ([0a0b078](https://github.com/okou-ai/okou/commit/0a0b078ab8f8266f808f3a029ba9ddf008f12e17))


### Performance Improvements

* **api:** fold missing connector catalog entries into environment snapshot ([#54794](https://github.com/okou-ai/okou/issues/54794)) ([58fd953](https://github.com/okou-ai/okou/commit/58fd95361567fbdbfcc73fc2fe328d204e89fd8d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.4
    * @okouai/core bumped to 8.918.0
    * @okouai/db bumped to 2.84.6
    * @okouai/pi-agent-runtime bumped to 1.53.4

## [2.182.3](https://github.com/okou-ai/okou/compare/api-v2.182.2...api-v2.182.3) (2026-12-07)


### Bug Fixes

* **api:** settle clerk membership reads in pending slack and teams welcomes ([#54780](https://github.com/okou-ai/okou/issues/54780)) ([c3785c0](https://github.com/okou-ai/okou/commit/c3785c0ddf16e44cb015ddb70c6dfac8c9156d38))


### Refactoring

* retire legacy antigravity dedicated-worker paths and ci env ([#54791](https://github.com/okou-ai/okou/issues/54791)) ([212502b](https://github.com/okou-ai/okou/commit/212502bbc38294a6df38af11afb9ed3d17d6145d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.3
    * @okouai/core bumped to 8.917.3
    * @okouai/db bumped to 2.84.5
    * @okouai/pi-agent-runtime bumped to 1.53.3

## [2.182.2](https://github.com/okou-ai/okou/compare/api-v2.182.1...api-v2.182.2) (2026-12-07)


### Refactoring

* **api:** retire run summary and stop agent_runs.summary access ([#54752](https://github.com/okou-ai/okou/issues/54752)) ([e0b0954](https://github.com/okou-ai/okou/commit/e0b09544704f123ca4b672c0b1d86f977cfaf54f))
* **billing:** retire app redemption flows ([#54141](https://github.com/okou-ai/okou/issues/54141)) ([090d33a](https://github.com/okou-ai/okou/commit/090d33a6e2aec11a9e44cf129633364a555e92bc))
* **guest-agent:** remove output secret masking ([#54764](https://github.com/okou-ai/okou/issues/54764)) ([7eccc37](https://github.com/okou-ai/okou/commit/7eccc37b728d027930aec326f0dd4559576ad772))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.2
    * @okouai/core bumped to 8.917.2
    * @okouai/db bumped to 2.84.4
    * @okouai/pi-agent-runtime bumped to 1.53.2

## [2.182.1](https://github.com/okou-ai/okou/compare/api-v2.182.0...api-v2.182.1) (2026-12-07)


### Bug Fixes

* **api:** retry transient axiom 502/503/504 in run telemetry webhook ([#54746](https://github.com/okou-ai/okou/issues/54746)) ([a408098](https://github.com/okou-ai/okou/commit/a408098bbfa319049f2ed05e24ec5b1b7483d83f))
* **app:** scope the quick actions connector catalog ([#54729](https://github.com/okou-ai/okou/issues/54729)) ([e5ddbb1](https://github.com/okou-ai/okou/commit/e5ddbb1cec54918a3b4d94d37e434e29c6f91c32))


### Refactoring

* remove the pi codex subscription reader path ([#54730](https://github.com/okou-ai/okou/issues/54730)) ([a572280](https://github.com/okou-ai/okou/commit/a572280454bacbd13488eeb5645d77803da9f75b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.1
    * @okouai/core bumped to 8.917.1
    * @okouai/db bumped to 2.84.3
    * @okouai/pi-agent-runtime bumped to 1.53.1

## [2.182.0](https://github.com/okou-ai/okou/compare/api-v2.181.0...api-v2.182.0) (2026-12-07)


### Features

* run codex subscriptions on native codex and retire the codex execution switch ([#54685](https://github.com/okou-ai/okou/issues/54685)) ([6d6f676](https://github.com/okou-ai/okou/commit/6d6f676cab42543ff83a46ae5907cf0637c5bb67))


### Refactoring

* remove expired deployment compatibility ([#54707](https://github.com/okou-ai/okou/issues/54707)) ([85c035f](https://github.com/okou-ai/okou/commit/85c035fdae43a173aa44675d8dbbc04f798c80a9))


### Performance Improvements

* **api:** defer network policy prep and cache run connector catalog ([#54679](https://github.com/okou-ai/okou/issues/54679)) ([520d9e0](https://github.com/okou-ai/okou/commit/520d9e081889b837da50f85680d26b9f50647d7b))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.170.0
    * @okouai/core bumped to 8.917.0
    * @okouai/db bumped to 2.84.2
    * @okouai/pi-agent-runtime bumped to 1.53.0

## [2.181.0](https://github.com/okou-ai/okou/compare/api-v2.180.0...api-v2.181.0) (2026-12-06)


### Features

* **api:** deliver android run notifications over fcm http v1 with workload identity ([#54653](https://github.com/okou-ai/okou/issues/54653)) ([a55a79c](https://github.com/okou-ai/okou/commit/a55a79cd66832325e0611be299c51ef67baf0632))


### Bug Fixes

* **api:** align antigravity web-search env and model catalog/selection routing ([#54670](https://github.com/okou-ai/okou/issues/54670)) ([2db3ea9](https://github.com/okou-ai/okou/commit/2db3ea933d2913b2aff5b54458b76284cfc97425))
* **api:** stop auto-continuing chats after account or model changes ([#54656](https://github.com/okou-ai/okou/issues/54656)) ([397180a](https://github.com/okou-ai/okou/commit/397180ae2bf8c1167af50191d69f2778cfcc429c))


### Refactoring

* **db:** drop retired run storage and stop run link writes ([#54678](https://github.com/okou-ai/okou/issues/54678)) ([ac326a2](https://github.com/okou-ai/okou/commit/ac326a2991aad8a51a25f67272612fe6192ecd00))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.1
    * @okouai/core bumped to 8.916.3
    * @okouai/db bumped to 2.84.1
    * @okouai/pi-agent-runtime bumped to 1.52.173

## [2.180.0](https://github.com/okou-ai/okou/compare/api-v2.179.0...api-v2.180.0) (2026-12-06)


### Features

* **api:** add android push registration store and notification reconciliation routes ([#54640](https://github.com/okou-ai/okou/issues/54640)) ([1f196e9](https://github.com/okou-ai/okou/commit/1f196e91e9c69639b6cac512c66c8487f87ad5db))


### Bug Fixes

* **api:** unify bounded transient retry for google oauth firewall refreshes ([#54604](https://github.com/okou-ai/okou/issues/54604)) ([1654328](https://github.com/okou-ai/okou/commit/1654328f407419ae0f40c625b2cac72350bc4c37))


### Refactoring

* **api:** unify personal subscription oauth refresh persistence and recovery ([#54626](https://github.com/okou-ai/okou/issues/54626)) ([38934ed](https://github.com/okou-ai/okou/commit/38934ede06d4b7b84b8f1c49a736e484a533ac4f))
* retire api-side memory mount path persistence ([#54628](https://github.com/okou-ai/okou/issues/54628)) ([4017094](https://github.com/okou-ai/okou/commit/40170946bcd7855fda5795eebf95236e07de8ded))


### Performance Improvements

* **api:** overlap dispatch body gzip encoding with first owner write ([#54616](https://github.com/okou-ai/okou/issues/54616)) ([99c8ed2](https://github.com/okou-ai/okou/commit/99c8ed220d3494494af27bd09020b60d39f0e487))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.169.0
    * @okouai/connectors bumped to 3.30.3
    * @okouai/core bumped to 8.916.2
    * @okouai/db bumped to 2.84.0
    * @okouai/pi-agent-runtime bumped to 1.52.172

## [2.179.0](https://github.com/okou-ai/okou/compare/api-v2.178.5...api-v2.179.0) (2026-12-06)


### Features

* report actual runner storage mounts in activity debug ([#54587](https://github.com/okou-ai/okou/issues/54587)) ([5298676](https://github.com/okou-ai/okou/commit/5298676a8619c4d502dc8af50aba2bb3ac65704b))


### Bug Fixes

* **api:** retain antigravity run credentials, cache oauth tokens, and classify decryption errors ([#54602](https://github.com/okou-ai/okou/issues/54602)) ([807320a](https://github.com/okou-ai/okou/commit/807320adb85030e5e10a0f1afabc149bb3ed7fde))


### Performance Improvements

* **api:** retain multiple warm db pool connections ([#54590](https://github.com/okou-ai/okou/issues/54590)) ([5edd5a2](https://github.com/okou-ai/okou/commit/5edd5a233d1e7a978462f1d9bd219db706e1c181))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.168.0
    * @okouai/core bumped to 8.916.1
    * @okouai/db bumped to 2.83.5
    * @okouai/pi-agent-runtime bumped to 1.52.171

## [2.178.5](https://github.com/okou-ai/okou/compare/api-v2.178.4...api-v2.178.5) (2026-12-06)


### Bug Fixes

* **antigravity:** surface reconnect_required and post-reconnect recovery ([#54469](https://github.com/okou-ai/okou/issues/54469)) ([8e5c328](https://github.com/okou-ai/okou/commit/8e5c328177abdbed107ec7b8bde163cba3038cb0))
* **api:** align antigravity cloud code firewall rules with agy and mitm-addon ([#54464](https://github.com/okou-ai/okou/issues/54464)) ([fba3758](https://github.com/okou-ai/okou/commit/fba375860b33add56190eefb6a9160fde954547d))
* **app:** use the composer image model for the current run ([#54219](https://github.com/okou-ai/okou/issues/54219)) ([5ff097c](https://github.com/okou-ai/okou/commit/5ff097c1b0393856cd0f1dca86debd15cdf9efe5))
* **platform:** reset ended google ai sign-in sessions and align account menu rows ([#54521](https://github.com/okou-ai/okou/issues/54521)) ([39666f6](https://github.com/okou-ai/okou/commit/39666f6e6450379d0c3f164d281eaf3540f5069a))


### Refactoring

* **api:** deliver stored failure copy to integration channels ([#54480](https://github.com/okou-ai/okou/issues/54480)) ([d2e03b2](https://github.com/okou-ai/okou/commit/d2e03b29ad0f7c5eaef88515ba0af8a3ba0526d5))
* **api:** drop run reads from model recovery and failed-run account routes ([#54479](https://github.com/okou-ai/okou/issues/54479)) ([d8c05b7](https://github.com/okou-ai/okou/commit/d8c05b7640b90e64b55bd0722e994d121232c8a1))
* retire workflow run history reads ([#54478](https://github.com/okou-ai/okou/issues/54478)) ([546d610](https://github.com/okou-ai/okou/commit/546d61023728f49398bfe42626aa4d56f09f3bb7))


### Performance Improvements

* **api:** instrument and avoid db pool contention on chat enqueue publication ([#54502](https://github.com/okou-ai/okou/issues/54502)) ([f7c36be](https://github.com/okou-ai/okou/commit/f7c36be558e0ef14fb4cc4a92b4b2803fbef6daf))
* **api:** narrow project artifact catalog before loading summaries ([#54484](https://github.com/okou-ai/okou/issues/54484)) ([13cb4b0](https://github.com/okou-ai/okou/commit/13cb4b0f0ab32b086373d7a9d49efd5cbf7e2477))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.3
    * @okouai/core bumped to 8.916.0
    * @okouai/db bumped to 2.83.4
    * @okouai/pi-agent-runtime bumped to 1.52.170

## [2.178.4](https://github.com/okou-ai/okou/compare/api-v2.178.3...api-v2.178.4) (2026-12-05)


### Bug Fixes

* **api,guest-agent:** move antigravity runtime overrides into api prompts ([#54415](https://github.com/okou-ai/okou/issues/54415)) ([4c690de](https://github.com/okou-ai/okou/commit/4c690def8f02efa7ffa0b06ec2e4c9e11f46629e))


### Refactoring

* **api:** deliver channel replies at most once without retries ([#54422](https://github.com/okou-ai/okou/issues/54422)) ([5bfccf6](https://github.com/okou-ai/okou/commit/5bfccf6c3159b40122a7f73171afa115f29994ee))
* **api:** remove unused run list and run detail routes ([#54425](https://github.com/okou-ai/okou/issues/54425)) ([b72b925](https://github.com/okou-ai/okou/commit/b72b92522b05eab38ffeb69e70e0f30a845db652))


### Performance Improvements

* **api:** warm runner dispatch https connections ahead of post handoff ([#54397](https://github.com/okou-ai/okou/issues/54397)) ([f424e51](https://github.com/okou-ai/okou/commit/f424e514fa571a80830dcbcbf38c60129a835bbd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.2
    * @okouai/core bumped to 8.915.6
    * @okouai/db bumped to 2.83.3
    * @okouai/pi-agent-runtime bumped to 1.52.169

## [2.178.3](https://github.com/okou-ai/okou/compare/api-v2.178.2...api-v2.178.3) (2026-12-05)


### Bug Fixes

* **api:** bind memory completion to captured writable identity ([#54410](https://github.com/okou-ai/okou/issues/54410)) ([dde0c7d](https://github.com/okou-ai/okou/commit/dde0c7df2a546101cd6f69bbcaf7e6916c9244c8))

## [2.178.2](https://github.com/okou-ai/okou/compare/api-v2.178.1...api-v2.178.2) (2026-12-05)


### Bug Fixes

* **api:** ask the guest to prepare again when a reused memory version is gone ([#54413](https://github.com/okou-ai/okou/issues/54413)) ([f827f56](https://github.com/okou-ai/okou/commit/f827f56224c4c961df87651cac6f07812c65564c))


### Refactoring

* **db:** drop dead run storage and stop unused run writes ([#54391](https://github.com/okou-ai/okou/issues/54391)) ([fbdd4c5](https://github.com/okou-ai/okou/commit/fbdd4c54a7dc04bc015fcc584e7ec125607b9378))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.1
    * @okouai/core bumped to 8.915.5
    * @okouai/db bumped to 2.83.2
    * @okouai/pi-agent-runtime bumped to 1.52.168

## [2.178.1](https://github.com/okou-ai/okou/compare/api-v2.178.0...api-v2.178.1) (2026-12-05)


### Documentation

* include antigravity in local agent session search guidance ([#54394](https://github.com/okou-ai/okou/issues/54394)) ([35ac90d](https://github.com/okou-ai/okou/commit/35ac90da5998af1d4f5e1b0ff667f811db32aafd))

## [2.178.0](https://github.com/okou-ai/okou/compare/api-v2.177.0...api-v2.178.0) (2026-12-05)


### Features

* **antigravity:** surface personal memory under dedicated mount ([#54335](https://github.com/okou-ai/okou/issues/54335)) ([c5af491](https://github.com/okou-ai/okou/commit/c5af4911be7c45410afe064f6d1a85696fb9d6c3))
* **api:** delete memory versions a day after they leave head ([#54392](https://github.com/okou-ai/okou/issues/54392)) ([31374c1](https://github.com/okou-ai/okou/commit/31374c18a10a9efbbad29c5404011611b1cf3a8e))


### Performance Improvements

* **api:** extend enqueue preparation receipts to idle existing-chat sends ([#54353](https://github.com/okou-ai/okou/issues/54353)) ([5eaa247](https://github.com/okou-ai/okou/commit/5eaa247a641733420ec600559f09268bcfc9947a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.167.0
    * @okouai/core bumped to 8.915.4
    * @okouai/db bumped to 2.83.1
    * @okouai/pi-agent-runtime bumped to 1.52.167

## [2.177.0](https://github.com/okou-ai/okou/compare/api-v2.176.0...api-v2.177.0) (2026-12-05)


### Features

* **api:** fence retiring memory versions from publication reuse ([#54390](https://github.com/okou-ai/okou/issues/54390)) ([1e415a4](https://github.com/okou-ai/okou/commit/1e415a4857a018a57352527194a7f01fc464e404))


### Bug Fixes

* **chat:** keep the member default model when chats send ([#54376](https://github.com/okou-ai/okou/issues/54376)) ([f30d351](https://github.com/okou-ai/okou/commit/f30d3512f7ac35473a295cfdc4ab7482acd524d9)) [#54375](https://github.com/okou-ai/okou/issues/54375)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.3
    * @okouai/core bumped to 8.915.3
    * @okouai/db bumped to 2.83.0
    * @okouai/pi-agent-runtime bumped to 1.52.166

## [2.176.0](https://github.com/okou-ai/okou/compare/api-v2.175.2...api-v2.176.0) (2026-12-04)


### Features

* **api:** record pg result row count on query spans ([#54344](https://github.com/okou-ai/okou/issues/54344)) ([80292d7](https://github.com/okou-ai/okou/commit/80292d7d156b58340a62da934ee3b2d1264ebb5d))

## [2.175.2](https://github.com/okou-ai/okou/compare/api-v2.175.1...api-v2.175.2) (2026-12-04)


### Bug Fixes

* support google ai subscription management ([#54291](https://github.com/okou-ai/okou/issues/54291)) ([f45b9b1](https://github.com/okou-ai/okou/commit/f45b9b1421236996c818fd71c5cc3aa491c42d8e))


### Performance Improvements

* **api:** avoid full firewall routing on cold run admission ([#54295](https://github.com/okou-ai/okou/issues/54295)) ([1efcfa2](https://github.com/okou-ai/okou/commit/1efcfa20e7fee75cc9ed54c0463fbbe6f7e1552d))
* **api:** read model configuration with the execution snapshot ([#54296](https://github.com/okou-ai/okou/issues/54296)) ([3a38129](https://github.com/okou-ai/okou/commit/3a381293f7eedb9f2964fdc0feb0c0f64ee344d7))
* **models:** unify startup model endpoints into get /api/v2/models ([#54280](https://github.com/okou-ai/okou/issues/54280)) ([ceaa263](https://github.com/okou-ai/okou/commit/ceaa263c5acec9ce1d5f8b8c675e1db0c04bfc10))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.2
    * @okouai/connectors bumped to 3.30.2
    * @okouai/core bumped to 8.915.2
    * @okouai/db bumped to 2.82.10
    * @okouai/pi-agent-runtime bumped to 1.52.165

## [2.175.1](https://github.com/okou-ai/okou/compare/api-v2.175.0...api-v2.175.1) (2026-12-04)


### Refactoring

* **api-contracts:** extract backend-only constants and mark side-effect-free ([#54272](https://github.com/okou-ai/okou/issues/54272)) ([bc19f87](https://github.com/okou-ai/okou/commit/bc19f872cc17549c20573d72e12b24ef95d5cc30))


### Performance Improvements

* **api:** cache third-party subscription usage in database ([#54273](https://github.com/okou-ai/okou/issues/54273)) ([edf995c](https://github.com/okou-ai/okou/commit/edf995c4b9eee2ff631f22d25144b57be7a2ccc1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.1
    * @okouai/core bumped to 8.915.1
    * @okouai/db bumped to 2.82.9
    * @okouai/pi-agent-runtime bumped to 1.52.164

## [2.175.0](https://github.com/okou-ai/okou/compare/api-v2.174.0...api-v2.175.0) (2026-12-04)


### Features

* filter artifact library by project ([#54249](https://github.com/okou-ai/okou/issues/54249)) ([3e88e07](https://github.com/okou-ai/okou/commit/3e88e07e75cb93a99ec79dcca5eb5b561e5f6972))


### Bug Fixes

* **runner:** discover antigravity skill bundles ([#54243](https://github.com/okou-ai/okou/issues/54243)) ([acd1a44](https://github.com/okou-ai/okou/commit/acd1a449520b21476c93d8dc7d994aaa314806ab))


### Performance Improvements

* **app:** serve built-in template catalogs via api ([#54238](https://github.com/okou-ai/okou/issues/54238)) ([3740421](https://github.com/okou-ai/okou/commit/37404210a3bcd62deb7e2ac18e14cfef7457d01c))
* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))
* **realtime:** use prefetched ably jwt for web realtime auth ([#54246](https://github.com/okou-ai/okou/issues/54246)) ([952499b](https://github.com/okou-ai/okou/commit/952499b666fb0d39c96da4af00a49b0ea4af295d))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.166.0
    * @okouai/core bumped to 8.915.0
    * @okouai/db bumped to 2.82.8
    * @okouai/pi-agent-runtime bumped to 1.52.163

## [2.174.0](https://github.com/okou-ai/okou/compare/api-v2.173.2...api-v2.174.0) (2026-12-04)


### Features

* roll out free-plan generation limits and remove their switches ([#54212](https://github.com/okou-ai/okou/issues/54212)) ([3206085](https://github.com/okou-ai/okou/commit/3206085a6a32c51e74cd7f404fd73b323e6213bb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.914.0
    * @okouai/db bumped to 2.82.7
    * @okouai/pi-agent-runtime bumped to 1.52.162

## [2.173.2](https://github.com/okou-ai/okou/compare/api-v2.173.1...api-v2.173.2) (2026-12-04)


### Bug Fixes

* **connectors:** mark blocked vercel backfills for reconnect ([#54196](https://github.com/okou-ai/okou/issues/54196)) ([58c6d3d](https://github.com/okou-ai/okou/commit/58c6d3d84cb2d2dd7f81c92d9ecb7eac9734d373))
* **org-invite:** limit free workspaces to three people ([#54175](https://github.com/okou-ai/okou/issues/54175)) ([5a05e2c](https://github.com/okou-ai/okou/commit/5a05e2c84fe8b78e371e50ba0da08a275d95cd3f))


### Refactoring

* **api:** switch resend email delivery to fire-and-forget and retire email_outbox ([#54190](https://github.com/okou-ai/okou/issues/54190)) ([95b79a4](https://github.com/okou-ai/okou/commit/95b79a4b77c1c29ac0b909795d038602bba17aed))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.3
    * @okouai/connectors bumped to 3.30.1
    * @okouai/core bumped to 8.913.0
    * @okouai/db bumped to 2.82.6
    * @okouai/pi-agent-runtime bumped to 1.52.161

## [2.173.1](https://github.com/okou-ai/okou/compare/api-v2.173.0...api-v2.173.1) (2026-12-04)


### Bug Fixes

* **image:** retire gpt image 1 ([#54173](https://github.com/okou-ai/okou/issues/54173)) ([5374092](https://github.com/okou-ai/okou/commit/5374092d81cbbfb287aa9fb6a31ab4e2baf3fc9f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.2
    * @okouai/core bumped to 8.912.1
    * @okouai/db bumped to 2.82.5
    * @okouai/pi-agent-runtime bumped to 1.52.160

## [2.173.0](https://github.com/okou-ai/okou/compare/api-v2.172.0...api-v2.173.0) (2026-12-04)


### Features

* roll out the email integration and remove its feature switch ([#54165](https://github.com/okou-ai/okou/issues/54165)) ([b1db4ee](https://github.com/okou-ai/okou/commit/b1db4ee1c1732edabb36af5a48c77e8c3c1e5975))


### Bug Fixes

* **billing:** classify underbilling alerts by charge eligibility ([#54146](https://github.com/okou-ai/okou/issues/54146)) ([3e28117](https://github.com/okou-ai/okou/commit/3e28117c9b3fa9a9ed558cbf9bf2bd556a990663))
* handle unavailable attachment downloads ([#54157](https://github.com/okou-ai/okou/issues/54157)) ([154eee4](https://github.com/okou-ai/okou/commit/154eee4ebc611611c0e725d8d1f2a1d233ab246d))


### Refactoring

* remove the artifact sharing roles feature switch ([#54163](https://github.com/okou-ai/okou/issues/54163)) ([2af2b01](https://github.com/okou-ai/okou/commit/2af2b01e3d3af29b56eeae906e5410b104017835))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.1
    * @okouai/core bumped to 8.912.0
    * @okouai/db bumped to 2.82.4
    * @okouai/pi-agent-runtime bumped to 1.52.159

## [2.172.0](https://github.com/okou-ai/okou/compare/api-v2.171.2...api-v2.172.0) (2026-12-04)


### Features

* enable private marketing prefill review for all browser users ([#54151](https://github.com/okou-ai/okou/issues/54151)) ([36078a7](https://github.com/okou-ai/okou/commit/36078a7df0088bf9dc8521685038a4c1437a76fe))


### Bug Fixes

* **org-invite:** cap free invitations and remove their credit bonus ([#54140](https://github.com/okou-ai/okou/issues/54140)) ([7b360a1](https://github.com/okou-ai/okou/commit/7b360a1732a92eb7e7dad956370e8ac8b0ed7971))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.911.0
    * @okouai/db bumped to 2.82.3
    * @okouai/pi-agent-runtime bumped to 1.52.158

## [2.171.2](https://github.com/okou-ai/okou/compare/api-v2.171.1...api-v2.171.2) (2026-12-04)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.165.0
    * @okouai/connectors bumped to 3.30.0
    * @okouai/core bumped to 8.910.1
    * @okouai/db bumped to 2.82.2
    * @okouai/pi-agent-runtime bumped to 1.52.157

## [2.171.1](https://github.com/okou-ai/okou/compare/api-v2.171.0...api-v2.171.1) (2026-12-04)


### Bug Fixes

* allow lab overrides for four beta switches ([#54134](https://github.com/okou-ai/okou/issues/54134)) ([bcbe280](https://github.com/okou-ai/okou/commit/bcbe2800bf0175a8a513c0c7c4924d4524b3ab81))


### Refactoring

* **billing:** retire the gift redemption feature switches ([#54142](https://github.com/okou-ai/okou/issues/54142)) ([ec12d75](https://github.com/okou-ai/okou/commit/ec12d75f965a30b8eda88f1ce71e9bd6e35dfdeb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.910.0
    * @okouai/db bumped to 2.82.1
    * @okouai/pi-agent-runtime bumped to 1.52.156

## [2.171.0](https://github.com/okou-ai/okou/compare/api-v2.170.0...api-v2.171.0) (2026-12-04)


### Features

* enforce the free presentation slide limit in chat ([#53384](https://github.com/okou-ai/okou/issues/53384)) ([4b89df8](https://github.com/okou-ai/okou/commit/4b89df8a91d45356d61887fa2f0a82d7b9ea0908))
* **image:** add opt-in paywall and default to gpt image 2 ([#53467](https://github.com/okou-ai/okou/issues/53467)) ([1d49156](https://github.com/okou-ai/okou/commit/1d491568147e99b10cbc47b5f1849e50c4d1e8c8))
* **ios:** follow tasks sent from ios in a live activity ([#53158](https://github.com/okou-ai/okou/issues/53158)) ([a1fa546](https://github.com/okou-ai/okou/commit/a1fa546a078afaad9263dbbe4892577680594e28))
* limit free-plan built-in image generation behind a switch ([#53475](https://github.com/okou-ai/okou/issues/53475)) ([db464b7](https://github.com/okou-ai/okou/commit/db464b7b8c36a0c3772de8af3acac385033eb696))


### Bug Fixes

* **api:** isolate Feed artifact transforms from draft contracts ([#53619](https://github.com/okou-ai/okou/issues/53619)) ([f6576dc](https://github.com/okou-ai/okou/commit/f6576dcb52a084d3f503ae5bed2cd31f8c873faa))


### Performance Improvements

* **api:** replace artifact editor joins and subqueries with indexed lookups ([#53496](https://github.com/okou-ai/okou/issues/53496)) ([b4a2cfd](https://github.com/okou-ai/okou/commit/b4a2cfdfde7ab9c42327c94a36016f404a936cf5))
* **api:** split background job crons and run handlers serially ([#53492](https://github.com/okou-ai/okou/issues/53492)) ([16ee4b0](https://github.com/okou-ai/okou/commit/16ee4b0c7b24f0de206793343c5843ea3959fc96))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.164.0
    * @okouai/core bumped to 8.909.0
    * @okouai/db bumped to 2.82.0
    * @okouai/pi-agent-runtime bumped to 1.52.155

## [2.170.0](https://github.com/okou-ai/okou/compare/api-v2.169.0...api-v2.170.0) (2026-12-03)


### Features

* **billing:** enable gift redemption for all workspaces ([#53398](https://github.com/okou-ai/okou/issues/53398)) ([32b36af](https://github.com/okou-ai/okou/commit/32b36af6b01dc47ed622eb01987e1af2729a42e6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.908.0
    * @okouai/db bumped to 2.81.1
    * @okouai/pi-agent-runtime bumped to 1.52.154

## [2.169.0](https://github.com/okou-ai/okou/compare/api-v2.168.0...api-v2.169.0) (2026-12-03)


### Features

* record daily check-ins independently of reward delivery ([#52989](https://github.com/okou-ai/okou/issues/52989)) ([ffbbeca](https://github.com/okou-ai/okou/commit/ffbbeca2547db41401a49a5b3763408e9a28d9d6))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.163.0
    * @okouai/core bumped to 8.907.0
    * @okouai/db bumped to 2.81.0
    * @okouai/pi-agent-runtime bumped to 1.52.153

## [2.168.0](https://github.com/okou-ai/okou/compare/api-v2.167.1...api-v2.168.0) (2026-12-03)


### Features

* add artifact library action to start a chat ([#53248](https://github.com/okou-ai/okou/issues/53248)) ([8a8b3fd](https://github.com/okou-ai/okou/commit/8a8b3fdcdb2265b8e8eedaf4e592b835f9429d9f))


### Refactoring

* **runner:** name the builtin firewall catalog get directly ([#53251](https://github.com/okou-ai/okou/issues/53251)) ([9c98e97](https://github.com/okou-ai/okou/commit/9c98e9722cf924163100414f76a4122e57d6fe77))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.162.0
    * @okouai/core bumped to 8.906.2
    * @okouai/db bumped to 2.80.2
    * @okouai/pi-agent-runtime bumped to 1.52.152

## [2.167.1](https://github.com/okou-ai/okou/compare/api-v2.167.0...api-v2.167.1) (2026-12-03)


### Bug Fixes

* remove edit-original shortcuts from artifacts ([#53241](https://github.com/okou-ai/okou/issues/53241)) ([b1d9c58](https://github.com/okou-ai/okou/commit/b1d9c58d0628b01b3519518969afda014ec95423))


### Refactoring

* **api:** retire history hash from completion retries ([#53175](https://github.com/okou-ai/okou/issues/53175)) ([2ebf64c](https://github.com/okou-ai/okou/commit/2ebf64c43d5c9d2497aceb0950ddbd2f62bb992d))
* **runner:** retire the legacy firewall catalog endpoint ([#53236](https://github.com/okou-ai/okou/issues/53236)) ([b7ff274](https://github.com/okou-ai/okou/commit/b7ff274cc27c03ec89a519a933c21eabd6b8a6e0))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.1
    * @okouai/core bumped to 8.906.1
    * @okouai/db bumped to 2.80.1
    * @okouai/pi-agent-runtime bumped to 1.52.151

## [2.167.0](https://github.com/okou-ai/okou/compare/api-v2.166.2...api-v2.167.0) (2026-12-03)


### Features

* add editor roles to artifact sharing ([#52938](https://github.com/okou-ai/okou/issues/52938)) ([f16f570](https://github.com/okou-ai/okou/commit/f16f570c9916945425775c06107b61be6f3a3623))
* **api:** include workspace and entitlement plan key in billing status ([#53164](https://github.com/okou-ai/okou/issues/53164)) ([40c56c1](https://github.com/okou-ai/okou/commit/40c56c1ea2a1fd9245343a49c8f60f5bf8ca69a1))
* **mail:** enable batch draft review for staff workspaces ([#53166](https://github.com/okou-ai/okou/issues/53166)) ([e82273f](https://github.com/okou-ai/okou/commit/e82273f842f45238941091cd6cabadfefd9e47d7))


### Bug Fixes

* **api:** choose artifact format by intended use ([#52986](https://github.com/okou-ai/okou/issues/52986)) ([5f1b039](https://github.com/okou-ai/okou/commit/5f1b039c5ac9629321b57deec9c1ec06a24fc77a))


### Refactoring

* **guest:** use the rpc budget for diagnostic events ([#53160](https://github.com/okou-ai/okou/issues/53160)) ([a2d29c0](https://github.com/okou-ai/okou/commit/a2d29c0d419501fc962877e0ab71b0b05a97ffd2))
* remove the presentation convert feature switch ([#53167](https://github.com/okou-ai/okou/issues/53167)) ([c553383](https://github.com/okou-ai/okou/commit/c55338386f3fa3d72e17eb3ea64cae087aecfb81))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/db bumped to 2.80.0
    * @okouai/pi-agent-runtime bumped to 1.52.150

## [2.166.2](https://github.com/okou-ai/okou/compare/api-v2.166.1...api-v2.166.2) (2026-12-03)


### Refactoring

* scope connector account access to members ([#53107](https://github.com/okou-ai/okou/issues/53107)) ([dcbeba4](https://github.com/okou-ai/okou/commit/dcbeba49e771c5a8842b3acd927b25a7a30f13a5))


### Performance Improvements

* **api,runner:** skip unchanged runner firewall catalog downloads ([#53126](https://github.com/okou-ai/okou/issues/53126)) ([51810d0](https://github.com/okou-ai/okou/commit/51810d0e6f4356d86641f4be754ff3af37c51fcd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.1
    * @okouai/core bumped to 8.905.1
    * @okouai/db bumped to 2.79.7
    * @okouai/pi-agent-runtime bumped to 1.52.149

## [2.166.1](https://github.com/okou-ai/okou/compare/api-v2.166.0...api-v2.166.1) (2026-12-03)


### Refactoring

* **api:** simplify run event batch ownership ([#53151](https://github.com/okou-ai/okou/issues/53151)) ([e5c5213](https://github.com/okou-ai/okou/commit/e5c52133845944684b33022ba4485fd8fc5904c5))

## [2.166.0](https://github.com/okou-ai/okou/compare/api-v2.165.0...api-v2.166.0) (2026-12-03)


### Features

* add account selection to the google drive picker ([#53103](https://github.com/okou-ai/okou/issues/53103)) ([413f7c1](https://github.com/okou-ai/okou/commit/413f7c17f3d0f287afd26b305085d3f34339524a))
* **billing:** redeem standalone member usage packs ([#53116](https://github.com/okou-ai/okou/issues/53116)) ([e60f4f7](https://github.com/okou-ai/okou/commit/e60f4f78bfb84d9cfa4e17593acec6401fa2a812))


### Bug Fixes

* preserve agentphone send rate limits and partial receipts ([#53127](https://github.com/okou-ai/okou/issues/53127)) ([984d65d](https://github.com/okou-ai/okou/commit/984d65dbc8918c96094f7da61ca30d14e4fc7931))


### Refactoring

* **api:** remove debug event forwarding remnants ([#53137](https://github.com/okou-ai/okou/issues/53137)) ([cb9161d](https://github.com/okou-ai/okou/commit/cb9161db07e2217a327707436ad5886250cf9097))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.160.0
    * @okouai/core bumped to 8.905.0
    * @okouai/db bumped to 2.79.6
    * @okouai/pi-agent-runtime bumped to 1.52.148

## [2.165.0](https://github.com/okou-ai/okou/compare/api-v2.164.1...api-v2.165.0) (2026-12-03)


### Features

* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))


### Bug Fixes

* **api:** apply sharing buttons in one click and batch channel grants ([#53039](https://github.com/okou-ai/okou/issues/53039)) ([b538ccf](https://github.com/okou-ai/okou/commit/b538ccfb311b5e8dd19075d65bd239e60666fd53))
* show retry guidance for rate-limited workspace invitations ([#53114](https://github.com/okou-ai/okou/issues/53114)) ([9310643](https://github.com/okou-ai/okou/commit/9310643aeb97191e27acb828491ef24babba3251))


### Refactoring

* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.159.0
    * @okouai/core bumped to 8.904.0
    * @okouai/db bumped to 2.79.5
    * @okouai/pi-agent-runtime bumped to 1.52.147

## [2.164.1](https://github.com/okou-ai/okou/compare/api-v2.164.0...api-v2.164.1) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 2.79.4

## [2.164.0](https://github.com/okou-ai/okou/compare/api-v2.163.0...api-v2.164.0) (2026-12-02)


### Features

* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))


### Performance Improvements

* **api,db:** backfill last_terminal_at and read unread indicators from chat_threads ([#53049](https://github.com/okou-ai/okou/issues/53049)) ([cec0451](https://github.com/okou-ai/okou/commit/cec0451eae12b9f11405b712fa9ea4948ea7e464))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.903.0
    * @okouai/db bumped to 2.79.3
    * @okouai/pi-agent-runtime bumped to 1.52.146

## [2.163.0](https://github.com/okou-ai/okou/compare/api-v2.162.1...api-v2.163.0) (2026-12-02)


### Features

* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))


### Performance Improvements

* **api,app,db:** optimize chat indicators queries and realtime triggers ([#52982](https://github.com/okou-ai/okou/issues/52982)) ([62952ff](https://github.com/okou-ai/okou/commit/62952ff0b6fd60ccc8fa081ab63942d12c52f5c9))
* **api:** prune presigned url cache hourly with a single indexed query ([#52964](https://github.com/okou-ai/okou/issues/52964)) ([e391a66](https://github.com/okou-ai/okou/commit/e391a66016240ab08e8d99163c7823feec81d098))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.158.0
    * @okouai/core bumped to 8.902.0
    * @okouai/db bumped to 2.79.2
    * @okouai/pi-agent-runtime bumped to 1.52.145

## [2.162.1](https://github.com/okou-ai/okou/compare/api-v2.162.0...api-v2.162.1) (2026-12-02)


### Bug Fixes

* **api:** put thread id last in browser action urls ([#53030](https://github.com/okou-ai/okou/issues/53030)) ([f70ed1a](https://github.com/okou-ai/okou/commit/f70ed1a7fa7c45962e5f83a575f5025e8a0e82ed))
* **api:** skip unfunded workflow loops before enqueue ([#52959](https://github.com/okou-ai/okou/issues/52959)) ([56d9432](https://github.com/okou-ai/okou/commit/56d9432a95cbac56e601a9f1ef374c0d0db13346))
* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))
* **chat:** filter presentation actions by pptx content ([#52988](https://github.com/okou-ai/okou/issues/52988)) ([254a966](https://github.com/okou-ai/okou/commit/254a966f634801f4a96955b6a7cad6b5e79c758d))


### Refactoring

* **api:** remove retired workflow storage cache pruning ([#52945](https://github.com/okou-ai/okou/issues/52945)) ([1f2f79b](https://github.com/okou-ai/okou/commit/1f2f79b0c2cc2884a95eb5dfb8cce6aeacf4c635))
* **db:** omit legacy chat eligibility from connector runtime queries ([#52940](https://github.com/okou-ai/okou/issues/52940)) ([d189526](https://github.com/okou-ai/okou/commit/d18952606b0d07685744293192d3628025ff5d55))


### Performance Improvements

* **api:** index event workflow automations and optimize github webhooks ([#52942](https://github.com/okou-ai/okou/issues/52942)) ([dcabf0a](https://github.com/okou-ai/okou/commit/dcabf0a4af18b8a233cc03c4e691425bb8b16464))
* **chat:** coalesce in-flight chat event syncs and honor syncThroughSeqId ([#53029](https://github.com/okou-ai/okou/issues/53029)) ([e0534f5](https://github.com/okou-ai/okou/commit/e0534f501b587f65b9074100242e0a4975d5a1d3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.1
    * @okouai/core bumped to 8.901.0
    * @okouai/db bumped to 2.79.1
    * @okouai/pi-agent-runtime bumped to 1.52.144

## [2.162.0](https://github.com/okou-ai/okou/compare/api-v2.161.2...api-v2.162.0) (2026-12-02)


### Features

* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))


### Bug Fixes

* **api:** stop using the www origin for api urls and oauth callbacks ([#52893](https://github.com/okou-ai/okou/issues/52893)) ([b9efb97](https://github.com/okou-ai/okou/commit/b9efb97dc4c41c6bdcd7305d56cb8a395a29dfce))
* upgrade clerk-js for clock skew, stop presence retries and log auth rejections ([#52862](https://github.com/okou-ai/okou/issues/52862)) ([92f7305](https://github.com/okou-ai/okou/commit/92f7305de00988b50fabc3fc8f4dc58c4c544289))


### Performance Improvements

* **api:** time chat source run authorization reads ([#52919](https://github.com/okou-ai/okou/issues/52919)) ([90d8841](https://github.com/okou-ai/okou/commit/90d884194558478a6e483149b4caf215cc94af92))
* **host:** reuse deployment-scoped asset grants for one hour ([#52921](https://github.com/okou-ai/okou/issues/52921)) ([938efaa](https://github.com/okou-ai/okou/commit/938efaa06afd3267cdefe4b1bd3745a5abb95b6f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.157.0
    * @okouai/connectors bumped to 3.29.1
    * @okouai/core bumped to 8.900.0
    * @okouai/db bumped to 2.79.0
    * @okouai/pi-agent-runtime bumped to 1.52.143

## [2.161.2](https://github.com/okou-ai/okou/compare/api-v2.161.1...api-v2.161.2) (2026-12-02)


### Refactoring

* decouple connector defaults from legacy chat eligibility ([#52898](https://github.com/okou-ai/okou/issues/52898)) ([e25cd34](https://github.com/okou-ai/okou/commit/e25cd34b9b0ab3feb48b7cc5ed7c514e0e1f2a9d))


### Performance Improvements

* **api:** bound pending chat input scans with terminal watermark ([#52900](https://github.com/okou-ai/okou/issues/52900)) ([6accc22](https://github.com/okou-ai/okou/commit/6accc225d241e8f4db3b4c726c53e9f9f31b7be1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/db bumped to 2.78.6

## [2.161.1](https://github.com/okou-ai/okou/compare/api-v2.161.0...api-v2.161.1) (2026-12-02)


### Bug Fixes

* reuse connector authorization for google drive picker ([#52850](https://github.com/okou-ai/okou/issues/52850)) ([f430000](https://github.com/okou-ai/okou/commit/f430000dc0dd58781e3a82f22e685cd0d36a826b))


### Performance Improvements

* keep hidden threads out of chat search and the sidebar ([#52859](https://github.com/okou-ai/okou/issues/52859)) ([9b6bf20](https://github.com/okou-ai/okou/commit/9b6bf20786e46c5423f7c5daa4b6bcae8d7be55a))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.1
    * @okouai/core bumped to 8.899.1
    * @okouai/db bumped to 2.78.5
    * @okouai/pi-agent-runtime bumped to 1.52.142

## [2.161.0](https://github.com/okou-ai/okou/compare/api-v2.160.0...api-v2.161.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **api:** enable workflow attachment cleanup without reaping in-flight saves ([#52870](https://github.com/okou-ai/okou/issues/52870)) ([9b2af2b](https://github.com/okou-ai/okou/commit/9b2af2b971f96e8a9ea2ac1232adf18a5f932eb7))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.156.0
    * @okouai/core bumped to 8.899.0
    * @okouai/db bumped to 2.78.4
    * @okouai/pi-agent-runtime bumped to 1.52.141

## [2.160.0](https://github.com/okou-ai/okou/compare/api-v2.159.2...api-v2.160.0) (2026-12-02)


### Features

* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.155.0
    * @okouai/core bumped to 8.898.0
    * @okouai/db bumped to 2.78.3
    * @okouai/pi-agent-runtime bumped to 1.52.140

## [2.159.2](https://github.com/okou-ai/okou/compare/api-v2.159.1...api-v2.159.2) (2026-12-02)


### Bug Fixes

* **antigravity:** request the ai code scope and pin agy to cloud code ([#52827](https://github.com/okou-ai/okou/issues/52827)) ([cae1a7e](https://github.com/okou-ai/okou/commit/cae1a7eceb69a540100f5d961455d348815df2a6))
* **api:** add bounded automatic chat read acknowledgments ([#52828](https://github.com/okou-ai/okou/issues/52828)) ([5598f8c](https://github.com/okou-ai/okou/commit/5598f8cfeca7056e4728f4588329a12350e78527))
* close the dns provider tab after domain setup ([#52831](https://github.com/okou-ai/okou/issues/52831)) ([fb037db](https://github.com/okou-ai/okou/commit/fb037db2c2d85c8aaaba301b05b9ccaf00f976bc))
* limit okou debug to entry points and default it off ([#52817](https://github.com/okou-ai/okou/issues/52817)) ([931eeb3](https://github.com/okou-ai/okou/commit/931eeb3061c871f5c308d0d44271c2365119c61d))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))


### Refactoring

* **api:** remove official workflow bundles from execution preparation ([#52832](https://github.com/okou-ai/okou/issues/52832)) ([3fe5a25](https://github.com/okou-ai/okou/commit/3fe5a25923f0f8fae9661fe513660a24f0dbada5))
* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))


### Performance Improvements

* **api:** serve proactive suggestions daily after a day without manual use ([#52813](https://github.com/okou-ai/okou/issues/52813)) ([05cdf74](https://github.com/okou-ai/okou/commit/05cdf74b85c090509979ba70dcd7f449d0f2ce0e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.2
    * @okouai/core bumped to 8.897.2
    * @okouai/db bumped to 2.78.2
    * @okouai/pi-agent-runtime bumped to 1.52.139

## [2.159.1](https://github.com/okou-ai/okou/compare/api-v2.159.0...api-v2.159.1) (2026-12-02)


### Bug Fixes

* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))


### Refactoring

* **api:** retire incremental storage prepare ([#52808](https://github.com/okou-ai/okou/issues/52808)) ([5832726](https://github.com/okou-ai/okou/commit/5832726c386c948b2dac9f7efecc1bead8c085f5))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.1
    * @okouai/core bumped to 8.897.1
    * @okouai/db bumped to 2.78.1
    * @okouai/pi-agent-runtime bumped to 1.52.138

## [2.159.0](https://github.com/okou-ai/okou/compare/api-v2.158.0...api-v2.159.0) (2026-12-02)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))


### Bug Fixes

* **api:** scope the first-input model to its new chat ([#52540](https://github.com/okou-ai/okou/issues/52540)) ([64b2972](https://github.com/okou-ai/okou/commit/64b29723364dc8009433f0b2fe7997115f680667))


### Refactoring

* **api:** retire the storage prepare parent version field ([#52607](https://github.com/okou-ai/okou/issues/52607)) ([85775b1](https://github.com/okou-ai/okou/commit/85775b1e8fe76598e5d231addaaa34d884c26dce))
* **db:** drop retired run activity and output columns ([#52741](https://github.com/okou-ai/okou/issues/52741)) ([e5c5f6c](https://github.com/okou-ai/okou/commit/e5c5f6cd8dfe29677c1897fa3e29d7b4e1052e3a))
* retire legacy connector access paths ([#52528](https://github.com/okou-ai/okou/issues/52528)) ([ae6bd49](https://github.com/okou-ai/okou/commit/ae6bd49322521cc28721e7c4ece63f4527cebd44))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.154.0
    * @okouai/core bumped to 8.897.0
    * @okouai/db bumped to 2.78.0
    * @okouai/pi-agent-runtime bumped to 1.52.137

## [2.158.0](https://github.com/okou-ai/okou/compare/api-v2.157.0...api-v2.158.0) (2026-12-01)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))


### Refactoring

* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))
* **db:** retire legacy connector account eligibility storage ([#52494](https://github.com/okou-ai/okou/issues/52494)) ([4e45a5b](https://github.com/okou-ai/okou/commit/4e45a5bfae6e8804dcb4ddc1ff2721f798cb5138))
* retire release 1 run event compatibility bridges ([#52510](https://github.com/okou-ai/okou/issues/52510)) ([869c6fe](https://github.com/okou-ai/okou/commit/869c6fef77ebcc8093fc7a921bc653a4c0037abb))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.153.0
    * @okouai/core bumped to 8.896.0
    * @okouai/db bumped to 2.77.1
    * @okouai/pi-agent-runtime bumped to 1.52.136

## [2.157.0](https://github.com/okou-ai/okou/compare/api-v2.156.0...api-v2.157.0) (2026-12-01)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))


### Refactoring

* **api:** retire the storage prepare force flag ([#52369](https://github.com/okou-ai/okou/issues/52369)) ([bca617f](https://github.com/okou-ai/okou/commit/bca617fb5e4249ed933f68a1821f73567f219848))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.152.0
    * @okouai/core bumped to 8.895.1
    * @okouai/db bumped to 2.77.0
    * @okouai/pi-agent-runtime bumped to 1.52.135

## [2.156.0](https://github.com/okou-ai/okou/compare/api-v2.155.0...api-v2.156.0) (2026-12-01)


### Features

* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))


### Refactoring

* **api:** retire the run completion volume snapshot ([#52355](https://github.com/okou-ai/okou/issues/52355)) ([56475ab](https://github.com/okou-ai/okou/commit/56475abdfb14cbfd1169dce71c875d287f3901dd))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.1
    * @okouai/core bumped to 8.895.0
    * @okouai/db bumped to 2.76.0
    * @okouai/pi-agent-runtime bumped to 1.52.134

## [2.155.0](https://github.com/okou-ai/okou/compare/api-v2.154.0...api-v2.155.0) (2026-12-01)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))


### Refactoring

* **connectors:** require a definition version for network admission ([#52354](https://github.com/okou-ai/okou/issues/52354)) ([06639d3](https://github.com/okou-ai/okou/commit/06639d323a1e5e49ee27b9e068959c2a5b34bd80))
* **connectors:** require a prepared network binding decision ([#52343](https://github.com/okou-ai/okou/issues/52343)) ([62f886b](https://github.com/okou-ai/okou/commit/62f886b3c153d007524849151a64a25de5b63d75))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.151.0
    * @okouai/core bumped to 8.894.0
    * @okouai/db bumped to 2.75.0
    * @okouai/pi-agent-runtime bumped to 1.52.133

## [2.154.0](https://github.com/okou-ai/okou/compare/api-v2.153.0...api-v2.154.0) (2026-12-01)


### Features

* support lossless flac voice clips for device clients ([#52323](https://github.com/okou-ai/okou/issues/52323)) ([919fd3f](https://github.com/okou-ai/okou/commit/919fd3f83480ea1c0efa9693b5526d9891487b91))


### Refactoring

* **connectors:** finish cloudflare access switch cleanup ([#52330](https://github.com/okou-ai/okou/issues/52330)) ([63cdb84](https://github.com/okou-ai/okou/commit/63cdb84069ba1c931b31fcdda7c5ba9e5d9cf79b))
* **connectors:** require network intent in custom runtime firewalls ([#52338](https://github.com/okou-ai/okou/issues/52338)) ([b1b34c5](https://github.com/okou-ai/okou/commit/b1b34c58361d1d9faf492de51d98b5bdb2e83e58))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.150.0
    * @okouai/core bumped to 8.893.1
    * @okouai/db bumped to 2.74.23
    * @okouai/pi-agent-runtime bumped to 1.52.132

## [2.153.0](https://github.com/okou-ai/okou/compare/api-v2.152.2...api-v2.153.0) (2026-12-01)


### Features

* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))


### Performance Improvements

* **api:** remove per-minute search convergence full-table count ([#52308](https://github.com/okou-ai/okou/issues/52308)) ([2739dac](https://github.com/okou-ai/okou/commit/2739dac34e5f9ac263212dcde3733eb6bf65ce15))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.4
    * @okouai/core bumped to 8.893.0
    * @okouai/db bumped to 2.74.22
    * @okouai/pi-agent-runtime bumped to 1.52.131

## [2.152.2](https://github.com/okou-ai/okou/compare/api-v2.152.1...api-v2.152.2) (2026-12-01)


### Refactoring

* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Performance Improvements

* **api:** attribute runner dispatch connection reuse ([#52288](https://github.com/okou-ai/okou/issues/52288)) ([8fff4dd](https://github.com/okou-ai/okou/commit/8fff4dd7062c759a95fa5f184fbce0d43ce74294))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.3
    * @okouai/core bumped to 8.892.6
    * @okouai/db bumped to 2.74.21
    * @okouai/pi-agent-runtime bumped to 1.52.130

## [2.152.1](https://github.com/okou-ai/okou/compare/api-v2.152.0...api-v2.152.1) (2026-12-01)


### Bug Fixes

* **billing:** require a paid member package for legacy plan conversions ([#52239](https://github.com/okou-ai/okou/issues/52239)) ([cdf12f0](https://github.com/okou-ai/okou/commit/cdf12f0c35200a909b095471e680b581e4a0401e))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.2
    * @okouai/core bumped to 8.892.5
    * @okouai/db bumped to 2.74.20
    * @okouai/pi-agent-runtime bumped to 1.52.129

## [2.152.0](https://github.com/okou-ai/okou/compare/api-v2.151.5...api-v2.152.0) (2026-12-01)


### Features

* **api:** deliver workflow completions independently to atom ([#52063](https://github.com/okou-ai/okou/issues/52063)) ([ce8388b](https://github.com/okou-ai/okou/commit/ce8388b89fcc4858c38e2d25c77c05becc439f83))


### Refactoring

* remove tiktok oauth connector feature switch ([#52229](https://github.com/okou-ai/okou/issues/52229)) ([b2a9ccc](https://github.com/okou-ai/okou/commit/b2a9ccca11a564fec1a586f41b998c161c824671))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.892.4
    * @okouai/db bumped to 2.74.19
    * @okouai/pi-agent-runtime bumped to 1.52.128

## [2.151.5](https://github.com/okou-ai/okou/compare/api-v2.151.4...api-v2.151.5) (2026-12-01)


### Bug Fixes

* **api:** publish firewall oauth refresh results atomically ([#52202](https://github.com/okou-ai/okou/issues/52202)) ([0d8b942](https://github.com/okou-ai/okou/commit/0d8b942a104fb09715822d914f8d3da327f11a9c))


### Documentation

* rotate api and app changelogs for 2026-12 ([#52195](https://github.com/okou-ai/okou/issues/52195)) ([8bac3ee](https://github.com/okou-ai/okou/commit/8bac3ee3b97ca112d0eb7ceaa16b667132f355e2))


### Performance Improvements

* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.1
    * @okouai/core bumped to 8.892.3
    * @okouai/db bumped to 2.74.18
    * @okouai/pi-agent-runtime bumped to 1.52.127

## [2.151.4](https://github.com/okou-ai/okou/compare/api-v2.151.3...api-v2.151.4) (2026-12-01)


### Bug Fixes

* **api:** make concurrent run upload completion idempotent ([#52149](https://github.com/okou-ai/okou/issues/52149)) ([774262e](https://github.com/okou-ai/okou/commit/774262e19d6568d27c4e86d598778ebc51c26336))
* **api:** use the app callback for Notion OAuth starts ([#52161](https://github.com/okou-ai/okou/issues/52161)) ([59b1e69](https://github.com/okou-ai/okou/commit/59b1e698454ebfb650f894d60f6309ed854a5003))


### Performance Improvements

* **api:** attribute global model catalog read latency ([#52143](https://github.com/okou-ai/okou/issues/52143)) ([83f9732](https://github.com/okou-ai/okou/commit/83f97323de84807374c98baa782e2f5fcca163d8))
* **api:** sign isolated bundle URL misses locally ([#52146](https://github.com/okou-ai/okou/issues/52146)) ([d587ae6](https://github.com/okou-ai/okou/commit/d587ae60873fa43909538a4521c28b68cd01c408))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.149.0
    * @okouai/core bumped to 8.892.2
    * @okouai/db bumped to 2.74.17
    * @okouai/pi-agent-runtime bumped to 1.52.126

## [2.151.3](https://github.com/okou-ai/okou/compare/api-v2.151.2...api-v2.151.3) (2026-11-30)


### Bug Fixes

* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))


### Refactoring

* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.148.5
    * @okouai/core bumped to 8.892.1
    * @okouai/db bumped to 2.74.16
    * @okouai/pi-agent-runtime bumped to 1.52.125
