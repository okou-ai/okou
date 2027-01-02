# Changelog

## [0.160.1](https://github.com/okou-ai/okou/compare/ios-v0.160.0...ios-v0.160.1) (2027-01-02)


### Bug Fixes

* **ios:** honor catalog fast mode for grok 4.7 ([#62319](https://github.com/okou-ai/okou/issues/62319)) ([828a9a9](https://github.com/okou-ai/okou/commit/828a9a9d2e706ed2f2a62a0e83575f3a814dd7b5))
* **ios:** rename computers to devices in settings and the device directory ([#62299](https://github.com/okou-ai/okou/issues/62299)) ([b4faacb](https://github.com/okou-ai/okou/commit/b4faacbc5045f9b5a9cfecf575b040ec5ef0c126))
* **ios:** soften the Devices list scroll edge under the navigation bar ([#62306](https://github.com/okou-ai/okou/issues/62306)) ([080f856](https://github.com/okou-ai/okou/commit/080f85680420c215ffc5d9ebfd4877b7e13e7f09))
* remove query completeness and fragment restrictions on action and auth links ([#62304](https://github.com/okou-ai/okou/issues/62304)) ([fe988f6](https://github.com/okou-ai/okou/commit/fe988f6a7a690c0dc2e654c76c012a1db49110b7))

## [0.160.0](https://github.com/okou-ai/okou/compare/ios-v0.159.0...ios-v0.160.0) (2027-01-02)


### Features

* expire old approvals and add mac desktop approval popup ([#62172](https://github.com/okou-ai/okou/issues/62172)) ([9576dd4](https://github.com/okou-ai/okou/commit/9576dd498acd79d00634582207daa0024def2ac3))


### Bug Fixes

* **ui:** keep inline reference chips within line height across composer and user messages ([#62200](https://github.com/okou-ai/okou/issues/62200)) ([39406d5](https://github.com/okou-ai/okou/commit/39406d5d4b67596865666d54838cb8be8b3257c0))

## [0.159.0](https://github.com/okou-ai/okou/compare/ios-v0.158.1...ios-v0.159.0) (2027-01-02)


### Features

* **app:** redraw the product illustrations as one set ([#62186](https://github.com/okou-ai/okou/issues/62186)) ([f5fc950](https://github.com/okou-ai/okou/commit/f5fc9506e15a8c17c9fe2986bd4be3b9abfbbd31))
* **ios:** support personal grok subscriptions and chat models ([#62170](https://github.com/okou-ai/okou/issues/62170)) ([558dd10](https://github.com/okou-ai/okou/commit/558dd1069a42dfca90e74e860c477b0ec679cc93))
* **markdown:** render rich inline captions in image_list blocks ([#62147](https://github.com/okou-ai/okou/issues/62147)) ([e1785f5](https://github.com/okou-ai/okou/commit/e1785f5a2e99013ef258f34fd0395318e55596f4))


### Bug Fixes

* **ios:** keep voice message durations across chat handoff and cell reuse ([#62161](https://github.com/okou-ai/okou/issues/62161)) ([478c54b](https://github.com/okou-ai/okou/commit/478c54bdc7ffc8344cce0ce2442e0fabc3c62550))
* **mobile:** keep computer and connector cards stable during refresh ([#62067](https://github.com/okou-ai/okou/issues/62067)) ([68773db](https://github.com/okou-ai/okou/commit/68773dbcd2e67a9b59fc146789b94f15bd94a473))


### Refactoring

* remove expired deployment compatibility ([#62155](https://github.com/okou-ai/okou/issues/62155)) ([050282e](https://github.com/okou-ai/okou/commit/050282eb6fb7ba92d19276efb9fb6c40ef13f35b))

## [0.158.1](https://github.com/okou-ai/okou/compare/ios-v0.158.0...ios-v0.158.1) (2027-01-01)


### Bug Fixes

* **ios:** keep answers steady when toggling work history ([#62142](https://github.com/okou-ai/okou/issues/62142)) ([5545602](https://github.com/okou-ai/okou/commit/5545602969872556e09ef8fdb9f2008b6df6390c))
* **ios:** keep image previews zoomable while originals load ([#62144](https://github.com/okou-ai/okou/issues/62144)) ([79c4809](https://github.com/okou-ai/okou/commit/79c48095c091c8b54d28676d022a3bfde7d73772))
* **ios:** keep voice input recording across audio route changes ([#62145](https://github.com/okou-ai/okou/issues/62145)) ([27c5df2](https://github.com/okou-ai/okou/commit/27c5df2c5ce43f8d8d003636e73622b203ff8b94))
* **ios:** raise live voice waveform sample cap to fill full tray ([#62129](https://github.com/okou-ai/okou/issues/62129)) ([6d3d122](https://github.com/okou-ai/okou/commit/6d3d12201c6fae5936c528adc7edd9fee0679535))

## [0.158.0](https://github.com/okou-ai/okou/compare/ios-v0.157.0...ios-v0.158.0) (2027-01-01)


### Features

* unify composer input item chips across web, ios, and android ([#62104](https://github.com/okou-ai/okou/issues/62104)) ([9645c1b](https://github.com/okou-ai/okou/commit/9645c1bc24cb8d7c06a58d60e02ba643992133c2))


### Bug Fixes

* preserve mounted editors and attachments during realtime draft sync ([#62103](https://github.com/okou-ai/okou/issues/62103)) ([e715e5a](https://github.com/okou-ai/okou/commit/e715e5a5d4e1160a44f5c4f377ad141df2d2b292))

## [0.157.0](https://github.com/okou-ai/okou/compare/ios-v0.156.6...ios-v0.157.0) (2027-01-01)


### Features

* unify global event sourcing sync frontier across clients ([#62053](https://github.com/okou-ai/okou/issues/62053)) ([86fba54](https://github.com/okou-ai/okou/commit/86fba54776b878e7df471e1f25a10ab0ef5a6c74))

## [0.156.6](https://github.com/okou-ai/okou/compare/ios-v0.156.5...ios-v0.156.6) (2027-01-01)


### Bug Fixes

* **ios:** keep cached chats quiet and show one composer error ([#62059](https://github.com/okou-ai/okou/issues/62059)) ([f45c46a](https://github.com/okou-ai/okou/commit/f45c46a760b1d74848ce6cc9d61e5e74213747d9))


### Refactoring

* **ios:** let ably drive workspace recovery without read retries ([#62063](https://github.com/okou-ai/okou/issues/62063)) ([b7e18f3](https://github.com/okou-ai/okou/commit/b7e18f3d8f97bc9ffb8a0a0588302f547a785787))

## [0.156.5](https://github.com/okou-ai/okou/compare/ios-v0.156.4...ios-v0.156.5) (2027-01-01)


### Bug Fixes

* **ios:** center the session restore screen in the window ([#62056](https://github.com/okou-ai/okou/issues/62056)) ([cf76f2a](https://github.com/okou-ai/okou/commit/cf76f2a0fe3ef342d9b744d926e4f4b2d0f3fe94))
* **ios:** keep weak network sync feedback quiet and dismissible ([#62041](https://github.com/okou-ai/okou/issues/62041)) ([3cc0357](https://github.com/okou-ai/okou/commit/3cc03578ae7455ab1e4cd971c1f4d0caa0815dca))

## [0.156.4](https://github.com/okou-ai/okou/compare/ios-v0.156.3...ios-v0.156.4) (2027-01-01)


### Refactoring

* **devices:** render owned devices from event sourcing and decouple shared and presence ([#62023](https://github.com/okou-ai/okou/issues/62023)) ([6c65397](https://github.com/okou-ai/okou/commit/6c653972525c9d1730288640c4e3500feff67df2))

## [0.156.3](https://github.com/okou-ai/okou/compare/ios-v0.156.2...ios-v0.156.3) (2026-12-31)


### Refactoring

* remove retired api routes and obsolete assertions ([#61902](https://github.com/okou-ai/okou/issues/61902)) ([e982ab9](https://github.com/okou-ai/okou/commit/e982ab914e227fa29834893482de63451a985723))

## [0.156.2](https://github.com/okou-ai/okou/compare/ios-v0.156.1...ios-v0.156.2) (2026-12-31)


### Bug Fixes

* clarify chat approval status and connector permissions across clients ([#61871](https://github.com/okou-ai/okou/issues/61871)) ([f60ccbf](https://github.com/okou-ai/okou/commit/f60ccbf1090771d357804a9c5a07c4094693f65c))
* **ios:** refresh open connector settings after member sync ([#61875](https://github.com/okou-ai/okou/issues/61875)) ([e45d1ca](https://github.com/okou-ai/okou/commit/e45d1caeab05f66be8606a400ba087240d19b2db))
* open chat links without retired approval routing rules ([#61873](https://github.com/okou-ai/okou/issues/61873)) ([3448363](https://github.com/okou-ai/okou/commit/344836325344fd9a236d563e6ef10ffb3f6d373c))

## [0.156.1](https://github.com/okou-ai/okou/compare/ios-v0.156.0...ios-v0.156.1) (2026-12-31)


### Bug Fixes

* **app:** show device access and controls on local agent mentions ([#61815](https://github.com/okou-ai/okou/issues/61815)) ([ff9d980](https://github.com/okou-ai/okou/commit/ff9d980232942511d5a6c7ddc85cb77d98d38bd3))
* **chat:** keep action links in new windows and route approvals through the server ([#61813](https://github.com/okou-ai/okou/issues/61813)) ([c150b77](https://github.com/okou-ai/okou/commit/c150b773ec8ee170b1e045b05048939ccdc2b4fe))
* **ci:** require internal and external availability for testflight upgrades ([#61844](https://github.com/okou-ai/okou/issues/61844)) ([460f6d6](https://github.com/okou-ai/okou/commit/460f6d6d2bb75114075734bd2bed271e21f9e354))


### Refactoring

* identify local agent sessions by device and name ([#61851](https://github.com/okou-ai/okou/issues/61851)) ([8c8c797](https://github.com/okou-ai/okou/commit/8c8c79759c0b9751524ccfa8c491043885cce801))
* retire composer voice dictation ([#61862](https://github.com/okou-ai/okou/issues/61862)) ([899e6c7](https://github.com/okou-ai/okou/commit/899e6c7ec46906c0e834594d104fa503d1c6cbd9))

## [0.156.0](https://github.com/okou-ai/okou/compare/ios-v0.155.4...ios-v0.156.0) (2026-12-31)


### Features

* review google workspace actions missing from official mcp tools ([#61810](https://github.com/okou-ai/okou/issues/61810)) ([4ab3a19](https://github.com/okou-ai/okou/commit/4ab3a19c0f374afcddc3c5a9f2825731c662e4ac))


### Bug Fixes

* **chat:** release voice composers on optimistic send ([#61794](https://github.com/okou-ai/okou/issues/61794)) ([d5ba074](https://github.com/okou-ai/okou/commit/d5ba074da61fe194733ec433ead7094b24999168))
* close the retired device approval path and remove stale approval clients ([#61795](https://github.com/okou-ai/okou/issues/61795)) ([32ca78b](https://github.com/okou-ai/okou/commit/32ca78b87265bb639538d14666381d52c758339c))


### Refactoring

* retire the built-in connector sync feature switch ([#61811](https://github.com/okou-ai/okou/issues/61811)) ([8d694bb](https://github.com/okou-ai/okou/commit/8d694bb63d65a36580516d3064a6f910cebabd1d))

## [0.155.4](https://github.com/okou-ai/okou/compare/ios-v0.155.3...ios-v0.155.4) (2026-12-31)


### Refactoring

* retire the personal device sync feature switch ([#61796](https://github.com/okou-ai/okou/issues/61796)) ([96ea30a](https://github.com/okou-ai/okou/commit/96ea30ad8e96457e3e8025944427d1cb6e56209b))

## [0.155.3](https://github.com/okou-ai/okou/compare/ios-v0.155.2...ios-v0.155.3) (2026-12-31)


### Bug Fixes

* show verified approval scope and decision receipts across chat clients ([#61772](https://github.com/okou-ai/okou/issues/61772)) ([42acb04](https://github.com/okou-ai/okou/commit/42acb0434cc15fb177bab3254b8b29422fae1859))

## [0.155.2](https://github.com/okou-ai/okou/compare/ios-v0.155.1...ios-v0.155.2) (2026-12-31)


### Refactoring

* **chat:** roll out media galleries and retire the feature switch ([#61182](https://github.com/okou-ai/okou/issues/61182)) ([35b4f98](https://github.com/okou-ai/okou/commit/35b4f98260e577dc490ff593c7a21dd7583213aa))

## [0.155.1](https://github.com/okou-ai/okou/compare/ios-v0.155.0...ios-v0.155.1) (2026-12-31)


### Refactoring

* retire legacy approval flows in favor of chat actions ([#61628](https://github.com/okou-ai/okou/issues/61628)) ([482cb96](https://github.com/okou-ai/okou/commit/482cb967bcc5e6df3d4bd22bfeffc509d0551153))

## [0.155.0](https://github.com/okou-ai/okou/compare/ios-v0.154.0...ios-v0.155.0) (2026-12-31)


### Features

* enable personal device sync and rank shared computers alongside owned devices ([#61764](https://github.com/okou-ai/okou/issues/61764)) ([169b5c6](https://github.com/okou-ai/okou/commit/169b5c62b75c13fdaa2acea934c7587154af1e2c))

## [0.154.0](https://github.com/okou-ai/okou/compare/ios-v0.153.0...ios-v0.154.0) (2026-12-31)


### Features

* gate google calendar and contacts agent access on official mcp ([#61735](https://github.com/okou-ai/okou/issues/61735)) ([8aeabe1](https://github.com/okou-ai/okou/commit/8aeabe122e82aa32ebbd5dc917229cc155d0ba63))

## [0.153.0](https://github.com/okou-ai/okou/compare/ios-v0.152.0...ios-v0.153.0) (2026-12-31)


### Features

* sync artifact favorites per workspace member across clients ([#61671](https://github.com/okou-ai/okou/issues/61671)) ([45be131](https://github.com/okou-ai/okou/commit/45be1318d1806d53b12d9dc61618cd4080b5f9b6))

## [0.152.0](https://github.com/okou-ai/okou/compare/ios-v0.151.0...ios-v0.152.0) (2026-12-31)


### Features

* **app:** show live local agent sessions in the workspace sidebar ([#61698](https://github.com/okou-ai/okou/issues/61698)) ([add1344](https://github.com/okou-ai/okou/commit/add13443c75efa5810d1e5f532dbb950e46d99f2))


### Bug Fixes

* **ci:** restore all deployment inputs after partial release retries ([#61728](https://github.com/okou-ai/okou/issues/61728)) ([6b513d0](https://github.com/okou-ai/okou/commit/6b513d0a1f2d950af11244b0d8aca31d8560f32c))

## [0.151.0](https://github.com/okou-ai/okou/compare/ios-v0.150.0...ios-v0.151.0) (2026-12-31)


### Features

* rank local artifact mentions by chat, project and recent edits ([#61708](https://github.com/okou-ai/okou/issues/61708)) ([3ad9622](https://github.com/okou-ai/okou/commit/3ad96220b33e4d2f3808f65b5607941ecc7f6606))


### Refactoring

* join personal device checkpoints with live access across clients ([#61655](https://github.com/okou-ai/okou/issues/61655)) ([d7aca89](https://github.com/okou-ai/okou/commit/d7aca89889e1e930afed6d9643517201852e736a))

## [0.150.0](https://github.com/okou-ai/okou/compare/ios-v0.149.0...ios-v0.150.0) (2026-12-31)


### Features

* group approval details and submit approvals inline across clients ([#61666](https://github.com/okou-ai/okou/issues/61666)) ([eded9de](https://github.com/okou-ai/okou/commit/eded9de5d29251b107090e995306eaff4792d149))


### Refactoring

* unify the google rollout for gmail, drive and slides ([#61150](https://github.com/okou-ai/okou/issues/61150)) ([9eb6acb](https://github.com/okou-ai/okou/commit/9eb6acbb4c9427d21adfff0459774e1763c38a42))
* use the personal artifact directory on all clients ([#61629](https://github.com/okou-ai/okou/issues/61629)) ([9d49d67](https://github.com/okou-ai/okou/commit/9d49d67de77a5aa1ce5fc9dc359b849b55c46572))

## [0.149.0](https://github.com/okou-ai/okou/compare/ios-v0.148.0...ios-v0.149.0) (2026-12-31)


### Features

* sync built-in connector accounts and permissions from member event streams ([#61589](https://github.com/okou-ai/okou/issues/61589)) ([25308cb](https://github.com/okou-ai/okou/commit/25308cbed82a46608e0c0706d9b74cd867c3f120))
* sync personal remote devices across web, ios and android ([#61588](https://github.com/okou-ai/okou/issues/61588)) ([ae3fb69](https://github.com/okou-ai/okou/commit/ae3fb69504b780083d6b20b0b43502ddaf4e7ebe))

## [0.148.0](https://github.com/okou-ai/okou/compare/ios-v0.147.1...ios-v0.148.0) (2026-12-30)


### Features

* sync personal artifact lists across web, ios and android ([#61505](https://github.com/okou-ai/okou/issues/61505)) ([83eb526](https://github.com/okou-ai/okou/commit/83eb5260fae09f5cf79828e34debcd25bca24fa0))
* unify chat approval requests across clients ([#61503](https://github.com/okou-ai/okou/issues/61503)) ([f296456](https://github.com/okou-ai/okou/commit/f296456cdace080f9b03033093639b647bd74c79))

## [0.147.1](https://github.com/okou-ai/okou/compare/ios-v0.147.0...ios-v0.147.1) (2026-12-30)


### Refactoring

* retire nine fully rolled out feature switches ([#61433](https://github.com/okou-ai/okou/issues/61433)) ([7fbaef3](https://github.com/okou-ai/okou/commit/7fbaef3009b8f13a1f52335e321a19936b413709))

## [0.147.0](https://github.com/okou-ai/okou/compare/ios-v0.146.0...ios-v0.147.0) (2026-12-30)


### Features

* **image:** replace qwen image 3 with qwen image 3.5 on fal ([#61445](https://github.com/okou-ai/okou/issues/61445)) ([450bdcc](https://github.com/okou-ai/okou/commit/450bdccfc660841f4a4b2be0884b4c9047a9ef7e))

## [0.146.0](https://github.com/okou-ai/okou/compare/ios-v0.145.4...ios-v0.146.0) (2026-12-30)


### Features

* **app:** gate the client rename from workflows to skills ([#61451](https://github.com/okou-ai/okou/issues/61451)) ([8e36cb0](https://github.com/okou-ai/okou/commit/8e36cb04f6dd1d7f5770033d13fc060f240cae02))

## [0.145.4](https://github.com/okou-ai/okou/compare/ios-v0.145.3...ios-v0.145.4) (2026-12-30)


### CI

* **ios:** keep trusted queue builds eligible as main advances ([#61431](https://github.com/okou-ai/okou/issues/61431)) ([f6f09f8](https://github.com/okou-ai/okou/commit/f6f09f83bfea3c38033e1f96857848c90033c4d6))

## [0.145.3](https://github.com/okou-ai/okou/compare/ios-v0.145.2...ios-v0.145.3) (2026-12-30)


### Bug Fixes

* explain regional restrictions when linking a codex subscription ([#61340](https://github.com/okou-ai/okou/issues/61340)) ([460ca13](https://github.com/okou-ai/okou/commit/460ca13c2f1818cd9ecee64a7250e463e2715a03))

## [0.145.2](https://github.com/okou-ai/okou/compare/ios-v0.145.1...ios-v0.145.2) (2026-12-30)


### Bug Fixes

* **ios:** prevent late for you refreshes from overriding suggestions ([#61305](https://github.com/okou-ai/okou/issues/61305)) ([cac8f8b](https://github.com/okou-ai/okou/commit/cac8f8b2a855edd8ed76cceabee960c7e762a8b4))

## [0.145.1](https://github.com/okou-ai/okou/compare/ios-v0.145.0...ios-v0.145.1) (2026-12-30)


### Bug Fixes

* **ios:** enforce required updates in for you summary, read receipts and reflection ([#61303](https://github.com/okou-ai/okou/issues/61303)) ([68f6619](https://github.com/okou-ai/okou/commit/68f66195e294205d151c3cf3eadfc3e658445244))

## [0.145.0](https://github.com/okou-ai/okou/compare/ios-v0.144.1...ios-v0.145.0) (2026-12-30)


### Features

* **ios:** choose templates for slides, websites and images in a new chat ([#61254](https://github.com/okou-ai/okou/issues/61254)) ([9312fc8](https://github.com/okou-ai/okou/commit/9312fc8f812232a7ba09dae7db65510f7507c486))

## [0.144.1](https://github.com/okou-ai/okou/compare/ios-v0.144.0...ios-v0.144.1) (2026-12-29)


### Bug Fixes

* **ios:** keep image preview actions visible while originals load ([#61194](https://github.com/okou-ai/okou/issues/61194)) ([f9ffe0c](https://github.com/okou-ai/okou/commit/f9ffe0c51d91883479f5b06912e173883cded7ef))
* **ios:** keep the chat composer in sync with keyboard motion ([#61195](https://github.com/okou-ai/okou/issues/61195)) ([5522245](https://github.com/okou-ai/okou/commit/55222453384f880a4da0c52986bc526ba763e02b))

## [0.144.0](https://github.com/okou-ai/okou/compare/ios-v0.143.2...ios-v0.144.0) (2026-12-29)


### Features

* order sidebar recents by latest run end ([#61181](https://github.com/okou-ai/okou/issues/61181)) ([2fdb528](https://github.com/okou-ai/okou/commit/2fdb5286c94423eeba848659ef570202288962a9))


### Bug Fixes

* **ios:** keep automation enable confirmation when reminder dismissal fails ([#61111](https://github.com/okou-ai/okou/issues/61111)) ([1ac6330](https://github.com/okou-ai/okou/commit/1ac63302775fff7a79d0e99617269f2be052b4c5))


### Performance Improvements

* **ios:** skip character rebuilding when typing around inline references ([#61132](https://github.com/okou-ai/okou/issues/61132)) ([fee341d](https://github.com/okou-ai/okou/commit/fee341da9c5e571e670b4e1cdb8c9bfeb3cc23f3))

## [0.143.2](https://github.com/okou-ai/okou/compare/ios-v0.143.1...ios-v0.143.2) (2026-12-29)


### Bug Fixes

* **ios:** keep widget update times tied to published chats ([#61114](https://github.com/okou-ai/okou/issues/61114)) ([2520e11](https://github.com/okou-ai/okou/commit/2520e113d625060288e090a49c4c59be85946f97))
* **ios:** preserve concurrent drafts after a failed send ([#61102](https://github.com/okou-ai/okou/issues/61102)) ([977f90d](https://github.com/okou-ai/okou/commit/977f90db6ac8524962b4a5b15e32f55f3b245969))
* **mobile:** show use at the end of expanded follow-up suggestions ([#61081](https://github.com/okou-ai/okou/issues/61081)) ([442c0ab](https://github.com/okou-ai/okou/commit/442c0ab460ea6ff86b66cd44c70b1c0abead4956))


### Refactoring

* **api:** retire project-scoped artifact lookups after the ios upgrade ([#61033](https://github.com/okou-ai/okou/issues/61033)) ([dcc3cfe](https://github.com/okou-ai/okou/commit/dcc3cfe3594a3ddaf40fdebeeaf7b2c98ac15fd7))

## [0.143.1](https://github.com/okou-ai/okou/compare/ios-v0.143.0...ios-v0.143.1) (2026-12-29)


### Bug Fixes

* align connector authorization and permission reviews across clients ([#60909](https://github.com/okou-ai/okou/issues/60909)) ([b6abcf7](https://github.com/okou-ai/okou/commit/b6abcf7da3239482d52b58840d1fc6b561c26e36)) [#60754](https://github.com/okou-ai/okou/issues/60754)

## [0.143.0](https://github.com/okou-ai/okou/compare/ios-v0.142.6...ios-v0.143.0) (2026-12-29)


### Features

* remove remote device and workspace member caps ([#60969](https://github.com/okou-ai/okou/issues/60969)) ([9d64d60](https://github.com/okou-ai/okou/commit/9d64d600f022debed7a1abd5cd7713f43419b0bb))
* show for you reflections as open letters on web and mobile ([#60936](https://github.com/okou-ai/okou/issues/60936)) ([697568e](https://github.com/okou-ai/okou/commit/697568e1ff0c9b251e5202dd10d7d677d663c173))

## [0.142.6](https://github.com/okou-ai/okou/compare/ios-v0.142.5...ios-v0.142.6) (2026-12-29)


### Bug Fixes

* **ios:** localize chat activity status for display and voiceover ([#60876](https://github.com/okou-ai/okou/issues/60876)) ([ab860fe](https://github.com/okou-ai/okou/commit/ab860febde88931994b04307b61470e8f2bc6a1f))

## [0.142.5](https://github.com/okou-ai/okou/compare/ios-v0.142.4...ios-v0.142.5) (2026-12-29)


### Bug Fixes

* **ios:** confirm before discarding unsent fork notes ([#60874](https://github.com/okou-ai/okou/issues/60874)) ([e145361](https://github.com/okou-ai/okou/commit/e14536140d73a2e5987ba14bf5d9f00e9f57cf1f))

## [0.142.4](https://github.com/okou-ai/okou/compare/ios-v0.142.3...ios-v0.142.4) (2026-12-29)


### CI

* **ios:** verify five queue predecessors with bounded mini api reads ([#60836](https://github.com/okou-ai/okou/issues/60836)) ([0275cb9](https://github.com/okou-ai/okou/commit/0275cb91fbfa1a205936d7ef9babc9fdbc9e42d8))

## [0.142.3](https://github.com/okou-ai/okou/compare/ios-v0.142.2...ios-v0.142.3) (2026-12-29)


### Bug Fixes

* keep the privacy screen active during remote desktop handoff ([#60541](https://github.com/okou-ai/okou/issues/60541)) ([c57cca3](https://github.com/okou-ai/okou/commit/c57cca3188b6d281d6c75a80a2efc3ca3f2daa03))

## [0.142.2](https://github.com/okou-ai/okou/compare/ios-v0.142.1...ios-v0.142.2) (2026-12-28)


### Bug Fixes

* **app:** keep optional client work from blocking uploads and chat actions ([#60715](https://github.com/okou-ai/okou/issues/60715)) ([7aca701](https://github.com/okou-ai/okou/commit/7aca70109cbb61012592d2d7ade2e8f866706d87))
* **mobile:** align sharing and banking, retire shell cards and clarify gmail errors ([#60700](https://github.com/okou-ai/okou/issues/60700)) ([8c9b9c5](https://github.com/okou-ai/okou/commit/8c9b9c5ad4ea85758cc461d819cd4ccff9dfafbe))

## [0.142.1](https://github.com/okou-ai/okou/compare/ios-v0.142.0...ios-v0.142.1) (2026-12-28)


### Bug Fixes

* **ios:** verify uploads from batched main pushes ([#60646](https://github.com/okou-ai/okou/issues/60646)) ([bf02d42](https://github.com/okou-ai/okou/commit/bf02d42c3a5f6066b4e6aa96165c8f106c213b18))
* **mobile:** keep mixed gallery photos and video posters aligned ([#60656](https://github.com/okou-ai/okou/issues/60656)) ([bbd3a01](https://github.com/okou-ai/okou/commit/bbd3a012e4b4db944efc4d575109cdf9726f27ba))

## [0.142.0](https://github.com/okou-ai/okou/compare/ios-v0.141.2...ios-v0.142.0) (2026-12-28)


### Features

* **connectors:** isolate drive and slides rollouts and unify gmail access ([#60518](https://github.com/okou-ai/okou/issues/60518)) ([72c9d23](https://github.com/okou-ai/okou/commit/72c9d23481fb71cbb3b9308486483fea1ba70080))

## [0.141.2](https://github.com/okou-ai/okou/compare/ios-v0.141.1...ios-v0.141.2) (2026-12-28)


### Bug Fixes

* **chat:** restart attachment uploads on the last transfer attempt ([#60531](https://github.com/okou-ai/okou/issues/60531)) ([eb5e753](https://github.com/okou-ai/okou/commit/eb5e7537d7f121fb1ff7d5b85db4b487c24b6ee2)) [#60445](https://github.com/okou-ai/okou/issues/60445)
* **ios:** show video buffering and keep the play button visible without a poster ([#60587](https://github.com/okou-ai/okou/issues/60587)) ([9e85e4c](https://github.com/okou-ai/okou/commit/9e85e4c79efff856c91a80a7ca42f6b4dccb2bdc))


### Refactoring

* remove markdown html preview feature switch ([#60592](https://github.com/okou-ai/okou/issues/60592)) ([bd29e06](https://github.com/okou-ai/okou/commit/bd29e06a95a07e232beb11d91da97ab305778fa1))

## [0.141.1](https://github.com/okou-ai/okou/compare/ios-v0.141.0...ios-v0.141.1) (2026-12-28)


### Bug Fixes

* **ios:** disable sentry app hang tracking ([#60512](https://github.com/okou-ai/okou/issues/60512)) ([5c3d7da](https://github.com/okou-ai/okou/commit/5c3d7da6424f488199d22da5445cdf83012e418e))

## [0.141.0](https://github.com/okou-ai/okou/compare/ios-v0.140.1...ios-v0.141.0) (2026-12-28)


### Features

* **preview:** use the shared api gateway for pull requests and staging ([#60395](https://github.com/okou-ai/okou/issues/60395)) ([561fd48](https://github.com/okou-ai/okou/commit/561fd4824d95173e72d2218f9da847bf3f84b985))


### Bug Fixes

* **release:** build pinned agent tools and finish testflight publication on upload ([#60467](https://github.com/okou-ai/okou/issues/60467)) ([8bef5cc](https://github.com/okou-ai/okou/commit/8bef5ccac66ef97ce9f888d5eb0315150beed72e))

## [0.140.1](https://github.com/okou-ai/okou/compare/ios-v0.140.0...ios-v0.140.1) (2026-12-28)


### Bug Fixes

* **ios:** match ipad hover highlights on chat header menus ([#60424](https://github.com/okou-ai/okou/issues/60424)) ([2834b73](https://github.com/okou-ai/okou/commit/2834b7366e40923651db45816f059df5a2844e24))

## [0.140.0](https://github.com/okou-ai/okou/compare/ios-v0.139.1...ios-v0.140.0) (2026-12-28)


### Features

* open local coding agents from the device panel ([#60333](https://github.com/okou-ai/okou/issues/60333)) ([8e37dba](https://github.com/okou-ai/okou/commit/8e37dba992b3cd4fcf68e9ee0478399b7d7dc1f5))

## [0.139.1](https://github.com/okou-ai/okou/compare/ios-v0.139.0...ios-v0.139.1) (2026-12-27)


### Bug Fixes

* **ios:** match iPad hover highlights to button shapes ([#60335](https://github.com/okou-ai/okou/issues/60335)) ([b4ba5d2](https://github.com/okou-ai/okou/commit/b4ba5d23acdd37ab9964d7d572bad18da79baec2))

## [0.139.0](https://github.com/okou-ai/okou/compare/ios-v0.138.0...ios-v0.139.0) (2026-12-27)


### Features

* **chat:** upload compressed voice messages while recording ([#60277](https://github.com/okou-ai/okou/issues/60277)) ([00a714c](https://github.com/okou-ai/okou/commit/00a714c487b0d290b92b5b7e359d322972c73905))
* **mobile:** choose a computer folder when creating a project ([#60155](https://github.com/okou-ai/okou/issues/60155)) ([4dae77f](https://github.com/okou-ai/okou/commit/4dae77f33d5c228d8b1636914ae4d0d8cf86725b))


### Bug Fixes

* **android:** preserve concurrent drafts when autosaving after a rejected send ([#60180](https://github.com/okou-ai/okou/issues/60180)) ([8138874](https://github.com/okou-ai/okou/commit/81388746a3b19881a0ed331d34b0ed4c07d4c9eb))
* **api:** bind connector oauth completion to the initiating user and client ([#60271](https://github.com/okou-ai/okou/issues/60271)) ([157a17e](https://github.com/okou-ai/okou/commit/157a17ecc628283a3b3c4c354631802300dcb35a))
* **connectors:** finish oauth in the originating browser or app ([#60311](https://github.com/okou-ai/okou/issues/60311)) ([0ad2f66](https://github.com/okou-ai/okou/commit/0ad2f6680222a2503a8936e14724eb17749ba383))


### Refactoring

* **platform:** keep api clients out of query state ([#60216](https://github.com/okou-ai/okou/issues/60216)) ([eb82d92](https://github.com/okou-ai/okou/commit/eb82d92ec14c0226780586176cea88afbf57fd10))

## [0.138.0](https://github.com/okou-ai/okou/compare/ios-v0.137.0...ios-v0.138.0) (2026-12-27)


### Features

* add a voice-only recording option to chat composers ([#60237](https://github.com/okou-ai/okou/issues/60237)) ([96e09b5](https://github.com/okou-ai/okou/commit/96e09b510e3365f090bf8213d47c04e85680c2b4))
* **app:** hide okou avatars in chat replies behind an alpha switch ([#60221](https://github.com/okou-ai/okou/issues/60221)) ([21ac5b0](https://github.com/okou-ai/okou/commit/21ac5b01d01267ca478af2db5518563e8e1ada75))

## [0.137.0](https://github.com/okou-ai/okou/compare/ios-v0.136.0...ios-v0.137.0) (2026-12-27)


### Features

* show sandbox cli versions in the model picker on web, ios and android ([#60217](https://github.com/okou-ai/okou/issues/60217)) ([8c1cfcd](https://github.com/okou-ai/okou/commit/8c1cfcd2a2d807fb2dd1fc5ee5943fc66d7a36df))


### Bug Fixes

* **ios:** show cloud browser availability before the first message ([#60175](https://github.com/okou-ai/okou/issues/60175)) ([69e69f5](https://github.com/okou-ai/okou/commit/69e69f57005273fd8f75f454ebcb5aa83d3206bb))

## [0.136.0](https://github.com/okou-ai/okou/compare/ios-v0.135.2...ios-v0.136.0) (2026-12-26)


### Features

* **mobile:** show this phone top section on android and add phone artwork ([#59944](https://github.com/okou-ai/okou/issues/59944)) ([968aeb6](https://github.com/okou-ai/okou/commit/968aeb6144bf6ae53e24e7710685b7b9c5445787))


### Bug Fixes

* **ios:** report main app hangs to sentry ([#59947](https://github.com/okou-ai/okou/issues/59947)) ([7f9b6aa](https://github.com/okou-ai/okou/commit/7f9b6aad658fd335e10755d777986159359348aa))
* **ios:** show cloud browser availability in existing chats ([#60108](https://github.com/okou-ai/okou/issues/60108)) ([659abcb](https://github.com/okou-ai/okou/commit/659abcb3c4f2e762c6b51cd0a3c5bcccd37dcdc7))
* **mobile:** count visible projects when deciding whether the inbox is empty ([#60025](https://github.com/okou-ai/okou/issues/60025)) ([1621b7e](https://github.com/okou-ai/okou/commit/1621b7edfb192ec4d3c4dec0bcaee3083d4ddad9))

## [0.135.2](https://github.com/okou-ai/okou/compare/ios-v0.135.1...ios-v0.135.2) (2026-12-26)


### Bug Fixes

* **ios:** keep the last selection handle visible above reply actions ([#59938](https://github.com/okou-ai/okou/issues/59938)) ([120682e](https://github.com/okou-ai/okou/commit/120682e9f409c7a9a861e8165867d75097c9a254))
* **ios:** use minimal window controls on iPad ([#59941](https://github.com/okou-ai/okou/issues/59941)) ([fb33114](https://github.com/okou-ai/okou/commit/fb33114cb60fd42441a0aa16d7720390824aa931))

## [0.135.1](https://github.com/okou-ai/okou/compare/ios-v0.135.0...ios-v0.135.1) (2026-12-26)


### Bug Fixes

* **ios:** add native iPad pointer feedback to custom controls ([#59897](https://github.com/okou-ai/okou/issues/59897)) ([364a66f](https://github.com/okou-ai/okou/commit/364a66f261cdf63faff3fa6033147e711b0ffc82))
* **ios:** keep final replies below late-confirmed follow-ups ([#59896](https://github.com/okou-ai/okou/issues/59896)) ([fafe166](https://github.com/okou-ai/okou/commit/fafe1661fa99ea46aa2807b89ce8aa87475d165e))

## [0.135.0](https://github.com/okou-ai/okou/compare/ios-v0.134.1...ios-v0.135.0) (2026-12-26)


### Features

* enable uniform capability-driven android host support across clients ([#59855](https://github.com/okou-ai/okou/issues/59855)) ([8a5ea73](https://github.com/okou-ai/okou/commit/8a5ea73ea3656ddcc836e17a4b477f76ff900e38))
* **ios:** use a native split view for the ipad workspace ([#59849](https://github.com/okou-ai/okou/issues/59849)) ([bd9ee7d](https://github.com/okou-ai/okou/commit/bd9ee7d53ff81f83439ba9907f708b83207ef170))

## [0.134.1](https://github.com/okou-ai/okou/compare/ios-v0.134.0...ios-v0.134.1) (2026-12-25)


### Bug Fixes

* **ios:** give new message the same sidebar gaps as on iphone ([#59840](https://github.com/okou-ai/okou/issues/59840)) ([f585589](https://github.com/okou-ai/okou/commit/f585589eb9b0728a41ec1d4e7cfe5e38ef680ed0))
* **ios:** group sidebar controls and keep chat centered during toggles ([#59837](https://github.com/okou-ai/okou/issues/59837)) ([183bf6b](https://github.com/okou-ai/okou/commit/183bf6b669ff8a4eedf41a76cbee938c4439eca5))
* **ios:** keep sidebar chat titles on one line ([#59826](https://github.com/okou-ai/okou/issues/59826)) ([96e49cb](https://github.com/okou-ai/okou/commit/96e49cbb8cc43571232a9fae1e2d71883ed9743c))
* **ios:** keep the ipad sidebar footer transparent and pinned ([#59828](https://github.com/okou-ai/okou/issues/59828)) ([31b83a1](https://github.com/okou-ai/okou/commit/31b83a13f9a14422d5024d4067b6035509945fe9))
* **ios:** prevent a chat height preference crash during asynchronous rendering ([#59846](https://github.com/okou-ai/okou/issues/59846)) ([286280c](https://github.com/okou-ai/okou/commit/286280c2e2ae1564c0790a1682de978877a27462))
* **ios:** send chat messages with hardware return ([#59838](https://github.com/okou-ai/okou/issues/59838)) ([c56d83d](https://github.com/okou-ai/okou/commit/c56d83dc4be6e20a6dd255178896322ac8318cef))


### Performance Improvements

* **ci:** decouple mobile design-doc audit and tighten docs/native ci routing ([#59810](https://github.com/okou-ai/okou/issues/59810)) ([7acd92f](https://github.com/okou-ai/okou/commit/7acd92f52bec388b04455bc105fe06ede75a7445))

## [0.134.0](https://github.com/okou-ai/okou/compare/ios-v0.133.0...ios-v0.134.0) (2026-12-25)


### Features

* **ios:** add native ipad support to the existing app ([#59759](https://github.com/okou-ai/okou/issues/59759)) ([b4f6c2d](https://github.com/okou-ai/okou/commit/b4f6c2d6fb3e663ae455ee7fe4e90d573e5d9488))

## [0.133.0](https://github.com/okou-ai/okou/compare/ios-v0.132.0...ios-v0.133.0) (2026-12-25)


### Features

* **ios:** control remote mac privacy screens from control center ([#59749](https://github.com/okou-ai/okou/issues/59749)) ([9adedcd](https://github.com/okou-ai/okou/commit/9adedcdb4dba99c0ce4c262ca6ddb613fab34ced))

## [0.132.0](https://github.com/okou-ai/okou/compare/ios-v0.131.7...ios-v0.132.0) (2026-12-25)


### Features

* **ios:** adapt the chat workspace to iphone duo ([#59476](https://github.com/okou-ai/okou/issues/59476)) ([8936067](https://github.com/okou-ai/okou/commit/8936067859b35c28117173e59da512cc929d25ed))

## [0.131.7](https://github.com/okou-ai/okou/compare/ios-v0.131.6...ios-v0.131.7) (2026-12-25)


### CI

* **ios:** limit inherited staging compiler cache history ([#59653](https://github.com/okou-ai/okou/issues/59653)) ([b0c6dce](https://github.com/okou-ai/okou/commit/b0c6dce7f5dfc2ec2fe7948351490ce17d0619d1))

## [0.131.6](https://github.com/okou-ai/okou/compare/ios-v0.131.5...ios-v0.131.6) (2026-12-25)


### Bug Fixes

* align multilingual greeting segmentation, typography, and entrance performance ([#59610](https://github.com/okou-ai/okou/issues/59610)) ([4b81183](https://github.com/okou-ai/okou/commit/4b8118332269424d31cdb449d4e8ab9e73d2cf78))

## [0.131.5](https://github.com/okou-ai/okou/compare/ios-v0.131.4...ios-v0.131.5) (2026-12-25)


### Bug Fixes

* **chat:** simplify gmail approval cards across clients ([#59544](https://github.com/okou-ai/okou/issues/59544)) ([fb8ae1e](https://github.com/okou-ai/okou/commit/fb8ae1e5ec5bcf6d80fccebdd19ee20649d616b0))

## [0.131.4](https://github.com/okou-ai/okou/compare/ios-v0.131.3...ios-v0.131.4) (2026-12-25)


### Bug Fixes

* **ios:** show the server reason when a reviewed gmail send fails ([#59612](https://github.com/okou-ai/okou/issues/59612)) ([cee29f4](https://github.com/okou-ai/okou/commit/cee29f4311509ad6ed48cbb3308cbf48349274fa))

## [0.131.3](https://github.com/okou-ai/okou/compare/ios-v0.131.2...ios-v0.131.3) (2026-12-25)


### Documentation

* **mobile:** finish mobile/design unification, shared ci, and ios reconnect copy ([#59471](https://github.com/okou-ai/okou/issues/59471)) ([5ee3899](https://github.com/okou-ai/okou/commit/5ee3899cf73a925797f72a29eac235d24bf331b5))

## [0.131.2](https://github.com/okou-ai/okou/compare/ios-v0.131.1...ios-v0.131.2) (2026-12-25)


### Bug Fixes

* **ios:** keep formatted replies and reading position stable during chat updates ([#59525](https://github.com/okou-ai/okou/issues/59525)) ([0a4e5f7](https://github.com/okou-ai/okou/commit/0a4e5f7472eb86fad1ad5bfbea6aab83fac00ae9))

## [0.131.1](https://github.com/okou-ai/okou/compare/ios-v0.131.0...ios-v0.131.1) (2026-12-24)


### Bug Fixes

* **ios:** keep submitted drafts out of the composer during delivery recovery ([#59483](https://github.com/okou-ai/okou/issues/59483)) ([dc3e9f9](https://github.com/okou-ai/okou/commit/dc3e9f9223e5a4151e25b6c9eea9b8e4404bb69e))
* **ios:** play video attachments from local or authorized urls ([#59482](https://github.com/okou-ai/okou/issues/59482)) ([837b018](https://github.com/okou-ai/okou/commit/837b018119a5a75bdd4d879358a22623ce78571e))


### CI

* **ios:** publish TestFlight without waiting for API readiness ([#59492](https://github.com/okou-ai/okou/issues/59492)) ([6c26e45](https://github.com/okou-ai/okou/commit/6c26e45be02ae251f929f25cc12a11c80b9ac5c2))
* **ios:** use optimized per-file swift compilation for staging ([#59523](https://github.com/okou-ai/okou/issues/59523)) ([8941fa3](https://github.com/okou-ai/okou/commit/8941fa34dae23259047e699762782697b90a82fc))

## [0.131.0](https://github.com/okou-ai/okou/compare/ios-v0.130.3...ios-v0.131.0) (2026-12-24)


### Features

* add svc:local-agent and local panel coding agent status and approvals ([#59411](https://github.com/okou-ai/okou/issues/59411)) ([945e959](https://github.com/okou-ai/okou/commit/945e959145ee75cf48a445d5e6e954ea2ecb4b11))
* sort computers by recent personal access on web, ios and android ([#59347](https://github.com/okou-ai/okou/issues/59347)) ([f9b2694](https://github.com/okou-ai/okou/commit/f9b2694aa01582d64884694ea2eba8fd04e4841d))


### Bug Fixes

* **chat:** fit tall phone screenshots in inline galleries ([#59338](https://github.com/okou-ai/okou/issues/59338)) ([c4d8495](https://github.com/okou-ai/okou/commit/c4d8495aa536e9c223c95bc51d68a2b46cd32040))
* **chat:** preserve inline media and render explicit image layouts across clients ([#59410](https://github.com/okou-ai/okou/issues/59410)) ([bb203e0](https://github.com/okou-ai/okou/commit/bb203e0165408d7dc0d673be68bbc73ed2d1cc78))
* **chat:** reuse full-size previews when switching gallery images ([#59400](https://github.com/okou-ai/okou/issues/59400)) ([5bd3628](https://github.com/okou-ai/okou/commit/5bd3628d01ac76d0be6840950e1bf640fea95127))
* **chat:** scope unread indicators to the requested project ([#59342](https://github.com/okou-ai/okou/issues/59342)) ([0a27ac0](https://github.com/okou-ai/okou/commit/0a27ac0a34b55f97d03b3ab8360741407e8d5e64))
* **ios:** align live usage meters and share matching capacity units ([#59451](https://github.com/okou-ai/okou/issues/59451)) ([8eabd40](https://github.com/okou-ai/okou/commit/8eabd40d05d96ad68836599e580ffb30d670c84f))
* **ios:** center the use button beside wrapped follow-up suggestions ([#59455](https://github.com/okou-ai/okou/issues/59455)) ([2d19668](https://github.com/okou-ai/okou/commit/2d196685c936c2ffec6df5b3663ac9d0eeafc48b))
* **ios:** fix markdown table sizing, cache measurements, and align reply cards symmetrically ([#59270](https://github.com/okou-ai/okou/issues/59270)) ([a923370](https://github.com/okou-ai/okou/commit/a92337070b3474955586efcbbfa6df01fee30c32))
* **ios:** keep cancelled prompts out of quick answer shares ([#59322](https://github.com/okou-ai/okou/issues/59322)) ([48b98ee](https://github.com/okou-ai/okou/commit/48b98ee6b8956b61453136792f38a5f05a591cbd))
* **ios:** keep gmail drafts readable during send confirmation ([#59276](https://github.com/okou-ai/okou/issues/59276)) ([596155c](https://github.com/okou-ai/okou/commit/596155c9643261a0c208355cfd13ba79ca851945))
* **ios:** keep the selected mention when search results change ([#59391](https://github.com/okou-ai/okou/issues/59391)) ([ab9686b](https://github.com/okou-ai/okou/commit/ab9686b930ddb6b85e1f499bae638218e2e3afe6))
* **ios:** make zip previews searchable and report archive limits ([#59330](https://github.com/okou-ai/okou/issues/59330)) ([c023e07](https://github.com/okou-ai/okou/commit/c023e074dcc9fbde7e154a97a3bde8e20f5262e5))
* **ios:** preserve full identifiers in inline code and quotes ([#59285](https://github.com/okou-ai/okou/issues/59285)) ([3de625d](https://github.com/okou-ai/okou/commit/3de625d3de98b47bf4c81a86e87bf250fbb9f677))
* **ios:** preserve unicode when copying markdown ([#59415](https://github.com/okou-ai/okou/issues/59415)) ([de00859](https://github.com/okou-ai/okou/commit/de00859b7e9ab4d6c5f8217c5ad885f84923a546))
* **ios:** prevent a crash on first text selection ([#59373](https://github.com/okou-ai/okou/issues/59373)) ([a193d43](https://github.com/okou-ai/okou/commit/a193d4300c71c3c2c37e59351c68aeb4eee61e9a))
* **ios:** reconcile remote device approvals with live access and chat receipts ([#59321](https://github.com/okou-ai/okou/issues/59321)) ([69e0f17](https://github.com/okou-ai/okou/commit/69e0f176dfbc955832e59132cd6cd1946134e6c1))
* **ios:** share pending image authorization across gallery sizes ([#59372](https://github.com/okou-ai/okou/issues/59372)) ([8d167f0](https://github.com/okou-ai/okou/commit/8d167f0b538a4a9252d47106fabd63fbb2904ae6))
* **ios:** show rejected and withdrawn remote task continuations ([#59428](https://github.com/okou-ai/okou/issues/59428)) ([7be1c03](https://github.com/okou-ai/okou/commit/7be1c032a50bd75cddfa82efe0e1b3424f83ab31))


### CI

* add merge-group bypass switches for ios and android checks ([#59389](https://github.com/okou-ai/okou/issues/59389)) ([63313e6](https://github.com/okou-ai/okou/commit/63313e63486adceb177a6f9144d4d02da5f89a15))


### Refactoring

* omit placeholder rows for empty expanded projects on web, ios, and android ([#59275](https://github.com/okou-ai/okou/issues/59275)) ([1b3cf34](https://github.com/okou-ai/okou/commit/1b3cf34125ccd1247da498cd500d12f23f35f849))


### Performance Improvements

* **ios:** avoid rebuilding plain text drafts character by character ([#59439](https://github.com/okou-ai/okou/issues/59439)) ([0fb195b](https://github.com/okou-ai/okou/commit/0fb195b16843617e34f689487b4b139a93c5e5a8))

## [0.130.3](https://github.com/okou-ai/okou/compare/ios-v0.130.2...ios-v0.130.3) (2026-12-24)


### Bug Fixes

* **ios:** keep chat image frames stable while previews load ([#59284](https://github.com/okou-ai/okou/issues/59284)) ([766bc48](https://github.com/okou-ai/okou/commit/766bc4816db237b1798f4586f643dd2274a92b7c))

## [0.130.2](https://github.com/okou-ai/okou/compare/ios-v0.130.1...ios-v0.130.2) (2026-12-24)


### CI

* **ios:** reuse verified checks for metadata-only releases ([#59295](https://github.com/okou-ai/okou/issues/59295)) ([8007d67](https://github.com/okou-ai/okou/commit/8007d6764237c427cf1475fe328033c1c3aab001))


### Performance Improvements

* **ios:** optimize okou avatar idle rig, scroll pause, and work header ([#59268](https://github.com/okou-ai/okou/issues/59268)) ([ff55217](https://github.com/okou-ai/okou/commit/ff552170160b77d7720b5b5a09ed079363044a11))

## [0.130.1](https://github.com/okou-ai/okou/compare/ios-v0.130.0...ios-v0.130.1) (2026-12-24)


### Bug Fixes

* **ios:** preserve project skills in chat drafts and slash suggestions ([#59240](https://github.com/okou-ai/okou/issues/59240)) ([a207385](https://github.com/okou-ai/okou/commit/a2073854bd0bf7f3bd3d6f8372f4b3f3cb2cbd73))

## [0.130.0](https://github.com/okou-ai/okou/compare/ios-v0.129.7...ios-v0.130.0) (2026-12-24)


### Features

* **ios:** bring desktop controls and device monitoring to the remote viewer ([#59242](https://github.com/okou-ai/okou/issues/59242)) ([3ef3f7f](https://github.com/okou-ai/okou/commit/3ef3f7fab424b89f5bb42a2d2aedaa854c877df2))

## [0.129.7](https://github.com/okou-ai/okou/compare/ios-v0.129.6...ios-v0.129.7) (2026-12-24)


### Bug Fixes

* **chat:** fit gallery previews to images and group similar heights ([#59157](https://github.com/okou-ai/okou/issues/59157)) ([4fb3e38](https://github.com/okou-ai/okou/commit/4fb3e38c1bdf2cd4bbde781689a8fb27ca857e2c))
* **ios:** remove the return arrow from the chat list header ([#59227](https://github.com/okou-ai/okou/issues/59227)) ([59a0aa4](https://github.com/okou-ai/okou/commit/59a0aa4fea843f40b617bd5e83dacafd16969427))


### Documentation

* **mobile:** establish mobile/design with unified principles, linter, and ci routing ([#59228](https://github.com/okou-ai/okou/issues/59228)) ([2f84a22](https://github.com/okou-ai/okou/commit/2f84a22e3d8a056a0a54f9842bb7ffcd5f52e6e6))


### Refactoring

* **ios:** retire the unused user preferences contract registration ([#59154](https://github.com/okou-ai/okou/issues/59154)) ([d9f9d8e](https://github.com/okou-ai/okou/commit/d9f9d8e86b0a081fc817f6573692ba13cd90b13d)) [#59151](https://github.com/okou-ai/okou/issues/59151)

## [0.129.6](https://github.com/okou-ai/okou/compare/ios-v0.129.5...ios-v0.129.6) (2026-12-24)


### Performance Improvements

* **ios:** clear unread indicators when the latest reply is displayed ([#59159](https://github.com/okou-ai/okou/issues/59159)) ([771617b](https://github.com/okou-ai/okou/commit/771617b7d11e6fe52dba927da88519bc9227826d)) [#59156](https://github.com/okou-ai/okou/issues/59156)

## [0.129.5](https://github.com/okou-ai/okou/compare/ios-v0.129.4...ios-v0.129.5) (2026-12-24)


### CI

* **ios:** build release archives after merging to main ([#59141](https://github.com/okou-ai/okou/issues/59141)) ([fdddab7](https://github.com/okou-ai/okou/commit/fdddab7f76ae3e8aeced2e763a53b81367a8733a))

## [0.129.4](https://github.com/okou-ai/okou/compare/ios-v0.129.3...ios-v0.129.4) (2026-12-24)


### Bug Fixes

* **ios:** open workflow sources in web automation settings ([#59117](https://github.com/okou-ai/okou/issues/59117)) ([7183ec6](https://github.com/okou-ai/okou/commit/7183ec67cdeed6c588ce9e61822dd197645e642d))

## [0.129.3](https://github.com/okou-ai/okou/compare/ios-v0.129.2...ios-v0.129.3) (2026-12-23)


### Refactoring

* retire the vm6.ai preview domain ([#59067](https://github.com/okou-ai/okou/issues/59067)) ([525723d](https://github.com/okou-ai/okou/commit/525723d518938fcd6b2bdefaa4a9bf374f9f8358))

## [0.129.2](https://github.com/okou-ai/okou/compare/ios-v0.129.1...ios-v0.129.2) (2026-12-23)


### CI

* **ios:** reuse verified queue tests for metadata-only releases ([#59060](https://github.com/okou-ai/okou/issues/59060)) ([b8b0a68](https://github.com/okou-ai/okou/commit/b8b0a68bc5253e8b52d383ce20b08d329d722e99))


### Refactoring

* **runner:** remove http header and body capture from network logs ([#58978](https://github.com/okou-ai/okou/issues/58978)) ([371bd82](https://github.com/okou-ai/okou/commit/371bd82682bd6faf4f44267b83af02f34b3250d6))

## [0.129.1](https://github.com/okou-ai/okou/compare/ios-v0.129.0...ios-v0.129.1) (2026-12-23)


### Refactoring

* **api:** retire five legacy remote device routes ([#58937](https://github.com/okou-ai/okou/issues/58937)) ([0a9efb9](https://github.com/okou-ai/okou/commit/0a9efb93828282bc914e37834f66e908f325c044))
* **chat:** remove composer image annotation ([#58964](https://github.com/okou-ai/okou/issues/58964)) ([1f729c5](https://github.com/okou-ai/okou/commit/1f729c59278a9bb25692cf4e91a583c41b36e720))

## [0.129.0](https://github.com/okou-ai/okou/compare/ios-v0.128.1...ios-v0.129.0) (2026-12-23)


### Features

* **chat:** show inline images and videos in responsive galleries ([#58781](https://github.com/okou-ai/okou/issues/58781)) ([4eaa644](https://github.com/okou-ai/okou/commit/4eaa6445e343b636a4ead5a5991ceccdb2a2bcb5))
* **ios:** match web composer mentions for projects, artifacts and paths ([#58867](https://github.com/okou-ai/okou/issues/58867)) ([0987d88](https://github.com/okou-ai/okou/commit/0987d88bbf80c63fb9494ddfc953366ea1c30171))


### CI

* **ios:** build release archives only for queued ios releases ([#58987](https://github.com/okou-ai/okou/issues/58987)) ([0eea867](https://github.com/okou-ai/okou/commit/0eea867b09fd15e5830bd594e6335f47863d07a6))

## [0.128.1](https://github.com/okou-ai/okou/compare/ios-v0.128.0...ios-v0.128.1) (2026-12-23)


### Bug Fixes

* **ios:** default to trackpad and distinguish pinches from scrolling ([#58944](https://github.com/okou-ai/okou/issues/58944)) ([39432e5](https://github.com/okou-ai/okou/commit/39432e599b8a68f72da6770b55466f9ac35eb483))


### CI

* **ios:** bound inherited release compiler cache history ([#58942](https://github.com/okou-ai/okou/issues/58942)) ([a634c23](https://github.com/okou-ai/okou/commit/a634c2326b9a6fa92b2be0943de8b300d748f8a0))
* **ios:** start testflight checks in parallel with production builds ([#58943](https://github.com/okou-ai/okou/issues/58943)) ([614478a](https://github.com/okou-ai/okou/commit/614478aea6a50021ebfd4b73f28ae5e6889ab775))


### Refactoring

* **ios:** group fixture request rules by api path root ([#58914](https://github.com/okou-ai/okou/issues/58914)) ([121dcf1](https://github.com/okou-ai/okou/commit/121dcf112424753639aa65d9fb802c04fac3a85b))

## [0.128.0](https://github.com/okou-ai/okou/compare/ios-v0.127.0...ios-v0.128.0) (2026-12-23)


### Features

* **ios:** release computers in add to chat and retire both composer switches ([#58915](https://github.com/okou-ai/okou/issues/58915)) ([30fc6f8](https://github.com/okou-ai/okou/commit/30fc6f8faabae2b18f79871c5463d7a4280ce4a0))
* support both remote device kind formats across clients ([#58877](https://github.com/okou-ai/okou/issues/58877)) ([dd2aafc](https://github.com/okou-ai/okou/commit/dd2aafc0a6287cf153965e2fda3db78d192781a4))


### Bug Fixes

* limit batch chat history sync to web startup and mobile foreground entry ([#58889](https://github.com/okou-ai/okou/issues/58889)) ([eec6b2d](https://github.com/okou-ai/okou/commit/eec6b2dce7d5fb5b11bd5f9ff87a9db393085b9c))
* **workflows:** confirm the gmail mailbox before activating triggers ([#58821](https://github.com/okou-ai/okou/issues/58821)) ([4399804](https://github.com/okou-ai/okou/commit/43998043b0735c0a3bb562db5a2b58aec3d931ce))

## [0.127.0](https://github.com/okou-ai/okou/compare/ios-v0.126.2...ios-v0.127.0) (2026-12-23)


### Features

* **mobile:** review gmail attachments inline and resume chat once ([#58808](https://github.com/okou-ai/okou/issues/58808)) ([7c61351](https://github.com/okou-ai/okou/commit/7c61351e00337fbffa8de8263124e76e7fa8d3fb))

## [0.126.2](https://github.com/okou-ai/okou/compare/ios-v0.126.1...ios-v0.126.2) (2026-12-23)


### Bug Fixes

* **ios:** show readable card text in chat search results ([#58815](https://github.com/okou-ai/okou/issues/58815)) ([ef42685](https://github.com/okou-ai/okou/commit/ef4268550bfec2c6d22140923ec9764db8d8bd6d))

## [0.126.1](https://github.com/okou-ai/okou/compare/ios-v0.126.0...ios-v0.126.1) (2026-12-23)


### Bug Fixes

* **ios:** dismiss the browser input sheet after a successful fill ([#58777](https://github.com/okou-ai/okou/issues/58777)) ([0206ad1](https://github.com/okou-ai/okou/commit/0206ad1b548526a2ba3cd15702fadae09fdc0fe2))

## [0.126.0](https://github.com/okou-ai/okou/compare/ios-v0.125.1...ios-v0.126.0) (2026-12-22)


### Features

* **subscriptions:** collect usage during runs and report codex credit expiry ([#58597](https://github.com/okou-ai/okou/issues/58597)) ([fdb6294](https://github.com/okou-ai/okou/commit/fdb62946143731b195b7423f51ec597e0b08d8eb))

## [0.125.1](https://github.com/okou-ai/okou/compare/ios-v0.125.0...ios-v0.125.1) (2026-12-22)


### Bug Fixes

* **ios:** cache returned chat updates before rebuilding snapshots ([#58648](https://github.com/okou-ai/okou/issues/58648)) ([c575893](https://github.com/okou-ai/okou/commit/c57589330560192572beef810e6fc288ca29f1e8))
* **ios:** focus the composer when tapping follow-up text ([#58677](https://github.com/okou-ai/okou/issues/58677)) ([3eb5b48](https://github.com/okou-ai/okou/commit/3eb5b48c01026b0eae773eec2476dc0cc96b234c))
* **ios:** keep pending chat questions below the latest reply ([#58668](https://github.com/okou-ai/okou/issues/58668)) ([9f193c0](https://github.com/okou-ai/okou/commit/9f193c03f983710518719af347e44db759bdb26b))

## [0.125.0](https://github.com/okou-ai/okou/compare/ios-v0.124.1...ios-v0.125.0) (2026-12-22)


### Features

* **ios,desktop:** complete remote desktop gestures and landscape controls ([#58591](https://github.com/okou-ai/okou/issues/58591)) ([07373ba](https://github.com/okou-ai/okou/commit/07373ba43325bb7e1ca8118d063eaccfa0459bbd))


### Bug Fixes

* **ios:** preserve artifact references in cross-device drafts ([#58598](https://github.com/okou-ai/okou/issues/58598)) ([59ffa35](https://github.com/okou-ai/okou/commit/59ffa35c659e119b840976f8031ece368ae94d74))

## [0.124.1](https://github.com/okou-ai/okou/compare/ios-v0.124.0...ios-v0.124.1) (2026-12-22)


### Performance Improvements

* **ios:** connect to the selected computer without waiting for other hosts ([#58579](https://github.com/okou-ai/okou/issues/58579)) ([1ae93fc](https://github.com/okou-ai/okou/commit/1ae93fce66eada340c2b48af266e7347b006de1a))
* **ios:** reuse unchanged chat list snapshots during sync ([#58581](https://github.com/okou-ai/okou/issues/58581)) ([4090cd3](https://github.com/okou-ai/okou/commit/4090cd3712db1cbcad62ab72ffc49ad7da33bf6e))
* **ios:** submit the first message with its new chat ([#58545](https://github.com/okou-ai/okou/issues/58545)) ([114b040](https://github.com/okou-ai/okou/commit/114b040dbc10a55d31a0e687c8828b9b49d558fa))

## [0.124.0](https://github.com/okou-ai/okou/compare/ios-v0.123.2...ios-v0.124.0) (2026-12-22)


### Features

* **ios:** mention computers in chat and preserve device references in drafts ([#58519](https://github.com/okou-ai/okou/issues/58519)) ([01ea207](https://github.com/okou-ai/okou/commit/01ea207c0a44c89c317f29e7d935333ecd7123e6))


### Bug Fixes

* **ios:** put Esc and Tab first on the remote desktop keyboard ([#58556](https://github.com/okou-ai/okou/issues/58556)) ([bb8e8a2](https://github.com/okou-ai/okou/commit/bb8e8a25d42ed07013c0cbb5d75cdeb8dee30763))


### Refactoring

* **node:** share v3 host handlers and retire exact tcp grants ([#58516](https://github.com/okou-ai/okou/issues/58516)) ([ff793af](https://github.com/okou-ai/okou/commit/ff793af32b67b44b2054fcf2c6e203ce2fbd8f77))

## [0.123.2](https://github.com/okou-ai/okou/compare/ios-v0.123.1...ios-v0.123.2) (2026-12-22)


### Bug Fixes

* **chat:** keep mobile mcp approvals native and clarify permissions across clients ([#58395](https://github.com/okou-ai/okou/issues/58395)) ([019611e](https://github.com/okou-ai/okou/commit/019611e86ec3101ca42bf472e12e0c017e4b4c0a))

## [0.123.1](https://github.com/okou-ai/okou/compare/ios-v0.123.0...ios-v0.123.1) (2026-12-22)


### Bug Fixes

* **ios:** keep stopping active runs when a queued recall fails ([#58527](https://github.com/okou-ai/okou/issues/58527)) ([9f0f026](https://github.com/okou-ai/okou/commit/9f0f0267d49da8b66ea45db7c04a754ccbed9e3e))

## [0.123.0](https://github.com/okou-ai/okou/compare/ios-v0.122.0...ios-v0.123.0) (2026-12-22)


### Features

* **ios:** add sticky modifier keys to remote desktops ([#58498](https://github.com/okou-ai/okou/issues/58498)) ([7f6e4c4](https://github.com/okou-ai/okou/commit/7f6e4c4e46d8562158056c77ca0a23ceadb866c0))
* **mail:** preview emails and move drafts to trash through gmail mcp ([#58489](https://github.com/okou-ai/okou/issues/58489)) ([c3b5bd4](https://github.com/okou-ai/okou/commit/c3b5bd4687fc9b6036c24d3fc61a9893391d4993))

## [0.122.0](https://github.com/okou-ai/okou/compare/ios-v0.121.0...ios-v0.122.0) (2026-12-22)


### Features

* recognize restricted android node hosts across device directories ([#58417](https://github.com/okou-ai/okou/issues/58417)) ([35c7303](https://github.com/okou-ai/okou/commit/35c7303e6c0ef5cbfcd4bad4930e6d0d62d5253d))


### Bug Fixes

* **ios:** finish notification chat navigation when the account is ready ([#58490](https://github.com/okou-ai/okou/issues/58490)) ([e59442f](https://github.com/okou-ai/okou/commit/e59442f78e5af80e5aa8bf313d3a411f15279ac9))


### Refactoring

* **api:** use worker invocation logs and simplify dispatch telemetry ([#58463](https://github.com/okou-ai/okou/issues/58463)) ([d935c3a](https://github.com/okou-ai/okou/commit/d935c3a837297d91aafbb56e5b1fa38431c8dfd7))

## [0.121.0](https://github.com/okou-ai/okou/compare/ios-v0.120.0...ios-v0.121.0) (2026-12-22)


### Features

* **ios:** accept recommended follow-ups from the editor, keep send as send ([#58459](https://github.com/okou-ai/okou/issues/58459)) ([970bc91](https://github.com/okou-ai/okou/commit/970bc91e1770d396ab9c41865fffadce297c3a98))
* **ios:** receive web links from the system share sheet ([#58435](https://github.com/okou-ai/okou/issues/58435)) ([5380f57](https://github.com/okou-ai/okou/commit/5380f57d3ecca1326ce2bf4c23d17d4a756bf018))


### Bug Fixes

* **ios:** buffer simulator output until XCTest finishes ([#58471](https://github.com/okou-ai/okou/issues/58471)) ([eabcc5a](https://github.com/okou-ai/okou/commit/eabcc5ac091825c221f7ec98de90455864f7ae03))
* **ios:** only mark displayed chat replies as read ([#58465](https://github.com/okou-ai/okou/issues/58465)) ([f01904c](https://github.com/okou-ai/okou/commit/f01904ce8463ec8bc9cb0f9477663bdc35d1bf52))
* **runner:** preserve sandbox dns and confirmed agent oom failure reasons ([#58423](https://github.com/okou-ai/okou/issues/58423)) ([e3850b6](https://github.com/okou-ai/okou/commit/e3850b68f289813fabbea1a7502673ca9043056f)) [#58416](https://github.com/okou-ai/okou/issues/58416)


### Performance Improvements

* **ios:** reuse confirmed draft snapshots and skip realtime echoes ([#58446](https://github.com/okou-ai/okou/issues/58446)) ([ddc2ee9](https://github.com/okou-ai/okou/commit/ddc2ee9be5a816ecffd5cb8ea4fbe5ce8f8b3149))

## [0.120.0](https://github.com/okou-ai/okou/compare/ios-v0.119.0...ios-v0.120.0) (2026-12-22)


### Features

* **ios:** add a switch for opening computers from the chat attachment menu ([#58406](https://github.com/okou-ai/okou/issues/58406)) ([ec4cde9](https://github.com/okou-ai/okou/commit/ec4cde9e02b4bdf2a6707a0fdfb9d34642c26278))


### Bug Fixes

* **ios:** keep terminal controls aligned during keyboard transitions ([#58400](https://github.com/okou-ai/okou/issues/58400)) ([e3bb6f5](https://github.com/okou-ai/okou/commit/e3bb6f553d7656c9c7ebacd671456d1523508a37))

## [0.119.0](https://github.com/okou-ai/okou/compare/ios-v0.118.0...ios-v0.119.0) (2026-12-22)


### Features

* switch displays in live remote desktop sessions ([#58294](https://github.com/okou-ai/okou/issues/58294)) ([af57176](https://github.com/okou-ai/okou/commit/af571769e2510e3222a4be8b5cc419a45743a78c))

## [0.118.0](https://github.com/okou-ai/okou/compare/ios-v0.117.1...ios-v0.118.0) (2026-12-22)


### Features

* **desktop:** control selected chrome profiles through okou desktop ([#58272](https://github.com/okou-ai/okou/issues/58272)) ([7f1b4ce](https://github.com/okou-ai/okou/commit/7f1b4ce7da156d72b1eede6aa092b63bb0b9ed7e))
* **ios:** render remote terminals with native ghostty ([#58304](https://github.com/okou-ai/okou/issues/58304)) ([d43461d](https://github.com/okou-ai/okou/commit/d43461d3b3610a3f03de892f84ffc2b50c3ebc37))


### Refactoring

* remove mail batch send and bounce status feature switches ([#58094](https://github.com/okou-ai/okou/issues/58094)) ([11d16d6](https://github.com/okou-ai/okou/commit/11d16d6c1055b23c762a57ff08b96cee2a68a7d7))

## [0.117.1](https://github.com/okou-ai/okou/compare/ios-v0.117.0...ios-v0.117.1) (2026-12-21)


### Bug Fixes

* **ios:** stabilize the desktop keyboard and restore picture in picture over the workspace ([#58301](https://github.com/okou-ai/okou/issues/58301)) ([25a0970](https://github.com/okou-ai/okou/commit/25a0970339f99984cbf167c89ffc90c01b1a4579))


### Performance Improvements

* **ios:** reuse the restored chat list for the first refresh ([#58316](https://github.com/okou-ai/okou/issues/58316)) ([2bdf8d0](https://github.com/okou-ai/okou/commit/2bdf8d0440a4e597aad46bb8336c83e4e7a5568e))

## [0.117.0](https://github.com/okou-ai/okou/compare/ios-v0.116.0...ios-v0.117.0) (2026-12-21)


### Features

* **ios:** use a native tunnel and video renderer for remote desktops ([#58253](https://github.com/okou-ai/okou/issues/58253)) ([5c47296](https://github.com/okou-ai/okou/commit/5c472964233dc84bd440d5855c2e6aa8c60a48e1))


### Bug Fixes

* simplify mobile batch email cards and show provider logos ([#58150](https://github.com/okou-ai/okou/issues/58150)) ([b1c414a](https://github.com/okou-ai/okou/commit/b1c414a63ba20b42a93a93482d4b3b09de0e56cf))


### Refactoring

* **node:** replace host polling with permission, session and output events ([#58115](https://github.com/okou-ai/okou/issues/58115)) ([b36b68b](https://github.com/okou-ai/okou/commit/b36b68bd48f627edd0a32455d1c4fc34e91e75d0))
* retire seven feature switches including computers at full rollout ([#58202](https://github.com/okou-ai/okou/issues/58202)) ([f250e28](https://github.com/okou-ai/okou/commit/f250e281ae81e9eaa40d9ba6ce5500fb65ef22b4))


### Performance Improvements

* **ios:** batch local cursor reads for chat history warming ([#58153](https://github.com/okou-ai/okou/issues/58153)) ([d56260d](https://github.com/okou-ai/okou/commit/d56260d5354b66819b411ce6893a2f6902d18fce)) [#58148](https://github.com/okou-ai/okou/issues/58148)
* **ios:** keep the synced sidebar order when there are no pending edits ([#58298](https://github.com/okou-ai/okou/issues/58298)) ([0d86ff3](https://github.com/okou-ai/okou/commit/0d86ff38b1884a14297cd8328c28061e859f1c7e))
* **ios:** skip the thread list read when refreshing indicators ([#58305](https://github.com/okou-ai/okou/issues/58305)) ([2bfc127](https://github.com/okou-ai/okou/commit/2bfc1270875bb0c3a9b6c27cc8a320415559b184))

## [0.116.0](https://github.com/okou-ai/okou/compare/ios-v0.115.3...ios-v0.116.0) (2026-12-21)


### Features

* **ios:** review gmail draft sends and resume google approvals ([#58107](https://github.com/okou-ai/okou/issues/58107)) ([f4d5207](https://github.com/okou-ai/okou/commit/f4d520790106864fcdd3ae0173e2fb63c2a275da))


### Bug Fixes

* **runner:** report control heartbeat failures on run completion ([#58129](https://github.com/okou-ai/okou/issues/58129)) ([8bc00e1](https://github.com/okou-ai/okou/commit/8bc00e119d8bd7bf851d60492b507cd08f9e33e3))


### Performance Improvements

* **ios:** prepare sidebar chat rows on demand and localize status updates ([#58147](https://github.com/okou-ai/okou/issues/58147)) ([fdd7962](https://github.com/okou-ai/okou/commit/fdd7962b8199c1659862cd8be728234afd15b4b4))
* **ios:** reuse the ordered chat list within a single sync ([#58149](https://github.com/okou-ai/okou/issues/58149)) ([30ff5e3](https://github.com/okou-ai/okou/commit/30ff5e3f0816a0f67afe1d6a79620db8ce569de5)) [#58142](https://github.com/okou-ai/okou/issues/58142)
* **ios:** skip unused widget snapshots and format only selected chats ([#58126](https://github.com/okou-ai/okou/issues/58126)) ([f795c65](https://github.com/okou-ai/okou/commit/f795c65bf02046cb37e1bfd0a023effd17fce188)) [#58114](https://github.com/okou-ai/okou/issues/58114)

## [0.115.3](https://github.com/okou-ai/okou/compare/ios-v0.115.2...ios-v0.115.3) (2026-12-21)


### CI

* **ios:** run iphone 18 pro simulator tests on ios 27.2 ([#58229](https://github.com/okou-ai/okou/issues/58229)) ([86f7901](https://github.com/okou-ai/okou/commit/86f7901d90a121470e42b34857b213b287473b28))

## [0.115.2](https://github.com/okou-ai/okou/compare/ios-v0.115.1...ios-v0.115.2) (2026-12-21)


### Performance Improvements

* **ios:** group chats in one pass and defer collapsed project rows ([#58132](https://github.com/okou-ai/okou/issues/58132)) ([bec5055](https://github.com/okou-ai/okou/commit/bec5055e7995c092a49613ce4d3e2a8b9f77cf09)) [#58119](https://github.com/okou-ai/okou/issues/58119)
* **ios:** overlap workspace draft reads with sidebar restoration ([#58151](https://github.com/okou-ai/okou/issues/58151)) ([a111967](https://github.com/okou-ai/okou/commit/a111967bb51be53ca0572b2a2a54c2c57351ca56)) [#58143](https://github.com/okou-ai/okou/issues/58143)

## [0.115.1](https://github.com/okou-ai/okou/compare/ios-v0.115.0...ios-v0.115.1) (2026-12-20)


### Refactoring

* require current node, desktop and web clients and retire quic stream pairing ([#58008](https://github.com/okou-ai/okou/issues/58008)) ([706aaf4](https://github.com/okou-ai/okou/commit/706aaf469a4435acf8d63e5edabb1befcafc1073))

## [0.115.0](https://github.com/okou-ai/okou/compare/ios-v0.114.3...ios-v0.115.0) (2026-12-20)


### Features

* **api:** use workers for previews, add lab routing and fix app store connect signing ([#57936](https://github.com/okou-ai/okou/issues/57936)) ([2f15667](https://github.com/okou-ai/okou/commit/2f15667d817dff79edd7cf024f76602ddd297c07))

## [0.114.3](https://github.com/okou-ai/okou/compare/ios-v0.114.2...ios-v0.114.3) (2026-12-20)


### Refactoring

* retire legacy device access and simplify tunnel streams and skill parsing ([#57897](https://github.com/okou-ai/okou/issues/57897)) ([081268e](https://github.com/okou-ai/okou/commit/081268e6bde6a009acddcb6236840ca2085b319e))

## [0.114.2](https://github.com/okou-ai/okou/compare/ios-v0.114.1...ios-v0.114.2) (2026-12-20)


### Bug Fixes

* **api:** use fetch defaults for outbound redirects across runtimes ([#57888](https://github.com/okou-ai/okou/issues/57888)) ([b0a4835](https://github.com/okou-ai/okou/commit/b0a483515ab5f585ca4fc216804d6557c5165415))

## [0.114.1](https://github.com/okou-ai/okou/compare/ios-v0.114.0...ios-v0.114.1) (2026-12-20)


### Bug Fixes

* **ios:** keep computer access entry points in settings ([#57880](https://github.com/okou-ai/okou/issues/57880)) ([8d2f1d1](https://github.com/okou-ai/okou/commit/8d2f1d131b38d571192f1daa8fdfc06f80256257))

## [0.114.0](https://github.com/okou-ai/okou/compare/ios-v0.113.0...ios-v0.114.0) (2026-12-19)


### Features

* **ios:** open computer desktops and terminals from settings and chat ([#57745](https://github.com/okou-ai/okou/issues/57745)) ([6b4c548](https://github.com/okou-ai/okou/commit/6b4c54806237f037fbbd22c53c5fe1db56cee0fb))


### Bug Fixes

* **ci:** verify kosovo in ios app store availability checks ([#57812](https://github.com/okou-ai/okou/issues/57812)) ([f203485](https://github.com/okou-ai/okou/commit/f203485b19dd8b411465dd9b57650a459e0c1c20))
* **ios:** include videos in recent chat attachments ([#57806](https://github.com/okou-ai/okou/issues/57806)) ([18eb2bf](https://github.com/okou-ai/okou/commit/18eb2bfe04e867a722f2f408821fc5622577fa6a))


### CI

* **ios:** allow unrelated changes in trusted mini queue builds ([#57814](https://github.com/okou-ai/okou/issues/57814)) ([125597b](https://github.com/okou-ai/okou/commit/125597befaf4dd9c04ae92f557439ba9c92436b4))


### Refactoring

* **chat:** remove instant mode and its stored data ([#57793](https://github.com/okou-ai/okou/issues/57793)) ([e0653a8](https://github.com/okou-ai/okou/commit/e0653a8bc2198d1ba017d8a23f9562c7c2fe1ddb))
* remove expired deployment compatibility ([#57872](https://github.com/okou-ai/okou/issues/57872)) ([3bedc5d](https://github.com/okou-ai/okou/commit/3bedc5d776f7a9c689bcf2781fe61279833d568e))

## [0.113.0](https://github.com/okou-ai/okou/compare/ios-v0.112.1...ios-v0.113.0) (2026-12-19)


### Features

* **android,api:** support google authorizationclient native oauth ([#57669](https://github.com/okou-ai/okou/issues/57669)) ([d13aa42](https://github.com/okou-ai/okou/commit/d13aa42c92977235446b1b90687ba1d0e5a82871))


### CI

* **ios:** verify queued predecessors before dispatching native builds ([#57756](https://github.com/okou-ai/okou/issues/57756)) ([97483b5](https://github.com/okou-ai/okou/commit/97483b5ceabef7a7d43cceca3d908d6abf9f38e8))

## [0.112.1](https://github.com/okou-ai/okou/compare/ios-v0.112.0...ios-v0.112.1) (2026-12-19)


### Bug Fixes

* **ios:** use native sheet dismissal for image previews ([#57751](https://github.com/okou-ai/okou/issues/57751)) ([b47b50d](https://github.com/okou-ai/okou/commit/b47b50d0feb042559f300319bf00c34636b2f906))


### Performance Improvements

* **ci:** reuse desktop third-party dependencies and native compilation caches ([#57761](https://github.com/okou-ai/okou/issues/57761)) ([d056567](https://github.com/okou-ai/okou/commit/d05656708f877a88233977e0fab0ffad72b41c6d))

## [0.112.0](https://github.com/okou-ai/okou/compare/ios-v0.111.2...ios-v0.112.0) (2026-12-19)


### Features

* review remote permissions in batches and choose grant durations ([#57698](https://github.com/okou-ai/okou/issues/57698)) ([f8a4517](https://github.com/okou-ai/okou/commit/f8a4517addf30e0762f371198e6d663f7985648f))

## [0.111.2](https://github.com/okou-ai/okou/compare/ios-v0.111.1...ios-v0.111.2) (2026-12-19)


### Bug Fixes

* restore live plan updates and scope member events by workspace ([#57697](https://github.com/okou-ai/okou/issues/57697)) ([fedf570](https://github.com/okou-ai/okou/commit/fedf570f6bc9b2e8c5143425a95daa35cd2f0c5d))

## [0.111.1](https://github.com/okou-ai/okou/compare/ios-v0.111.0...ios-v0.111.1) (2026-12-19)


### Bug Fixes

* **ios:** upgrade clerk-ios to 1.8.2 for session reverification ([#57688](https://github.com/okou-ai/okou/issues/57688)) ([cbe273b](https://github.com/okou-ai/okou/commit/cbe273b489e7274de8fd4393cb87a71eeb3be654))

## [0.111.0](https://github.com/okou-ai/okou/compare/ios-v0.110.0...ios-v0.111.0) (2026-12-18)


### Features

* **chat:** stream instant replies and let the agent accept them ([#57645](https://github.com/okou-ai/okou/issues/57645)) ([278a6d0](https://github.com/okou-ai/okou/commit/278a6d0ae9867fad1c1489c16a22b271f9a7c92e))
* sync composer drafts across devices with yjs ([#57658](https://github.com/okou-ai/okou/issues/57658)) ([c14be49](https://github.com/okou-ai/okou/commit/c14be49ee985b8539127f232334aee7f42b52962))


### CI

* **ios:** import simulator results when release resolution is skipped ([#57653](https://github.com/okou-ai/okou/issues/57653)) ([419b04e](https://github.com/okou-ai/okou/commit/419b04e1e72980cba1c076ad2c93b153637ff512))


### Documentation

* **ios:** clarify simulator job limits and where to verify routing ([#57648](https://github.com/okou-ai/okou/issues/57648)) ([21eed7b](https://github.com/okou-ai/okou/commit/21eed7bd05194a2d560d3301a2f76c97bad64b19))

## [0.110.0](https://github.com/okou-ai/okou/compare/ios-v0.109.2...ios-v0.110.0) (2026-12-18)


### Features

* **android,api,app-worker:** support native return for all android connector oauth flows ([#57558](https://github.com/okou-ai/okou/issues/57558)) ([9707601](https://github.com/okou-ai/okou/commit/9707601650748f946d6a56d1b5ec7bac6aa8c80f))


### CI

* **ios:** bound simulator shutdown before hosted fallback ([#57638](https://github.com/okou-ai/okou/issues/57638)) ([448b2e0](https://github.com/okou-ai/okou/commit/448b2e0e8a6190920155eeab99beb5eb5d74998b))

## [0.109.2](https://github.com/okou-ai/okou/compare/ios-v0.109.1...ios-v0.109.2) (2026-12-18)


### CI

* **ios:** bound mini pickup to 20s and retry infrastructure failures ([#57631](https://github.com/okou-ai/okou/issues/57631)) ([e6dfc98](https://github.com/okou-ai/okou/commit/e6dfc9871cf18268d6a8b54961c6660ab5fff30f))

## [0.109.1](https://github.com/okou-ai/okou/compare/ios-v0.109.0...ios-v0.109.1) (2026-12-18)


### CI

* **ios:** route eligible queue simulator tests to sea-mini-1 with hosted fallback ([#57586](https://github.com/okou-ai/okou/issues/57586)) ([db0f865](https://github.com/okou-ai/okou/commit/db0f865cf2d4e35016358f73f51ce63313568aeb))

## [0.109.0](https://github.com/okou-ai/okou/compare/ios-v0.108.1...ios-v0.109.0) (2026-12-18)


### Features

* **ios:** receive attachments from the system share sheet ([#57262](https://github.com/okou-ai/okou/issues/57262)) ([dcee25c](https://github.com/okou-ai/okou/commit/dcee25c64b8415ea7afe2dfec1e4980ce38caaa1))

## [0.108.1](https://github.com/okou-ai/okou/compare/ios-v0.108.0...ios-v0.108.1) (2026-12-18)


### Bug Fixes

* **connectors:** preserve manual secret spaces and expand web manual auth config ([#57488](https://github.com/okou-ai/okou/issues/57488)) ([2df8118](https://github.com/okou-ai/okou/commit/2df8118062f763ae48dfd3526f04768fc550243b))
* **mail:** let users retry gmail draft reads after connection timeouts ([#57507](https://github.com/okou-ai/okou/issues/57507)) ([93de91b](https://github.com/okou-ai/okou/commit/93de91b73a6a11ffb32923dc7c62d2d74969d357))

## [0.108.0](https://github.com/okou-ai/okou/compare/ios-v0.107.1...ios-v0.108.0) (2026-12-18)


### Features

* **ios:** align bulk email sending and batch review with web ([#57451](https://github.com/okou-ai/okou/issues/57451)) ([e544504](https://github.com/okou-ai/okou/commit/e54450449bd654773c766bd84e24c714bf30284d))

## [0.107.1](https://github.com/okou-ai/okou/compare/ios-v0.107.0...ios-v0.107.1) (2026-12-17)


### Refactoring

* retire phone use from okou ([#57388](https://github.com/okou-ai/okou/issues/57388)) ([c32c7ee](https://github.com/okou-ai/okou/commit/c32c7ee55f7e599fcf4765c8b37372a28e2eb1ff))

## [0.107.0](https://github.com/okou-ai/okou/compare/ios-v0.106.1...ios-v0.107.0) (2026-12-17)


### Features

* add subscription account name visibility toggle ([#57340](https://github.com/okou-ai/okou/issues/57340)) ([c8f9e1b](https://github.com/okou-ai/okou/commit/c8f9e1bc602f8982fa36400b1ea715a2dd6d103c))
* **presentation:** add 7 cmf material presentation templates ([#57344](https://github.com/okou-ai/okou/issues/57344)) ([a8d5665](https://github.com/okou-ai/okou/commit/a8d56650ed4c2cad41fec5e606757b0f875f8170))

## [0.106.1](https://github.com/okou-ai/okou/compare/ios-v0.106.0...ios-v0.106.1) (2026-12-17)


### Bug Fixes

* **ios,desktop:** accept web passkeys in session reverification ([#57277](https://github.com/okou-ai/okou/issues/57277)) ([9ac11da](https://github.com/okou-ai/okou/commit/9ac11da7aa2eb7d77688f4cfdcee38958600444d))

## [0.106.0](https://github.com/okou-ai/okou/compare/ios-v0.105.0...ios-v0.106.0) (2026-12-17)


### Features

* **connectors:** support catalog v5 and per-tool mcp permissions ([#56638](https://github.com/okou-ai/okou/issues/56638)) ([fc023b7](https://github.com/okou-ai/okou/commit/fc023b7bb56b7c60d707c21d9800b7b20ef4536f))

## [0.105.0](https://github.com/okou-ai/okou/compare/ios-v0.104.0...ios-v0.105.0) (2026-12-16)


### Features

* **ios:** ask before any action shares content with ai services ([#56796](https://github.com/okou-ai/okou/issues/56796)) ([7797d8f](https://github.com/okou-ai/okou/commit/7797d8fad8213472bebca1bf541776c3678faf05))

## [0.104.0](https://github.com/okou-ai/okou/compare/ios-v0.103.0...ios-v0.104.0) (2026-12-16)


### Features

* **remote:** share computer sessions by service and isolate network access ([#57009](https://github.com/okou-ai/okou/issues/57009)) ([b3f4d63](https://github.com/okou-ai/okou/commit/b3f4d6314ebc8127026d37bacde6f0054d357cdc))

## [0.103.0](https://github.com/okou-ai/okou/compare/ios-v0.102.0...ios-v0.103.0) (2026-12-16)


### Features

* **presentation:** refresh precision-minimal, bold-signal, and editorial-luxury preview assets ([#56999](https://github.com/okou-ai/okou/issues/56999)) ([fba4652](https://github.com/okou-ai/okou/commit/fba465251be24d2ae65a63cdbb0b279b245e2e55))

## [0.102.0](https://github.com/okou-ai/okou/compare/ios-v0.101.0...ios-v0.102.0) (2026-12-16)


### Features

* **presentation:** add eight Ambient scenes and three paired styles ([#56968](https://github.com/okou-ai/okou/issues/56968)) ([7750314](https://github.com/okou-ai/okou/commit/7750314de2bd6401fc32e74acab18e62c5a09953))

## [0.101.0](https://github.com/okou-ai/okou/compare/ios-v0.100.0...ios-v0.101.0) (2026-12-16)


### Features

* roll out mcp form elicitation and retire its feature switch ([#56923](https://github.com/okou-ai/okou/issues/56923)) ([af5df38](https://github.com/okou-ai/okou/commit/af5df385b2b7f37330d113602d2e6b8860657dd8))


### CI

* move ios swiftpm and xcode build caches to r2 ([#56888](https://github.com/okou-ai/okou/issues/56888)) ([92067c5](https://github.com/okou-ai/okou/commit/92067c56c4970cf02594fa1cd546b4f55247d30a))

## [0.100.0](https://github.com/okou-ai/okou/compare/ios-v0.99.1...ios-v0.100.0) (2026-12-16)


### Features

* **presentation:** add mediterranean presentation template ([#56678](https://github.com/okou-ai/okou/issues/56678)) ([a7f05f3](https://github.com/okou-ai/okou/commit/a7f05f3abc6955727db8e2133e99a6804ab47492))

## [0.99.1](https://github.com/okou-ai/okou/compare/ios-v0.99.0...ios-v0.99.1) (2026-12-15)


### Documentation

* consolidate coding practices and retire repository agent skills ([#56676](https://github.com/okou-ai/okou/issues/56676)) ([1d311e8](https://github.com/okou-ai/okou/commit/1d311e8572ba2c70d3b0541fb181a3f3c3d7d615))

## [0.99.0](https://github.com/okou-ai/okou/compare/ios-v0.98.0...ios-v0.99.0) (2026-12-15)


### Features

* reverify sensitive grants and audit web terminal and desktop access ([#56554](https://github.com/okou-ai/okou/issues/56554)) ([1d86393](https://github.com/okou-ai/okou/commit/1d863930f12a16bac46893eb9fde3fc80c307529))
* start chats from computers and mention them in messages ([#56526](https://github.com/okou-ai/okou/issues/56526)) ([f0a432e](https://github.com/okou-ai/okou/commit/f0a432ee5e7f9de50d6a949fedaef920c9c941f6))

## [0.98.0](https://github.com/okou-ai/okou/compare/ios-v0.97.0...ios-v0.98.0) (2026-12-15)


### Features

* **app:** render static html previews in chat replies under the markdown switch ([#56327](https://github.com/okou-ai/okou/issues/56327)) ([d77f705](https://github.com/okou-ai/okou/commit/d77f70565a82c7131786d9a3b38391cbf34863b0))


### Bug Fixes

* classify antigravity account verification failures ([#56381](https://github.com/okou-ai/okou/issues/56381)) ([8096cdd](https://github.com/okou-ai/okou/commit/8096cdd5c8b246bc6c6b133e1b509220c906eff7))

## [0.97.0](https://github.com/okou-ai/okou/compare/ios-v0.96.0...ios-v0.97.0) (2026-12-14)


### Features

* **ios:** support mcp form elicitation cards in conversations ([#56321](https://github.com/okou-ai/okou/issues/56321)) ([613b59f](https://github.com/okou-ai/okou/commit/613b59fc30b91d2af9f3abe8d1cae308bedbb84d))

## [0.96.0](https://github.com/okou-ai/okou/compare/ios-v0.95.1...ios-v0.96.0) (2026-12-14)


### Features

* **ios:** display model-scoped weekly subscription usage windows ([#56345](https://github.com/okou-ai/okou/issues/56345)) ([a9bfe3d](https://github.com/okou-ai/okou/commit/a9bfe3d161aa3d63e528820e4e87649e33efeed4))

## [0.95.1](https://github.com/okou-ai/okou/compare/ios-v0.95.0...ios-v0.95.1) (2026-12-14)


### CI

* **ios:** publish release caches independently and limit archive refills ([#56175](https://github.com/okou-ai/okou/issues/56175)) ([3639578](https://github.com/okou-ai/okou/commit/363957875bc56056deb5e260f5f995351392c2e3))

## [0.95.0](https://github.com/okou-ai/okou/compare/ios-v0.94.4...ios-v0.95.0) (2026-12-14)


### Features

* open remote terminals and desktops in sidebars ([#56152](https://github.com/okou-ai/okou/issues/56152)) ([aff001a](https://github.com/okou-ai/okou/commit/aff001a376087cd7da56138b48c3c5e56d5ec00a))

## [0.94.4](https://github.com/okou-ai/okou/compare/ios-v0.94.3...ios-v0.94.4) (2026-12-13)


### Refactoring

* make 17 chat, model and remote features permanent ([#56097](https://github.com/okou-ai/okou/issues/56097)) ([759a6a7](https://github.com/okou-ai/okou/commit/759a6a74f5960e8663214832346cce9d9b83b458))

## [0.94.3](https://github.com/okou-ai/okou/compare/ios-v0.94.2...ios-v0.94.3) (2026-12-13)


### Refactoring

* **api:** retire legacy chat connector access compatibility ([#56027](https://github.com/okou-ai/okou/issues/56027)) ([1719958](https://github.com/okou-ai/okou/commit/1719958719f6ff1d9da821c8f70b943ad9249a7b))

## [0.94.2](https://github.com/okou-ai/okou/compare/ios-v0.94.1...ios-v0.94.2) (2026-12-13)


### Refactoring

* retire remote-devices feature switch and legacy remote auth ([#55976](https://github.com/okou-ai/okou/issues/55976)) ([bab3b29](https://github.com/okou-ai/okou/commit/bab3b293041e5f39b81201c343b428d9593a3045))

## [0.94.1](https://github.com/okou-ai/okou/compare/ios-v0.94.0...ios-v0.94.1) (2026-12-13)


### Refactoring

* retire private networks and standalone remote hosts ([#55982](https://github.com/okou-ai/okou/issues/55982)) ([13d3bc8](https://github.com/okou-ai/okou/commit/13d3bc8a62de0d57bd97b02ef3416e0ef69fe314))

## [0.94.0](https://github.com/okou-ai/okou/compare/ios-v0.93.2...ios-v0.94.0) (2026-12-13)


### Features

* scope gateway access to registered connections and retire standalone remote hosts ([#55955](https://github.com/okou-ai/okou/issues/55955)) ([2066090](https://github.com/okou-ai/okou/commit/20660909a345b88f641fc6f0b76910e3fa99da3b))

## [0.93.2](https://github.com/okou-ai/okou/compare/ios-v0.93.1...ios-v0.93.2) (2026-12-12)


### Bug Fixes

* **ios:** drain chat refreshes independently of workspace resources ([#55900](https://github.com/okou-ai/okou/issues/55900)) ([944b516](https://github.com/okou-ai/okou/commit/944b516ddc06d8ad2922646142692ed2f9cea688))
* **ios:** enforce workspace upgrades and publish chat selection atomically ([#55897](https://github.com/okou-ai/okou/issues/55897)) ([72a69cd](https://github.com/okou-ai/okou/commit/72a69cd10420527af8345d297ae5f166620c7dd1))


### Refactoring

* **ios:** scope account and chat action state to ccstate ([#55905](https://github.com/okou-ai/okou/issues/55905)) ([41ff4f0](https://github.com/okou-ai/okou/commit/41ff4f022a6c86f4e7d6827ea907715533e71a80))


### Performance Improvements

* **ios:** bound artifact reads and release idle covers on memory pressure ([#55903](https://github.com/okou-ai/okou/issues/55903)) ([580bd21](https://github.com/okou-ai/okou/commit/580bd21e79dfd61e3aa8281207d5c95a2c7862a9))
* **ios:** share durable message identities across live output reads ([#55898](https://github.com/okou-ai/okou/issues/55898)) ([f36fb47](https://github.com/okou-ai/okou/commit/f36fb47b464a37d54d72fd12072d18a080d31da9))

## [0.93.1](https://github.com/okou-ai/okou/compare/ios-v0.93.0...ios-v0.93.1) (2026-12-12)


### CI

* **ios:** reduce simulator test transfer size and decoder memory ([#55849](https://github.com/okou-ai/okou/issues/55849)) ([a9f3aa9](https://github.com/okou-ai/okou/commit/a9f3aa9036997407d53f8e72dcd92e7f91d0691b))

## [0.93.0](https://github.com/okou-ai/okou/compare/ios-v0.92.7...ios-v0.93.0) (2026-12-12)


### Features

* fork a chat from a specific assistant reply ([#55765](https://github.com/okou-ai/okou/issues/55765)) ([058922e](https://github.com/okou-ai/okou/commit/058922e6d1cea0f2dbe942f53281f77b6f3c5fac))

## [0.92.7](https://github.com/okou-ai/okou/compare/ios-v0.92.6...ios-v0.92.7) (2026-12-11)


### CI

* **ios:** reuse app test products across macos builds with one toolchain ([#55638](https://github.com/okou-ai/okou/issues/55638)) ([63d79a2](https://github.com/okou-ai/okou/commit/63d79a24384d1232a35fbf8af8060cd3b4f44843)) [#55148](https://github.com/okou-ai/okou/issues/55148)

## [0.92.6](https://github.com/okou-ai/okou/compare/ios-v0.92.5...ios-v0.92.6) (2026-12-10)


### Refactoring

* **api:** decouple billing ledger from agent_runs ([#55487](https://github.com/okou-ai/okou/issues/55487)) ([8d559c7](https://github.com/okou-ai/okou/commit/8d559c769943306c4fd46ce61b5ee11f3e097e90))

## [0.92.5](https://github.com/okou-ai/okou/compare/ios-v0.92.4...ios-v0.92.5) (2026-12-10)


### Refactoring

* remove ios connector app authorization switch ([#55517](https://github.com/okou-ai/okou/issues/55517)) ([fdba7ba](https://github.com/okou-ai/okou/commit/fdba7ba0773cd130ea657888e0b926fbe9912f97))

## [0.92.4](https://github.com/okou-ai/okou/compare/ios-v0.92.3...ios-v0.92.4) (2026-12-10)


### Refactoring

* remove ios chat image stacks feature switch ([#55416](https://github.com/okou-ai/okou/issues/55416)) ([9b644aa](https://github.com/okou-ai/okou/commit/9b644aaf23919dfa67284f2d3ae2b6a40396b4ca))

## [0.92.3](https://github.com/okou-ai/okou/compare/ios-v0.92.2...ios-v0.92.3) (2026-12-10)


### Refactoring

* **ios:** play voice clips through a replaceable output ([#55350](https://github.com/okou-ai/okou/issues/55350)) ([fa98bac](https://github.com/okou-ai/okou/commit/fa98bac5941692fccda01b2338779df53b477b30))

## [0.92.2](https://github.com/okou-ai/okou/compare/ios-v0.92.1...ios-v0.92.2) (2026-12-09)


### Bug Fixes

* **mail:** retry transient gmail send declines and send batches two at a time ([#55293](https://github.com/okou-ai/okou/issues/55293)) ([bbdb558](https://github.com/okou-ai/okou/commit/bbdb558f151d166f531f9d9f7d730cad9c2f54bf))

## [0.92.1](https://github.com/okou-ai/okou/compare/ios-v0.92.0...ios-v0.92.1) (2026-12-09)


### Bug Fixes

* **ios:** load batch email cards from one batch read and cap draft reads ([#55248](https://github.com/okou-ai/okou/issues/55248)) ([9253964](https://github.com/okou-ai/okou/commit/9253964fb02cb04691325dbe3582d14547707afb))

## [0.92.0](https://github.com/okou-ai/okou/compare/ios-v0.91.1...ios-v0.92.0) (2026-12-09)


### Features

* **app:** add contextual composer placeholders ([#55250](https://github.com/okou-ai/okou/issues/55250)) ([21996d8](https://github.com/okou-ai/okou/commit/21996d8bbbba6ce59f533db5dfdc081b1e77327a))

## [0.91.1](https://github.com/okou-ai/okou/compare/ios-v0.91.0...ios-v0.91.1) (2026-12-09)


### Bug Fixes

* **ios:** stop batch mail sends when a draft reports rejection ([#55192](https://github.com/okou-ai/okou/issues/55192)) ([be9108b](https://github.com/okou-ai/okou/commit/be9108b93efabcd637447872358ffdfb4037bce6))

## [0.91.0](https://github.com/okou-ai/okou/compare/ios-v0.90.1...ios-v0.91.0) (2026-12-09)


### Features

* rename built-in auto model display name to okou ([#55180](https://github.com/okou-ai/okou/issues/55180)) ([097c6b3](https://github.com/okou-ai/okou/commit/097c6b3e21c8e5ea6f7f77778c21dcd83f0463a4))

## [0.90.1](https://github.com/okou-ai/okou/compare/ios-v0.90.0...ios-v0.90.1) (2026-12-08)


### Refactoring

* remove remote device connection moves and simplify device cards ([#55120](https://github.com/okou-ai/okou/issues/55120)) ([6c6d55c](https://github.com/okou-ai/okou/commit/6c6d55c8e9655772f948a669e24af35d18390621))

## [0.90.0](https://github.com/okou-ai/okou/compare/ios-v0.89.1...ios-v0.90.0) (2026-12-08)


### Features

* **chat-events:** upgrade chat event schema to v9 and decouple agent_runs ([#54984](https://github.com/okou-ai/okou/issues/54984)) ([a52967c](https://github.com/okou-ai/okou/commit/a52967c5e2a8d78ad91002cb3c66f067361dbea8))


### Bug Fixes

* **ios:** recover realtime silently instead of showing a live-updates banner ([#55117](https://github.com/okou-ai/okou/issues/55117)) ([e845065](https://github.com/okou-ai/okou/commit/e8450657863a2279bd2dca99ea8b383296b5e742))
* **ios:** show timed remote device access instead of off ([#55109](https://github.com/okou-ai/okou/issues/55109)) ([88c2fd9](https://github.com/okou-ai/okou/commit/88c2fd90c44d31d1252800823cf20de9617e8a1f))

## [0.89.1](https://github.com/okou-ai/okou/compare/ios-v0.89.0...ios-v0.89.1) (2026-12-08)


### Refactoring

* remove followup placeholder and thread workspace feature switches ([#55068](https://github.com/okou-ai/okou/issues/55068)) ([3559790](https://github.com/okou-ai/okou/commit/3559790b71e8005d2208f27916ac324f977b516c))

## [0.89.0](https://github.com/okou-ai/okou/compare/ios-v0.88.3...ios-v0.89.0) (2026-12-08)


### Features

* **mail:** send confirmed mail batches with rolling concurrency of 3 ([#55050](https://github.com/okou-ai/okou/issues/55050)) ([309bc0d](https://github.com/okou-ai/okou/commit/309bc0dccf185110bf69ff0a991ef4d09145cc70))

## [0.88.3](https://github.com/okou-ai/okou/compare/ios-v0.88.2...ios-v0.88.3) (2026-12-08)


### Bug Fixes

* keep ios sends working in chats bound to a direct host ([#54997](https://github.com/okou-ai/okou/issues/54997)) ([6266ace](https://github.com/okou-ai/okou/commit/6266ace96d311f23311d587740d6f95e56f43b04))

## [0.88.2](https://github.com/okou-ai/okou/compare/ios-v0.88.1...ios-v0.88.2) (2026-12-08)


### Documentation

* **ios:** refresh production release marker ([#54974](https://github.com/okou-ai/okou/issues/54974)) ([9262750](https://github.com/okou-ai/okou/commit/9262750debd69090b9823c619f00aee72420c677))

## [0.88.1](https://github.com/okou-ai/okou/compare/ios-v0.88.0...ios-v0.88.1) (2026-12-08)


### Bug Fixes

* **ios:** expand inline code chips when quoting or forking messages ([#54963](https://github.com/okou-ai/okou/issues/54963)) ([c5a8b03](https://github.com/okou-ai/okou/commit/c5a8b033c8394780b893d0736983ebe8793471ab))

## [0.88.0](https://github.com/okou-ai/okou/compare/ios-v0.87.10...ios-v0.88.0) (2026-12-07)


### Features

* load batch email reviews on scroll and send across the full selection ([#54859](https://github.com/okou-ai/okou/issues/54859)) ([a976317](https://github.com/okou-ai/okou/commit/a976317b56120152002c329fc0722b9e1b63400e))

## [0.87.10](https://github.com/okou-ai/okou/compare/ios-v0.87.9...ios-v0.87.10) (2026-12-07)


### Refactoring

* **chat:** retire the cancellation recovery pending thread state ([#54814](https://github.com/okou-ai/okou/issues/54814)) ([c33142b](https://github.com/okou-ai/okou/commit/c33142b1603a2ba04986ebb4a92b5b37a5741eba))

## [0.87.9](https://github.com/okou-ai/okou/compare/ios-v0.87.8...ios-v0.87.9) (2026-12-06)


### Bug Fixes

* **ios:** copy a selection inside one list item without its marker ([#54488](https://github.com/okou-ai/okou/issues/54488)) ([6b67411](https://github.com/okou-ai/okou/commit/6b674110347145b7c762da57ceb49c0163304892))
* **ios:** let the code block copy button receive taps ([#54554](https://github.com/okou-ai/okou/issues/54554)) ([8a4b93c](https://github.com/okou-ai/okou/commit/8a4b93cbd3723044cc70cf07da42fca19fc0c090))
* **ios:** stop squeezing inline code chips in chat tables ([#54485](https://github.com/okou-ai/okou/issues/54485)) ([a62a2a4](https://github.com/okou-ai/okou/commit/a62a2a42d4d46184f21c84b30e2a63b30c7a8dbe))


### CI

* **ios:** run installer regression tests when the swiftlint builder changes ([#54542](https://github.com/okou-ai/okou/issues/54542)) ([2fba715](https://github.com/okou-ai/okou/commit/2fba71569d42b51a2eb6484cc8ea606907492923))


### Performance Improvements

* **ios:** keep drawn answers when collapsed work adds no deliverable ([#54500](https://github.com/okou-ai/okou/issues/54500)) ([3c5d10d](https://github.com/okou-ai/okou/commit/3c5d10d60fecdef1a369155a042b3d36c3698bdc))

## [0.87.8](https://github.com/okou-ai/okou/compare/ios-v0.87.7...ios-v0.87.8) (2026-12-05)


### Bug Fixes

* **ci:** retry transient ios package source fetches ([#54239](https://github.com/okou-ai/okou/issues/54239)) ([bca284f](https://github.com/okou-ai/okou/commit/bca284f00c3f70cfda0908a2665425c08b3bb061))


### Performance Improvements

* **ios:** open conversations with four render groups ([#54417](https://github.com/okou-ai/okou/issues/54417)) ([9307d1b](https://github.com/okou-ai/okou/commit/9307d1bd441f28ead0bd5c680ad5940503c1c561))
* **ios:** pipeline row measurement and keep it across late row changes ([#54385](https://github.com/okou-ai/okou/issues/54385)) ([51663bc](https://github.com/okou-ai/okou/commit/51663bccf0ba9a2a31965e873aad660007158607))

## [0.87.7](https://github.com/okou-ai/okou/compare/ios-v0.87.6...ios-v0.87.7) (2026-12-05)


### Bug Fixes

* **ios:** show remote device connections and allow rename and delete ([#54388](https://github.com/okou-ai/okou/issues/54388)) ([6555bb2](https://github.com/okou-ai/okou/commit/6555bb2241e585ef302663268898707fc6b4e82d))

## [0.87.6](https://github.com/okou-ai/okou/compare/ios-v0.87.5...ios-v0.87.6) (2026-12-05)


### Bug Fixes

* **chat:** keep the member default model when chats send ([#54376](https://github.com/okou-ai/okou/issues/54376)) ([f30d351](https://github.com/okou-ai/okou/commit/f30d3512f7ac35473a295cfdc4ab7482acd524d9)) [#54375](https://github.com/okou-ai/okou/issues/54375)

## [0.87.5](https://github.com/okou-ai/okou/compare/ios-v0.87.4...ios-v0.87.5) (2026-12-04)


### Bug Fixes

* **ios:** correct google ai model and usage recovery ([#54324](https://github.com/okou-ai/okou/issues/54324)) ([a9f621c](https://github.com/okou-ai/okou/commit/a9f621c4b92d6ae2c003f0510456a151ab31429d))

## [0.87.4](https://github.com/okou-ai/okou/compare/ios-v0.87.3...ios-v0.87.4) (2026-12-04)


### Performance Improvements

* **ios:** draw chat table cells as plain text with character selection ([#54298](https://github.com/okou-ai/okou/issues/54298)) ([726afda](https://github.com/okou-ai/okou/commit/726afdad9995aa0ff29a47735e5561e26d14de66))
* **models:** unify startup model endpoints into get /api/v2/models ([#54280](https://github.com/okou-ai/okou/issues/54280)) ([ceaa263](https://github.com/okou-ai/okou/commit/ceaa263c5acec9ce1d5f8b8c675e1db0c04bfc10))

## [0.87.3](https://github.com/okou-ai/okou/compare/ios-v0.87.2...ios-v0.87.3) (2026-12-04)


### Performance Improvements

* **feature-switches:** add lightweight enabled and lab endpoints ([#54220](https://github.com/okou-ai/okou/issues/54220)) ([3e59279](https://github.com/okou-ai/okou/commit/3e5927993ef855b3f721b1c3822b115ba6faaa5f))

## [0.87.2](https://github.com/okou-ai/okou/compare/ios-v0.87.1...ios-v0.87.2) (2026-12-04)


### Bug Fixes

* **ios:** keep chat image previews visible while paging ([#54149](https://github.com/okou-ai/okou/issues/54149)) ([a724af8](https://github.com/okou-ai/okou/commit/a724af84aa3ed50be0e35474ebcedeaf23379591))

## [0.87.1](https://github.com/okou-ai/okou/compare/ios-v0.87.0...ios-v0.87.1) (2026-12-04)


### Refactoring

* **app:** remove IntersectionObserver usages and ban DOM observers ([#54167](https://github.com/okou-ai/okou/issues/54167)) ([d8c538a](https://github.com/okou-ai/okou/commit/d8c538ade3ada7f21bad15e86ffaa4c35cf6e2c5))

## [0.87.0](https://github.com/okou-ai/okou/compare/ios-v0.86.0...ios-v0.87.0) (2026-12-04)


### Features

* **ios:** follow tasks sent from ios in a live activity ([#53158](https://github.com/okou-ai/okou/issues/53158)) ([a1fa546](https://github.com/okou-ai/okou/commit/a1fa546a078afaad9263dbbe4892577680594e28))


### Performance Improvements

* **ios:** cache row heights for answers with actions or collapsed work ([#53542](https://github.com/okou-ai/okou/issues/53542)) ([c4815be](https://github.com/okou-ai/okou/commit/c4815be744ce25326c70e00e9501224fc44f5cb8))

## [0.86.0](https://github.com/okou-ai/okou/compare/ios-v0.85.1...ios-v0.86.0) (2026-12-03)


### Features

* mention project artifacts in chat ([#53066](https://github.com/okou-ai/okou/issues/53066)) ([7cf3475](https://github.com/okou-ai/okou/commit/7cf3475b1ab59536e3894435818ceee3478ac24a))

## [0.85.1](https://github.com/okou-ai/okou/compare/ios-v0.85.0...ios-v0.85.1) (2026-12-03)


### Refactoring

* scope connector account access to members ([#53107](https://github.com/okou-ai/okou/issues/53107)) ([dcbeba4](https://github.com/okou-ai/okou/commit/dcbeba49e771c5a8842b3acd927b25a7a30f13a5))

## [0.85.0](https://github.com/okou-ai/okou/compare/ios-v0.84.1...ios-v0.85.0) (2026-12-02)


### Features

* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))

## [0.84.1](https://github.com/okou-ai/okou/compare/ios-v0.84.0...ios-v0.84.1) (2026-12-02)


### Bug Fixes

* **ios:** rest the for you caught-up panel on the ground ([#53037](https://github.com/okou-ai/okou/issues/53037)) ([c457b21](https://github.com/okou-ai/okou/commit/c457b214bd9bc1dd9b9ce8304bde149fe8829d5f))

## [0.84.0](https://github.com/okou-ai/okou/compare/ios-v0.83.0...ios-v0.84.0) (2026-12-02)


### Features

* **ios:** stack consecutive chat images and swipe through attachments ([#52933](https://github.com/okou-ai/okou/issues/52933)) ([fe78bca](https://github.com/okou-ai/okou/commit/fe78bcab34ff360338e804b204b7192e1f133348))

## [0.83.0](https://github.com/okou-ai/okou/compare/ios-v0.82.0...ios-v0.83.0) (2026-12-02)


### Features

* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))

## [0.82.0](https://github.com/okou-ai/okou/compare/ios-v0.81.1...ios-v0.82.0) (2026-12-02)


### Features

* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))

## [0.81.1](https://github.com/okou-ai/okou/compare/ios-v0.81.0...ios-v0.81.1) (2026-12-02)


### Bug Fixes

* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))


### Refactoring

* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))

## [0.81.0](https://github.com/okou-ai/okou/compare/ios-v0.80.0...ios-v0.81.0) (2026-12-01)


### Features

* **ios:** add chat message cards and sheets to design system catalog ([#52335](https://github.com/okou-ai/okou/issues/52335)) ([bf6b582](https://github.com/okou-ai/okou/commit/bf6b582d7505582e445f9a62f7a64dc009aed78b))

## [0.80.0](https://github.com/okou-ai/okou/compare/ios-v0.79.0...ios-v0.80.0) (2026-12-01)


### Features

* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))

## [0.79.0](https://github.com/okou-ai/okou/compare/ios-v0.78.0...ios-v0.79.0) (2026-12-01)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))

## [0.78.0](https://github.com/okou-ai/okou/compare/ios-v0.77.0...ios-v0.78.0) (2026-12-01)


### Features

* **ios:** refine the task live activity layouts ([#52329](https://github.com/okou-ai/okou/issues/52329)) ([2801121](https://github.com/okou-ai/okou/commit/2801121334101ff19e059d68f76048922d575efd))

## [0.77.0](https://github.com/okou-ai/okou/compare/ios-v0.76.1...ios-v0.77.0) (2026-12-01)


### Features

* **ios:** add the task live activity layouts ([#52300](https://github.com/okou-ai/okou/issues/52300)) ([ec982d4](https://github.com/okou-ai/okou/commit/ec982d417aaa7da1fefb54456038eb9245bc4630))

## [0.76.1](https://github.com/okou-ai/okou/compare/ios-v0.76.0...ios-v0.76.1) (2026-11-30)


### Bug Fixes

* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))

## [0.76.0](https://github.com/okou-ai/okou/compare/ios-v0.75.1...ios-v0.76.0) (2026-11-30)


### Features

* **ios:** align chat message information architecture and native layouts ([#52031](https://github.com/okou-ai/okou/issues/52031)) ([35cf227](https://github.com/okou-ai/okou/commit/35cf22764bb2e57f52f7d00f8b27f83647cb1c5b))

## [0.75.1](https://github.com/okou-ai/okou/compare/ios-v0.75.0...ios-v0.75.1) (2026-11-30)


### Bug Fixes

* **ios:** preserve sources in for you draft handoffs ([#52078](https://github.com/okou-ai/okou/issues/52078)) ([8f07e2a](https://github.com/okou-ai/okou/commit/8f07e2a6aa63c402d7cfd7438cf2c2b7394c4dfd))
* **ios:** upload chat attachment parts concurrently and retry transient failures ([#52073](https://github.com/okou-ai/okou/issues/52073)) ([61dd9a8](https://github.com/okou-ai/okou/commit/61dd9a878452e587a37a9467337159977f712fc3))

## [0.75.0](https://github.com/okou-ai/okou/compare/ios-v0.74.4...ios-v0.75.0) (2026-11-30)


### Features

* aggregate voice clips into single composer slot across web, ios, and api ([#52030](https://github.com/okou-ai/okou/issues/52030)) ([b507f40](https://github.com/okou-ai/okou/commit/b507f407c0f81744c208ab4e8a612b427b9145ba))


### Bug Fixes

* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))

## [0.74.4](https://github.com/okou-ai/okou/compare/ios-v0.74.3...ios-v0.74.4) (2026-11-30)


### Bug Fixes

* **ios:** load thread connectors in one request with skeleton rows ([#51642](https://github.com/okou-ai/okou/issues/51642)) ([99b56cf](https://github.com/okou-ai/okou/commit/99b56cf94094fbc6fb13b4ef3c9f6b588f85b43e))

## [0.74.3](https://github.com/okou-ai/okou/compare/ios-v0.74.2...ios-v0.74.3) (2026-11-30)


### Bug Fixes

* **ios:** decouple ephemeral composer voice input and isolate for you cover ([#51928](https://github.com/okou-ai/okou/issues/51928)) ([b92bb42](https://github.com/okou-ai/okou/commit/b92bb42edabcb67ab466928f783a247114045f47))

## [0.74.2](https://github.com/okou-ai/okou/compare/ios-v0.74.1...ios-v0.74.2) (2026-11-29)


### Bug Fixes

* **ios:** measure for you room height on persistent content container ([#51809](https://github.com/okou-ai/okou/issues/51809)) ([a00ef5f](https://github.com/okou-ai/okou/commit/a00ef5f2f4520d84778139aaf4a390f90978e667)) [#51694](https://github.com/okou-ai/okou/issues/51694)
* remove the remote device approval scope notice ([#51779](https://github.com/okou-ai/okou/issues/51779)) ([3c64087](https://github.com/okou-ai/okou/commit/3c6408732b33a67cacb747eb13a42b0eb9a9f90d))

## [0.74.1](https://github.com/okou-ai/okou/compare/ios-v0.74.0...ios-v0.74.1) (2026-11-27)


### Bug Fixes

* **ios:** show optimistic thinking footer and keep queued avatar ([#51619](https://github.com/okou-ai/okou/issues/51619)) ([769f407](https://github.com/okou-ai/okou/commit/769f4079c8a763b42fdb2f1d462d1bf1190fecc1))

## [0.74.0](https://github.com/okou-ai/okou/compare/ios-v0.73.0...ios-v0.74.0) (2026-11-27)


### Features

* **artifacts:** add unified artifact access api, files dual-write, and client migration ([#51416](https://github.com/okou-ai/okou/issues/51416)) ([2980f4b](https://github.com/okou-ai/okou/commit/2980f4b5f176b0fa5cd871b71a1c5a9a90717eb5))

## [0.73.0](https://github.com/okou-ai/okou/compare/ios-v0.72.0...ios-v0.73.0) (2026-11-27)


### Features

* **ios:** sync recent workflows with the server ([#51413](https://github.com/okou-ai/okou/issues/51413)) ([c3b0cef](https://github.com/okou-ai/okou/commit/c3b0cef6ccc1065beb156f836920882fe91b867b))

## [0.72.0](https://github.com/okou-ai/okou/compare/ios-v0.71.2...ios-v0.72.0) (2026-11-27)


### Features

* **api,ios:** remove transitional client transforms and support google ai on ios ([#51397](https://github.com/okou-ai/okou/issues/51397)) ([837d89a](https://github.com/okou-ai/okou/commit/837d89a786d8b798eb44305ade70b8a17fd66c1d))

## [0.71.2](https://github.com/okou-ai/okou/compare/ios-v0.71.1...ios-v0.71.2) (2026-11-27)


### Bug Fixes

* **ios:** show google ai models in the model picker ([#51365](https://github.com/okou-ai/okou/issues/51365)) ([90e5c77](https://github.com/okou-ai/okou/commit/90e5c7752f976704692e584b03827e4c5e332400))

## [0.71.1](https://github.com/okou-ai/okou/compare/ios-v0.71.0...ios-v0.71.1) (2026-11-27)


### Bug Fixes

* **ios:** allow swiping back across an empty for you page ([#51308](https://github.com/okou-ai/okou/issues/51308)) ([dc770d5](https://github.com/okou-ai/okou/commit/dc770d5689bb1dd38ba597e5330e7dbe0c376d3c))
* **ios:** keep archive undo on its originating page ([#51309](https://github.com/okou-ai/okou/issues/51309)) ([79877d3](https://github.com/okou-ai/okou/commit/79877d3c667aad5f39e61c278ce91bea88ede5da))
* **ios:** load connected settings from the batch overview ([#51311](https://github.com/okou-ai/okou/issues/51311)) ([61c46a1](https://github.com/okou-ai/okou/commit/61c46a16f08270103ace5b3eeaa2058de7a4f4ce))

## [0.71.0](https://github.com/okou-ai/okou/compare/ios-v0.70.2...ios-v0.71.0) (2026-11-27)


### Features

* **ios:** accept follow-up suggestions from composer primary slot ([#51286](https://github.com/okou-ai/okou/issues/51286)) ([7ebaab9](https://github.com/okou-ai/okou/commit/7ebaab990143b3c9968a5ec37092e26abc6a4684))


### Bug Fixes

* **ios:** match web thread motion, completion and day dividers ([#51170](https://github.com/okou-ai/okou/issues/51170)) ([445c951](https://github.com/okou-ai/okou/commit/445c9518defb3bb86f104d8e26c06066dafb2ea0))

## [0.70.2](https://github.com/okou-ai/okou/compare/ios-v0.70.1...ios-v0.70.2) (2026-11-27)


### Bug Fixes

* **ios:** restore the for you card when the keyboard closes ([#51262](https://github.com/okou-ai/okou/issues/51262)) ([a8675a3](https://github.com/okou-ai/okou/commit/a8675a39689a07ef203ab1e2b8527062648aeb3f))

## [0.70.1](https://github.com/okou-ai/okou/compare/ios-v0.70.0...ios-v0.70.1) (2026-11-26)


### Bug Fixes

* **ios:** dismiss image previews with a vertical swipe ([#51247](https://github.com/okou-ai/okou/issues/51247)) ([236705f](https://github.com/okou-ai/okou/commit/236705fb0a1e82efd56c0dd239178c92f3ebd32b))
* **ios:** scope chat archive undo to the originating view ([#51253](https://github.com/okou-ai/okou/issues/51253)) ([391e1f9](https://github.com/okou-ai/okou/commit/391e1f9114e3e9309972a716e52489541366d87a))

## [0.70.0](https://github.com/okou-ai/okou/compare/ios-v0.69.3...ios-v0.70.0) (2026-11-26)


### Features

* **ios:** focus for you on one larger card at a time ([#51218](https://github.com/okou-ai/okou/issues/51218)) ([632780d](https://github.com/okou-ai/okou/commit/632780d28fe673558abb8f5e22bdaaab4da2d086))


### Bug Fixes

* **ios:** preserve inline voice recordings in sent messages ([#51251](https://github.com/okou-ai/okou/issues/51251)) ([4881092](https://github.com/okou-ai/okou/commit/4881092121fbe885d59bf634dbbdc123d7e5b584))

## [0.69.3](https://github.com/okou-ai/okou/compare/ios-v0.69.2...ios-v0.69.3) (2026-11-26)


### Bug Fixes

* **ios:** keep single recording sends compact ([#51248](https://github.com/okou-ai/okou/issues/51248)) ([b6e7974](https://github.com/okou-ai/okou/commit/b6e7974d6b9966f048fc82702ce32614cb73375d))

## [0.69.2](https://github.com/okou-ai/okou/compare/ios-v0.69.1...ios-v0.69.2) (2026-11-26)


### Bug Fixes

* **ios:** play voice clips inline in the chat composer ([#51227](https://github.com/okou-ai/okou/issues/51227)) ([6e628b5](https://github.com/okou-ai/okou/commit/6e628b513de31b758330caf30e856f9133c04200))

## [0.69.1](https://github.com/okou-ai/okou/compare/ios-v0.69.0...ios-v0.69.1) (2026-11-26)


### Refactoring

* **ios:** remove spotify app authorization sdk ([#51237](https://github.com/okou-ai/okou/issues/51237)) ([45ada95](https://github.com/okou-ai/okou/commit/45ada953eccf4f768fe2e931063aca34e601019b))
* resolve message artifacts by url and navigate within their chat group ([#51081](https://github.com/okou-ai/okou/issues/51081)) ([fe23396](https://github.com/okou-ai/okou/commit/fe233968313c8ef91e51bd11ea6d75a4551ddf83))

## [0.69.0](https://github.com/okou-ai/okou/compare/ios-v0.68.0...ios-v0.69.0) (2026-11-26)


### Features

* **ios:** reject graph state in observable owners ([#51160](https://github.com/okou-ai/okou/issues/51160)) ([efff3c2](https://github.com/okou-ai/okou/commit/efff3c205360bd4ed8334b5e6e4ecd0204110c83))

## [0.68.0](https://github.com/okou-ai/okou/compare/ios-v0.67.4...ios-v0.68.0) (2026-11-26)


### Features

* offer four feedback choices on suggestion cards ([#51173](https://github.com/okou-ai/okou/issues/51173)) ([4f89ea3](https://github.com/okou-ai/okou/commit/4f89ea375bdad29e8180bf76011733206f402fcf))


### Bug Fixes

* **ios:** match the web chat thinking animation ([#51168](https://github.com/okou-ai/okou/issues/51168)) ([a82432a](https://github.com/okou-ai/okou/commit/a82432a4cd630f2ab87180431cd4627ad89d619f))


### Refactoring

* **ios:** keep the connector choices' status in the session graph ([#51146](https://github.com/okou-ai/okou/issues/51146)) ([f655b57](https://github.com/okou-ai/okou/commit/f655b576c8a8e843d398d459c47d0fbfea243132))
* **ios:** keep the for you deck in the session graph ([#51153](https://github.com/okou-ai/okou/issues/51153)) ([5202a6d](https://github.com/okou-ai/okou/commit/5202a6d7103599bcaa8e3ae4fa03fd37b1779423))

## [0.67.4](https://github.com/okou-ai/okou/compare/ios-v0.67.3...ios-v0.67.4) (2026-11-26)


### Bug Fixes

* **ci:** allow compatible ios test products across runner image revisions ([#51147](https://github.com/okou-ai/okou/issues/51147)) ([7495108](https://github.com/okou-ai/okou/commit/74951083c486ca09acf7b775d65232202e0d12a6))

## [0.67.3](https://github.com/okou-ai/okou/compare/ios-v0.67.2...ios-v0.67.3) (2026-11-26)


### Bug Fixes

* **ios:** use skeletons while connector lists load ([#51076](https://github.com/okou-ai/okou/issues/51076)) ([d060f19](https://github.com/okou-ai/okou/commit/d060f19e17e0e66d65a6445dd28f53280ce93475))

## [0.67.2](https://github.com/okou-ai/okou/compare/ios-v0.67.1...ios-v0.67.2) (2026-11-26)


### Refactoring

* **ios:** remove connector management feature switch ([#51077](https://github.com/okou-ai/okou/issues/51077)) ([79c9d56](https://github.com/okou-ai/okou/commit/79c9d5630289c1fc7058fa7984c18593943ce31a))

## [0.67.1](https://github.com/okou-ai/okou/compare/ios-v0.67.0...ios-v0.67.1) (2026-11-26)


### Refactoring

* **ios:** keep the workspace status and chat row mutations in the session graph ([#51053](https://github.com/okou-ai/okou/issues/51053)) ([fce69c7](https://github.com/okou-ai/okou/commit/fce69c7005f6edbb6ea110eb1e9e8477c53cfe6d))

## [0.67.0](https://github.com/okou-ai/okou/compare/ios-v0.66.10...ios-v0.67.0) (2026-11-26)


### Features

* **ios:** authorize supported connectors through installed apps ([#50975](https://github.com/okou-ai/okou/issues/50975)) ([a105bd9](https://github.com/okou-ai/okou/commit/a105bd92a24247370daf3b932a7d20fc7ab61d87))


### Refactoring

* **ios:** keep the connector account page's lifetime in the graph ([#51034](https://github.com/okou-ai/okou/issues/51034)) ([e72339f](https://github.com/okou-ai/okou/commit/e72339f4f24242df267ee4d5af099d2b8e771d21))

## [0.66.10](https://github.com/okou-ai/okou/compare/ios-v0.66.9...ios-v0.66.10) (2026-11-26)


### Refactoring

* **ios:** keep the attachment and result viewers in the session graph ([#51015](https://github.com/okou-ai/okou/issues/51015)) ([683b716](https://github.com/okou-ai/okou/commit/683b716b2431956524e87d38797c2847a1f3052b))

## [0.66.9](https://github.com/okou-ai/okou/compare/ios-v0.66.8...ios-v0.66.9) (2026-11-26)


### Bug Fixes

* **ios:** keep attachment upload progress on composer thumbnails ([#51004](https://github.com/okou-ai/okou/issues/51004)) ([bd65095](https://github.com/okou-ai/okou/commit/bd65095b87d2f95c15bca6b636b43a778532e926))

## [0.66.8](https://github.com/okou-ai/okou/compare/ios-v0.66.7...ios-v0.66.8) (2026-11-26)


### Bug Fixes

* **ios:** return to the current for you card after viewing its source ([#50995](https://github.com/okou-ai/okou/issues/50995)) ([2b45f72](https://github.com/okou-ai/okou/commit/2b45f72d02f722a97207a5134074bd77d67b933e))

## [0.66.7](https://github.com/okou-ai/okou/compare/ios-v0.66.6...ios-v0.66.7) (2026-11-26)


### Bug Fixes

* **ios:** open connector oauth in the default browser ([#50955](https://github.com/okou-ai/okou/issues/50955)) ([4f36183](https://github.com/okou-ai/okou/commit/4f3618352c844513ac47b64b5f269b74a3c01dd5))
* **ios:** share website links from chat previews ([#50977](https://github.com/okou-ai/okou/issues/50977)) ([f902c7b](https://github.com/okou-ai/okou/commit/f902c7b6ff7f46ee7cdb9e1f22ee97ab4429d317))
* **ios:** show credit usage alongside reply actions ([#50996](https://github.com/okou-ai/okou/issues/50996)) ([bc1c783](https://github.com/okou-ai/okou/commit/bc1c783e7646cd34bb234dde28a6faf154a0f7c6))

## [0.66.6](https://github.com/okou-ai/okou/compare/ios-v0.66.5...ios-v0.66.6) (2026-11-26)


### Refactoring

* **ios:** keep model selection state in the session graph ([#50925](https://github.com/okou-ai/okou/issues/50925)) ([176ebd4](https://github.com/okou-ai/okou/commit/176ebd47b318936c2a82c12e1f7bec0a881d11ec))

## [0.66.5](https://github.com/okou-ai/okou/compare/ios-v0.66.4...ios-v0.66.5) (2026-11-25)


### Bug Fixes

* **ios:** display chat time elements in the device locale ([#50904](https://github.com/okou-ai/okou/issues/50904)) ([377b31f](https://github.com/okou-ai/okou/commit/377b31f32803a708edefe0d55d8f7b9101a53526))

## [0.66.4](https://github.com/okou-ai/okou/compare/ios-v0.66.3...ios-v0.66.4) (2026-11-25)


### Bug Fixes

* **ios:** stack filename and size in composer attachment chips ([#50903](https://github.com/okou-ai/okou/issues/50903)) ([eb3e75a](https://github.com/okou-ai/okou/commit/eb3e75a5d174504f462d93ca430ffb1e4dc2366c))

## [0.66.3](https://github.com/okou-ai/okou/compare/ios-v0.66.2...ios-v0.66.3) (2026-11-25)


### Refactoring

* **ios:** keep connector action status reads in the session store ([#50878](https://github.com/okou-ai/okou/issues/50878)) ([5c8f655](https://github.com/okou-ai/okou/commit/5c8f655bc972079a32ec613ac75ccf0f8d719f6c))

## [0.66.2](https://github.com/okou-ai/okou/compare/ios-v0.66.1...ios-v0.66.2) (2026-11-25)


### Bug Fixes

* **ios:** open google authorization directly and show connection progress ([#50834](https://github.com/okou-ai/okou/issues/50834)) ([1bbaf52](https://github.com/okou-ai/okou/commit/1bbaf52d0c037bf6ee54454478c15bd561dac7c9))


### Refactoring

* **ios:** keep composer connector reads and their snapshot in the session graph ([#50867](https://github.com/okou-ai/okou/issues/50867)) ([f2940d7](https://github.com/okou-ai/okou/commit/f2940d7d832b793868382a90310c15897c231024))

## [0.66.1](https://github.com/okou-ai/okou/compare/ios-v0.66.0...ios-v0.66.1) (2026-11-25)


### Bug Fixes

* **ios:** return all connector oauth attempts to the app ([#50773](https://github.com/okou-ai/okou/issues/50773)) ([e683a88](https://github.com/okou-ai/okou/commit/e683a886bb389afe4671e7eca49a100d485137eb))


### Refactoring

* **ios:** let identity images own their request instead of a graph read ([#50835](https://github.com/okou-ai/okou/issues/50835)) ([151555b](https://github.com/okou-ai/okou/commit/151555b72075f400ce1aee266fa5f11a5924555d))
* **ios:** pass mention sources through SwiftUI instead of the editor ([#50848](https://github.com/okou-ai/okou/issues/50848)) ([2038a32](https://github.com/okou-ai/okou/commit/2038a32d33c66d819514dee25cba746ae8095c7c))

## [0.66.0](https://github.com/okou-ai/okou/compare/ios-v0.65.10...ios-v0.66.0) (2026-11-25)


### Features

* show the workspace initial on default workspace logos ([#50380](https://github.com/okou-ai/okou/issues/50380)) ([1b432c5](https://github.com/okou-ai/okou/commit/1b432c5ccfdb04d7dcddb8ac26ff7f0ce471834a))


### Bug Fixes

* **ios:** lift the for you dock off the sea with veiled glass ([#50822](https://github.com/okou-ai/okou/issues/50822)) ([00fc5e9](https://github.com/okou-ai/okou/commit/00fc5e98623ea71fbc6df6c77bd319bd3a3e9b53))


### Refactoring

* **ios:** keep confirmed personal subscriptions in the session graph ([#50814](https://github.com/okou-ai/okou/issues/50814)) ([980deec](https://github.com/okou-ai/okou/commit/980deec9750a67b53da3b4ac09df30f81e3496cf))

## [0.65.10](https://github.com/okou-ai/okou/compare/ios-v0.65.9...ios-v0.65.10) (2026-11-25)


### Bug Fixes

* **ios:** try google connector universal links before browser authorization ([#50771](https://github.com/okou-ai/okou/issues/50771)) ([9b3c7f0](https://github.com/okou-ai/okou/commit/9b3c7f08e8a1669d118bf367000a4ec0012120c1))


### Refactoring

* **ios:** read the chat list and selection from the session graph ([#50787](https://github.com/okou-ai/okou/issues/50787)) ([1ecc07f](https://github.com/okou-ai/okou/commit/1ecc07f20e600c6943e0b4fe2987cb44cfb1aab2))

## [0.65.9](https://github.com/okou-ai/okou/compare/ios-v0.65.8...ios-v0.65.9) (2026-11-25)


### Bug Fixes

* **ios:** support connector method switching and direct oauth ([#50742](https://github.com/okou-ai/okou/issues/50742)) ([15898a8](https://github.com/okou-ai/okou/commit/15898a82453dea810807d25dadf545365d4c16df))

## [0.65.8](https://github.com/okou-ai/okou/compare/ios-v0.65.7...ios-v0.65.8) (2026-11-25)


### CI

* **ios:** remove the app review submission workflow ([#50737](https://github.com/okou-ai/okou/issues/50737)) ([dc6de0a](https://github.com/okou-ai/okou/commit/dc6de0af465f9e8b273502f5d6de0d0c8a87b48a))


### Refactoring

* **ios:** keep the conversation reading window in the session graph ([#50739](https://github.com/okou-ai/okou/issues/50739)) ([3edf334](https://github.com/okou-ai/okou/commit/3edf334954030f929e51cd046fe7c599eea55dc3))
* **ios:** keep the sidebar draft marks in the session graph ([#50756](https://github.com/okou-ai/okou/issues/50756)) ([b63a254](https://github.com/okou-ai/okou/commit/b63a254b7e35c1ebbe2b045abb9549b0cb953da5))
* **ios:** keep the workspace search input in the session graph ([#50750](https://github.com/okou-ai/okou/issues/50750)) ([e466437](https://github.com/okou-ai/okou/commit/e466437b3f09c0597efbbb7fa84bdb569acd57f7))

## [0.65.7](https://github.com/okou-ai/okou/compare/ios-v0.65.6...ios-v0.65.7) (2026-11-25)


### Refactoring

* **ios:** keep the failure recovery state in the session graph ([#50722](https://github.com/okou-ai/okou/issues/50722)) ([d4491b4](https://github.com/okou-ai/okou/commit/d4491b4516895fe48a692663b6784a5146e12801))

## [0.65.6](https://github.com/okou-ai/okou/compare/ios-v0.65.5...ios-v0.65.6) (2026-11-25)


### Refactoring

* **ios:** keep the conversation's delivery state in the session graph ([#50712](https://github.com/okou-ai/okou/issues/50712)) ([98141fe](https://github.com/okou-ai/okou/commit/98141fecb19a1f8c853a6b283c61f65f5686195e))

## [0.65.5](https://github.com/okou-ai/okou/compare/ios-v0.65.4...ios-v0.65.5) (2026-11-25)


### Refactoring

* **ios:** keep the permission batch card state in the session graph ([#50695](https://github.com/okou-ai/okou/issues/50695)) ([d36b536](https://github.com/okou-ai/okou/commit/d36b536ce5084a1bb4bc5b46762e6e9dba73ab24))
* **ios:** keep the permission card state in the session graph ([#50685](https://github.com/okou-ai/okou/issues/50685)) ([f2257c6](https://github.com/okou-ai/okou/commit/f2257c692f9adf2e21817021b00c3e69b4d3db73))

## [0.65.4](https://github.com/okou-ai/okou/compare/ios-v0.65.3...ios-v0.65.4) (2026-11-25)


### Refactoring

* **ios:** keep the fork attempt and model settings in the session graph ([#50673](https://github.com/okou-ai/okou/issues/50673)) ([5bd6a2a](https://github.com/okou-ai/okou/commit/5bd6a2a951279a84d432acbe8c91271959357fe7))
* **ios:** keep the run usage table in the session graph ([#50672](https://github.com/okou-ai/okou/issues/50672)) ([1419225](https://github.com/okou-ai/okou/commit/1419225a07be06a556836059caf28a770f588345))

## [0.65.3](https://github.com/okou-ai/okou/compare/ios-v0.65.2...ios-v0.65.3) (2026-11-24)


### Refactoring

* **ios:** keep the activity phrase selection in the session graph ([#50646](https://github.com/okou-ai/okou/issues/50646)) ([1961638](https://github.com/okou-ai/okou/commit/1961638b7019cad78ea503e57304250cb3e2db0f))
* **ios:** keep the mail draft card state in the session graph ([#50625](https://github.com/okou-ai/okou/issues/50625)) ([e19e656](https://github.com/okou-ai/okou/commit/e19e656af29b540697e9ae5b6277d8418bb78458))

## [0.65.2](https://github.com/okou-ai/okou/compare/ios-v0.65.1...ios-v0.65.2) (2026-11-24)


### Refactoring

* **ios:** keep approval card values in the session store ([#50587](https://github.com/okou-ai/okou/issues/50587)) ([2cfbd20](https://github.com/okou-ai/okou/commit/2cfbd20b2879317c984a3615ae2a283385b371c1))
* **ios:** keep the computer access card's state in the session graph ([#50617](https://github.com/okou-ai/okou/issues/50617)) ([e61f5f2](https://github.com/okou-ai/okou/commit/e61f5f20a81081c75631ea5cf104eca6aee758b8))
* **ios:** keep the ssh access card's state in the session graph ([#50611](https://github.com/okou-ai/okou/issues/50611)) ([51c0094](https://github.com/okou-ai/okou/commit/51c009401272ec7af574e6e6309b54aebed98eeb))

## [0.65.1](https://github.com/okou-ai/okou/compare/ios-v0.65.0...ios-v0.65.1) (2026-11-24)


### Refactoring

* **ios:** keep message attachment and artifact reads in the session store ([#50569](https://github.com/okou-ai/okou/issues/50569)) ([4a6e96a](https://github.com/okou-ai/okou/commit/4a6e96a6132f20fbf567f21e3788d5f208e3add7))
* **ios:** keep permission card reads in the session store ([#50581](https://github.com/okou-ai/okou/issues/50581)) ([df3660c](https://github.com/okou-ai/okou/commit/df3660c158d67eba3b2d72261794679cde347491))

## [0.65.0](https://github.com/okou-ai/okou/compare/ios-v0.64.0...ios-v0.65.0) (2026-11-24)


### Features

* **ios:** say what for you directions do and throw the top card both ways ([#50568](https://github.com/okou-ai/okou/issues/50568)) ([dfc99d5](https://github.com/okou-ai/okou/commit/dfc99d5c28b54aa7d1d7960f2d46938732f8e19a))


### Bug Fixes

* **ios:** close the fork after its sheet dismisses ([#50554](https://github.com/okou-ai/okou/issues/50554)) ([ef5b4dc](https://github.com/okou-ai/okou/commit/ef5b4dc21a619da181fa8c6283fe07c00b72e3d0))


### Refactoring

* **ios:** keep conversation reads and run usage in the session Store ([#50556](https://github.com/okou-ai/okou/issues/50556)) ([229d5ea](https://github.com/okou-ai/okou/commit/229d5ea180cebda0c13f98987025c841d2211651))

## [0.64.0](https://github.com/okou-ai/okou/compare/ios-v0.63.1...ios-v0.64.0) (2026-11-24)


### Features

* add member-wide connector account approval ([#50516](https://github.com/okou-ai/okou/issues/50516)) ([ff76d52](https://github.com/okou-ai/okou/commit/ff76d52e21a55cd8f3e34a513e7e5fcfd8ab1e1b))
* **ios:** scroll for you reasons in place instead of show more ([#50498](https://github.com/okou-ai/okou/issues/50498)) ([6a86eb2](https://github.com/okou-ai/okou/commit/6a86eb23751bda3334908e384e9ddc100a553bb7))


### Bug Fixes

* **ios:** discard drafts for unavailable chats ([#50503](https://github.com/okou-ai/okou/issues/50503)) ([4aeac42](https://github.com/okou-ai/okou/commit/4aeac42344c6a9c6a81bbb472d509e04548d8c1d))
* **ios:** truncate collapsed follow-up suggestions to one line ([#50529](https://github.com/okou-ai/okou/issues/50529)) ([85dc94d](https://github.com/okou-ai/okou/commit/85dc94d473e47d9fbb4606946970e8c58b8985f6))


### Refactoring

* **ios:** keep the conversation transcript in the workspace graph ([#50497](https://github.com/okou-ai/okou/issues/50497)) ([36d3201](https://github.com/okou-ai/okou/commit/36d3201459a8c12fd00393f3593e1691679de5db))


### Performance Improvements

* **ci:** overlap ios simulator startup and compilation in the merge queue ([#50530](https://github.com/okou-ai/okou/issues/50530)) ([63e4fae](https://github.com/okou-ai/okou/commit/63e4fae81f0ab37694e0ad1b66473ceb47a45957))

## [0.63.1](https://github.com/okou-ai/okou/compare/ios-v0.63.0...ios-v0.63.1) (2026-11-24)


### Bug Fixes

* **ios:** preserve the first voice input through microphone permission ([#50506](https://github.com/okou-ai/okou/issues/50506)) ([f372155](https://github.com/okou-ai/okou/commit/f3721557e647ec53aee0209cbf830b6ef237e7be))

## [0.63.0](https://github.com/okou-ai/okou/compare/ios-v0.62.2...ios-v0.63.0) (2026-11-24)


### Features

* **native:** manage member-wide connector account access ([#50496](https://github.com/okou-ai/okou/issues/50496)) ([eda9b10](https://github.com/okou-ai/okou/commit/eda9b103a4531c6c23058180f5150e11a3a986e9))


### Bug Fixes

* **ios:** use the native multiline return key in chat ([#50487](https://github.com/okou-ai/okou/issues/50487)) ([4a913f2](https://github.com/okou-ai/okou/commit/4a913f2959d900ff4ef2491ce2bebbf48accd0b8))

## [0.62.2](https://github.com/okou-ai/okou/compare/ios-v0.62.1...ios-v0.62.2) (2026-11-24)


### Refactoring

* **ios:** keep the composer's state in the workspace graph ([#50406](https://github.com/okou-ai/okou/issues/50406)) ([accb5df](https://github.com/okou-ai/okou/commit/accb5df191d2eae42ebbadd7b392e23883744ebf))

## [0.62.1](https://github.com/okou-ai/okou/compare/ios-v0.62.0...ios-v0.62.1) (2026-11-24)


### Bug Fixes

* **ios:** avoid document cover flashes on preview open ([#50426](https://github.com/okou-ai/okou/issues/50426)) ([21678e5](https://github.com/okou-ai/okou/commit/21678e5b1400ed8d4f5770148b2e38cb6f5a44d9))

## [0.62.0](https://github.com/okou-ai/okou/compare/ios-v0.61.1...ios-v0.62.0) (2026-11-24)


### Features

* **ios:** add connector management and align chat account controls ([#50371](https://github.com/okou-ai/okou/issues/50371)) ([b6afd7e](https://github.com/okou-ai/okou/commit/b6afd7e2be27cb0356358062dc7bb813200d18f9))
* **ios:** support follow-up placeholders and cache workspace feature switches ([#50378](https://github.com/okou-ai/okou/issues/50378)) ([4e41392](https://github.com/okou-ai/okou/commit/4e41392755b97917cdaa67a070b7951d2a219921))


### Bug Fixes

* **ios:** align the sidebar loading row with chat titles ([#50410](https://github.com/okou-ai/okou/issues/50410)) ([2e85a3a](https://github.com/okou-ai/okou/commit/2e85a3acd10b9599ebada526124bb6471f4fbff7))

## [0.61.1](https://github.com/okou-ai/okou/compare/ios-v0.61.0...ios-v0.61.1) (2026-11-24)


### Bug Fixes

* **ios:** offer password sign-in from the email code screen ([#50382](https://github.com/okou-ai/okou/issues/50382)) ([7f77e6e](https://github.com/okou-ai/okou/commit/7f77e6e291605036e6a31afab9f3ef6aa4e5dbab))


### Refactoring

* **ios:** drive workspace returns with one pan recognizer ([#50355](https://github.com/okou-ai/okou/issues/50355)) ([aad511d](https://github.com/okou-ai/okou/commit/aad511d326a04d0b83628f801b5191c97b47dbe7))

## [0.61.0](https://github.com/okou-ai/okou/compare/ios-v0.60.0...ios-v0.61.0) (2026-11-24)


### Features

* add recording chips to chat composers behind a switch ([#50334](https://github.com/okou-ai/okou/issues/50334)) ([7fa55b1](https://github.com/okou-ai/okou/commit/7fa55b15b8286465939af85fe2faeaa1d39a952e))

## [0.60.0](https://github.com/okou-ai/okou/compare/ios-v0.59.2...ios-v0.60.0) (2026-11-23)


### Features

* archive projects in the chat sidebar ([#50306](https://github.com/okou-ai/okou/issues/50306)) ([8c9f004](https://github.com/okou-ai/okou/commit/8c9f004ac760d95f3f47e8e3fa83d470f2de28c6))


### Bug Fixes

* **ios:** slide chat feedback out from its drag position ([#50328](https://github.com/okou-ai/okou/issues/50328)) ([2b8f121](https://github.com/okou-ai/okou/commit/2b8f121778cb8bf819e69ac616bcc89ac3a23204))
* **ios:** use touch displacement to arbitrate chat swipe back ([#50323](https://github.com/okou-ai/okou/issues/50323)) ([845fc22](https://github.com/okou-ai/okou/commit/845fc225c04e06afd813173ebd272d03193e553f))

## [0.59.2](https://github.com/okou-ai/okou/compare/ios-v0.59.1...ios-v0.59.2) (2026-11-23)


### Bug Fixes

* remove the Okou symbol from default workspace avatars ([#50313](https://github.com/okou-ai/okou/issues/50313)) ([caf7355](https://github.com/okou-ai/okou/commit/caf73558c2663ca0345dd35943f05379213c4c4f))

## [0.59.1](https://github.com/okou-ai/okou/compare/ios-v0.59.0...ios-v0.59.1) (2026-11-23)


### Bug Fixes

* **ios:** keep the keyboard up when an attachment finishes uploading ([#50298](https://github.com/okou-ai/okou/issues/50298)) ([d6f92a0](https://github.com/okou-ai/okou/commit/d6f92a03ce1b2937b3b053d1fbea640774620f8d))

## [0.59.0](https://github.com/okou-ai/okou/compare/ios-v0.58.0...ios-v0.59.0) (2026-11-23)


### Features

* **ios:** follow the finger through the for you deck ([#50252](https://github.com/okou-ai/okou/issues/50252)) ([b5cfa65](https://github.com/okou-ai/okou/commit/b5cfa6513ee993e11a9e436c6b0a1bd883fe99ea))


### Bug Fixes

* **ios:** hide unavailable image preview navigation ([#50226](https://github.com/okou-ai/okou/issues/50226)) ([8e503c2](https://github.com/okou-ai/okou/commit/8e503c2c908538eea5b470b2b1111e9d7fdea908)) [#50204](https://github.com/okou-ai/okou/issues/50204)
* **ios:** match draft attachment glass to the composer ([#50244](https://github.com/okou-ai/okou/issues/50244)) ([8b3f19c](https://github.com/okou-ai/okou/commit/8b3f19c2a7346b8c05966fa0457b8d78952539ee))

## [0.58.0](https://github.com/okou-ai/okou/compare/ios-v0.57.0...ios-v0.58.0) (2026-11-23)


### Features

* **ios:** authorize strava through the installed app ([#50179](https://github.com/okou-ai/okou/issues/50179)) ([f98f068](https://github.com/okou-ai/okou/commit/f98f068841b3ff663dcf250beec2267eb5122f66))

## [0.57.0](https://github.com/okou-ai/okou/compare/ios-v0.56.1...ios-v0.57.0) (2026-11-23)


### Features

* **ios:** rework the for you page around its directions ([#50196](https://github.com/okou-ai/okou/issues/50196)) ([6cbc8e2](https://github.com/okou-ai/okou/commit/6cbc8e2dea0e7c095eae00a6510f3deeb29ecc42))


### Bug Fixes

* **ios:** keep the keyboard down under a sheet when the return key refreshes ([#50193](https://github.com/okou-ai/okou/issues/50193)) ([76b22ce](https://github.com/okou-ai/okou/commit/76b22ce30c83afe73b2619dc495bf6683477525a))
* **ios:** remove purchase guidance from chat ([#50192](https://github.com/okou-ai/okou/issues/50192)) ([178d62c](https://github.com/okou-ai/okou/commit/178d62c4525156146c89cf5ec8816e4f0b323934))

## [0.56.1](https://github.com/okou-ai/okou/compare/ios-v0.56.0...ios-v0.56.1) (2026-11-23)


### Bug Fixes

* **ios:** link to web account deletion from settings ([#50177](https://github.com/okou-ai/okou/issues/50177)) ([bb798bd](https://github.com/okou-ai/okou/commit/bb798bdb47506ec28dfd5f8386179e3be7a2de0d))

## [0.56.0](https://github.com/okou-ai/okou/compare/ios-v0.55.0...ios-v0.56.0) (2026-11-23)


### Features

* **ios:** add the native for you deck ([#50086](https://github.com/okou-ai/okou/issues/50086)) ([8ff411e](https://github.com/okou-ai/okou/commit/8ff411ea4757a12255c04401bcceb0b47246fd35))

## [0.55.0](https://github.com/okou-ai/okou/compare/ios-v0.54.0...ios-v0.55.0) (2026-11-23)


### Features

* **ios:** prepare the first workspace after native signup ([#50108](https://github.com/okou-ai/okou/issues/50108)) ([9499f31](https://github.com/okou-ai/okou/commit/9499f31f58180a7010bfa12b87c4898ced5e3ea0))

## [0.54.0](https://github.com/okou-ai/okou/compare/ios-v0.53.3...ios-v0.54.0) (2026-11-23)


### Features

* **api:** separate app store and testflight minimum versions ([#50101](https://github.com/okou-ai/okou/issues/50101)) ([fe33370](https://github.com/okou-ai/okou/commit/fe333701c6a92676741d61982e3aeadd99fd0f85))

## [0.53.3](https://github.com/okou-ai/okou/compare/ios-v0.53.2...ios-v0.53.3) (2026-11-23)


### Bug Fixes

* **ios:** include apple sign-in in the app signature ([#50096](https://github.com/okou-ai/okou/issues/50096)) ([73ebcd1](https://github.com/okou-ai/okou/commit/73ebcd10dda7a8c787e2dfe5d0fec958c294d776))

## [0.53.2](https://github.com/okou-ai/okou/compare/ios-v0.53.1...ios-v0.53.2) (2026-11-22)


### Refactoring

* migrate run telemetry and runner callbacks ([#50027](https://github.com/okou-ai/okou/issues/50027)) ([08dc352](https://github.com/okou-ai/okou/commit/08dc352da3fda206528eaddfef6bb60efcf68db6))

## [0.53.1](https://github.com/okou-ai/okou/compare/ios-v0.53.0...ios-v0.53.1) (2026-11-22)


### CI

* **ios:** compile app tests while the pr simulator starts ([#49964](https://github.com/okou-ai/okou/issues/49964)) ([1e43c55](https://github.com/okou-ai/okou/commit/1e43c5505f2ac5b0c8e33406c3439c7bc1041f6d))

## [0.53.0](https://github.com/okou-ai/okou/compare/ios-v0.52.1...ios-v0.53.0) (2026-11-22)


### Features

* **ios:** add model subscriptions to settings ([#49963](https://github.com/okou-ai/okou/issues/49963)) ([72ecc81](https://github.com/okou-ai/okou/commit/72ecc819a9a20d2ad3e8df5ac5e9a89f7b748bf5))


### Bug Fixes

* **ios:** skip unknown parts when reading chat history ([#49957](https://github.com/okou-ai/okou/issues/49957)) ([1a11a42](https://github.com/okou-ai/okou/commit/1a11a42cc7401a96a7b0aaa66e475d68d7e45dd4))

## [0.52.1](https://github.com/okou-ai/okou/compare/ios-v0.52.0...ios-v0.52.1) (2026-11-22)


### Refactoring

* retire product agent apis and use member identity across clients ([#49933](https://github.com/okou-ai/okou/issues/49933)) ([1d34e53](https://github.com/okou-ai/okou/commit/1d34e531ac4c777d6df6236fa871ce6c834f5380))

## [0.52.0](https://github.com/okou-ai/okou/compare/ios-v0.51.12...ios-v0.52.0) (2026-11-22)


### Features

* **ios:** show working and muted chats in the sidebar's trailing slot ([#49929](https://github.com/okou-ai/okou/issues/49929)) ([221b5e7](https://github.com/okou-ai/okou/commit/221b5e78a062f443a9eefd034d834b47ea92f5d8))

## [0.51.12](https://github.com/okou-ai/okou/compare/ios-v0.51.11...ios-v0.51.12) (2026-11-22)


### Refactoring

* **app:** retire agent prerequisites from member flows ([#49854](https://github.com/okou-ai/okou/issues/49854)) ([6eea61b](https://github.com/okou-ai/okou/commit/6eea61b4a4f5c7a3e218bb027b148f10c3d4dab7))

## [0.51.11](https://github.com/okou-ai/okou/compare/ios-v0.51.10...ios-v0.51.11) (2026-11-22)


### Bug Fixes

* **ios:** render member-scoped connector permission cards ([#49914](https://github.com/okou-ai/okou/issues/49914)) ([8bc9d40](https://github.com/okou-ai/okou/commit/8bc9d4097ec91dac14bc33e3d5fe752b3a5c645b))

## [0.51.10](https://github.com/okou-ai/okou/compare/ios-v0.51.9...ios-v0.51.10) (2026-11-22)


### Bug Fixes

* **mobile:** prepare native clients for workspace apis without agent ids ([#49889](https://github.com/okou-ai/okou/issues/49889)) ([acc1180](https://github.com/okou-ai/okou/commit/acc1180b74cc5401511eb40984f43c64db058604))

## [0.51.9](https://github.com/okou-ai/okou/compare/ios-v0.51.8...ios-v0.51.9) (2026-11-21)


### CI

* shorten app publication and scope ios script checks ([#49872](https://github.com/okou-ai/okou/issues/49872)) ([5181cd2](https://github.com/okou-ai/okou/commit/5181cd28d322da866f40aa508234af7a6417f370))


### Refactoring

* contract legacy chat and run agent storage ([#49868](https://github.com/okou-ai/okou/issues/49868)) ([abbf9f8](https://github.com/okou-ai/okou/commit/abbf9f8e672ac56f0f98583cfb0b536e9225e905))

## [0.51.8](https://github.com/okou-ai/okou/compare/ios-v0.51.7...ios-v0.51.8) (2026-11-21)


### Refactoring

* stage retirement of chat and run agent identity ([#49839](https://github.com/okou-ai/okou/issues/49839)) ([01b34f9](https://github.com/okou-ai/okou/commit/01b34f9b9f1a7f7b117739ad834931fa646a1b8b))

## [0.51.7](https://github.com/okou-ai/okou/compare/ios-v0.51.6...ios-v0.51.7) (2026-11-21)


### Bug Fixes

* **ios:** keep the keyboard session when emptying a quoted draft ([#49668](https://github.com/okou-ai/okou/issues/49668)) ([6459c98](https://github.com/okou-ai/okou/commit/6459c98c7bceb217c8338c5d4e8b82918488efdb))
* **ios:** present the fork sheet at its fitted height ([#49671](https://github.com/okou-ai/okou/issues/49671)) ([27f2ec7](https://github.com/okou-ai/okou/commit/27f2ec79a4f78b25f4953780a0f18fd2208309a6))

## [0.51.6](https://github.com/okou-ai/okou/compare/ios-v0.51.5...ios-v0.51.6) (2026-11-21)


### Refactoring

* scope chat run admission to workspace members ([#49637](https://github.com/okou-ai/okou/issues/49637)) ([30c1941](https://github.com/okou-ai/okou/commit/30c1941239202722c767b1190718538a5c0b00d3))

## [0.51.5](https://github.com/okou-ai/okou/compare/ios-v0.51.4...ios-v0.51.5) (2026-11-20)


### Bug Fixes

* **connectors:** align web and ios connection requests ([#49530](https://github.com/okou-ai/okou/issues/49530)) ([8343cc9](https://github.com/okou-ai/okou/commit/8343cc9e65b2da35c1a45fdf189d8cc91508461d))

## [0.51.4](https://github.com/okou-ai/okou/compare/ios-v0.51.3...ios-v0.51.4) (2026-11-20)


### CI

* **ios:** save swiftlint tool caches on pull request refs ([#49485](https://github.com/okou-ai/okou/issues/49485)) ([56341ff](https://github.com/okou-ai/okou/commit/56341ff42e39f6b2317b92b5f2670fbd22b68a4f))

## [0.51.3](https://github.com/okou-ai/okou/compare/ios-v0.51.2...ios-v0.51.3) (2026-11-20)


### CI

* **ios:** run swiftlint checks in one job ([#48682](https://github.com/okou-ai/okou/issues/48682)) ([8666b98](https://github.com/okou-ai/okou/commit/8666b9829b54fd86e91dc84d18e97961a4721570))

## [0.51.2](https://github.com/okou-ai/okou/compare/ios-v0.51.1...ios-v0.51.2) (2026-11-20)


### Refactoring

* **api:** retire agent connector execution grants ([#49268](https://github.com/okou-ai/okou/issues/49268)) ([596e8ca](https://github.com/okou-ai/okou/commit/596e8ca5d65c2ba7d7b447816042a9bc48fa8b44))

## [0.51.1](https://github.com/okou-ai/okou/compare/ios-v0.51.0...ios-v0.51.1) (2026-11-20)


### Bug Fixes

* **mobile:** use chat bubble icons for mark read and unread ([#49277](https://github.com/okou-ai/okou/issues/49277)) ([745cfcf](https://github.com/okou-ai/okou/commit/745cfcfc47b9c05ba40031ab4af73765385a3c5d))

## [0.51.0](https://github.com/okou-ai/okou/compare/ios-v0.50.0...ios-v0.51.0) (2026-11-19)


### Features

* **ios:** use native icon-only chat swipe actions with confirmed delete ([#49057](https://github.com/okou-ai/okou/issues/49057)) ([4cd8d4a](https://github.com/okou-ai/okou/commit/4cd8d4a79fad1014a190aa880e3bf0f459dd1568))

## [0.50.0](https://github.com/okou-ai/okou/compare/ios-v0.49.1...ios-v0.50.0) (2026-11-19)


### Features

* **api:** roll out chat connector accounts and retire the switch ([#48841](https://github.com/okou-ai/okou/issues/48841)) ([a5a153e](https://github.com/okou-ai/okou/commit/a5a153e20f5e7e9e3d3d7761772bd80720b3f684))


### Bug Fixes

* **ios:** play chat media through the playback audio session ([#48962](https://github.com/okou-ai/okou/issues/48962)) ([b475198](https://github.com/okou-ai/okou/commit/b4751988cb0fe6df4a694528b08fde1b1ba44687)) [#48955](https://github.com/okou-ai/okou/issues/48955)


### CI

* **ios:** reuse published archives and tests for release metadata ([#48938](https://github.com/okou-ai/okou/issues/48938)) ([f545101](https://github.com/okou-ai/okou/commit/f545101921e62153a1b699a7e6a567e491b76d3a))

## [0.49.1](https://github.com/okou-ai/okou/compare/ios-v0.49.0...ios-v0.49.1) (2026-11-19)


### Performance Improvements

* **ios:** streamline batch permission approval ([#48901](https://github.com/okou-ai/okou/issues/48901)) ([01a31c9](https://github.com/okou-ai/okou/commit/01a31c98eeb201647d291affe58ea67f2d050413))

## [0.49.0](https://github.com/okou-ai/okou/compare/ios-v0.48.6...ios-v0.49.0) (2026-11-19)


### Features

* **ios:** refresh home screen widgets when chats change elsewhere ([#47010](https://github.com/okou-ai/okou/issues/47010)) ([a3459ce](https://github.com/okou-ai/okou/commit/a3459ce8b0a9e90434e1b2ae3d1791108e7eebd1))

## [0.48.6](https://github.com/okou-ai/okou/compare/ios-v0.48.5...ios-v0.48.6) (2026-11-18)


### Bug Fixes

* **ios:** synchronize composer expansion with the keyboard ([#48650](https://github.com/okou-ai/okou/issues/48650)) ([051df79](https://github.com/okou-ai/okou/commit/051df795abeb15c4ce942e70a4d668f27f8f5600))


### Refactoring

* **ios:** limit type nesting to two levels ([#48654](https://github.com/okou-ai/okou/issues/48654)) ([4f801bd](https://github.com/okou-ai/okou/commit/4f801bdddecbe98866fa84819829f991efe924bb))

## [0.48.5](https://github.com/okou-ai/okou/compare/ios-v0.48.4...ios-v0.48.5) (2026-11-18)


### Refactoring

* **ios:** enable the large tuple lint rule ([#48631](https://github.com/okou-ai/okou/issues/48631)) ([55aa63d](https://github.com/okou-ai/okou/commit/55aa63dc24ff614767e11e994563573c95599118))

## [0.48.4](https://github.com/okou-ai/okou/compare/ios-v0.48.3...ios-v0.48.4) (2026-11-18)


### Bug Fixes

* **chat:** dismiss archived reminders without marking chats read ([#48560](https://github.com/okou-ai/okou/issues/48560)) ([d3d69ae](https://github.com/okou-ai/okou/commit/d3d69ae2e7738d8b0b02450dde04399c91641a54))
* **native:** cover every public run failure reason ([#48612](https://github.com/okou-ai/okou/issues/48612)) ([c1416bf](https://github.com/okou-ai/okou/commit/c1416bf15801f329cb95d836b1b66a722fb6a543))


### Refactoring

* **ios:** limit functions to five required parameters ([#48618](https://github.com/okou-ai/okou/issues/48618)) ([970f0db](https://github.com/okou-ai/okou/commit/970f0db7fb4b7a5c0f25d3dcd4487fc540a91076))

## [0.48.3](https://github.com/okou-ai/okou/compare/ios-v0.48.2...ios-v0.48.3) (2026-11-18)


### Performance Improvements

* **ios:** streamline permission approval submission ([#48542](https://github.com/okou-ai/okou/issues/48542)) ([f0110f5](https://github.com/okou-ai/okou/commit/f0110f51b1411e20c8dc77366430b3c77a0f9ea7))

## [0.48.2](https://github.com/okou-ai/okou/compare/ios-v0.48.1...ios-v0.48.2) (2026-11-18)


### Bug Fixes

* **ios:** avoid blocking add-to-chat presentation ([#48439](https://github.com/okou-ai/okou/issues/48439)) ([a5131e5](https://github.com/okou-ai/okou/commit/a5131e5e12dc709e41e837aa7cb3fbac96da3742))
* **ios:** simplify archive feedback and dismiss it horizontally ([#48530](https://github.com/okou-ai/okou/issues/48530)) ([39057be](https://github.com/okou-ai/okou/commit/39057be2e26d8dae7551e5b459d88a12ee7ad624))


### Refactoring

* **ios:** enforce 500-line type bodies ([#48529](https://github.com/okou-ai/okou/issues/48529)) ([381066e](https://github.com/okou-ai/okou/commit/381066e04464453b0688fb896abb842d533e0527))


### Performance Improvements

* **ios:** avoid redundant foreground client refresh ([#48456](https://github.com/okou-ai/okou/issues/48456)) ([d82f94e](https://github.com/okou-ai/okou/commit/d82f94e60008d47c5c008016be21b3c3902f6403))

## [0.48.1](https://github.com/okou-ai/okou/compare/ios-v0.48.0...ios-v0.48.1) (2026-11-18)


### Refactoring

* **ios:** enforce 100-line function bodies ([#48406](https://github.com/okou-ai/okou/issues/48406)) ([36918bb](https://github.com/okou-ai/okou/commit/36918bb484f28c31afe1b48452edb879d5a6eef7))

## [0.48.0](https://github.com/okou-ai/okou/compare/ios-v0.47.4...ios-v0.48.0) (2026-11-17)


### Features

* add independent project sorting ([#48352](https://github.com/okou-ai/okou/issues/48352)) ([5ace277](https://github.com/okou-ai/okou/commit/5ace277384c9a3e0da65abdbf87a89fea3311d85))


### Bug Fixes

* **ios:** coordinate chat navigation and keyboard focus ([#48346](https://github.com/okou-ai/okou/issues/48346)) ([2bd7aa3](https://github.com/okou-ai/okou/commit/2bd7aa378d14fdb0d96b39f3ac9216bd0e8e60ca))

## [0.47.4](https://github.com/okou-ai/okou/compare/ios-v0.47.3...ios-v0.47.4) (2026-11-17)


### Refactoring

* **ios:** enforce an 800-line file limit ([#48345](https://github.com/okou-ai/okou/issues/48345)) ([8b97e92](https://github.com/okou-ai/okou/commit/8b97e92fb58d517478fd9e5dcccbb43ec3738c37))

## [0.47.3](https://github.com/okou-ai/okou/compare/ios-v0.47.2...ios-v0.47.3) (2026-11-17)


### Refactoring

* define client run and activity read models ([#48165](https://github.com/okou-ai/okou/issues/48165)) ([9be7072](https://github.com/okou-ai/okou/commit/9be7072fcdb23c781cc0d68a93dc88fc7b86f8da))

## [0.47.2](https://github.com/okou-ai/okou/compare/ios-v0.47.1...ios-v0.47.2) (2026-11-17)


### Performance Improvements

* **ios:** share the startup indicators baseline ([#48218](https://github.com/okou-ai/okou/issues/48218)) ([82937be](https://github.com/okou-ai/okou/commit/82937be28205937e2fced458c1636e493bc5a695))

## [0.47.1](https://github.com/okou-ai/okou/compare/ios-v0.47.0...ios-v0.47.1) (2026-11-17)


### Bug Fixes

* **ios:** make the composer's toolbar concentric with its surface ([#48226](https://github.com/okou-ai/okou/issues/48226)) ([26cfe0e](https://github.com/okou-ai/okou/commit/26cfe0e3a66b115404d607b765220a7ed0ede274))

## [0.47.0](https://github.com/okou-ai/okou/compare/ios-v0.46.2...ios-v0.47.0) (2026-11-17)


### Features

* **ios:** reject duplicate branch conditions ([#48141](https://github.com/okou-ai/okou/issues/48141)) ([e081fac](https://github.com/okou-ai/okou/commit/e081fac3a340d260c94717be23735e14f60ed2ad))


### Refactoring

* prepare structured run failure clients ([#48006](https://github.com/okou-ai/okou/issues/48006)) ([4839506](https://github.com/okou-ai/okou/commit/483950651b69db523f06a72f7cf2490c913ff8ab))

## [0.46.2](https://github.com/okou-ai/okou/compare/ios-v0.46.1...ios-v0.46.2) (2026-11-17)


### Bug Fixes

* **ios:** restore the cached sidebar before its first render ([#48090](https://github.com/okou-ai/okou/issues/48090)) ([29915ab](https://github.com/okou-ai/okou/commit/29915ab2fc03bfc71e58120bb0e77ab9ed06b8e7))

## [0.46.1](https://github.com/okou-ai/okou/compare/ios-v0.46.0...ios-v0.46.1) (2026-11-17)


### Bug Fixes

* **ios:** keep the composer's model mark while reading history ([#48071](https://github.com/okou-ai/okou/issues/48071)) ([f59a85d](https://github.com/okou-ai/okou/commit/f59a85d6fd19a63e0f5f91368d3e51c1ba43e47b))

## [0.46.0](https://github.com/okou-ai/okou/compare/ios-v0.45.4...ios-v0.46.0) (2026-11-17)


### Features

* **ios:** reject catch handlers that only rethrow ([#48008](https://github.com/okou-ai/okou/issues/48008)) ([7b37bf5](https://github.com/okou-ai/okou/commit/7b37bf575611ac645ecf968b450105a66da9dc2b))


### Bug Fixes

* **ios:** place billing after preferences in settings ([#47984](https://github.com/okou-ai/okou/issues/47984)) ([0c5b5fb](https://github.com/okou-ai/okou/commit/0c5b5fb346b5a7b5d20700ac3f4a5b0134feff86))

## [0.45.4](https://github.com/okou-ai/okou/compare/ios-v0.45.3...ios-v0.45.4) (2026-11-16)


### Bug Fixes

* **ios:** catch discarded throwing task factory results ([#47904](https://github.com/okou-ai/okou/issues/47904)) ([9cfea8d](https://github.com/okou-ai/okou/commit/9cfea8db96cfeb18dc91e3b810a8d0bcb74220cb))

## [0.45.3](https://github.com/okou-ai/okou/compare/ios-v0.45.2...ios-v0.45.3) (2026-11-16)


### Bug Fixes

* **ios:** standardize native diagnostic logging ([#47892](https://github.com/okou-ai/okou/issues/47892)) ([edf71fc](https://github.com/okou-ai/okou/commit/edf71fc2a86ab1f02a4ff9d3852af457ad03bfbf))


### CI

* **ios:** retain simulator selection failure evidence ([#47897](https://github.com/okou-ai/okou/issues/47897)) ([cf93b96](https://github.com/okou-ai/okou/commit/cf93b96f94c32ce6d04880087d81c864dd49c5d2))

## [0.45.2](https://github.com/okou-ai/okou/compare/ios-v0.45.1...ios-v0.45.2) (2026-11-16)


### Bug Fixes

* **ios:** check async data helper failures ([#47808](https://github.com/okou-ai/okou/issues/47808)) ([dbbac95](https://github.com/okou-ai/okou/commit/dbbac95f25f1fd1a240ef6da5ca9a9475dfd92aa))
* **ios:** defer composer focus until native readiness ([#47819](https://github.com/okou-ai/okou/issues/47819)) ([bb9a424](https://github.com/okou-ai/okou/commit/bb9a424f2dad6444d80551dd580c1b0269bf9477))
* **ios:** place chat toasts above visible bottom controls with swipe dismissal ([#47765](https://github.com/okou-ai/okou/issues/47765)) ([39d14d8](https://github.com/okou-ai/okou/commit/39d14d8d79d1ab75de271192e9ffb262ea98af40))
* **ios:** preserve and display the source project when forking ([#47774](https://github.com/okou-ai/okou/issues/47774)) ([1a69af5](https://github.com/okou-ai/okou/commit/1a69af5d285106809745ab6dfdd4375ecdfea39d))
* **ios:** reconcile unread watermarks after concurrent refreshes ([#47767](https://github.com/okou-ai/okou/issues/47767)) ([eda4480](https://github.com/okou-ai/okou/commit/eda4480becc181aab9211b1fe8909b8a636e9780))


### Refactoring

* remove ios settings credits feature switch ([#47822](https://github.com/okou-ai/okou/issues/47822)) ([051dbad](https://github.com/okou-ai/okou/commit/051dbad9a13dba24291a9adf76b7665e6208a18f))

## [0.45.1](https://github.com/okou-ai/okou/compare/ios-v0.45.0...ios-v0.45.1) (2026-11-16)


### Refactoring

* prepare structured run failures and recovery ([#47749](https://github.com/okou-ai/okou/issues/47749)) ([fca7335](https://github.com/okou-ai/okou/commit/fca73354c6b5b0aa4f122e78947565b274323991))

## [0.45.0](https://github.com/okou-ai/okou/compare/ios-v0.44.0...ios-v0.45.0) (2026-11-16)


### Features

* **ios:** show available credits in billing settings ([#47612](https://github.com/okou-ai/okou/issues/47612)) ([7230a84](https://github.com/okou-ai/okou/commit/7230a84274aa093ba3e10103ad493c9572ec2dda))


### Bug Fixes

* **ios:** fade model picker while reading chat history ([#47571](https://github.com/okou-ai/okou/issues/47571)) ([52914dc](https://github.com/okou-ai/okou/commit/52914dc836cd741ca384d1a41205211aea7a90bd))
* **ios:** preserve keyboard state when starting voice input ([#47566](https://github.com/okou-ai/okou/issues/47566)) ([0e8ddc8](https://github.com/okou-ai/okou/commit/0e8ddc8b23be89f5fb027932f814d24b8ebc0a61))

## [0.44.0](https://github.com/okou-ai/okou/compare/ios-v0.43.9...ios-v0.44.0) (2026-11-15)


### Features

* **ios:** fork selected passages in a sheet ([#47450](https://github.com/okou-ai/okou/issues/47450)) ([2ca4ef5](https://github.com/okou-ai/okou/commit/2ca4ef5df81498919d2cbfa065e5606a096ffc4e))

## [0.43.9](https://github.com/okou-ai/okou/compare/ios-v0.43.8...ios-v0.43.9) (2026-11-15)


### Bug Fixes

* **ios:** preserve cancellation through aliases and switches ([#47252](https://github.com/okou-ai/okou/issues/47252)) ([22088a6](https://github.com/okou-ai/okou/commit/22088a64171461c16dfab329c6c51b6c9f471f5c))


### Performance Improvements

* **ios:** coalesce project startup and healthy resume reads ([#47461](https://github.com/okou-ai/okou/issues/47461)) ([97ce489](https://github.com/okou-ai/okou/commit/97ce4894082954d3ec5944675091b3ff60bab411))
* **ios:** narrow history warming triggers ([#47251](https://github.com/okou-ai/okou/issues/47251)) ([f767dca](https://github.com/okou-ai/okou/commit/f767dca04f1577ee18c6387abc86e91632ffb74c))
* **ios:** narrow notification reconciliation demand ([#47421](https://github.com/okou-ai/okou/issues/47421)) ([6b8fdf5](https://github.com/okou-ai/okou/commit/6b8fdf5391b75f6a954a87286985f4328b5f666a))

## [0.43.8](https://github.com/okou-ai/okou/compare/ios-v0.43.7...ios-v0.43.8) (2026-11-14)


### Bug Fixes

* **ios:** preserve share selection bottom corners ([#47238](https://github.com/okou-ai/okou/issues/47238)) ([b783453](https://github.com/okou-ai/okou/commit/b7834534422818a17e2228f793eb95c3e9fce111))

## [0.43.7](https://github.com/okou-ai/okou/compare/ios-v0.43.6...ios-v0.43.7) (2026-11-14)


### Bug Fixes

* **ios:** keep avatars beside share selection indicators ([#47225](https://github.com/okou-ai/okou/issues/47225)) ([dab0641](https://github.com/okou-ai/okou/commit/dab0641360d957a7615bf7e9c6c33c9cc3f0f8d7))

## [0.43.6](https://github.com/okou-ai/okou/compare/ios-v0.43.5...ios-v0.43.6) (2026-11-14)


### Bug Fixes

* **ios:** align list refresh triggers with web ([#47204](https://github.com/okou-ai/okou/issues/47204)) ([4aab60e](https://github.com/okou-ai/okou/commit/4aab60ea48ad722a76d781d9a637100206722abf))
* **ios:** check collection publication after await ([#47208](https://github.com/okou-ai/okou/issues/47208)) ([b32c72b](https://github.com/okou-ai/okou/commit/b32c72b765f0127b998460407e951d07fa18cd22))

## [0.43.5](https://github.com/okou-ai/okou/compare/ios-v0.43.4...ios-v0.43.5) (2026-11-14)


### Bug Fixes

* **ios:** make chat sharing responsive and selectable by row ([#47166](https://github.com/okou-ai/okou/issues/47166)) ([e8fa864](https://github.com/okou-ai/okou/commit/e8fa86470cbf3d6adaf67c1ca47176b64d53e012))

## [0.43.4](https://github.com/okou-ai/okou/compare/ios-v0.43.3...ios-v0.43.4) (2026-11-14)


### Bug Fixes

* **ios:** enable keyboard send after selecting a follow-up ([#47143](https://github.com/okou-ai/okou/issues/47143)) ([d2c090f](https://github.com/okou-ai/okou/commit/d2c090fd685bae44dc9ccfb79675a74092e15e7f))
* **ios:** return to the chat list after archiving ([#47169](https://github.com/okou-ai/okou/issues/47169)) ([8374e88](https://github.com/okou-ai/okou/commit/8374e8835c8a4ae4ab12ec9a887bddf15c3f8094))

## [0.43.3](https://github.com/okou-ai/okou/compare/ios-v0.43.2...ios-v0.43.3) (2026-11-14)


### Bug Fixes

* **ios:** match existing web chat sharing behavior ([#47105](https://github.com/okou-ai/okou/issues/47105)) ([e25ad70](https://github.com/okou-ai/okou/commit/e25ad705a20e4cf55d75ade9c6dd7c0a9d45d0e5))

## [0.43.2](https://github.com/okou-ai/okou/compare/ios-v0.43.1...ios-v0.43.2) (2026-11-14)


### Performance Improvements

* **ios:** sync projects incrementally ([#47111](https://github.com/okou-ai/okou/issues/47111)) ([ebe2e3d](https://github.com/okou-ai/okou/commit/ebe2e3dfd4be9b8c0593f9289cd17e80681bba37))

## [0.43.1](https://github.com/okou-ai/okou/compare/ios-v0.43.0...ios-v0.43.1) (2026-11-13)


### Bug Fixes

* **ios:** allow native swipe back during chat scrolling ([#47081](https://github.com/okou-ai/okou/issues/47081)) ([5068feb](https://github.com/okou-ai/okou/commit/5068febc06c6f171186ed0cf4143e9b400a6867d))
* **ios:** avoid quadratic chat list refreshes ([#47096](https://github.com/okou-ai/okou/issues/47096)) ([6711ba3](https://github.com/okou-ai/okou/commit/6711ba3a97144a99268929e4c1bdadd94f76626a))
* **ios:** cache sidebar draft membership independently ([#47083](https://github.com/okou-ai/okou/issues/47083)) ([51d2a15](https://github.com/okou-ai/okou/commit/51d2a15501c9388fdd471a713352b1e15cd38e2c))

## [0.43.0](https://github.com/okou-ai/okou/compare/ios-v0.42.1...ios-v0.43.0) (2026-11-13)


### Features

* align web and ios chat message sharing ([#47059](https://github.com/okou-ai/okou/issues/47059)) ([971a42f](https://github.com/okou-ai/okou/commit/971a42fa47c06591adb653265a8ce4055c40b266))

## [0.42.1](https://github.com/okou-ai/okou/compare/ios-v0.42.0...ios-v0.42.1) (2026-11-13)


### Bug Fixes

* **ios:** move model selection above the composer ([#47046](https://github.com/okou-ai/okou/issues/47046)) ([e3b7d1f](https://github.com/okou-ai/okou/commit/e3b7d1fbd5952883db4b88f8ea13adf93778ac15))

## [0.42.0](https://github.com/okou-ai/okou/compare/ios-v0.41.1...ios-v0.42.0) (2026-11-13)


### Features

* **ios:** add plan and billing management to settings ([#47013](https://github.com/okou-ai/okou/issues/47013)) ([441cd8e](https://github.com/okou-ai/okou/commit/441cd8e0a323e3aa9b6f2b0863fed86b888c7de7))

## [0.41.1](https://github.com/okou-ai/okou/compare/ios-v0.41.0...ios-v0.41.1) (2026-11-13)


### Bug Fixes

* **ios:** coordinate foreground model recovery with realtime ([#46997](https://github.com/okou-ai/okou/issues/46997)) ([68c1605](https://github.com/okou-ai/okou/commit/68c1605c029aa34ac48bac4f51df3b3e467c14b1))

## [0.41.0](https://github.com/okou-ai/okou/compare/ios-v0.40.0...ios-v0.41.0) (2026-11-13)


### Features

* **ios:** give every widget state one header and fill rows to the foot ([#46973](https://github.com/okou-ai/okou/issues/46973)) ([37da565](https://github.com/okou-ai/okou/commit/37da56509445dfb7b6905aa6efd48d75db80137a))
* **ios:** put unread widget chats first with one new-chat button ([#46960](https://github.com/okou-ai/okou/issues/46960)) ([f37af98](https://github.com/okou-ai/okou/commit/f37af98d68eea19d1ec38234fae680285a459ccc))


### Bug Fixes

* **ios:** add interactive paging to image previews ([#46944](https://github.com/okou-ai/okou/issues/46944)) ([958faaf](https://github.com/okou-ai/okou/commit/958faaf46aa5df1439bba1607141f5bbfa007adf))
* **ios:** open the project picker at half height ([#46965](https://github.com/okou-ai/okou/issues/46965)) ([03b8c57](https://github.com/okou-ai/okou/commit/03b8c573bf5a7e8b1a09929c0fd23cfe9383992e))


### Refactoring

* **ios:** share thread list reads ([#46949](https://github.com/okou-ai/okou/issues/46949)) ([31100e0](https://github.com/okou-ai/okou/commit/31100e02c26c5e7c75d4d88bbb5009ff604b2a1f))

## [0.40.0](https://github.com/okou-ai/okou/compare/ios-v0.39.0...ios-v0.40.0) (2026-11-13)


### Features

* **ios:** enable full-swipe chat actions ([#46943](https://github.com/okou-ai/okou/issues/46943)) ([618b52a](https://github.com/okou-ai/okou/commit/618b52ac577d8d47c063e742fdf1f945c6af2912))


### Bug Fixes

* **ios:** distinguish inactive scenes from background resumes ([#46941](https://github.com/okou-ai/okou/issues/46941)) ([3379228](https://github.com/okou-ai/okou/commit/33792284c46bdf265f0787500ea953a59baab136))

## [0.39.0](https://github.com/okou-ai/okou/compare/ios-v0.38.0...ios-v0.39.0) (2026-11-13)


### Features

* **ios:** approve ssh access from native chat cards ([#46878](https://github.com/okou-ai/okou/issues/46878)) ([249aa82](https://github.com/okou-ai/okou/commit/249aa82f481613ecc2997f79e69feb0199c441ee))


### Bug Fixes

* **ios:** coordinate initial model reads with realtime subscriptions ([#46881](https://github.com/okou-ai/okou/issues/46881)) ([4a6f9b1](https://github.com/okou-ai/okou/commit/4a6f9b1aa7ec4a3eac13d79ba82b206a894deee9))
* **ios:** detect explicitly discarded throwing tasks ([#46880](https://github.com/okou-ai/okou/issues/46880)) ([aa363ad](https://github.com/okou-ai/okou/commit/aa363adfba0a32b88b0be27a74d2d621319ad4d2))
* **ios:** split chat row actions by swipe direction ([#46933](https://github.com/okou-ai/okou/issues/46933)) ([1a2cce6](https://github.com/okou-ai/okou/commit/1a2cce6b851ba7ebf4c78a587eafc3d4ec87c0f4))


### Refactoring

* **ios:** share conversation model selection reads ([#46931](https://github.com/okou-ai/okou/issues/46931)) ([7ae7bf8](https://github.com/okou-ai/okou/commit/7ae7bf8c3bd98fd5d1c6952ce4835af6436ff59a))

## [0.38.0](https://github.com/okou-ai/okou/compare/ios-v0.37.0...ios-v0.38.0) (2026-11-12)


### Features

* **ios:** customize the keyboard return key ([#46861](https://github.com/okou-ai/okou/issues/46861)) ([8cce055](https://github.com/okou-ai/okou/commit/8cce0558e2ce00ecc65726657f6e7b588fbe1b5a))


### Bug Fixes

* **ios:** await lifecycle teardown before fixture cleanup ([#46885](https://github.com/okou-ai/okou/issues/46885)) ([922b708](https://github.com/okou-ai/okou/commit/922b7086785eddf0a56bde04d7a0a4b982f831ad))
* **ios:** cancel photokit reads and clean up photo imports ([#46883](https://github.com/okou-ai/okou/issues/46883)) ([e0c42d1](https://github.com/okou-ai/okou/commit/e0c42d1f6440df8eba6433d04d9191790f2eaebc))

## [0.37.0](https://github.com/okou-ai/okou/compare/ios-v0.36.7...ios-v0.37.0) (2026-11-12)


### Features

* **ios:** draw okou with the animated design-system avatar ([#46781](https://github.com/okou-ai/okou/issues/46781)) ([be6c6ee](https://github.com/okou-ai/okou/commit/be6c6eea7c70d71a04c844330983ab557d274e81))


### Bug Fixes

* **ios:** prepare the send button when the composer expands ([#46831](https://github.com/okou-ai/okou/issues/46831)) ([a63c041](https://github.com/okou-ai/okou/commit/a63c04177c01b36bef9f04abb9614e5d2cf4f255))


### Refactoring

* **ios:** own artifact preview and share reads with ccstate ([#46835](https://github.com/okou-ai/okou/issues/46835)) ([7ceae7e](https://github.com/okou-ai/okou/commit/7ceae7e828565f52ced77236716558a14d0f2c52))

## [0.36.7](https://github.com/okou-ai/okou/compare/ios-v0.36.6...ios-v0.36.7) (2026-11-12)


### Bug Fixes

* **ios:** autoplay video previews on open ([#46803](https://github.com/okou-ai/okou/issues/46803)) ([9c9bc36](https://github.com/okou-ai/okou/commit/9c9bc36c4140f8a05b0cadca66a165679474fad8))
* **ios:** avoid refreshing agents when reopening the sidebar ([#46804](https://github.com/okou-ai/okou/issues/46804)) ([1da7df3](https://github.com/okou-ai/okou/commit/1da7df37a318f1eb00eef6e87f3272915784f859))
* **ios:** detect swallowed resource cancellation branches ([#46811](https://github.com/okou-ai/okou/issues/46811)) ([3aa476e](https://github.com/okou-ai/okou/commit/3aa476ed7b889811f6a340984eae8aa6b371fe36))
* **ios:** remove agent subtitle from chat search results ([#46805](https://github.com/okou-ai/okou/issues/46805)) ([20e7991](https://github.com/okou-ai/okou/commit/20e7991691308cb3b52189f1162b6ec6e5895a34))


### Refactoring

* **ios:** organize the design system into foundations, components and patterns ([#46132](https://github.com/okou-ai/okou/issues/46132)) ([018fd7a](https://github.com/okou-ai/okou/commit/018fd7a3d9732ec5ed2fc76f3a36454986a43c6d))
* **ios:** own app lifecycle coordination by scope ([#46780](https://github.com/okou-ai/okou/issues/46780)) ([a34188d](https://github.com/okou-ai/okou/commit/a34188dc2049df0190c907aa91167985b4674171))

## [0.36.6](https://github.com/okou-ai/okou/compare/ios-v0.36.5...ios-v0.36.6) (2026-11-12)


### Bug Fixes

* **ios:** remove sidebar left-swipe navigation ([#46763](https://github.com/okou-ai/okou/issues/46763)) ([7ed3520](https://github.com/okou-ai/okou/commit/7ed35209d876c6425672c52ec44c934ce88d821d))

## [0.36.5](https://github.com/okou-ai/okou/compare/ios-v0.36.4...ios-v0.36.5) (2026-11-12)


### Refactoring

* **ios:** derive conversation projections with ccstate ([#46741](https://github.com/okou-ai/okou/issues/46741)) ([4c85af9](https://github.com/okou-ai/okou/commit/4c85af9f1351df685b44d28c163cb89c0394fedb))

## [0.36.4](https://github.com/okou-ai/okou/compare/ios-v0.36.3...ios-v0.36.4) (2026-11-12)


### Bug Fixes

* **ios:** use native navigation gestures without custom interaction locks ([#46681](https://github.com/okou-ai/okou/issues/46681)) ([80482b8](https://github.com/okou-ai/okou/commit/80482b8e402082c5f77338058ed9e0785da57be6))


### Refactoring

* **ios:** own workspace memberships at account scope ([#46709](https://github.com/okou-ai/okou/issues/46709)) ([20a7704](https://github.com/okou-ai/okou/commit/20a77046ac2ee0caaf1c63cbe60a56f0fce4106c))

## [0.36.3](https://github.com/okou-ai/okou/compare/ios-v0.36.2...ios-v0.36.3) (2026-11-12)


### Refactoring

* **ios:** own conversation history and recovery reads ([#46672](https://github.com/okou-ai/okou/issues/46672)) ([335ad62](https://github.com/okou-ai/okou/commit/335ad62be0a2dbde459cf02165a1d7b3601440c9))

## [0.36.2](https://github.com/okou-ai/okou/compare/ios-v0.36.1...ios-v0.36.2) (2026-11-11)


### Bug Fixes

* **ios:** badge a folded project's folder and overlap the unread badge ([#46651](https://github.com/okou-ai/okou/issues/46651)) ([80fb3be](https://github.com/okou-ai/okou/commit/80fb3bef905a255b7206f39fdd4827d3a678b200))
* **ios:** fade composer controls with the keyboard ([#46669](https://github.com/okou-ai/okou/issues/46669)) ([0702f33](https://github.com/okou-ai/okou/commit/0702f33e5c5aaa099ca4a91e8f4448330a27e176))
* **ios:** keep empty editor height stable during focus ([#46636](https://github.com/okou-ai/okou/issues/46636)) ([cb7c831](https://github.com/okou-ai/okou/commit/cb7c8313b9d8c0a116b9593605fdf0c3e293c487))


### Refactoring

* **ios:** own mail draft card reads with ccstate ([#46613](https://github.com/okou-ai/okou/issues/46613)) ([ebfecbd](https://github.com/okou-ai/okou/commit/ebfecbd2b153b09e1a9f53a99f2dd59ca33bfd22))
* **ios:** retire computer authorization read owners ([#46656](https://github.com/okou-ai/okou/issues/46656)) ([b5c49ba](https://github.com/okou-ai/okou/commit/b5c49bad63eec5d9085db7b56eeec9b27c3d424d))
* **ios:** use native navigation for the chat sidebar ([#46659](https://github.com/okou-ai/okou/issues/46659)) ([137d86e](https://github.com/okou-ai/okou/commit/137d86e92b9c8f595a32c30e28ed0110ebb1cb47))

## [0.36.1](https://github.com/okou-ai/okou/compare/ios-v0.36.0...ios-v0.36.1) (2026-11-11)


### Bug Fixes

* **ios:** allow testflight builds to progress beyond internal testing ([#46626](https://github.com/okou-ai/okou/issues/46626)) ([8e0e118](https://github.com/okou-ai/okou/commit/8e0e1187f3b6bb1048d6619482419128d13fb81d))
* **ios:** keep search fixed at the top of its sheet ([#46617](https://github.com/okou-ai/okou/issues/46617)) ([aacfa85](https://github.com/okou-ai/okou/commit/aacfa8560e3e9e194cedb13ae290898d55e8935c))

## [0.36.0](https://github.com/okou-ai/okou/compare/ios-v0.35.3...ios-v0.36.0) (2026-11-11)


### Features

* **ios:** order the sidebar by projects and neutralize the brown accent ([#46586](https://github.com/okou-ai/okou/issues/46586)) ([8ad7f1e](https://github.com/okou-ai/okou/commit/8ad7f1e2b471d08ddbd0cf67e63e1428f1bbc6e0))


### Refactoring

* **ios:** persist project disclosure in sqlite ([#46546](https://github.com/okou-ai/okou/issues/46546)) ([b82ee92](https://github.com/okou-ai/okou/commit/b82ee92b4d09e499175a224ba5b9bb51ca7b503a))
* **ios:** share permission card read resources ([#46584](https://github.com/okou-ai/okou/issues/46584)) ([5335094](https://github.com/okou-ai/okou/commit/53350940c22251d11f8ea1351af172e8ea9bfe05))

## [0.35.3](https://github.com/okou-ai/okou/compare/ios-v0.35.2...ios-v0.35.3) (2026-11-11)


### Refactoring

* **ios:** own connector action status reads with ccstate ([#46554](https://github.com/okou-ai/okou/issues/46554)) ([3e0d3dd](https://github.com/okou-ai/okou/commit/3e0d3dda2a3a24c890b8fd91b8418d1c14d86c02))

## [0.35.2](https://github.com/okou-ai/okou/compare/ios-v0.35.1...ios-v0.35.2) (2026-11-11)


### Refactoring

* **ios:** own failure recovery context reads with ccstate ([#46504](https://github.com/okou-ai/okou/issues/46504)) ([f86603d](https://github.com/okou-ai/okou/commit/f86603db4e80fb6be0cb4cf17d2b29af36166c42))

## [0.35.1](https://github.com/okou-ai/okou/compare/ios-v0.35.0...ios-v0.35.1) (2026-11-11)


### Refactoring

* **ios:** derive sidebar filters and groups with ccstate ([#46476](https://github.com/okou-ai/okou/issues/46476)) ([4ad354c](https://github.com/okou-ai/okou/commit/4ad354c8879331424d72a2e4f0790481ecfc79b1))

## [0.35.0](https://github.com/okou-ai/okou/compare/ios-v0.34.2...ios-v0.35.0) (2026-11-11)


### Features

* **ios:** unify text-first composer suggestions ([#46393](https://github.com/okou-ai/okou/issues/46393)) ([b3e314a](https://github.com/okou-ai/okou/commit/b3e314a7fd7ed8258f7f059881c25854f124d719))


### Bug Fixes

* **ios:** present search in a focused native sheet ([#46418](https://github.com/okou-ai/okou/issues/46418)) ([54f94c2](https://github.com/okou-ai/okou/commit/54f94c2a37e0de75e42807901cf246432980f26a))


### Refactoring

* **ios:** separate project reads from confirmed operations ([#46437](https://github.com/okou-ai/okou/issues/46437)) ([f6cc5b8](https://github.com/okou-ai/okou/commit/f6cc5b8f3b32746edca6363eb828feaa2d84cabe))

## [0.34.2](https://github.com/okou-ai/okou/compare/ios-v0.34.1...ios-v0.34.2) (2026-11-10)


### Bug Fixes

* **ios:** arbitrate sidebar closing against list scrolling ([#46415](https://github.com/okou-ai/okou/issues/46415)) ([eb98a9b](https://github.com/okou-ai/okou/commit/eb98a9bac54f0fb76edf3ee990bec9aefe68c6af))
* **ios:** preserve computer access cards during refresh ([#46435](https://github.com/okou-ai/okou/issues/46435)) ([3bc99f8](https://github.com/okou-ai/okou/commit/3bc99f8f811b6c4575ab1bef423a37054a183010))

## [0.34.1](https://github.com/okou-ai/okou/compare/ios-v0.34.0...ios-v0.34.1) (2026-11-10)


### Bug Fixes

* **ios:** move chats between projects optimistically ([#46417](https://github.com/okou-ai/okou/issues/46417)) ([949d67f](https://github.com/okou-ai/okou/commit/949d67f7fa44f7b3e72b6f22b7a5ec8597347d75))

## [0.34.0](https://github.com/okou-ai/okou/compare/ios-v0.33.1...ios-v0.34.0) (2026-11-10)


### Features

* add workflow and email follow-up suggestions ([#46409](https://github.com/okou-ai/okou/issues/46409)) ([dcd6403](https://github.com/okou-ai/okou/commit/dcd6403fd62681e52300224fa020d8c7b9f443d2))


### Refactoring

* **ios:** own shared agent navigation reads ([#46408](https://github.com/okou-ai/okou/issues/46408)) ([99108df](https://github.com/okou-ai/okou/commit/99108df2c8a5ddfc4f9761172876afa9fc96ba91))

## [0.33.1](https://github.com/okou-ai/okou/compare/ios-v0.33.0...ios-v0.33.1) (2026-11-10)


### Bug Fixes

* **ios:** prioritize unread status in collapsed projects ([#46372](https://github.com/okou-ai/okou/issues/46372)) ([1da2394](https://github.com/okou-ai/okou/commit/1da2394344850424f2080a7287a44842095dfbd6))

## [0.33.0](https://github.com/okou-ai/okou/compare/ios-v0.32.0...ios-v0.33.0) (2026-11-10)


### Features

* **ios:** add pr staging device builds and fix project selection ([#46329](https://github.com/okou-ai/okou/issues/46329)) ([9cb770d](https://github.com/okou-ai/okou/commit/9cb770d1ebc1ae457a7ac6c9bec42234230a642c))
* **ios:** show chat states in the sidebar and push the chat aside ([#46347](https://github.com/okou-ai/okou/issues/46347)) ([dbdeb62](https://github.com/okou-ai/okou/commit/dbdeb62e2ddb9daadb4a3110e4966ab0321d8257))


### Bug Fixes

* **ios:** align composer actions with the sidebar footer ([#46341](https://github.com/okou-ai/okou/issues/46341)) ([8d93fb9](https://github.com/okou-ai/okou/commit/8d93fb9e5d4747f03bd6c0e640c297e6b081ba52))

## [0.32.0](https://github.com/okou-ai/okou/compare/ios-v0.31.6...ios-v0.32.0) (2026-11-10)


### Features

* **app:** keep connector account selection internal ([#46315](https://github.com/okou-ai/okou/issues/46315)) ([ffa08a3](https://github.com/okou-ai/okou/commit/ffa08a3ffa9ada48ff12bf01a82549577a889aa6))


### Bug Fixes

* **ios:** complete computer access authorization cards ([#46297](https://github.com/okou-ai/okou/issues/46297)) ([10193ca](https://github.com/okou-ai/okou/commit/10193cafd27dcf463de9fb27cde359b2fc239d88))

## [0.31.6](https://github.com/okou-ai/okou/compare/ios-v0.31.5...ios-v0.31.6) (2026-11-10)


### Bug Fixes

* **ios:** hide expanded project status indicators ([#46289](https://github.com/okou-ai/okou/issues/46289)) ([91d429b](https://github.com/okou-ai/okou/commit/91d429b80ad08ecd93382220678f26871bfb8d19))
* **ios:** share compact composer geometry with the design system ([#46285](https://github.com/okou-ai/okou/issues/46285)) ([3340655](https://github.com/okou-ai/okou/commit/33406555bdd75ea4da78ea1a8325a1f044c21bab))
* **ios:** suspend sidebar swipes while the filter menu is open ([#46282](https://github.com/okou-ai/okou/issues/46282)) ([84637e1](https://github.com/okou-ai/okou/commit/84637e196985af3edffe638b4fb707905f5a29d6))

## [0.31.5](https://github.com/okou-ai/okou/compare/ios-v0.31.4...ios-v0.31.5) (2026-11-10)


### Bug Fixes

* discard whitespace-only web and ios drafts ([#46256](https://github.com/okou-ai/okou/issues/46256)) ([3b76330](https://github.com/okou-ai/okou/commit/3b763302427a8b0b75990dc31f07d466b80b4e83))
* **ios:** align chat action menus ([#46243](https://github.com/okou-ai/okou/issues/46243)) ([e50c434](https://github.com/okou-ai/okou/commit/e50c434e6044b5fc109feb1e1995cd71a6afb05f))
* **ios:** retry realtime subscriptions and clarify sync failures ([#46263](https://github.com/okou-ai/okou/issues/46263)) ([cc196f6](https://github.com/okou-ai/okou/commit/cc196f6d15024a8667b365612bfb8bdd014e6267))

## [0.31.4](https://github.com/okou-ai/okou/compare/ios-v0.31.3...ios-v0.31.4) (2026-11-10)


### Bug Fixes

* **ios:** remove duplicate sidebar folder chevrons ([#46244](https://github.com/okou-ai/okou/issues/46244)) ([2b10dcb](https://github.com/okou-ai/okou/commit/2b10dcbfd28ed18167663f93eac5a2a05bb28279))


### Refactoring

* **ios:** share connector icons through ccstate ([#46192](https://github.com/okou-ai/okou/issues/46192)) ([55ce894](https://github.com/okou-ai/okou/commit/55ce8948e47e102aaf614c48e0f31b8f953b7924))

## [0.31.3](https://github.com/okou-ai/okou/compare/ios-v0.31.2...ios-v0.31.3) (2026-11-10)


### Bug Fixes

* **ios:** restore sidebar identity from local cache ([#46190](https://github.com/okou-ai/okou/issues/46190)) ([dc79c0a](https://github.com/okou-ai/okou/commit/dc79c0a2fc7f9672ff22cbb458721bc69c7a7ae1))

## [0.31.2](https://github.com/okou-ai/okou/compare/ios-v0.31.1...ios-v0.31.2) (2026-11-09)


### Bug Fixes

* **ios:** match the unread badge outline to the glass control ([#46177](https://github.com/okou-ai/okou/issues/46177)) ([900254b](https://github.com/okou-ai/okou/commit/900254bfb2e1ec5f6a791db74599fb4d4b79c637))


### Refactoring

* **ios:** share attachment thumbnails through ccstate ([#46183](https://github.com/okou-ai/okou/issues/46183)) ([9cda004](https://github.com/okou-ai/okou/commit/9cda004a8462176541f2dc0f3e1312256c34a813))

## [0.31.1](https://github.com/okou-ai/okou/compare/ios-v0.31.0...ios-v0.31.1) (2026-11-09)


### Bug Fixes

* **ios:** remove redundant mark as read menu item ([#46181](https://github.com/okou-ai/okou/issues/46181)) ([e78ea9a](https://github.com/okou-ai/okou/commit/e78ea9afd522dd1454d6773af8024510194db02e))

## [0.31.0](https://github.com/okou-ai/okou/compare/ios-v0.30.1...ios-v0.31.0) (2026-11-09)


### Features

* **ios:** glass workspace button and soft top edge in the sidebar ([#46114](https://github.com/okou-ai/okou/issues/46114)) ([54cdfbd](https://github.com/okou-ai/okou/commit/54cdfbdd87dfb6664a3c81b167e4163e22e50d00))


### Bug Fixes

* **ios:** use the default agent for new chats ([#46082](https://github.com/okou-ai/okou/issues/46082)) ([4cb7f33](https://github.com/okou-ai/okou/commit/4cb7f33d55158fad276d4c647c8ba7c4cf96408e))


### Refactoring

* **ios:** remove retired agent selection ui ([#46144](https://github.com/okou-ai/okou/issues/46144)) ([7e8c2e5](https://github.com/okou-ai/okou/commit/7e8c2e5055de575b46d5f26810f34315d75ad34f))
* **ios:** share artifact card reads through ccstate ([#46116](https://github.com/okou-ai/okou/issues/46116)) ([091601a](https://github.com/okou-ai/okou/commit/091601a6e23546f96700e926499accb51d36dd1f))

## [0.30.1](https://github.com/okou-ai/okou/compare/ios-v0.30.0...ios-v0.30.1) (2026-11-09)


### Bug Fixes

* **ios:** reset workflow picker scroll for each search ([#46075](https://github.com/okou-ai/okou/issues/46075)) ([792f418](https://github.com/okou-ai/okou/commit/792f41859e14a10535387d0fcdff8d84cc874ede))


### Refactoring

* **ios:** move connector account pages to ccstate ([#46041](https://github.com/okou-ai/okou/issues/46041)) ([d9017ed](https://github.com/okou-ai/okou/commit/d9017ed8610cdc20b1498cc8f5156f455e33d188))

## [0.30.0](https://github.com/okou-ai/okou/compare/ios-v0.29.3...ios-v0.30.0) (2026-11-09)


### Features

* **ios:** add voice input home screen and app shortcuts ([#46037](https://github.com/okou-ai/okou/issues/46037)) ([ffc5932](https://github.com/okou-ai/okou/commit/ffc59321492cdb183cd3ea80a4cf1b2218484c0b))


### Bug Fixes

* **ios:** persist unread indicators across notification prefetch and app launches ([#46005](https://github.com/okou-ai/okou/issues/46005)) ([b20437b](https://github.com/okou-ai/okou/commit/b20437beaffe414c9605ed6675d32e9b85ddd2ef))

## [0.29.3](https://github.com/okou-ai/okou/compare/ios-v0.29.2...ios-v0.29.3) (2026-11-09)


### Refactoring

* **ios:** move connector permissions to ccstate ([#46007](https://github.com/okou-ai/okou/issues/46007)) ([843fdd5](https://github.com/okou-ai/okou/commit/843fdd5a8454ac5a5ba8975957e2f51ac3e75028))

## [0.29.2](https://github.com/okou-ai/okou/compare/ios-v0.29.1...ios-v0.29.2) (2026-11-09)


### Refactoring

* **ios:** share connector directory reads with ccstate ([#45984](https://github.com/okou-ai/okou/issues/45984)) ([4dd1192](https://github.com/okou-ai/okou/commit/4dd1192db1a6083baeff6568691ad62f78ffcaab))
* **ios:** subscribe to batched run usage resources ([#45980](https://github.com/okou-ai/okou/issues/45980)) ([f8df12f](https://github.com/okou-ai/okou/commit/f8df12fd880956dfe5bd179824a0b2d23c294f18))

## [0.29.1](https://github.com/okou-ai/okou/compare/ios-v0.29.0...ios-v0.29.1) (2026-11-08)


### Refactoring

* **ios:** separate subscription resources and native presentation ([#45965](https://github.com/okou-ai/okou/issues/45965)) ([0f71f7f](https://github.com/okou-ai/okou/commit/0f71f7f1dbf7b37ae6e452c81abf587a10817475))

## [0.29.0](https://github.com/okou-ai/okou/compare/ios-v0.28.11...ios-v0.29.0) (2026-11-08)


### Features

* **ios:** add new chat entry points and retire ask okou ([#45962](https://github.com/okou-ai/okou/issues/45962)) ([1b91656](https://github.com/okou-ai/okou/commit/1b91656f6caee83800f09ead73a0de9fe8a3317b))


### Bug Fixes

* **ios:** show unread indicator on the sidebar button ([#45943](https://github.com/okou-ai/okou/issues/45943)) ([d24393e](https://github.com/okou-ai/okou/commit/d24393ed0bf3b0919846a8940a412668e2eaee8b))
* **ios:** skip confirmed silence with system sound analysis ([#45946](https://github.com/okou-ai/okou/issues/45946)) ([5fee97b](https://github.com/okou-ai/okou/commit/5fee97bbe37c39abf525fe8a615c01a78adc8389))
* **ios:** use the system soft top edge and hide bottom scroll-edge blur ([#45963](https://github.com/okou-ai/okou/issues/45963)) ([c6df61b](https://github.com/okou-ai/okou/commit/c6df61be3a6772381f7fb109958c7c27c1837d5a))


### Refactoring

* **ios:** derive composer workflow candidates with ccstate ([#45945](https://github.com/okou-ai/okou/issues/45945)) ([92d6869](https://github.com/okou-ai/okou/commit/92d6869130b9994c161c87d02b968ef84c2f270a))

## [0.28.11](https://github.com/okou-ai/okou/compare/ios-v0.28.10...ios-v0.28.11) (2026-11-08)


### Bug Fixes

* **ios:** keep sidebar layout stable during navigation refresh ([#45947](https://github.com/okou-ai/okou/issues/45947)) ([aa7c849](https://github.com/okou-ai/okou/commit/aa7c849327d96aba1bbb3f2c08963bda829d4e95))

## [0.28.10](https://github.com/okou-ai/okou/compare/ios-v0.28.9...ios-v0.28.10) (2026-11-08)


### Documentation

* **ios:** define native development and ccstate standards ([#45934](https://github.com/okou-ai/okou/issues/45934)) ([50aaabc](https://github.com/okou-ai/okou/commit/50aaabcaa091640e3e22df007373acc71c02fb50))


### Refactoring

* **ios:** bind sidebar navigation through ccstate swiftui ([#45925](https://github.com/okou-ai/okou/issues/45925)) ([3c37fa4](https://github.com/okou-ai/okou/commit/3c37fa4b319d8436a33a0c580434e3c0dfc7f6b9))
* **ios:** derive search resource state with ccstate ([#45936](https://github.com/okou-ai/okou/issues/45936)) ([1ff03a1](https://github.com/okou-ai/okou/commit/1ff03a1dd487a0b394a7bed125dfc7ecaa4c29ea))
* **ios:** isolate composer drafts in ccstate ([#45924](https://github.com/okou-ai/okou/issues/45924)) ([db94d5c](https://github.com/okou-ai/okou/commit/db94d5ca16785a710c8e3f25931f2543bc964e2f))

## [0.28.9](https://github.com/okou-ai/okou/compare/ios-v0.28.8...ios-v0.28.9) (2026-11-08)


### Refactoring

* **ios:** bind model configuration through ccstate swiftui ([#45915](https://github.com/okou-ai/okou/issues/45915)) ([96ccfbf](https://github.com/okou-ai/okou/commit/96ccfbf91faa3846245f106784178ea98cbfc449))

## [0.28.8](https://github.com/okou-ai/okou/compare/ios-v0.28.7...ios-v0.28.8) (2026-11-07)


### Performance Improvements

* **ios:** present cached home before identity refresh ([#45901](https://github.com/okou-ai/okou/issues/45901)) ([d98c265](https://github.com/okou-ai/okou/commit/d98c2653ad0cb69c66c41896e2eb088a0abc4351))

## [0.28.7](https://github.com/okou-ai/okou/compare/ios-v0.28.6...ios-v0.28.7) (2026-11-07)


### Performance Improvements

* **ios:** load chats alongside model catch-up ([#45884](https://github.com/okou-ai/okou/issues/45884)) ([27e1434](https://github.com/okou-ai/okou/commit/27e1434d236f5c34ba3cf66abd5058587433807b))
* **ios:** show home before background workspace loads finish ([#45885](https://github.com/okou-ai/okou/issues/45885)) ([56815e0](https://github.com/okou-ai/okou/commit/56815e0e40db0efbab54d8aa01a5a61ab89f9f8e))

## [0.28.6](https://github.com/okou-ai/okou/compare/ios-v0.28.5...ios-v0.28.6) (2026-11-07)


### Bug Fixes

* **ios:** preserve successful navigation resources on partial failure ([#45835](https://github.com/okou-ai/okou/issues/45835)) ([fa7ad1c](https://github.com/okou-ai/okou/commit/fa7ad1c33c425dd858528ebe92cba77f7c77ed6b))

## [0.28.5](https://github.com/okou-ai/okou/compare/ios-v0.28.4...ios-v0.28.5) (2026-11-07)


### Bug Fixes

* cap chat attachment uploads at 512 megabytes ([#45845](https://github.com/okou-ai/okou/issues/45845)) ([3936b03](https://github.com/okou-ai/okou/commit/3936b03aa991094a7417091344c17c5ff0287bf2))

## [0.28.4](https://github.com/okou-ai/okou/compare/ios-v0.28.3...ios-v0.28.4) (2026-11-07)


### Performance Improvements

* **ios:** publish messages sooner and parallelize navigation ([#45836](https://github.com/okou-ai/okou/issues/45836)) ([57436b2](https://github.com/okou-ai/okou/commit/57436b2eb258e81a2df28720b32c3410b5a6de73))

## [0.28.3](https://github.com/okou-ai/okou/compare/ios-v0.28.2...ios-v0.28.3) (2026-11-07)


### Bug Fixes

* **ios:** preserve text selection when dismissing the composer ([#45812](https://github.com/okou-ai/okou/issues/45812)) ([0b1f54a](https://github.com/okou-ai/okou/commit/0b1f54a7d4b8ac27640e30c198e172face9dac58))
* **ios:** scope model defaults to new chats ([#45807](https://github.com/okou-ai/okou/issues/45807)) ([2b5c67d](https://github.com/okou-ai/okou/commit/2b5c67dc67b8bc8caf959f17e3a0848793974233))


### Performance Improvements

* **ios:** coalesce realtime subscription catch-up reads ([#45823](https://github.com/okou-ai/okou/issues/45823)) ([96d88d8](https://github.com/okou-ai/okou/commit/96d88d8561f696b42b99e6c4ec14117454313d1f))

## [0.28.2](https://github.com/okou-ai/okou/compare/ios-v0.28.1...ios-v0.28.2) (2026-11-07)


### Performance Improvements

* **ios:** reuse model metadata reads with ccstate ([#45778](https://github.com/okou-ai/okou/issues/45778)) ([c97efb6](https://github.com/okou-ai/okou/commit/c97efb658e94bfcfae697552c042764eb0cfe8c4))

## [0.28.1](https://github.com/okou-ai/okou/compare/ios-v0.28.0...ios-v0.28.1) (2026-11-06)


### Bug Fixes

* **ios:** share attachment previews and cache sent files ([#45737](https://github.com/okou-ai/okou/issues/45737)) ([ca4a103](https://github.com/okou-ai/okou/commit/ca4a103b83e02d854800cd5ce5ee9557b3eeb08a))

## [0.28.0](https://github.com/okou-ai/okou/compare/ios-v0.27.3...ios-v0.28.0) (2026-11-06)


### Features

* **ios:** full-page search, one-step sign-in and the earlier chat edges ([#45700](https://github.com/okou-ai/okou/issues/45700)) ([1959dee](https://github.com/okou-ai/okou/commit/1959dee6558ad067b4ac89e9c616bcaf93b46444))


### CI

* **ios:** enforce pinned swiftlint checks ([#45699](https://github.com/okou-ai/okou/issues/45699)) ([bea40bc](https://github.com/okou-ai/okou/commit/bea40bc14488ae1c657a6cc46ccebef516ba352f))


### Performance Improvements

* **ios:** reuse sidebar status column decision ([#45709](https://github.com/okou-ai/okou/issues/45709)) ([44eaf98](https://github.com/okou-ai/okou/commit/44eaf98300233f4db3f8638be446261cb1a53657))

## [0.27.3](https://github.com/okou-ai/okou/compare/ios-v0.27.2...ios-v0.27.3) (2026-11-06)


### Refactoring

* remove chat thread archiving and muting feature switches ([#45680](https://github.com/okou-ai/okou/issues/45680)) ([4183b2f](https://github.com/okou-ai/okou/commit/4183b2f44fb472a38962c5ad3124939bb11b5cdc))

## [0.27.2](https://github.com/okou-ai/okou/compare/ios-v0.27.1...ios-v0.27.2) (2026-11-06)


### Bug Fixes

* **ios:** restore translucent headers and clear bottom scroll edges ([#45633](https://github.com/okou-ai/okou/issues/45633)) ([29ba128](https://github.com/okou-ai/okou/commit/29ba128b48bf00d1f7c7637c1b8fc8bd50e2ab43))

## [0.27.1](https://github.com/okou-ai/okou/compare/ios-v0.27.0...ios-v0.27.1) (2026-11-06)


### Bug Fixes

* **ios:** keep multiline text inside the composer ([#45583](https://github.com/okou-ai/okou/issues/45583)) ([adb42f9](https://github.com/okou-ai/okou/commit/adb42f944934a8ba2160f3a0dbc2a4d8882c345b))

## [0.27.0](https://github.com/okou-ai/okou/compare/ios-v0.26.3...ios-v0.27.0) (2026-11-06)


### Features

* **ios:** result cards with covers, shimmer loading and a debug design system entry ([#45629](https://github.com/okou-ai/okou/issues/45629)) ([42c54e2](https://github.com/okou-ai/okou/commit/42c54e28f920e8e26c4251a423eeffac46c70684))

## [0.26.3](https://github.com/okou-ai/okou/compare/ios-v0.26.2...ios-v0.26.3) (2026-11-06)


### Bug Fixes

* **ios:** align unread and running chat indicators ([#45619](https://github.com/okou-ai/okou/issues/45619)) ([ed8745e](https://github.com/okou-ai/okou/commit/ed8745e46b3419de58b0eb19f02a4ea805c96515))
* **ios:** center the scroll-to-bottom button ([#45585](https://github.com/okou-ai/okou/issues/45585)) ([b7953fe](https://github.com/okou-ai/okou/commit/b7953fe66db41196fc81724cdec165094b743628))
* **ios:** remove open on web from chat menu ([#45600](https://github.com/okou-ai/okou/issues/45600)) ([e461c73](https://github.com/okou-ai/okou/commit/e461c7358bbffcc58bbdec33a236d383c5076749))
* **ios:** remove the active chats section ([#45599](https://github.com/okou-ai/okou/issues/45599)) ([3b57ddb](https://github.com/okou-ai/okou/commit/3b57ddbcfe1d87f27996a456f14fb11224134902))
* **ios:** reuse downloaded originals when opening attachments ([#45623](https://github.com/okou-ai/okou/issues/45623)) ([1347e46](https://github.com/okou-ai/okou/commit/1347e46d422c01491481d16e2ccef53a881f4652))
* **ios:** vertically center chat feedback icons ([#45596](https://github.com/okou-ai/okou/issues/45596)) ([30371e5](https://github.com/okou-ai/okou/commit/30371e5186c358deae9bba97e0fec878605c4c76))


### Refactoring

* **ios:** remove experimental single-agent support ([#45601](https://github.com/okou-ai/okou/issues/45601)) ([69c431b](https://github.com/okou-ai/okou/commit/69c431b9e6b0347371608402686a861a310256d0))
* **ios:** remove unused voice and labeled-value code ([#45597](https://github.com/okou-ai/okou/issues/45597)) ([5f0c461](https://github.com/okou-ai/okou/commit/5f0c461cee8515e80fd0c57c544bfd72dabaf9e7))

## [0.26.2](https://github.com/okou-ai/okou/compare/ios-v0.26.1...ios-v0.26.2) (2026-11-06)


### Bug Fixes

* **ios:** match sidebar placeholder row styling ([#45588](https://github.com/okou-ai/okou/issues/45588)) ([65429a6](https://github.com/okou-ai/okou/commit/65429a66fbd24f60c91efcbaa63ddcca12d73448))
* **ios:** remove timestamps from expanded work history ([#45577](https://github.com/okou-ai/okou/issues/45577)) ([bc16ddc](https://github.com/okou-ai/okou/commit/bc16ddc00291b91329b79bec96670c54aac14364))


### Refactoring

* **ios:** remove agent profile views ([#45594](https://github.com/okou-ai/okou/issues/45594)) ([d58b7f6](https://github.com/okou-ai/okou/commit/d58b7f618ce1fde86e3614ba62bcce56d2fafca6))
* **ios:** simplify agent avatars ([#45578](https://github.com/okou-ai/okou/issues/45578)) ([dd6f40e](https://github.com/okou-ai/okou/commit/dd6f40e04f8a31e425f53698bb33030bc8766131))

## [0.26.1](https://github.com/okou-ai/okou/compare/ios-v0.26.0...ios-v0.26.1) (2026-11-06)


### Bug Fixes

* **ios:** initialize transcript before the first inset layout ([#45530](https://github.com/okou-ai/okou/issues/45530)) ([8620c89](https://github.com/okou-ai/okou/commit/8620c89476abcdd3d6a887e32543d6987472c12f))
* **ios:** match voice input to plain composer actions ([#45538](https://github.com/okou-ai/okou/issues/45538)) ([f6350b7](https://github.com/okou-ai/okou/commit/f6350b77c29530e134e51d548ae017bc286395ad))
* **ios:** remove native account deletion ([#45532](https://github.com/okou-ai/okou/issues/45532)) ([6239e04](https://github.com/okou-ai/okou/commit/6239e04de25d73fbcc173d51b52ef4c5c86d2c27))
* **ios:** remove run log link from chat work history ([#45537](https://github.com/okou-ai/okou/issues/45537)) ([c360a30](https://github.com/okou-ai/okou/commit/c360a3065b172b66fee97bdce7d9c24abcf15141))

## [0.26.0](https://github.com/okou-ai/okou/compare/ios-v0.25.5...ios-v0.26.0) (2026-11-05)


### Features

* add personal my okou across web and ios ([#45501](https://github.com/okou-ai/okou/issues/45501)) ([0b7757b](https://github.com/okou-ai/okou/commit/0b7757b586be66bb28c08b014868b1d7159aa9bc))
* **ios:** redesign the app on a shared mobile design system ([#45447](https://github.com/okou-ai/okou/issues/45447)) ([65b91f4](https://github.com/okou-ai/okou/commit/65b91f42cf460d00ae698da512e157b0f1563607))


### Bug Fixes

* **ios:** fade chat feedback in and out ([#45500](https://github.com/okou-ai/okou/issues/45500)) ([1cd112c](https://github.com/okou-ai/okou/commit/1cd112c5763f4bc1792bdb13f5c848013f1ccd8f))

## [0.25.5](https://github.com/okou-ai/okou/compare/ios-v0.25.4...ios-v0.25.5) (2026-11-05)


### Bug Fixes

* **ios:** animate voice composer expansion ([#45453](https://github.com/okou-ai/okou/issues/45453)) ([f3f57c7](https://github.com/okou-ai/okou/commit/f3f57c760101f080b294532b36f1f5a4556c099a))
* **ios:** keep remote control icon neutral during sheet transitions ([#45448](https://github.com/okou-ai/okou/issues/45448)) ([852d563](https://github.com/okou-ai/okou/commit/852d5635416711f6cd56a7bbcf030b9db3ca5313))

## [0.25.4](https://github.com/okou-ai/okou/compare/ios-v0.25.3...ios-v0.25.4) (2026-11-05)


### Bug Fixes

* **ios:** align sidebar menu text and shorten mark all read ([#45446](https://github.com/okou-ai/okou/issues/45446)) ([93d8c4e](https://github.com/okou-ai/okou/commit/93d8c4e181604f652d43356c529c5ca1afd5d667))

## [0.25.3](https://github.com/okou-ai/okou/compare/ios-v0.25.2...ios-v0.25.3) (2026-11-05)


### Bug Fixes

* **ios:** start voice capture before quota checks complete ([#45324](https://github.com/okou-ai/okou/issues/45324)) ([768172f](https://github.com/okou-ai/okou/commit/768172f593d9488da5dfaef0b1608f5e148b16ed))

## [0.25.2](https://github.com/okou-ai/okou/compare/ios-v0.25.1...ios-v0.25.2) (2026-11-05)


### Performance Improvements

* **ios:** retain rendered conversation rows across scrolls ([#45307](https://github.com/okou-ai/okou/issues/45307)) ([391bc36](https://github.com/okou-ai/okou/commit/391bc364ce508c365e6ae333126e26b367a0ffd0))

## [0.25.1](https://github.com/okou-ai/okou/compare/ios-v0.25.0...ios-v0.25.1) (2026-11-04)


### Bug Fixes

* **ios:** float shared feedback below navigation ([#45254](https://github.com/okou-ai/okou/issues/45254)) ([c9e8665](https://github.com/okou-ai/okou/commit/c9e8665af07485f33289a79e41481e24785be625))

## [0.25.0](https://github.com/okou-ai/okou/compare/ios-v0.24.2...ios-v0.25.0) (2026-11-04)


### Features

* **ios:** add recoverable voice input ([#45177](https://github.com/okou-ai/okou/issues/45177)) ([2395272](https://github.com/okou-ai/okou/commit/23952723a3d5d2433d3462a20aacdbd5854df8a9))


### Performance Improvements

* **ios:** reuse conversation content with upstream textual ([#45154](https://github.com/okou-ai/okou/issues/45154)) ([4047328](https://github.com/okou-ai/okou/commit/4047328fc87ad57ae71c29b8b32f2c99f0afb2e3))

## [0.24.2](https://github.com/okou-ai/okou/compare/ios-v0.24.1...ios-v0.24.2) (2026-11-04)


### Bug Fixes

* **ios:** reserve space for feedback outside the sliding sidebar ([#45142](https://github.com/okou-ai/okou/issues/45142)) ([689d91e](https://github.com/okou-ai/okou/commit/689d91e8d5066e871d203902cedba10f38f90c3e))

## [0.24.1](https://github.com/okou-ai/okou/compare/ios-v0.24.0...ios-v0.24.1) (2026-11-04)


### CI

* **ios:** reuse verified validation for release metadata ([#45104](https://github.com/okou-ai/okou/issues/45104)) ([d762b49](https://github.com/okou-ai/okou/commit/d762b4926a3c13c56f592d11e0f9dc7b26314a73))

## [0.24.0](https://github.com/okou-ai/okou/compare/ios-v0.23.5...ios-v0.24.0) (2026-11-04)


### Features

* **ios:** add native batch permission approvals ([#45039](https://github.com/okou-ai/okou/issues/45039)) ([74b6c4d](https://github.com/okou-ai/okou/commit/74b6c4dde9d1851dc819dacc7157a2457e380750))
* **ios:** adopt chat connector account access ([#45032](https://github.com/okou-ai/okou/issues/45032)) ([046f3c4](https://github.com/okou-ai/okou/commit/046f3c4a2d530844dc7a06da9179d30ebbd3310a))


### Bug Fixes

* **ios:** keep connector loading in the services list ([#45034](https://github.com/okou-ai/okou/issues/45034)) ([0243414](https://github.com/okou-ai/okou/commit/02434140b4095d3feb434265fc285cd50d1da0fc))

## [0.23.5](https://github.com/okou-ai/okou/compare/ios-v0.23.4...ios-v0.23.5) (2026-11-03)


### Bug Fixes

* **ios:** suspend sidebar gestures while the account menu is open ([#44987](https://github.com/okou-ai/okou/issues/44987)) ([086ce99](https://github.com/okou-ai/okou/commit/086ce99e20d4057c356bc869f31125eb954c307f))


### CI

* **ios:** skip simulator job when release test evidence matches ([#44998](https://github.com/okou-ai/okou/issues/44998)) ([fefb76e](https://github.com/okou-ai/okou/commit/fefb76e40cdcf255ecc2aa057edbb7ad8f67514b))

## [0.23.4](https://github.com/okou-ai/okou/compare/ios-v0.23.3...ios-v0.23.4) (2026-11-03)


### Bug Fixes

* **ios:** streamline sheet loading and information density ([#44918](https://github.com/okou-ai/okou/issues/44918)) ([e1b713b](https://github.com/okou-ai/okou/commit/e1b713b0273253223c5290466b53d460ddefdf11))
* **ios:** unify chat feedback in a top glass overlay ([#44971](https://github.com/okou-ai/okou/issues/44971)) ([82158b6](https://github.com/okou-ai/okou/commit/82158b6342e9cf228ec43089db4a9880fc0617bf))


### Refactoring

* retire project wire preparation adapters ([#44956](https://github.com/okou-ai/okou/issues/44956)) ([babbf94](https://github.com/okou-ai/okou/commit/babbf9431679a767b0e6e8221d99a3c50b094293))


### Performance Improvements

* **ios:** reuse chat row heights across launches ([#44951](https://github.com/okou-ai/okou/issues/44951)) ([53cf861](https://github.com/okou-ai/okou/commit/53cf861c00b3befb8d05f4618bec7d90bae5aff6))

## [0.23.3](https://github.com/okou-ai/okou/compare/ios-v0.23.2...ios-v0.23.3) (2026-11-03)


### Bug Fixes

* **ios:** separate sync status from navigation controls ([#44893](https://github.com/okou-ai/okou/issues/44893)) ([2df6c92](https://github.com/okou-ai/okou/commit/2df6c922e318c3eb0eddf3c69a06ae7d87eb2f22))

## [0.23.2](https://github.com/okou-ai/okou/compare/ios-v0.23.1...ios-v0.23.2) (2026-11-03)


### Bug Fixes

* **ios:** preserve object-owned failure recovery ([#44829](https://github.com/okou-ai/okou/issues/44829)) ([e3efe07](https://github.com/okou-ai/okou/commit/e3efe076313b47d01778f22560578de190e74bff))

## [0.23.1](https://github.com/okou-ai/okou/compare/ios-v0.23.0...ios-v0.23.1) (2026-11-03)


### Bug Fixes

* **ios:** keep failures with their owning operation ([#44813](https://github.com/okou-ai/okou/issues/44813)) ([1c24557](https://github.com/okou-ai/okou/commit/1c2455761e6ddc487804be3168637a431a9c327f))
* **ios:** recover background sync without blocking the composer ([#44815](https://github.com/okou-ai/okou/issues/44815)) ([ad45490](https://github.com/okou-ai/okou/commit/ad4549007c15462a926faafa1a107b63fc0c0d0a))
* use chat consistently in interface copy ([#44841](https://github.com/okou-ai/okou/issues/44841)) ([cab1f61](https://github.com/okou-ai/okou/commit/cab1f617736d9918070fae7060b92f01f7d7e1b1))

## [0.23.0](https://github.com/okou-ai/okou/compare/ios-v0.22.6...ios-v0.23.0) (2026-11-02)


### Features

* implement private cross-agent projects behind release gate ([#44617](https://github.com/okou-ai/okou/issues/44617)) ([428f461](https://github.com/okou-ai/okou/commit/428f46154beb1a11cdf09f150650c388826e539c))


### Bug Fixes

* **ios:** enforce api consumption inventory ([#44689](https://github.com/okou-ai/okou/issues/44689)) ([adf382d](https://github.com/okou-ai/okou/commit/adf382d5b3c011c430d13fe44c3bf2c2ad745469))

## [0.22.6](https://github.com/okou-ai/okou/compare/ios-v0.22.5...ios-v0.22.6) (2026-11-01)


### Bug Fixes

* **ios:** authorize hosted site previews like the pwa ([#44474](https://github.com/okou-ai/okou/issues/44474)) ([51abd00](https://github.com/okou-ai/okou/commit/51abd001b14377f9d329605d6489866f70df8b72))

## [0.22.5](https://github.com/okou-ai/okou/compare/ios-v0.22.4...ios-v0.22.5) (2026-10-30)


### Bug Fixes

* **ios:** accept failure retries during background sync ([#44098](https://github.com/okou-ai/okou/issues/44098)) ([288ae5e](https://github.com/okou-ai/okou/commit/288ae5e20e91801a65da15c1932ba11c865347c6))
* **ios:** load permission cards once per page visit ([#44097](https://github.com/okou-ai/okou/issues/44097)) ([3550b67](https://github.com/okou-ai/okou/commit/3550b6747ead35bba28b6fca88f92f0cea4955f8))
* **ios:** remove reintroduced chinese translations ([#44096](https://github.com/okou-ai/okou/issues/44096)) ([fff2ea2](https://github.com/okou-ai/okou/commit/fff2ea2653475988ad477934e98c448f8eacd44e))
* **ios:** restore measured history and retire sent editors immediately ([#44099](https://github.com/okou-ai/okou/issues/44099)) ([480b450](https://github.com/okou-ai/okou/commit/480b4508066af35be06e034b3edde3bde42e1c9b))

## [0.22.4](https://github.com/okou-ai/okou/compare/ios-v0.22.3...ios-v0.22.4) (2026-10-29)


### Bug Fixes

* **ios:** show and animate the first message before chat creation completes ([#44027](https://github.com/okou-ai/okou/issues/44027)) ([2f94563](https://github.com/okou-ai/okou/commit/2f94563e6ab9c72727b10a2ef233fecffbd529cb))

## [0.22.3](https://github.com/okou-ai/okou/compare/ios-v0.22.2...ios-v0.22.3) (2026-10-29)


### Bug Fixes

* **ios:** keep connector reads alive across navigation ([#43969](https://github.com/okou-ai/okou/issues/43969)) ([9112ceb](https://github.com/okou-ai/okou/commit/9112ceb6c3f88e8a7f98ee80d0459ebe7da91952))

## [0.22.2](https://github.com/okou-ai/okou/compare/ios-v0.22.1...ios-v0.22.2) (2026-10-29)


### Bug Fixes

* **ios:** keep workflow suggestions in the workspace touch layer ([#43852](https://github.com/okou-ai/okou/issues/43852)) ([47e4a00](https://github.com/okou-ai/okou/commit/47e4a00e88b42092169509da68dbfc8c93428b76))

## [0.22.1](https://github.com/okou-ai/okou/compare/ios-v0.22.0...ios-v0.22.1) (2026-10-29)


### Bug Fixes

* **ios:** render mermaid code blocks as native diagrams ([#43777](https://github.com/okou-ai/okou/issues/43777)) ([ac28e21](https://github.com/okou-ai/okou/commit/ac28e218a1b1205f5baa55b1e8c842dc3d95a27b))

## [0.22.0](https://github.com/okou-ai/okou/compare/ios-v0.21.3...ios-v0.22.0) (2026-10-29)


### Features

* **ios:** add sentry crash reporting and symbol uploads ([#43688](https://github.com/okou-ai/okou/issues/43688)) ([1f8dfdc](https://github.com/okou-ai/okou/commit/1f8dfdc63da464277f3ddede5ca527fca352c402))


### Performance Improvements

* **ios:** measure conversation rows near the viewport ([#43748](https://github.com/okou-ai/okou/issues/43748)) ([a6f22a6](https://github.com/okou-ai/okou/commit/a6f22a6c5640d9b424f7107f691f9da932398731))

## [0.21.3](https://github.com/okou-ai/okou/compare/ios-v0.21.2...ios-v0.21.3) (2026-10-28)


### Bug Fixes

* **ios:** animate chat anchoring with the keyboard ([#43565](https://github.com/okou-ai/okou/issues/43565)) ([1554870](https://github.com/okou-ai/okou/commit/1554870a2a6b0b66647b5fdf9983a89acbbd980b))
* **ios:** keep keyboard open when removing quotes ([#43553](https://github.com/okou-ai/okou/issues/43553)) ([edf179f](https://github.com/okou-ai/okou/commit/edf179fc1d3d5cd29bf5bbe28016ec2fbb899ba6))
* **ios:** move remote control above services ([#43556](https://github.com/okou-ai/okou/issues/43556)) ([8e6ede9](https://github.com/okou-ai/okou/commit/8e6ede96d578b2213f248a5a875790bea1b0aae8))
* **ios:** remove pull-to-refresh from connectors ([#43561](https://github.com/okou-ai/okou/issues/43561)) ([2a28063](https://github.com/okou-ai/okou/commit/2a28063b80c4de37df7a33a91fed30401fc57d5b))

## [0.21.2](https://github.com/okou-ai/okou/compare/ios-v0.21.1...ios-v0.21.2) (2026-10-27)


### Bug Fixes

* **ios:** align chat card layouts with web ([#43503](https://github.com/okou-ai/okou/issues/43503)) ([df2ac12](https://github.com/okou-ai/okou/commit/df2ac120e2fd0b8d75f90dce76f0d8944ad2904d))
* **ios:** select and quote message text in place ([#43514](https://github.com/okou-ai/okou/issues/43514)) ([94575e1](https://github.com/okou-ai/okou/commit/94575e138a0380f15e4c2613e178ae6d1ba4fc69))


### CI

* **ios:** reset oversized compiler history before warming ([#43523](https://github.com/okou-ai/okou/issues/43523)) ([4983c38](https://github.com/okou-ai/okou/commit/4983c38f6d805d0020ce87c07d7f067773bb5d30))

## [0.21.1](https://github.com/okou-ai/okou/compare/ios-v0.21.0...ios-v0.21.1) (2026-10-27)


### Bug Fixes

* **ios:** animate sent messages from the composer ([#43446](https://github.com/okou-ai/okou/issues/43446)) ([a1eaff8](https://github.com/okou-ai/okou/commit/a1eaff89f5c436d173378e780aa89808d4395bc1))
* **ios:** place caret at end when expanding composer ([#43491](https://github.com/okou-ai/okou/issues/43491)) ([79cc482](https://github.com/okou-ai/okou/commit/79cc482f4134ebe74824c231d007e268c68dafb5))
* **ios:** remove sidebar bottom scroll blur ([#43478](https://github.com/okou-ai/okou/issues/43478)) ([f25fc18](https://github.com/okou-ai/okou/commit/f25fc18906f3e7cd3b30a66df8f1c83ff834377c))


### CI

* **ios:** skip cache downloads for fully warm producers ([#43465](https://github.com/okou-ai/okou/issues/43465)) ([7217232](https://github.com/okou-ai/okou/commit/72172326916f0348a8a26fa97386e523639ca806))


### Refactoring

* remove ios composer connectors feature switch ([#43460](https://github.com/okou-ai/okou/issues/43460)) ([200c6e7](https://github.com/okou-ai/okou/commit/200c6e7fb5f600110cb3005c88175fffcbc57738))


### Performance Improvements

* **ios:** reduce cached chat restoration latency ([#43493](https://github.com/okou-ai/okou/issues/43493)) ([3813c92](https://github.com/okou-ai/okou/commit/3813c92b0539ac0e06fc39531ec535b4934b29d8))

## [0.21.0](https://github.com/okou-ai/okou/compare/ios-v0.20.6...ios-v0.21.0) (2026-10-27)


### Features

* **ios:** prefetch notification content through a service extension ([#43364](https://github.com/okou-ai/okou/issues/43364)) ([28aeca6](https://github.com/okou-ai/okou/commit/28aeca6140c499cc17746d4d15c29eb69c478382))

## [0.20.6](https://github.com/okou-ai/okou/compare/ios-v0.20.5...ios-v0.20.6) (2026-10-27)


### Bug Fixes

* **ios:** make notification prefetch independent of view startup ([#43351](https://github.com/okou-ai/okou/issues/43351)) ([31755af](https://github.com/okou-ai/okou/commit/31755af2464549923535e305a545ab1cf5618fd0))

## [0.20.5](https://github.com/okou-ai/okou/compare/ios-v0.20.4...ios-v0.20.5) (2026-10-27)


### Bug Fixes

* **chat:** preserve drafts when selected connector accounts disappear ([#43293](https://github.com/okou-ai/okou/issues/43293)) ([351b13f](https://github.com/okou-ai/okou/commit/351b13f0f371eeae1f968a57887595b25b7762dc))
* **ios:** refine scroll-to-bottom button size, spacing and motion ([#43282](https://github.com/okou-ai/okou/issues/43282)) ([1abd90a](https://github.com/okou-ai/okou/commit/1abd90aa9f5ef0c8e40b631100b5b647674e6bd0))

## [0.20.4](https://github.com/okou-ai/okou/compare/ios-v0.20.3...ios-v0.20.4) (2026-10-27)


### Bug Fixes

* **ios:** synchronize notification read state and icon badges ([#43254](https://github.com/okou-ai/okou/issues/43254)) ([3f5d6fc](https://github.com/okou-ai/okou/commit/3f5d6fcaf6de5148ea3266d0e0eec538f136df94))

## [0.20.3](https://github.com/okou-ai/okou/compare/ios-v0.20.2...ios-v0.20.3) (2026-10-27)


### Bug Fixes

* **ios:** close the sidebar after notification navigation ([#43241](https://github.com/okou-ai/okou/issues/43241)) ([ced229a](https://github.com/okou-ai/okou/commit/ced229a9a614b7f90531f433576f6ee10d03c9da))


### Refactoring

* **chat:** remove citation processing and reduce history rendering ([#43148](https://github.com/okou-ai/okou/issues/43148)) ([26bacab](https://github.com/okou-ai/okou/commit/26bacab4693d32e4a4453dce5c84e565d7129b9c))

## [0.20.2](https://github.com/okou-ai/okou/compare/ios-v0.20.1...ios-v0.20.2) (2026-10-26)


### Bug Fixes

* **ios:** present cached chats before network refresh ([#43180](https://github.com/okou-ai/okou/issues/43180)) ([d45c12a](https://github.com/okou-ai/okou/commit/d45c12ab06fc063b66d10924b6f7d49a7825d920))

## [0.20.1](https://github.com/okou-ai/okou/compare/ios-v0.20.0...ios-v0.20.1) (2026-10-26)


### CI

* **ios:** reuse immutable publisher provenance within each process ([#43100](https://github.com/okou-ai/okou/issues/43100)) ([cf63daa](https://github.com/okou-ai/okou/commit/cf63daabf6063a23dffb052220f1d4640eaff66e))

## [0.20.0](https://github.com/okou-ai/okou/compare/ios-v0.19.5...ios-v0.20.0) (2026-10-26)


### Features

* **ios:** add native push notifications and background chat sync ([#43061](https://github.com/okou-ai/okou/issues/43061)) ([bf9afc5](https://github.com/okou-ai/okou/commit/bf9afc5c36eb41eb67a9be3e7f8ec99fcbaad217))

## [0.19.5](https://github.com/okou-ai/okou/compare/ios-v0.19.4...ios-v0.19.5) (2026-10-26)


### Bug Fixes

* **ios:** preserve transcript continuity when sending ([#42937](https://github.com/okou-ai/okou/issues/42937)) ([d0565a6](https://github.com/okou-ai/okou/commit/d0565a6f4e21bf0a919e3853f613e8c75417233c))

## [0.19.4](https://github.com/okou-ai/okou/compare/ios-v0.19.3...ios-v0.19.4) (2026-10-25)


### Bug Fixes

* **ios:** restore custom headers and align floating controls ([#42884](https://github.com/okou-ai/okou/issues/42884)) ([e4af90e](https://github.com/okou-ai/okou/commit/e4af90e9f1fefeb1dcce25f12814fa464b889efc))
* **ios:** retain fixture ownership across request cancellation ([#42873](https://github.com/okou-ai/okou/issues/42873)) ([2d0fa3c](https://github.com/okou-ai/okou/commit/2d0fa3c8717cd32670b03dbe64ed55b462453da0))
* **ios:** reuse attachment thumbnails across scrolling ([#42890](https://github.com/okou-ai/okou/issues/42890)) ([18dfd26](https://github.com/okou-ai/okou/commit/18dfd2650e4a4b8b169de9e93c1ae890cdc4e3da))

## [0.19.3](https://github.com/okou-ai/okou/compare/ios-v0.19.2...ios-v0.19.3) (2026-10-25)


### Bug Fixes

* **ios:** align navigation and refine composer geometry ([#42857](https://github.com/okou-ai/okou/issues/42857)) ([8fa7a9b](https://github.com/okou-ai/okou/commit/8fa7a9b462dba2b895a085fca0ef1923573036d7))

## [0.19.2](https://github.com/okou-ai/okou/compare/ios-v0.19.1...ios-v0.19.2) (2026-10-25)


### Bug Fixes

* **ios:** align chat bars with system navigation sizing ([#42838](https://github.com/okou-ai/okou/issues/42838)) ([20c24fb](https://github.com/okou-ai/okou/commit/20c24fb1b05e27e31362f9fe8e4715bf7bc61a85))
* **ios:** keep the composer model settings entry stable ([#42842](https://github.com/okou-ai/okou/issues/42842)) ([770d1e5](https://github.com/okou-ai/okou/commit/770d1e57b08853ad669592d73f4570e762f87d51))
* **ios:** rename chats optimistically like the pwa ([#42830](https://github.com/okou-ai/okou/issues/42830)) ([321e3d0](https://github.com/okou-ai/okou/commit/321e3d0ed36ba27f8cf07d03a0a61cb68c6f3fb4))
* **ios:** restore attachment card contrast and compact file details ([#42837](https://github.com/okou-ai/okou/issues/42837)) ([6cefa25](https://github.com/okou-ai/okou/commit/6cefa251eb62d73ae720db2f0e027f9c6014a232))

## [0.19.1](https://github.com/okou-ai/okou/compare/ios-v0.19.0...ios-v0.19.1) (2026-10-25)


### Bug Fixes

* **ios:** match composer model button to leading actions ([#42785](https://github.com/okou-ai/okou/issues/42785)) ([a3f2356](https://github.com/okou-ai/okou/commit/a3f2356232dcc4a72bd081279a73245f67802d68))
* **ios:** restore connector row layout and separate actions ([#42786](https://github.com/okou-ai/okou/issues/42786)) ([ceadb97](https://github.com/okou-ai/okou/commit/ceadb9771aa5fb47bcefd47535340d59cd6532af))
* **ios:** retain feature switches when refresh fails ([#42787](https://github.com/okou-ai/okou/issues/42787)) ([5cbaf9e](https://github.com/okou-ai/okou/commit/5cbaf9e1d3a53854b531d5d8b18f0d143304d3ea))

## [0.19.0](https://github.com/okou-ai/okou/compare/ios-v0.18.11...ios-v0.19.0) (2026-10-24)


### Features

* **ios:** bring composer connector controls to native chat ([#42767](https://github.com/okou-ai/okou/issues/42767)) ([35daba9](https://github.com/okou-ai/okou/commit/35daba9e983a3c54fe75dabfef43b4d7fff6f30c))


### Bug Fixes

* **ios:** align thinking indicator with conversation content ([#42746](https://github.com/okou-ai/okou/issues/42746)) ([761394c](https://github.com/okou-ai/okou/commit/761394cb8f8f94b4fc197f17e86ea5ac4319bc76))


### CI

* **ios:** measure release archive cache on clean runners ([#42747](https://github.com/okou-ai/okou/issues/42747)) ([8352e4a](https://github.com/okou-ai/okou/commit/8352e4a6a41982130f8cdcadff9485f5352320af))
* **ios:** reuse persistent caches for release archives ([#42758](https://github.com/okou-ai/okou/issues/42758)) ([56aa4a9](https://github.com/okou-ai/okou/commit/56aa4a9cdc88ed36e1b0043067a4a21048b645a0))

## [0.18.11](https://github.com/okou-ai/okou/compare/ios-v0.18.10...ios-v0.18.11) (2026-10-24)


### Bug Fixes

* **ios:** align chat activity indicators with pwa ([#42731](https://github.com/okou-ai/okou/issues/42731)) ([8d988ba](https://github.com/okou-ai/okou/commit/8d988ba77e5baff30a57f17b52ef0a47172d7481))
* **ios:** align running indicator with pwa thinking text ([#42718](https://github.com/okou-ai/okou/issues/42718)) ([45eef06](https://github.com/okou-ai/okou/commit/45eef06ac80622c6321a34f05196930d290dd58c))
* **ios:** preserve reading position when loading earlier messages ([#42723](https://github.com/okou-ai/okou/issues/42723)) ([3349633](https://github.com/okou-ai/okou/commit/33496339eab82c7cf59984986998f53a39e0ad58))
* recover chat sync after returning to the foreground ([#42693](https://github.com/okou-ai/okou/issues/42693)) ([c202d59](https://github.com/okou-ai/okou/commit/c202d594a57aca54f2fd6c6e666decda445c80b6))


### CI

* **ios:** profile startup and compile before simulator boot ([#42679](https://github.com/okou-ai/okou/issues/42679)) ([b4a6621](https://github.com/okou-ai/okou/commit/b4a6621c65cbe139b468ae774536e54b63114341))

## [0.18.10](https://github.com/okou-ai/okou/compare/ios-v0.18.9...ios-v0.18.10) (2026-10-23)


### Bug Fixes

* **ios:** load archive visibility before restoring cached chats ([#42633](https://github.com/okou-ai/okou/issues/42633)) ([e451c54](https://github.com/okou-ai/okou/commit/e451c543b44e30b96efc2b63dcddc1362d1d4d50))


### CI

* **ios:** resolve dependencies before simulator startup ([#42644](https://github.com/okou-ai/okou/issues/42644)) ([60b1d29](https://github.com/okou-ai/okou/commit/60b1d29b60beee8628618b1b853d9da185c2a5b4))

## [0.18.9](https://github.com/okou-ai/okou/compare/ios-v0.18.8...ios-v0.18.9) (2026-10-23)


### Bug Fixes

* **ios:** keep prominent button labels readable in dark mode ([#42618](https://github.com/okou-ai/okou/issues/42618)) ([e55d825](https://github.com/okou-ai/okou/commit/e55d8250e5c363a84c1cdf653f2abd546e28ed59))
* **ios:** preserve native control contrast across appearances ([#42628](https://github.com/okou-ai/okou/issues/42628)) ([99e3042](https://github.com/okou-ai/okou/commit/99e3042fcade73bcd5ae1ffd4cdab2c35ef62a48))
* **ios:** unify empty conversation loading indicators ([#42622](https://github.com/okou-ai/okou/issues/42622)) ([077748b](https://github.com/okou-ai/okou/commit/077748b591cb74c1157e1ed67f914033009d561b))

## [0.18.8](https://github.com/okou-ai/okou/compare/ios-v0.18.7...ios-v0.18.8) (2026-10-23)


### CI

* restore writable ios cache refills ([#42597](https://github.com/okou-ai/okou/issues/42597)) ([c22124b](https://github.com/okou-ai/okou/commit/c22124bb5ba19d353ff6d87a9c64d3b95cff5b55))


### Performance Improvements

* download authorized files directly from providers ([#42546](https://github.com/okou-ai/okou/issues/42546)) ([1b0a44c](https://github.com/okou-ai/okou/commit/1b0a44c01821d2825c8022560b08b70c0f41130b))

## [0.18.7](https://github.com/okou-ai/okou/compare/ios-v0.18.6...ios-v0.18.7) (2026-10-23)


### Refactoring

* **db:** retire pi memory tables after api cutover ([#42495](https://github.com/okou-ai/okou/issues/42495)) ([f7e221b](https://github.com/okou-ai/okou/commit/f7e221beddbd012c07790d6da3e2816825ccc205))

## [0.18.6](https://github.com/okou-ai/okou/compare/ios-v0.18.5...ios-v0.18.6) (2026-10-23)


### Bug Fixes

* **ios:** align draft sync lifecycle and errors with pwa ([#42502](https://github.com/okou-ai/okou/issues/42502)) ([1c4650e](https://github.com/okou-ai/okou/commit/1c4650e098d728f6f1156732d94619ebee0bd13e))
* **ios:** size user message bubbles to their text ([#42500](https://github.com/okou-ai/okou/issues/42500)) ([8ea235c](https://github.com/okou-ai/okou/commit/8ea235c123fa3a570fae77a59b5bc516ef104df1))

## [0.18.5](https://github.com/okou-ai/okou/compare/ios-v0.18.4...ios-v0.18.5) (2026-10-23)


### Bug Fixes

* **ios:** coordinate message insertion with keyboard dismissal ([#42423](https://github.com/okou-ai/okou/issues/42423)) ([0f20af9](https://github.com/okou-ai/okou/commit/0f20af95c933bd5262e33d317c75a10ea3c708be))
* **ios:** prevent stale chat loaders and archive evidence races ([#42413](https://github.com/okou-ai/okou/issues/42413)) ([d556bff](https://github.com/okou-ai/okou/commit/d556bff069a762a7b5b082c2eeba56f6023d4c4d))
* **ios:** stabilize native ui prerequisites and trim smoke checks ([#42407](https://github.com/okou-ai/okou/issues/42407)) ([84d3c28](https://github.com/okou-ai/okou/commit/84d3c28b38d8f7630f87861e399c3e8c97fb317c))


### Refactoring

* **connector:** activate canonical account status ([#42333](https://github.com/okou-ai/okou/issues/42333)) ([dc3fba8](https://github.com/okou-ai/okou/commit/dc3fba8d008ee10e4d65b9485a9fca63431face3))

## [0.18.4](https://github.com/okou-ai/okou/compare/ios-v0.18.3...ios-v0.18.4) (2026-10-22)


### CI

* **ios:** refill shared caches automatically ([#42330](https://github.com/okou-ai/okou/issues/42330)) ([c6ddf76](https://github.com/okou-ai/okou/commit/c6ddf76e5afcd312e1a237dadeef3c353cff5fee))

## [0.18.3](https://github.com/okou-ai/okou/compare/ios-v0.18.2...ios-v0.18.3) (2026-10-22)


### Bug Fixes

* **ios:** fail promptly and isolate startup test http ([#42143](https://github.com/okou-ai/okou/issues/42143)) ([b70b5c3](https://github.com/okou-ai/okou/commit/b70b5c35e00ba9e516bb7a069907fd38dd259e6a))

## [0.18.2](https://github.com/okou-ai/okou/compare/ios-v0.18.1...ios-v0.18.2) (2026-10-22)


### Bug Fixes

* **ios:** let follow-up cards scroll to screen edges ([#42239](https://github.com/okou-ai/okou/issues/42239)) ([1a8432e](https://github.com/okou-ai/okou/commit/1a8432ea748fae22401cafedd30cd0c0dc8057dd))

## [0.18.1](https://github.com/okou-ai/okou/compare/ios-v0.18.0...ios-v0.18.1) (2026-10-22)


### Bug Fixes

* **ios:** preserve new chat navigation during stale refreshes ([#42249](https://github.com/okou-ai/okou/issues/42249)) ([f9bffde](https://github.com/okou-ai/okou/commit/f9bffde77ae98f9cf08a63aac943b1c621712d3d))

## [0.18.0](https://github.com/okou-ai/okou/compare/ios-v0.17.1...ios-v0.18.0) (2026-10-22)


### Features

* **ios:** add native chat actions menu ([#42002](https://github.com/okou-ai/okou/issues/42002)) ([ab20a1a](https://github.com/okou-ai/okou/commit/ab20a1a6f88fa71f1aa6bd05c6e9d9199fd3c714))
* **ios:** add native chat and agent mentions ([#42038](https://github.com/okou-ai/okou/issues/42038)) ([a3f9341](https://github.com/okou-ai/okou/commit/a3f93419202b07f2c96d44566b98c365d045aaaa))
* **ios:** add native workflow search and insertion ([#42035](https://github.com/okou-ai/okou/issues/42035)) ([97ac686](https://github.com/okou-ai/okou/commit/97ac68666f3b87831c15e1a6dad78e51f87d1fea))
* **ios:** preview generated results and share authorized files ([#42001](https://github.com/okou-ai/okou/issues/42001)) ([6804acb](https://github.com/okou-ai/okou/commit/6804acbd74b680dbb8f39879c283226262c95584))


### Bug Fixes

* **ios:** finish connector account reader retirement ([#42061](https://github.com/okou-ai/okou/issues/42061)) ([58b3610](https://github.com/okou-ai/okou/commit/58b361038c010829daed7946ddc601842127741f))
* **ios:** finish workspace restoration before leaving startup ([#41994](https://github.com/okou-ai/okou/issues/41994)) ([e6bd0be](https://github.com/okou-ai/okou/commit/e6bd0be67b22a6263e09dc3097a42e3b45778056))
* **ios:** prepare caches with the system bash ([#42123](https://github.com/okou-ai/okou/issues/42123)) ([008aa4f](https://github.com/okou-ai/okou/commit/008aa4f296a279ebb0f1e7243c7437b24791977b))


### CI

* **ios:** upgrade xcode 27.1 and share native build caches ([#42069](https://github.com/okou-ai/okou/issues/42069)) ([87ef43d](https://github.com/okou-ai/okou/commit/87ef43d58247fbd09b5d9ebd1c9a0f1c1d7fff45))

## [0.17.1](https://github.com/okou-ai/okou/compare/ios-v0.17.0...ios-v0.17.1) (2026-10-21)


### Bug Fixes

* **ios:** right-align model and fast mode change labels ([#41973](https://github.com/okou-ai/okou/issues/41973)) ([3d35a3f](https://github.com/okou-ai/okou/commit/3d35a3fbf92be40da04f61f139b513faa38dff16))

## [0.17.0](https://github.com/okou-ai/okou/compare/ios-v0.16.0...ios-v0.17.0) (2026-10-21)


### Features

* **ios:** move chat list actions into the recent menu ([#41975](https://github.com/okou-ai/okou/issues/41975)) ([42acd54](https://github.com/okou-ai/okou/commit/42acd549abb1badc67a40b9c10798c7a01fd8f00))


### Bug Fixes

* **ios:** remove simplified chinese localization ([#41996](https://github.com/okou-ai/okou/issues/41996)) ([7354b16](https://github.com/okou-ai/okou/commit/7354b16deac91ae677fa1edbfb82d16c5c6e5504))

## [0.16.0](https://github.com/okou-ai/okou/compare/ios-v0.15.0...ios-v0.16.0) (2026-10-20)


### Features

* **ios:** add native chat connector authorization cards ([#41798](https://github.com/okou-ai/okou/issues/41798)) ([faeb0f9](https://github.com/okou-ai/okou/commit/faeb0f9992cf8d9750780a89538ea0d0aebc02c3))
* **ios:** add native chat connector permission cards ([#41815](https://github.com/okou-ai/okou/issues/41815)) ([ec4c254](https://github.com/okou-ai/okou/commit/ec4c2541550380dbf2fbfad690352f020b35b6b8))
* **ios:** add native chat failure recovery ([#41835](https://github.com/okou-ai/okou/issues/41835)) ([14202e2](https://github.com/okou-ai/okou/commit/14202e2fbac3612ac2705abbe94b5699c0d37ad2))


### Bug Fixes

* **ios:** align optimistic chat pin interactions with pwa ([#41879](https://github.com/okou-ai/okou/issues/41879)) ([37a8415](https://github.com/okou-ai/okou/commit/37a8415d88fe906316c678243cf5e057881eef80))
* **ios:** blend chat headers with native scroll edges ([#41901](https://github.com/okou-ai/okou/issues/41901)) ([a9752b3](https://github.com/okou-ai/okou/commit/a9752b39593bc4887f1ddbf65f3f99815bf40728))
* **ios:** dismiss the keyboard when sending chat messages ([#41885](https://github.com/okou-ai/okou/issues/41885)) ([45387a2](https://github.com/okou-ai/okou/commit/45387a2507fad5b8e0e06162ba34045a40f67fdc))
* **ios:** keep model settings visible beside send ([#41894](https://github.com/okou-ai/okou/issues/41894)) ([79e882a](https://github.com/okou-ai/okou/commit/79e882a83882832794d8b4e9745b1876c8478257))
* **ios:** suspend transcript scrolling during sidebar gestures ([#41888](https://github.com/okou-ai/okou/issues/41888)) ([e284c6a](https://github.com/okou-ai/okou/commit/e284c6ae6f6eb4447d89510e1729e2cf00efdfe2))

## [0.15.0](https://github.com/okou-ai/okou/compare/ios-v0.14.0...ios-v0.15.0) (2026-10-20)


### Features

* **ios:** quote assistant passages in chat drafts ([#41853](https://github.com/okou-ai/okou/issues/41853)) ([06785aa](https://github.com/okou-ai/okou/commit/06785aadea213019f4e9ecdc26c5bc1483249507))
* **ios:** show settled credit usage for chat runs ([#41840](https://github.com/okou-ai/okou/issues/41840)) ([6931d82](https://github.com/okou-ai/okou/commit/6931d82185f10dc94b25acb56fa0d1d13c4086be))


### Bug Fixes

* **ios:** keep chat titles readable over scrolling history ([#41844](https://github.com/okou-ai/okou/issues/41844)) ([c41783d](https://github.com/okou-ai/okou/commit/c41783d5602554fca036f534ac84f09cdfcdce37))
* **ios:** open message source chats in the app ([#41871](https://github.com/okou-ai/okou/issues/41871)) ([4c67ec9](https://github.com/okou-ai/okou/commit/4c67ec998e787dcd4b9e9ca17ace8aed6e089134))
* **ios:** remove the redundant web conversation link ([#41877](https://github.com/okou-ai/okou/issues/41877)) ([8a4b623](https://github.com/okou-ai/okou/commit/8a4b623400075ad6820632f0dc3d1ab50b740228))

## [0.14.0](https://github.com/okou-ai/okou/compare/ios-v0.13.0...ios-v0.14.0) (2026-10-20)


### Features

* **ios:** add native message text selection ([#41848](https://github.com/okou-ai/okou/issues/41848)) ([a77dd33](https://github.com/okou-ai/okou/commit/a77dd33a57f584d60ed24610fa588ce4a5240275))
* **ios:** add native recommended follow-up suggestions ([#41852](https://github.com/okou-ai/okou/issues/41852)) ([e46045a](https://github.com/okou-ai/okou/commit/e46045a1ec7a30435dc9890774c13b389e8b4b64))

## [0.13.0](https://github.com/okou-ai/okou/compare/ios-v0.12.1...ios-v0.13.0) (2026-10-20)


### Features

* **ios:** render structured user messages ([#41810](https://github.com/okou-ai/okou/issues/41810)) ([8ec30fd](https://github.com/okou-ai/okou/commit/8ec30fd1b5c5b197c824dc353a68744d77c657a4))

## [0.12.1](https://github.com/okou-ai/okou/compare/ios-v0.12.0...ios-v0.12.1) (2026-10-20)


### Bug Fixes

* **ios:** prevent work history toggle scroll flicker ([#41781](https://github.com/okou-ai/okou/issues/41781)) ([9b1180b](https://github.com/okou-ai/okou/commit/9b1180bc0e510b1553a2711c7c310f9b6d5182c9))

## [0.12.0](https://github.com/okou-ai/okou/compare/ios-v0.11.0...ios-v0.12.0) (2026-10-20)


### Features

* **ios:** add workspace chat search and unread controls ([#41660](https://github.com/okou-ai/okou/issues/41660)) ([d709362](https://github.com/okou-ai/okou/commit/d7093621fb92b80f5598635a1f0953157fc2d1f5))

## [0.11.0](https://github.com/okou-ai/okou/compare/ios-v0.10.0...ios-v0.11.0) (2026-10-20)


### Features

* **ios:** paste images into chat attachments ([#41652](https://github.com/okou-ai/okou/issues/41652)) ([1a74785](https://github.com/okou-ai/okou/commit/1a74785397fb00f47ba73f39674f00a93b78a363))


### Refactoring

* **ios:** remove dedicated feature switches ([#41675](https://github.com/okou-ai/okou/issues/41675)) ([261b88c](https://github.com/okou-ai/okou/commit/261b88cfcbd8edc9073b6ae64863b5d56e7baaa9))

## [0.10.0](https://github.com/okou-ai/okou/compare/ios-v0.9.1...ios-v0.10.0) (2026-10-20)


### Features

* **ios:** align chat model selection and personal subscriptions ([#41668](https://github.com/okou-ai/okou/issues/41668)) ([3c7a3cb](https://github.com/okou-ai/okou/commit/3c7a3cbda46f217ebedf178a6ea2083a24f08291))
* **ios:** show live chat activity summaries ([#41639](https://github.com/okou-ai/okou/issues/41639)) ([3c2ee1b](https://github.com/okou-ai/okou/commit/3c2ee1b3137f64db78c4498270eae0b6c92fa1b3))
* **ios:** support native chat attachments ([#41516](https://github.com/okou-ai/okou/issues/41516)) ([ae89baa](https://github.com/okou-ai/okou/commit/ae89baa9f4034b924e552cc86dce39509ddaec40))


### Bug Fixes

* **ios:** align chat pinning and native scrolling controls ([#41547](https://github.com/okou-ai/okou/issues/41547)) ([2ba436e](https://github.com/okou-ai/okou/commit/2ba436e9d322eda2c0b19cb2d863c95f403e4bfb))
* **ios:** persist and synchronize composer drafts ([#41661](https://github.com/okou-ai/okou/issues/41661)) ([74e18af](https://github.com/okou-ai/okou/commit/74e18aff4c26262dbdef56314c2e98f483ae5d45))
* **ios:** preview chat attachments natively ([#41640](https://github.com/okou-ai/okou/issues/41640)) ([83ac1df](https://github.com/okou-ai/okou/commit/83ac1df4790b3f69373dad9b0adadacf36c47850))

## [0.9.1](https://github.com/okou-ai/okou/compare/ios-v0.9.0...ios-v0.9.1) (2026-10-19)


### Bug Fixes

* **ios:** align sign-in design with pwa ([#41501](https://github.com/okou-ai/okou/issues/41501)) ([24931e4](https://github.com/okou-ai/okou/commit/24931e46160514a1d6b10d4276aab232a5ecf73e))
* **ios:** align startup animation with pwa ([#41449](https://github.com/okou-ai/okou/issues/41449)) ([5e0ffbe](https://github.com/okou-ai/okou/commit/5e0ffbe2d57a07ff1f1792abd887b0aaf71bfc96))

## [0.9.0](https://github.com/okou-ai/okou/compare/ios-v0.8.2...ios-v0.9.0) (2026-10-19)


### Features

* **api:** pin official workflows to auto and configure thread visibility ([#41404](https://github.com/okou-ai/okou/issues/41404)) ([a6fb382](https://github.com/okou-ai/okou/commit/a6fb382f4dc9f56f62813a5a1ff7378faffa859f))
* **ios:** align chat transcript presentation with pwa ([#41354](https://github.com/okou-ai/okou/issues/41354)) ([371cb2b](https://github.com/okou-ai/okou/commit/371cb2bfea8e4cb1b5c491ec5b3ba21bf8de9fd4))

## [0.8.2](https://github.com/okou-ai/okou/compare/ios-v0.8.1...ios-v0.8.2) (2026-10-13)


### Refactoring

* **ci:** give policy validators explicit ownership and entry points ([#39589](https://github.com/okou-ai/okou/issues/39589)) ([9e8bc47](https://github.com/okou-ai/okou/commit/9e8bc4744e052af1243e388fd1822c7a6071a5c1))

## [0.8.1](https://github.com/okou-ai/okou/compare/ios-v0.8.0...ios-v0.8.1) (2026-10-10)


### Bug Fixes

* replace okou branding with final rudy logo assets ([#38732](https://github.com/okou-ai/okou/issues/38732)) ([0207873](https://github.com/okou-ai/okou/commit/020787385355dd03548bda3ea621bf414f159cf5))

## [0.8.0](https://github.com/okou-ai/okou/compare/ios-v0.7.4...ios-v0.8.0) (2026-10-10)


### Features

* **ios:** advertise client type and version headers on api requests ([#38607](https://github.com/okou-ai/okou/issues/38607)) ([a4cffaf](https://github.com/okou-ai/okou/commit/a4cffafefcdadb739be0050846605a6ee24d012b)), closes [#38585](https://github.com/okou-ai/okou/issues/38585)

## [0.7.4](https://github.com/okou-ai/okou/compare/ios-v0.7.3...ios-v0.7.4) (2026-10-09)


### Refactoring

* **api:** remove unreachable legacy desktop manifest reader ([#38441](https://github.com/okou-ai/okou/issues/38441)) ([b6ce3d8](https://github.com/okou-ai/okou/commit/b6ce3d830f65c026632f5058e514e5653ce90763))

## [0.7.3](https://github.com/okou-ai/okou/compare/ios-v0.7.2...ios-v0.7.3) (2026-10-09)


### Refactoring

* **ios:** centralize conversation scroll intent ([#38385](https://github.com/okou-ai/okou/issues/38385)) ([34f6c4c](https://github.com/okou-ai/okou/commit/34f6c4c0e63b72d0f310ba223a0a8c4711bd60f4))
* **ios:** isolate chat data in a local swift package ([#38409](https://github.com/okou-ai/okou/issues/38409)) ([f66592e](https://github.com/okou-ai/okou/commit/f66592e7aecdb983341d5b8ce9ec25c064dcdb69))

## [0.7.2](https://github.com/okou-ai/okou/compare/ios-v0.7.1...ios-v0.7.2) (2026-10-09)


### Bug Fixes

* **ios:** share static artifact storage across release environments ([#38353](https://github.com/okou-ai/okou/issues/38353)) ([608ed35](https://github.com/okou-ai/okou/commit/608ed35b352eb75c233c01c00dd8a211434bc1a1))


### Refactoring

* **ios:** extract chat domain into a local swift package ([#38362](https://github.com/okou-ai/okou/issues/38362)) ([9b3fc18](https://github.com/okou-ai/okou/commit/9b3fc18cfb00e31ee8176981f70712d4c34aedc8))

## [0.7.1](https://github.com/okou-ai/okou/compare/ios-v0.7.0...ios-v0.7.1) (2026-10-09)


### CI

* **ios:** promote verified immutable archives to testflight ([#38232](https://github.com/okou-ai/okou/issues/38232)) ([e7107ba](https://github.com/okou-ai/okou/commit/e7107ba0aba194ef052ee6a087eeb752959ba01e))

## [0.7.0](https://github.com/okou-ai/okou/compare/ios-v0.6.8...ios-v0.7.0) (2026-10-09)


### Features

* prepare model identity compatibility without switching writes ([#38092](https://github.com/okou-ai/okou/issues/38092)) ([21177df](https://github.com/okou-ai/okou/commit/21177dfd37bc19114098a628a094adb67fb60db0))

## [0.6.8](https://github.com/okou-ai/okou/compare/ios-v0.6.7...ios-v0.6.8) (2026-10-08)


### CI

* skip native builds on release-please pull requests ([#38180](https://github.com/okou-ai/okou/issues/38180)) ([c48c06d](https://github.com/okou-ai/okou/commit/c48c06d5d74c6122dfa094b946f6c8516ad843c7))

## [0.6.7](https://github.com/okou-ai/okou/compare/ios-v0.6.6...ios-v0.6.7) (2026-10-08)


### Bug Fixes

* **ios:** stabilize conversation row heights while scrolling ([#38077](https://github.com/okou-ai/okou/issues/38077)) ([ca6ff65](https://github.com/okou-ai/okou/commit/ca6ff65fb0f20601c1495c3f88a1da3c05410374))

## [0.6.6](https://github.com/okou-ai/okou/compare/ios-v0.6.5...ios-v0.6.6) (2026-10-08)


### Bug Fixes

* **ios:** use native button styles for chat controls ([#37999](https://github.com/okou-ai/okou/issues/37999)) ([76c3939](https://github.com/okou-ai/okou/commit/76c39390b0d332de51404e2473e43fb1e52a3d5d))


### Performance Improvements

* **ios:** progressively render conversation history ([#37954](https://github.com/okou-ai/okou/issues/37954)) ([2fe38a9](https://github.com/okou-ai/okou/commit/2fe38a969ceb2824c400ffc5a3e2547071c38750))

## [0.6.5](https://github.com/okou-ai/okou/compare/ios-v0.6.4...ios-v0.6.5) (2026-10-08)


### Refactoring

* **ios:** extract thread model selection into a pure function ([#37919](https://github.com/okou-ai/okou/issues/37919)) ([9b92382](https://github.com/okou-ai/okou/commit/9b92382260fa4f0fc48a6e91c09e9d313fffd90e))

## [0.6.4](https://github.com/okou-ai/okou/compare/ios-v0.6.3...ios-v0.6.4) (2026-10-07)


### Refactoring

* represent auto model selection as null ([#37901](https://github.com/okou-ai/okou/issues/37901)) ([d0e0b71](https://github.com/okou-ai/okou/commit/d0e0b7191fe168e8935e1abf3df1fa1806efea2a))

## [0.6.3](https://github.com/okou-ai/okou/compare/ios-v0.6.2...ios-v0.6.3) (2026-10-07)


### Refactoring

* remove custom provider and gateway traces ([#37890](https://github.com/okou-ai/okou/issues/37890)) ([f59490d](https://github.com/okou-ai/okou/commit/f59490d298d2c0b3c3b903d005846e13524bc59e))
* retire cooldown, ultrafast, us routing and model provider leftovers ([#37884](https://github.com/okou-ai/okou/issues/37884)) ([a9c3270](https://github.com/okou-ai/okou/commit/a9c3270099034c0f7ee73f6c730b07efa7d1d733))

## [0.6.2](https://github.com/okou-ai/okou/compare/ios-v0.6.1...ios-v0.6.2) (2026-10-07)


### Bug Fixes

* **ios:** restore sidebar gestures and stabilize chat rendering ([#37877](https://github.com/okou-ai/okou/issues/37877)) ([232e9c8](https://github.com/okou-ai/okou/commit/232e9c829a9fdc63f36042999f6fc405676c8dab))


### Refactoring

* remove remaining model provider residue ([#37870](https://github.com/okou-ai/okou/issues/37870)) ([a93133b](https://github.com/okou-ai/okou/commit/a93133b0493858a39924a1206ff5a5677e43cad6))

## [0.6.1](https://github.com/okou-ai/okou/compare/ios-v0.6.0...ios-v0.6.1) (2026-10-06)


### Refactoring

* retire organization custom model configuration ([#37746](https://github.com/okou-ai/okou/issues/37746)) ([014fe18](https://github.com/okou-ai/okou/commit/014fe1867c6d1830fd35b03c3d77491da5aaa36a))

## [0.6.0](https://github.com/okou-ai/okou/compare/ios-v0.5.0...ios-v0.6.0) (2026-10-03)


### Features

* **ios:** persist and replay chat threads from server events ([#37658](https://github.com/okou-ai/okou/issues/37658)) ([415824a](https://github.com/okou-ai/okou/commit/415824ab86f7f8842db67d9fd26f67652ff6325b))

## [0.5.0](https://github.com/okou-ai/okou/compare/ios-v0.4.1...ios-v0.5.0) (2026-09-30)


### Features

* make the database model catalog the model authority ([#37416](https://github.com/okou-ai/okou/issues/37416)) ([7a8cf4d](https://github.com/okou-ai/okou/commit/7a8cf4d005dea492e0375b91ac46bcf3201d902d))

## [0.4.1](https://github.com/okou-ai/okou/compare/ios-v0.4.0...ios-v0.4.1) (2026-09-30)


### Refactoring

* **chat:** complete chat event v8 transition cleanup ([#37411](https://github.com/okou-ai/okou/issues/37411)) ([cd4aac5](https://github.com/okou-ai/okou/commit/cd4aac5fa635dd7f71eb82756529c5643c552cc9))

## [0.4.0](https://github.com/okou-ai/okou/compare/ios-v0.3.1...ios-v0.4.0) (2026-09-28)


### Features

* **api:** enqueue once and pick in the background for every chat input ([#37116](https://github.com/okou-ai/okou/issues/37116)) ([a4aaee6](https://github.com/okou-ai/okou/commit/a4aaee679a34922e1069146d265190e43a627b31))

## [0.3.1](https://github.com/okou-ai/okou/compare/ios-v0.3.0...ios-v0.3.1) (2026-09-26)


### Bug Fixes

* **ios:** load remote chat snapshots and round sidebar shadow ([#36994](https://github.com/okou-ai/okou/issues/36994)) ([8a1af9b](https://github.com/okou-ai/okou/commit/8a1af9b1a3bbec1f8bea5ad5b903b9dd2d5a552e))

## [0.3.0](https://github.com/okou-ai/okou/compare/ios-v0.2.1...ios-v0.3.0) (2026-09-25)


### Features

* **ios:** add native chat sidebar and composer ([#36930](https://github.com/okou-ai/okou/issues/36930)) ([4e7b024](https://github.com/okou-ai/okou/commit/4e7b024bc3cef22aa8b4bb8e10eefa90ce1c59bd))

## [0.2.1](https://github.com/okou-ai/okou/compare/ios-v0.2.0...ios-v0.2.1) (2026-09-25)


### Bug Fixes

* **ios:** scope distribution profile to app target ([#36825](https://github.com/okou-ai/okou/issues/36825)) ([9f555df](https://github.com/okou-ai/okou/commit/9f555df0c099a6be762a735e36552c630ca6888f))

## [0.2.0](https://github.com/okou-ai/okou/compare/ios-v0.1.0...ios-v0.2.0) (2026-09-24)


### Features

* store chat thread archive state instead of title emoji ([#36480](https://github.com/okou-ai/okou/issues/36480)) ([f5a0de6](https://github.com/okou-ai/okou/commit/f5a0de65c0621ca58c35edd65fc257417becdaa3))


### CI

* **ios:** publish internal testflight builds through release-please ([#36638](https://github.com/okou-ai/okou/issues/36638)) ([b898db6](https://github.com/okou-ai/okou/commit/b898db69fd2e1c9a13b79171bf03cab656995caf))
