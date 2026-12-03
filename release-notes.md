:robot: I have created a release *beep* *boop*
---


<details><summary>android: 0.84.0</summary>

## [0.84.0](https://github.com/okou-ai/okou/compare/android-v0.83.4...android-v0.84.0) (2026-12-03)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **android:** add a reasoning effort slider across model pickers ([#52087](https://github.com/okou-ai/okou/issues/52087)) ([be24d64](https://github.com/okou-ai/okou/commit/be24d6490411d92d359681e42624cd69f46d1019))
* **android:** add the native for you feed ([#52037](https://github.com/okou-ai/okou/issues/52037)) ([80cc2c1](https://github.com/okou-ai/okou/commit/80cc2c11010e4159f42c88d6d7d79c49fad260f1))
* **android:** add weekly and monthly workflow schedules ([#51993](https://github.com/okou-ai/okou/issues/51993)) ([9263bad](https://github.com/okou-ai/okou/commit/9263badf903caebaaba3a483e291bda3e7654338))
* **android:** archive, restore and reorder projects in the chat list ([#52140](https://github.com/okou-ai/okou/issues/52140)) ([212df6a](https://github.com/okou-ai/okou/commit/212df6a1cce8be6f493bc7b5b61b16cba4bb9c6a))
* **android:** choose a project when sending a new chat ([#52539](https://github.com/okou-ai/okou/issues/52539)) ([32fe191](https://github.com/okou-ai/okou/commit/32fe191060efb8c0e3e5c73e5667b8ec54f74ac1))
* **android:** show trigger origins in conversation messages ([#52064](https://github.com/okou-ai/okou/issues/52064)) ([e5b40c8](https://github.com/okou-ai/okou/commit/e5b40c8657dd2b080b96cd370df1104a2e0eba87))
* **android:** support all calendar workflow events ([#52281](https://github.com/okou-ai/okou/issues/52281)) ([b29b777](https://github.com/okou-ai/okou/commit/b29b777b4e36288b4fc63151e180595a67145e80))
* **android:** swipe between for you cards ([#52424](https://github.com/okou-ai/okou/issues/52424)) ([25ac03a](https://github.com/okou-ai/okou/commit/25ac03a83665cccba500a900757a986769dcef81))
* **api:** atomically accept a new chat's project and first input ([#52269](https://github.com/okou-ai/okou/issues/52269)) ([9892acf](https://github.com/okou-ai/okou/commit/9892acf6bfef36273f55f48ea3b71606a2d894d3))
* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **android:** align active unread and bulk read with web ([#53111](https://github.com/okou-ai/okou/issues/53111)) ([5b93f41](https://github.com/okou-ai/okou/commit/5b93f417d951dd0ecf3e8badd656938edf14902f))
* **android:** align artifact preview continuation with design ([#52020](https://github.com/okou-ai/okou/issues/52020)) ([be2ca90](https://github.com/okou-ai/okou/commit/be2ca9070781159e9cd97c7c4fad8ec2b524cd3b))
* **android:** align cold-start settings read failures ([#52730](https://github.com/okou-ai/okou/issues/52730)) ([e9767d9](https://github.com/okou-ai/okou/commit/e9767d9b89cb8a1b077d02220d07858323432fd9))
* **android:** align connector service account buttons ([#52019](https://github.com/okou-ai/okou/issues/52019)) ([bd29070](https://github.com/okou-ai/okou/commit/bd290702ea7d17a3ab274cf149a7e11911e622e5))
* **android:** align conversation reading-edge navigation and feedback ([#52525](https://github.com/okou-ai/okou/issues/52525)) ([4d33ec4](https://github.com/okou-ai/okou/commit/4d33ec47d73a5e865f44e8868b14566c1386c513))
* **android:** align for you feedback row surfaces ([#52364](https://github.com/okou-ai/okou/issues/52364)) ([e90001b](https://github.com/okou-ai/okou/commit/e90001bec1e4c39b0286a6747e2a9c4dc01de418))
* **android:** align for you first-read retry ([#52723](https://github.com/okou-ai/okou/issues/52723)) ([4f57a89](https://github.com/okou-ai/okou/commit/4f57a899fadb36daf0522701f5a6538f90cc69ce))
* **android:** align settings choice keyboard focus ([#52276](https://github.com/okou-ai/okou/issues/52276)) ([32d9828](https://github.com/okou-ai/okou/commit/32d98283710a52a721bfcd11152c9749b11b76bf))
* **android:** align settings row keyboard focus with design ([#52218](https://github.com/okou-ai/okou/issues/52218)) ([ca74498](https://github.com/okou-ai/okou/commit/ca74498167931d3162e6436c9435540d502c6841))
* **android:** align the device authorization waiting state ([#52062](https://github.com/okou-ai/okou/issues/52062)) ([79b993f](https://github.com/okou-ai/okou/commit/79b993f3ad232fb4dc889c02f7e95a103830a0ce))
* **android:** align the for you inbox row and unread badge ([#52724](https://github.com/okou-ai/okou/issues/52724)) ([3bf8a19](https://github.com/okou-ai/okou/commit/3bf8a1935e7d3fff9344217f74291afe7c622ea0))
* **android:** align workspace entry progress color with design ([#52221](https://github.com/okou-ai/okou/issues/52221)) ([95631f2](https://github.com/okou-ai/okou/commit/95631f2bbb04f2b7dad22e1591ab3d79100bef7b))
* **android:** align workspace success feedback with v523 ([#52888](https://github.com/okou-ai/okou/issues/52888)) ([a1ca481](https://github.com/okou-ai/okou/commit/a1ca481f8d6259df844e5f96337d4df5ac9afdf0))
* **android:** anchor for you skeletons to the feed read ([#52227](https://github.com/okou-ai/okou/issues/52227)) ([41ceedb](https://github.com/okou-ai/okou/commit/41ceedbd587ed2a9abe651fe39b0c7dc0032d973))
* **android:** anchor workspace search feedback to active reads ([#52045](https://github.com/okou-ai/okou/issues/52045)) ([ddf42cf](https://github.com/okou-ai/okou/commit/ddf42cf5c11dc6783844e5ad32cdf02c3aa6963f))
* **android:** bound automatic reads to displayed terminal events ([#52857](https://github.com/okou-ai/okou/issues/52857)) ([ca12c3e](https://github.com/okou-ai/okou/commit/ca12c3edcefc59a83e6446b229bbcb2643967032))
* **android:** classify settings write conflicts by endpoint evidence ([#52100](https://github.com/okou-ai/okou/issues/52100)) ([7dbdf0c](https://github.com/okou-ai/okou/commit/7dbdf0c903690a30970b9932ee69cb62172c4401))
* **android:** distinguish paused automation actions in for you ([#52519](https://github.com/okou-ai/okou/issues/52519)) ([0d7d6a9](https://github.com/okou-ai/okou/commit/0d7d6a9441bc1cf3bdfa3871ee3451ad0b50bfcc))
* **android:** ease chat row swipes into the reveal limit ([#53129](https://github.com/okou-ai/okou/issues/53129)) ([ced2bee](https://github.com/okou-ai/okou/commit/ced2bee4506b31fe33b43209a762a77bd24a4084))
* **android:** fit tool directory labels at large text sizes ([#52068](https://github.com/okou-ai/okou/issues/52068)) ([8374725](https://github.com/okou-ai/okou/commit/837472514e8c707cfd7e92abcdca9aff4f3ebe58))
* **android:** group connector browser authorization actions in the footer ([#52101](https://github.com/okou-ai/okou/issues/52101)) ([3074656](https://github.com/okou-ai/okou/commit/30746566b29865944206021d1e4f4b400cb4cd10))
* **android:** keep automation conditions visible during connector recovery ([#52225](https://github.com/okou-ai/okou/issues/52225)) ([ed20cce](https://github.com/okou-ai/okou/commit/ed20cce1a2adbf8aea3b394d44a01db94c956d6a))
* **android:** keep chat refresh feedback tied to the read start ([#52009](https://github.com/okou-ai/okou/issues/52009)) ([5c4ae71](https://github.com/okou-ai/okou/commit/5c4ae714775e12661dcd8075af7e3f3e882d0e00))
* **android:** keep connector authorization feedback beside its actions ([#52597](https://github.com/okou-ai/okou/issues/52597)) ([f52d872](https://github.com/okou-ai/okou/commit/f52d872d7b369fc629c88964c3821fc5304943ed))
* **android:** keep connector disconnect feedback in its confirmation ([#52726](https://github.com/okou-ai/okou/issues/52726)) ([7e29ac1](https://github.com/okou-ai/okou/commit/7e29ac12646423c350029c3c6d8b83e4d6031ffc))
* **android:** keep device authorization stable during verification ([#52521](https://github.com/okou-ai/okou/issues/52521)) ([ef20797](https://github.com/okou-ai/okou/commit/ef20797f336cf5b36032fd4f45acd852366206f0))
* **android:** keep direct connector authorization in place ([#52279](https://github.com/okou-ai/okou/issues/52279)) ([3b08dd2](https://github.com/okou-ai/okou/commit/3b08dd20baa62e8ffb102d43fb6bb643dd75a839))
* **android:** keep new chat editable during workspace startup ([#52112](https://github.com/okou-ai/okou/issues/52112)) ([5fa16d9](https://github.com/okou-ai/okou/commit/5fa16d94caab4ffb3244cc5909dcde675053c9fa))
* **android:** keep one send indicator through automatic confirmation ([#53032](https://github.com/okou-ai/okou/issues/53032)) ([68f6ad8](https://github.com/okou-ai/okou/commit/68f6ad82b4ba7889dbf4c686812fa0f51088ff11))
* **android:** keep restored artifact previews stable during startup ([#52529](https://github.com/okou-ai/okou/issues/52529)) ([6921719](https://github.com/okou-ai/okou/commit/6921719ef91c865d34a0b4fcb1c3d4edefa0e814))
* **android:** keep save confirmations on their originating preview ([#52904](https://github.com/okou-ai/okou/issues/52904)) ([885ea1f](https://github.com/okou-ai/okou/commit/885ea1fd25a2619b27af469b391d2b9dad0032e3))
* **android:** keep skeletons visible through first-content handoffs ([#52600](https://github.com/okou-ai/okou/issues/52600)) ([3d18ab6](https://github.com/okou-ai/okou/commit/3d18ab62c1fd85f07875b89275ecf8fc100ed7a0))
* **android:** keep workflow detail tabs readable at large text sizes ([#52104](https://github.com/okou-ai/okou/issues/52104)) ([42b33f5](https://github.com/okou-ai/okou/commit/42b33f50b79a522e75a04cbce2ef1f4662033245))
* **android:** keep workspace switch feedback and focus visible ([#52025](https://github.com/okou-ai/okou/issues/52025)) ([d2dab03](https://github.com/okou-ai/okou/commit/d2dab03e7f4c0c1855d56e95266ba7fccb6a888c))
* **android:** limit optimistic chat list success feedback to undo ([#52604](https://github.com/okou-ai/okou/issues/52604)) ([fefb214](https://github.com/okou-ai/okou/commit/fefb21419a32dda19c00466fe10fb8e7717cd07a))
* **android:** open cached chats during workspace startup ([#52163](https://github.com/okou-ai/okou/issues/52163)) ([b332cd7](https://github.com/okou-ai/okou/commit/b332cd717b1403b8af86881b2b6fcb3dbeccdab0))
* **android:** open workspace destinations during cold startup ([#52361](https://github.com/okou-ai/okou/issues/52361)) ([26bea2f](https://github.com/okou-ai/okou/commit/26bea2fda8c17fc05b8cb2e9a943f6befcc71377))
* **android:** optimistically mark displayed conversations read ([#52226](https://github.com/okou-ai/okou/issues/52226)) ([7192ba2](https://github.com/okou-ai/okou/commit/7192ba291d274a33b2cc999cf3ee0efc4696cdf3))
* **android:** preserve for you action retry across refresh feedback ([#52890](https://github.com/okou-ai/okou/issues/52890)) ([a9fccfc](https://github.com/okou-ai/okou/commit/a9fccfc6d8e8e0ed0893251b04ac9542aff016c6))
* **android:** preserve image loading layout across artifact startup ([#52727](https://github.com/okou-ai/okou/issues/52727)) ([596c05e](https://github.com/okou-ai/okou/commit/596c05e897179a9a096b5a9b52b36002108ecdc0))
* **android:** preserve model picker focus across window changes ([#52065](https://github.com/okou-ai/okou/issues/52065)) ([508689d](https://github.com/okou-ai/okou/commit/508689d07bd7089de68dd70398c5f4d26363f7f2))
* **android:** preserve unconfirmed project first sends ([#52869](https://github.com/okou-ai/okou/issues/52869)) ([55f6ff4](https://github.com/okou-ai/okou/commit/55f6ff4eb39e3bcbe62333f2bb66eaf7bfd5d71d))
* **android:** remove for you first-read retry button ([#52753](https://github.com/okou-ai/okou/issues/52753)) ([32ff561](https://github.com/okou-ai/okou/commit/32ff56101cb7973caae77b146cc404b98df3e665))
* **android:** restart workspace search feedback for a new scope ([#52071](https://github.com/okou-ai/okou/issues/52071)) ([8ed3299](https://github.com/okou-ai/okou/commit/8ed32992305f47ccab73c0a0ce3f48acf38e5b33))
* **android:** restore artifact preview focus after external navigation ([#52069](https://github.com/okou-ai/okou/issues/52069)) ([b10cda8](https://github.com/okou-ai/okou/commit/b10cda818d97cd5b440e933463e99973ce9b79a3))
* **android:** restore credit expiry acknowledgement after failure ([#52908](https://github.com/okou-ai/okou/issues/52908)) ([1518bde](https://github.com/okou-ai/okou/commit/1518bde2527907e2669d1f826e5a681fe7c9198c))
* **android:** restore focus when the image model picker becomes unavailable ([#52825](https://github.com/okou-ai/okou/issues/52825)) ([cfb99d5](https://github.com/okou-ai/okou/commit/cfb99d54adc1b4af2edc13e535b1e765006414cd))
* **android:** restore the opening artifact catalog on preview close ([#52224](https://github.com/okou-ai/okou/issues/52224)) ([fa7b950](https://github.com/okou-ai/okou/commit/fa7b950e92a689e8d2e43825db8bc36a451646d6))
* **android:** restore website focus after browser access loss ([#52282](https://github.com/okou-ai/okou/issues/52282)) ([22a0190](https://github.com/okou-ai/okou/commit/22a0190c2e3cf4792ea38f06cdc847f6f052eb29))
* **android:** retain search pagination feedback timing ([#52220](https://github.com/okou-ai/okou/issues/52220)) ([fa80033](https://github.com/okou-ai/okou/commit/fa800335f297f158031ceef9ee17741b0f604bae))
* **android:** retry rejected sends from the error icon ([#53054](https://github.com/okou-ai/okou/issues/53054)) ([e39b1f7](https://github.com/okou-ai/okou/commit/e39b1f7d72ffb29b27a5107dcd97e446bc2da686))
* **android:** return focus to email settings after account help ([#52516](https://github.com/okou-ai/okou/issues/52516)) ([f734f35](https://github.com/okou-ai/okou/commit/f734f35b154128d04c05a4677d7facd488ee083c))
* **android:** schedule update checks while a window is visible ([#52254](https://github.com/okou-ai/okou/issues/52254)) ([b011ff9](https://github.com/okou-ai/okou/commit/b011ff9ae58b295f99c6152c1031cf3a946dc169))
* **android:** scope artifact painters to image requests ([#52158](https://github.com/okou-ai/okou/issues/52158)) ([fec5d63](https://github.com/okou-ai/okou/commit/fec5d6378b028ab3746c50b41c5129b5a00c5695))
* **android:** scope the artifact pager to its preview visit ([#52159](https://github.com/okou-ai/okou/issues/52159)) ([65f6404](https://github.com/okou-ai/okou/commit/65f640426a95e7597a6d22eb14d77919b31373a2))
* **android:** share tool directory skeleton text geometry ([#52021](https://github.com/okou-ai/okou/issues/52021)) ([231dc04](https://github.com/okou-ai/okou/commit/231dc046c7f5a2efc788e22a6bb8e3f218846e5f))
* **android:** show all saved gmail workflow conditions ([#52532](https://github.com/okou-ai/okou/issues/52532)) ([2908501](https://github.com/okou-ai/okou/commit/2908501e130f02f85b09e241ba6604d302cc43a9))
* **android:** show connector verification progress on the action ([#52222](https://github.com/okou-ai/okou/issues/52222)) ([2b98938](https://github.com/okou-ai/okou/commit/2b98938026c0bdb77eccfdd2ba058dc842dc5c93))
* **android:** show covers for linked website previews ([#52357](https://github.com/okou-ai/okou/issues/52357)) ([696446a](https://github.com/okou-ai/okou/commit/696446ad5933184f3583c44fd29cad9c55aa309f))
* **android:** show first-send failures in the shared snackbar ([#53064](https://github.com/okou-ai/okou/issues/53064)) ([4c23d0f](https://github.com/okou-ai/okou/commit/4c23d0f01a87eef8895720deeff3e30dd3893ccb))
* **android:** show folder-add for pending Project destination ([#53067](https://github.com/okou-ai/okou/issues/53067)) ([3a6b18f](https://github.com/okou-ai/okou/commit/3a6b18ffee2ca4239f00d03aa04f6f1e0af48670))
* **android:** show for you success feedback only when needed ([#52878](https://github.com/okou-ai/okou/issues/52878)) ([5dad028](https://github.com/okou-ai/okou/commit/5dad0289dc5ece67be53d3e84b158eaf7da1a6fc))
* **android:** show for you when the inbox first becomes usable ([#52340](https://github.com/okou-ai/okou/issues/52340)) ([0f45e0a](https://github.com/okou-ai/okou/commit/0f45e0acc8045f2cc85dc81c97720a7e099e2f13))
* **android:** show saved github workflow conditions ([#52729](https://github.com/okou-ai/okou/issues/52729)) ([1075582](https://github.com/okou-ai/okou/commit/10755829063d7e9f7b160f2a2cf50eed49ac04a2))
* **android:** show the for you direction send destination ([#52208](https://github.com/okou-ai/okou/issues/52208)) ([be50feb](https://github.com/okou-ai/okou/commit/be50febcf5d942d1394f91435049649ea3810015))
* **android:** show the send destination for new project chats ([#52156](https://github.com/okou-ai/okou/issues/52156)) ([aa1cf9f](https://github.com/okou-ai/okou/commit/aa1cf9f3282ddb03a36af853cddc0bbb4c2b0875))
* **android:** show when paused automation actions are processing ([#52593](https://github.com/okou-ai/okou/issues/52593)) ([b00366e](https://github.com/okou-ai/okou/commit/b00366ef664cb3a0d87554f374e98b2721462ebe))
* **android:** space wrapped for you card actions ([#52596](https://github.com/okou-ai/okou/issues/52596)) ([c15eeec](https://github.com/okou-ai/okou/commit/c15eeec80eb7a69c560e4ac63c960cdd9d2c8889))
* **android:** stabilize app update settings and detail layouts ([#52284](https://github.com/okou-ai/okou/issues/52284)) ([a53c732](https://github.com/okou-ai/okou/commit/a53c732dac920d2045660610f5dfee61288c60a7))
* **android:** stabilize centered settings dialogs ([#52090](https://github.com/okou-ai/okou/issues/52090)) ([0827130](https://github.com/okou-ai/okou/commit/0827130c584c960f54394dfaf4be8776c3c4da49))
* **android:** stop search loading after failed workspace preparation ([#52537](https://github.com/okou-ai/okou/issues/52537)) ([1aeba4e](https://github.com/okou-ai/okou/commit/1aeba4ebd65712e99576396304554a915f219504))
* **android:** time remaining settings skeletons from active reads ([#51979](https://github.com/okou-ai/okou/issues/51979)) ([3aa8988](https://github.com/okou-ai/okou/commit/3aa89885d0dea0b7f6726b88a6e5c79702354bfe))
* **android:** unify first-content skeleton timing ([#52907](https://github.com/okou-ai/okou/issues/52907)) ([01f9d9a](https://github.com/okou-ai/okou/commit/01f9d9a1e6f3d100691e6197851918154b1d71fb))
* **android:** use input chips for send destinations ([#53070](https://github.com/okou-ai/okou/issues/53070)) ([6624fb4](https://github.com/okou-ai/okou/commit/6624fb4a1851f41d7134b75e55fa07efaa3d74ba))
* **api:** add bounded automatic chat read acknowledgments ([#52828](https://github.com/okou-ai/okou/issues/52828)) ([5598f8c](https://github.com/okou-ai/okou/commit/5598f8cfeca7056e4728f4588329a12350e78527))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))
* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))


### Documentation

* **android:** clarify accepted design trade-offs ([#53125](https://github.com/okou-ai/okou/issues/53125)) ([a3b2276](https://github.com/okou-ai/okou/commit/a3b22762c4842ac7c7e314fb32880c0c8af77a03))
* **android:** migrate the design specification into the repository ([#52915](https://github.com/okou-ai/okou/issues/52915)) ([693cc7d](https://github.com/okou-ai/okou/commit/693cc7dc101abca8a4b4826374a7c6a48f316c60))


### Refactoring

* **android:** align conversation resource rows with material 3 ([#52728](https://github.com/okou-ai/okou/issues/52728)) ([9407af0](https://github.com/okou-ai/okou/commit/9407af0d9fd6e294ac60f7748a3737dfe1055b4f))
* **android:** share restored preview loading timing ([#53138](https://github.com/okou-ai/okou/issues/53138)) ([d732311](https://github.com/okou-ai/okou/commit/d732311e49fc5be1411549149cb5a3a3a3e82787))
* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))


### Performance Improvements

* **android:** bound conversation find text retention ([#52263](https://github.com/okou-ai/okou/issues/52263)) ([f290b0d](https://github.com/okou-ai/okou/commit/f290b0df6f45833a154522f8191a218f36a91753))
* **android:** bound recent conversation timeline retention ([#52721](https://github.com/okou-ai/okou/issues/52721)) ([e14c019](https://github.com/okou-ai/okou/commit/e14c019c9bc39c5b3ccd3e645445a3af6ae4704e))
* **android:** narrow inbox observation to the for you unread count ([#52930](https://github.com/okou-ai/okou/issues/52930)) ([c37e52e](https://github.com/okou-ai/okou/commit/c37e52e5f1a004a166f5a4a533797bb4f584e83b))
* **android:** warm the chat cache during authentication startup ([#52318](https://github.com/okou-ai/okou/issues/52318)) ([ec81054](https://github.com/okou-ai/okou/commit/ec810549932a7d446b45026c42862e47aa277309))
</details>

<details><summary>api-contracts: 2.161.0</summary>

## [2.161.0](https://github.com/okou-ai/okou/compare/api-contracts-v2.160.0...api-contracts-v2.161.0) (2026-12-03)


### Features

* add account selection to the google drive picker ([#53103](https://github.com/okou-ai/okou/issues/53103)) ([413f7c1](https://github.com/okou-ai/okou/commit/413f7c17f3d0f287afd26b305085d3f34339524a))
* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))
* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **android:** add the native for you feed ([#52037](https://github.com/okou-ai/okou/issues/52037)) ([80cc2c1](https://github.com/okou-ai/okou/commit/80cc2c11010e4159f42c88d6d7d79c49fad260f1))
* **android:** archive, restore and reorder projects in the chat list ([#52140](https://github.com/okou-ai/okou/issues/52140)) ([212df6a](https://github.com/okou-ai/okou/commit/212df6a1cce8be6f493bc7b5b61b16cba4bb9c6a))
* **api:** atomically accept a new chat's project and first input ([#52269](https://github.com/okou-ai/okou/issues/52269)) ([9892acf](https://github.com/okou-ai/okou/commit/9892acf6bfef36273f55f48ea3b71606a2d894d3))
* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* **api:** include unread count in the feed summary ([#52006](https://github.com/okou-ai/okou/issues/52006)) ([7606923](https://github.com/okou-ai/okou/commit/76069233a7d397cbaabcaff653de7f2f158ac2d6))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))
* **billing:** redeem standalone member usage packs ([#53116](https://github.com/okou-ai/okou/issues/53116)) ([e60f4f7](https://github.com/okou-ai/okou/commit/e60f4f78bfb84d9cfa4e17593acec6401fa2a812))
* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))
* **ios:** unify approval sheets, add chat cards, and browse zip artifacts ([#52258](https://github.com/okou-ai/okou/issues/52258)) ([91a82ce](https://github.com/okou-ai/okou/commit/91a82ce86bf77d04f591bcfad83445cbb4bf27f8))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))
* support lossless flac voice clips for device clients ([#52323](https://github.com/okou-ai/okou/issues/52323)) ([919fd3f](https://github.com/okou-ai/okou/commit/919fd3f83480ea1c0efa9693b5526d9891487b91))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **android:** align active unread and bulk read with web ([#53111](https://github.com/okou-ai/okou/issues/53111)) ([5b93f41](https://github.com/okou-ai/okou/commit/5b93f417d951dd0ecf3e8badd656938edf14902f))
* **antigravity:** inject credentials on ai code shadow reads ([#52867](https://github.com/okou-ai/okou/issues/52867)) ([bdd887b](https://github.com/okou-ai/okou/commit/bdd887bf25d8a4eb8288cd2115af8f94c3f27e3a))
* **api:** add bounded automatic chat read acknowledgments ([#52828](https://github.com/okou-ai/okou/issues/52828)) ([5598f8c](https://github.com/okou-ai/okou/commit/5598f8cfeca7056e4728f4588329a12350e78527))
* **api:** enforce mcp scopes per tool ([#52105](https://github.com/okou-ai/okou/issues/52105)) ([8348c67](https://github.com/okou-ai/okou/commit/8348c67b2f8d7ed54ab81350820334bcacf88c3f))
* **billing:** require a paid member package for legacy plan conversions ([#52239](https://github.com/okou-ai/okou/issues/52239)) ([cdf12f0](https://github.com/okou-ai/okou/commit/cdf12f0c35200a909b095471e680b581e4a0401e))
* **chat:** filter presentation actions by pptx content ([#52988](https://github.com/okou-ai/okou/issues/52988)) ([254a966](https://github.com/okou-ai/okou/commit/254a966f634801f4a96955b6a7cad6b5e79c758d))
* limit okou debug to entry points and default it off ([#52817](https://github.com/okou-ai/okou/issues/52817)) ([931eeb3](https://github.com/okou-ai/okou/commit/931eeb3061c871f5c308d0d44271c2365119c61d))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))
* **platform:** use google ai subscription branding ([#52055](https://github.com/okou-ai/okou/issues/52055)) ([a7cc5b9](https://github.com/okou-ai/okou/commit/a7cc5b92919933409dd1f7c0d8e421ea000b5d20))
* preserve agentphone send rate limits and partial receipts ([#53127](https://github.com/okou-ai/okou/issues/53127)) ([984d65d](https://github.com/okou-ai/okou/commit/984d65dbc8918c96094f7da61ca30d14e4fc7931))
* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))
* recover desktop authorization in both remote device modes ([#52005](https://github.com/okou-ai/okou/issues/52005)) ([048870f](https://github.com/okou-ai/okou/commit/048870fa6e7955cd64d190a9dee9bc94d6c2eb7f))
* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))
* reuse connector authorization for google drive picker ([#52850](https://github.com/okou-ai/okou/issues/52850)) ([f430000](https://github.com/okou-ai/okou/commit/f430000dc0dd58781e3a82f22e685cd0d36a826b))
* show retry guidance for rate-limited workspace invitations ([#53114](https://github.com/okou-ai/okou/issues/53114)) ([9310643](https://github.com/okou-ai/okou/commit/9310643aeb97191e27acb828491ef24babba3251))


### Refactoring

* **api:** remove official workflow bundles from execution preparation ([#52832](https://github.com/okou-ai/okou/issues/52832)) ([3fe5a25](https://github.com/okou-ai/okou/commit/3fe5a25923f0f8fae9661fe513660a24f0dbada5))
* **api:** remove retired workflow storage cache pruning ([#52945](https://github.com/okou-ai/okou/issues/52945)) ([1f2f79b](https://github.com/okou-ai/okou/commit/1f2f79b0c2cc2884a95eb5dfb8cce6aeacf4c635))
* **api:** retire incremental storage prepare ([#52808](https://github.com/okou-ai/okou/issues/52808)) ([5832726](https://github.com/okou-ai/okou/commit/5832726c386c948b2dac9f7efecc1bead8c085f5))
* **api:** retire the run completion volume snapshot ([#52355](https://github.com/okou-ai/okou/issues/52355)) ([56475ab](https://github.com/okou-ai/okou/commit/56475abdfb14cbfd1169dce71c875d287f3901dd))
* **api:** retire the storage prepare force flag ([#52369](https://github.com/okou-ai/okou/issues/52369)) ([bca617f](https://github.com/okou-ai/okou/commit/bca617fb5e4249ed933f68a1821f73567f219848))
* **api:** retire the storage prepare parent version field ([#52607](https://github.com/okou-ai/okou/issues/52607)) ([85775b1](https://github.com/okou-ai/okou/commit/85775b1e8fe76598e5d231addaaa34d884c26dce))
* retire release 1 run event compatibility bridges ([#52510](https://github.com/okou-ai/okou/issues/52510)) ([869c6fe](https://github.com/okou-ai/okou/commit/869c6fef77ebcc8093fc7a921bc653a4c0037abb))
* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))
* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))
* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Performance Improvements

* **api:** backfill legacy workflow bundles from cron ([#52059](https://github.com/okou-ai/okou/issues/52059)) ([c15dc68](https://github.com/okou-ai/okou/commit/c15dc6802f4eda806f212b52cc8c094157da9838))
* **api:** remove per-minute search convergence full-table count ([#52308](https://github.com/okou-ai/okou/issues/52308)) ([2739dac](https://github.com/okou-ai/okou/commit/2739dac34e5f9ac263212dcde3733eb6bf65ce15))
* **host:** reuse deployment-scoped asset grants for one hour ([#52921](https://github.com/okou-ai/okou/issues/52921)) ([938efaa](https://github.com/okou-ai/okou/commit/938efaa06afd3267cdefe4b1bd3745a5abb95b6f))
* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))
</details>

<details><summary>app: 0.1220.0</summary>

## [0.1220.0](https://github.com/okou-ai/okou/compare/app-v0.1219.0...app-v0.1220.0) (2026-12-03)


### Features

* add account selection to the google drive picker ([#53103](https://github.com/okou-ai/okou/issues/53103)) ([413f7c1](https://github.com/okou-ai/okou/commit/413f7c17f3d0f287afd26b305085d3f34339524a))
* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))
* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* aggregate voice clips into single composer slot across web, ios, and api ([#52030](https://github.com/okou-ai/okou/issues/52030)) ([b507f40](https://github.com/okou-ai/okou/commit/b507f407c0f81744c208ab4e8a612b427b9145ba))
* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* **api:** include unread count in the feed summary ([#52006](https://github.com/okou-ai/okou/issues/52006)) ([7606923](https://github.com/okou-ai/okou/commit/76069233a7d397cbaabcaff653de7f2f158ac2d6))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))
* **app:** add a persistent remote access guide ([#52350](https://github.com/okou-ai/okou/issues/52350)) ([2f06a2d](https://github.com/okou-ai/okou/commit/2f06a2d05685e473bd75fd78ce776cf89eeb4e98))
* **app:** attribute billing conversion entry points ([#52834](https://github.com/okou-ai/okou/issues/52834)) ([091f62f](https://github.com/okou-ai/okou/commit/091f62f3073b2983e62b26df2871419c53284c5b))
* **app:** roll out zip artifact previews and retire the feature switch ([#52307](https://github.com/okou-ai/okou/issues/52307)) ([0785766](https://github.com/okou-ai/okou/commit/0785766a120f1d2a710fbad0cca1c5d92791d828))
* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))
* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))
* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))
* **platform:** add quick actions composer shell behind a feature switch ([#52932](https://github.com/okou-ai/okou/issues/52932)) ([039c35e](https://github.com/okou-ai/okou/commit/039c35e25637fa759525fd7e0c8a00b1d872b69f))
* **platform:** unify remote access management in connectors ([#52113](https://github.com/okou-ai/okou/issues/52113)) ([0e717f0](https://github.com/okou-ai/okou/commit/0e717f0faf3c837ec0d8df5a2057ffcb0a5f3052))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))
* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))
* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **api:** put thread id last in browser action urls ([#53030](https://github.com/okou-ai/okou/issues/53030)) ([f70ed1a](https://github.com/okou-ai/okou/commit/f70ed1a7fa7c45962e5f83a575f5025e8a0e82ed))
* **app:** align remote form action button heights ([#52011](https://github.com/okou-ai/okou/issues/52011)) ([9a4bb66](https://github.com/okou-ai/okou/commit/9a4bb66e86841281227520271d336db5e6fcc336))
* **app:** consolidate response feedback into a circular menu ([#52871](https://github.com/okou-ai/okou/issues/52871)) ([7003e10](https://github.com/okou-ai/okou/commit/7003e1080c63698c0d13ff0ad1090d2c57fe381d))
* **app:** continue sign-in with registration for new emails ([#52747](https://github.com/okou-ai/okou/issues/52747)) ([8270aec](https://github.com/okou-ai/okou/commit/8270aecdcc4d17854354066258684584c9db9503))
* **app:** fit artifact sidebar videos and small images to the panel ([#52128](https://github.com/okou-ai/okou/issues/52128)) ([8309e6b](https://github.com/okou-ai/okou/commit/8309e6b14c471f0ffcf5bec258193d8780e56b6f))
* **app:** keep remote access dialogs stable across setup steps ([#52324](https://github.com/okou-ai/okou/issues/52324)) ([537ac33](https://github.com/okou-ai/okou/commit/537ac336a5784c69c677266318b21260a031a19c))
* **app:** launch google drive picker directly from the add menu ([#52815](https://github.com/okou-ai/okou/issues/52815)) ([55cae47](https://github.com/okou-ai/okou/commit/55cae4739d1bb114ef950d6223a5bc31922faae3))
* **app:** match response feedback icon tone to toolbar ([#53102](https://github.com/okou-ai/okou/issues/53102)) ([1b0b6f6](https://github.com/okou-ai/okou/commit/1b0b6f6d01f51a4a245ce1803e17401eea14529a))
* **app:** open sign-up for signed-out onboarding redeem links ([#52742](https://github.com/okou-ai/okou/issues/52742)) ([9bea541](https://github.com/okou-ai/okou/commit/9bea541ac510ba74f484f71ec85d26f2235d0702))
* **app:** preserve neutral initial feedback menu focus ([#53045](https://github.com/okou-ai/okou/issues/53045)) ([0da96e1](https://github.com/okou-ai/okou/commit/0da96e1605152606a884be7d355e6c7fec529460))
* **app:** resolve embedded markdown artifact images ([#52287](https://github.com/okou-ai/okou/issues/52287)) ([1f8a15a](https://github.com/okou-ai/okou/commit/1f8a15a770ec802863883b8ffe2e5d9758f8f472))
* **app:** show authorized artifact actions in favorites ([#52302](https://github.com/okou-ai/okou/issues/52302)) ([966b92e](https://github.com/okou-ai/okou/commit/966b92ef7476061cb3218234f2b5edd9893e60ec))
* **app:** show google ai plan usage in the subscription sidebar ([#52058](https://github.com/okou-ai/okou/issues/52058)) ([62cc735](https://github.com/okou-ai/okou/commit/62cc735315dbf7d1aa7d553963e2c6cb3e833330))
* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))
* **app:** trim presentation format setup menu ([#52320](https://github.com/okou-ai/okou/issues/52320)) ([d9d255b](https://github.com/okou-ai/okou/commit/d9d255b581a13762a2c69e2924c1c51caee544f1))
* **billing:** require a paid member package for legacy plan conversions ([#52239](https://github.com/okou-ai/okou/issues/52239)) ([cdf12f0](https://github.com/okou-ai/okou/commit/cdf12f0c35200a909b095471e680b581e4a0401e))
* **billing:** use plan and usage packs for queue upgrades ([#52839](https://github.com/okou-ai/okou/issues/52839)) ([7d9fe5a](https://github.com/okou-ai/okou/commit/7d9fe5a8cdcfb1841da1144c72aa1fdefc9090b4))
* **chat:** filter presentation actions by pptx content ([#52988](https://github.com/okou-ai/okou/issues/52988)) ([254a966](https://github.com/okou-ai/okou/commit/254a966f634801f4a96955b6a7cad6b5e79c758d))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))
* **platform:** align artifacts page with sibling main tabs and shared tile spec ([#52927](https://github.com/okou-ai/okou/issues/52927)) ([28f0377](https://github.com/okou-ai/okou/commit/28f03771eb6af309aed7c2858ff30a11aabdb5b3))
* **platform:** distinguish connector connection methods with tabs ([#52237](https://github.com/okou-ai/okou/issues/52237)) ([020ae7c](https://github.com/okou-ai/okou/commit/020ae7c19e47f491109b5843694358969ddf443c))
* **platform:** keep forwarded voice-only messages in the standalone player ([#52331](https://github.com/okou-ai/okou/issues/52331)) ([0d4173c](https://github.com/okou-ai/okou/commit/0d4173c790ab4fa2b40a75901bce4c8c3daab80f))
* **platform:** keep google drive picker selectable while it prepares ([#52910](https://github.com/okou-ai/okou/issues/52910)) ([1e6c134](https://github.com/okou-ai/okou/commit/1e6c134962f5ca2a2f8efdd6ca605058be4203fa))
* **platform:** put the artifacts scope switch, search and view controls on one row ([#53122](https://github.com/okou-ai/okou/issues/53122)) ([28e9bbe](https://github.com/okou-ai/okou/commit/28e9bbe7a15f5c3e55ff73aac041143c344ffbe8))
* **platform:** replace account name radios with a name field and preset chips ([#52095](https://github.com/okou-ai/okou/issues/52095)) ([499cf71](https://github.com/okou-ai/okou/commit/499cf71e4bad34fc9ecf927827fbbfbb5070919d))
* **platform:** show expiry dates in credit additions ([#52240](https://github.com/okou-ai/okou/issues/52240)) ([bd624cb](https://github.com/okou-ai/okou/commit/bd624cbb9589216827166bc24a56cc452a3bb77b))
* **platform:** simplify pptx follow-up suggestions ([#52838](https://github.com/okou-ai/okou/issues/52838)) ([031bd6b](https://github.com/okou-ai/okou/commit/031bd6b25ac8d25f2cb139aac2a97bfa4d3c99e8))
* **platform:** stand workspace page headers above their scroll regions ([#52117](https://github.com/okou-ai/okou/issues/52117)) ([8474f4d](https://github.com/okou-ai/okou/commit/8474f4de6e31ff61028a5e8dfb536192f715c73f))
* **platform:** theme and tighten the chat voice player ([#52243](https://github.com/okou-ai/okou/issues/52243)) ([110fc5b](https://github.com/okou-ai/okou/commit/110fc5b7c84e408929ca670dbfe0c0f7c0b3ce96))
* **platform:** upload drive files using independent picker authorization ([#53117](https://github.com/okou-ai/okou/issues/53117)) ([9814254](https://github.com/okou-ai/okou/commit/9814254787d756ee971e7272b69a07ddfe97a7bb))
* **platform:** use google ai subscription branding ([#52055](https://github.com/okou-ai/okou/issues/52055)) ([a7cc5b9](https://github.com/okou-ai/okou/commit/a7cc5b92919933409dd1f7c0d8e421ea000b5d20))
* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))
* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))
* reuse connector authorization for google drive picker ([#52850](https://github.com/okou-ai/okou/issues/52850)) ([f430000](https://github.com/okou-ai/okou/commit/f430000dc0dd58781e3a82f22e685cd0d36a826b))
* separate presentation context from generation intent ([#52082](https://github.com/okou-ai/okou/issues/52082)) ([a7b42e2](https://github.com/okou-ai/okou/commit/a7b42e294f9370dc5b08b52116446734857b18a9))
* show retry guidance for rate-limited workspace invitations ([#53114](https://github.com/okou-ai/okou/issues/53114)) ([9310643](https://github.com/okou-ai/okou/commit/9310643aeb97191e27acb828491ef24babba3251))
* show the current invitation status when revoking a stale invite ([#53112](https://github.com/okou-ai/okou/issues/53112)) ([529ce65](https://github.com/okou-ai/okou/commit/529ce659d1ccef8cc8c49a29c62aa4430e2276d8))
* upgrade clerk-js for clock skew, stop presence retries and log auth rejections ([#52862](https://github.com/okou-ai/okou/issues/52862)) ([92f7305](https://github.com/okou-ai/okou/commit/92f7305de00988b50fabc3fc8f4dc58c4c544289))


### Documentation

* rotate api and app changelogs for 2026-12 ([#52195](https://github.com/okou-ai/okou/issues/52195)) ([8bac3ee](https://github.com/okou-ai/okou/commit/8bac3ee3b97ca112d0eb7ceaa16b667132f355e2))


### Refactoring

* **app:** remove legacy /activity redirect routes ([#52837](https://github.com/okou-ai/okou/issues/52837)) ([fb83bc6](https://github.com/okou-ai/okou/commit/fb83bc6c9327709eaf2b4ef23469c4aa2b113fca))
* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))
* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))
* **platform:** remove subscription reload compensation ([#52310](https://github.com/okou-ai/okou/issues/52310)) ([4edf313](https://github.com/okou-ai/okou/commit/4edf3139346a01c49a601c440e2221adf1b8ed26))


### Performance Improvements

* **api,app,db:** optimize chat indicators queries and realtime triggers ([#52982](https://github.com/okou-ai/okou/issues/52982)) ([62952ff](https://github.com/okou-ai/okou/commit/62952ff0b6fd60ccc8fa081ab63942d12c52f5c9))
* **app:** render only appended artifact pages and reuse locale formatters ([#52866](https://github.com/okou-ai/okou/issues/52866)) ([a6c0f3b](https://github.com/okou-ai/okou/commit/a6c0f3beea49c0238a3d616b8e3cf992ad7f548b))
* **app:** throttle realtime threadListChanged refreshes ([#53024](https://github.com/okou-ai/okou/issues/53024)) ([fbb8e4d](https://github.com/okou-ai/okou/commit/fbb8e4d974150731f1ddd1937c5223691e48cbac))
* **chat:** coalesce in-flight chat event syncs and honor syncThroughSeqId ([#53029](https://github.com/okou-ai/okou/issues/53029)) ([e0534f5](https://github.com/okou-ai/okou/commit/e0534f501b587f65b9074100242e0a4975d5a1d3))
* keep hidden threads out of chat search and the sidebar ([#52859](https://github.com/okou-ai/okou/issues/52859)) ([9b6bf20](https://github.com/okou-ai/okou/commit/9b6bf20786e46c5423f7c5daa4b6bcae8d7be55a))
* **platform:** serialize cold-start snapshot recovery and stop redundant tail reads ([#53013](https://github.com/okou-ai/okou/issues/53013)) ([b4710e7](https://github.com/okou-ai/okou/commit/b4710e76bfb67f5caa4f20ad895b5fe8853b5245))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/ui bumped to 1.24.0
</details>

<details><summary>app-worker: 1.16.0</summary>

## [1.16.0](https://github.com/okou-ai/okou/compare/app-worker-v1.15.1...app-worker-v1.16.0) (2026-12-03)


### Features

* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))


### Bug Fixes

* close the dns provider tab after domain setup ([#52831](https://github.com/okou-ai/okou/issues/52831)) ([fb037db](https://github.com/okou-ai/okou/commit/fb037db2c2d85c8aaaba301b05b9ccaf00f976bc))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
</details>

<details><summary>cli: 10.54.0</summary>

## [10.54.0](https://github.com/okou-ai/okou/compare/cli-v10.53.2...cli-v10.54.0) (2026-12-03)


### Features

* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))
* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))
* **platform:** unify remote access management in connectors ([#52113](https://github.com/okou-ai/okou/issues/52113)) ([0e717f0](https://github.com/okou-ai/okou/commit/0e717f0faf3c837ec0d8df5a2057ffcb0a5f3052))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))
* preserve agentphone send rate limits and partial receipts ([#53127](https://github.com/okou-ai/okou/issues/53127)) ([984d65d](https://github.com/okou-ai/okou/commit/984d65dbc8918c96094f7da61ca30d14e4fc7931))
* recover desktop authorization in both remote device modes ([#52005](https://github.com/okou-ai/okou/issues/52005)) ([048870f](https://github.com/okou-ai/okou/commit/048870fa6e7955cd64d190a9dee9bc94d6c2eb7f))
* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))
* separate presentation context from generation intent ([#52082](https://github.com/okou-ai/okou/issues/52082)) ([a7b42e2](https://github.com/okou-ai/okou/commit/a7b42e294f9370dc5b08b52116446734857b18a9))
* target remote channels and recover device access ([#51984](https://github.com/okou-ai/okou/issues/51984)) ([3a61865](https://github.com/okou-ai/okou/commit/3a6186550bbc788226e2ef50fc7e9a2c32c47866))


### Refactoring

* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))
* **connectors:** finish cloudflare access switch cleanup ([#52330](https://github.com/okou-ai/okou/issues/52330)) ([63cdb84](https://github.com/okou-ai/okou/commit/63cdb84069ba1c931b31fcdda7c5ba9e5d9cf79b))
* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))
* retire legacy connector access paths ([#52528](https://github.com/okou-ai/okou/issues/52528)) ([ae6bd49](https://github.com/okou-ai/okou/commit/ae6bd49322521cc28721e7c4ece63f4527cebd44))


### Dependencies

* The following workspace dependencies were updated
  * devDependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/pi-agent-runtime bumped to 1.52.149
</details>

<details><summary>core: 8.906.0</summary>

## [8.906.0](https://github.com/okou-ai/okou/compare/core-v8.905.0...core-v8.906.0) (2026-12-03)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))
* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))
* **app:** roll out zip artifact previews and retire the feature switch ([#52307](https://github.com/okou-ai/okou/issues/52307)) ([0785766](https://github.com/okou-ai/okou/commit/0785766a120f1d2a710fbad0cca1c5d92791d828))
* **billing:** redeem standalone member usage packs ([#53116](https://github.com/okou-ai/okou/issues/53116)) ([e60f4f7](https://github.com/okou-ai/okou/commit/e60f4f78bfb84d9cfa4e17593acec6401fa2a812))
* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))
* **core:** enable approved tiktok oauth for all workspaces ([#52120](https://github.com/okou-ai/okou/issues/52120)) ([e86bf51](https://github.com/okou-ai/okou/commit/e86bf51ad58dd403c394bbd7ec5a4999007729fd))
* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* enable slash actions for staff orgs ([#53034](https://github.com/okou-ai/okou/issues/53034)) ([1af2aed](https://github.com/okou-ai/okou/commit/1af2aed66880ff900e61485f207dd58cbaf27f1c))
* **ios:** stack consecutive chat images and swipe through attachments ([#52933](https://github.com/okou-ai/okou/issues/52933)) ([fe78bca](https://github.com/okou-ai/okou/commit/fe78bcab34ff360338e804b204b7192e1f133348))
* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))
* **platform:** add quick actions composer shell behind a feature switch ([#52932](https://github.com/okou-ai/okou/issues/52932)) ([039c35e](https://github.com/okou-ai/okou/commit/039c35e25637fa759525fd7e0c8a00b1d872b69f))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))
* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))
* roll out custom connector reconnect cards to all workspaces ([#53027](https://github.com/okou-ai/okou/issues/53027)) ([3f04fc9](https://github.com/okou-ai/okou/commit/3f04fc96ffbd3401c4be1c7e73fd065f4767cd1d))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))
* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))
* close the dns provider tab after domain setup ([#52831](https://github.com/okou-ai/okou/issues/52831)) ([fb037db](https://github.com/okou-ai/okou/commit/fb037db2c2d85c8aaaba301b05b9ccaf00f976bc))
* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))
* limit okou debug to entry points and default it off ([#52817](https://github.com/okou-ai/okou/issues/52817)) ([931eeb3](https://github.com/okou-ai/okou/commit/931eeb3061c871f5c308d0d44271c2365119c61d))
* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))
* separate presentation context from generation intent ([#52082](https://github.com/okou-ai/okou/issues/52082)) ([a7b42e2](https://github.com/okou-ai/okou/commit/a7b42e294f9370dc5b08b52116446734857b18a9))


### Refactoring

* **api:** retire incremental storage prepare ([#52808](https://github.com/okou-ai/okou/issues/52808)) ([5832726](https://github.com/okou-ai/okou/commit/5832726c386c948b2dac9f7efecc1bead8c085f5))
* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))
* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))
* remove tiktok oauth connector feature switch ([#52229](https://github.com/okou-ai/okou/issues/52229)) ([b2a9ccc](https://github.com/okou-ai/okou/commit/b2a9ccca11a564fec1a586f41b998c161c824671))
* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Performance Improvements

* **api:** backfill legacy workflow bundles from cron ([#52059](https://github.com/okou-ai/okou/issues/52059)) ([c15dc68](https://github.com/okou-ai/okou/commit/c15dc6802f4eda806f212b52cc8c094157da9838))
* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
</details>

<details><summary>db: 2.80.0</summary>

## [2.80.0](https://github.com/okou-ai/okou/compare/db-v2.79.6...db-v2.80.0) (2026-12-03)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))
* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))


### Bug Fixes

* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))


### Refactoring

* **api:** retire official workflow run provenance reads ([#52843](https://github.com/okou-ai/okou/issues/52843)) ([676f97d](https://github.com/okou-ai/okou/commit/676f97d52edb965adf523c871bde08f98a29c128))
* **db:** drop legacy connector chat eligibility column ([#53059](https://github.com/okou-ai/okou/issues/53059)) ([927d4cd](https://github.com/okou-ai/okou/commit/927d4cd41f02fa8e989663a1351199fa5b3b808d))
* **db:** drop retired presigned url refresh column ([#53097](https://github.com/okou-ai/okou/issues/53097)) ([1e882d0](https://github.com/okou-ai/okou/commit/1e882d0aee5bb32d90be85b0e44bfe2b8e1231ae))
* **db:** drop retired run activity and output columns ([#52741](https://github.com/okou-ai/okou/issues/52741)) ([e5c5f6c](https://github.com/okou-ai/okou/commit/e5c5f6cd8dfe29677c1897fa3e29d7b4e1052e3a))
* **db:** drop retired workflow backfill state ([#52235](https://github.com/okou-ai/okou/issues/52235)) ([23a23cc](https://github.com/okou-ai/okou/commit/23a23cc4bbc8e224743fbf9668262d713e8edca4))
* **db:** omit legacy chat eligibility from connector runtime queries ([#52940](https://github.com/okou-ai/okou/issues/52940)) ([d189526](https://github.com/okou-ai/okou/commit/d18952606b0d07685744293192d3628025ff5d55))
* **db:** retire claimed workflow attachment references ([#53120](https://github.com/okou-ai/okou/issues/53120)) ([7c7ecc6](https://github.com/okou-ai/okou/commit/7c7ecc63da2ce8987828f1d184c151cbe1c428ce)) [#46783](https://github.com/okou-ai/okou/issues/46783)
* **db:** retire legacy connector account eligibility storage ([#52494](https://github.com/okou-ai/okou/issues/52494)) ([4e45a5b](https://github.com/okou-ai/okou/commit/4e45a5bfae6e8804dcb4ddc1ff2721f798cb5138))
* decouple connector defaults from legacy chat eligibility ([#52898](https://github.com/okou-ai/okou/issues/52898)) ([e25cd34](https://github.com/okou-ai/okou/commit/e25cd34b9b0ab3feb48b7cc5ed7c514e0e1f2a9d))
* retire release 1 run event compatibility bridges ([#52510](https://github.com/okou-ai/okou/issues/52510)) ([869c6fe](https://github.com/okou-ai/okou/commit/869c6fef77ebcc8093fc7a921bc653a4c0037abb))


### Performance Improvements

* **api,app,db:** optimize chat indicators queries and realtime triggers ([#52982](https://github.com/okou-ai/okou/issues/52982)) ([62952ff](https://github.com/okou-ai/okou/commit/62952ff0b6fd60ccc8fa081ab63942d12c52f5c9))
* **api,db:** backfill last_terminal_at and read unread indicators from chat_threads ([#53049](https://github.com/okou-ai/okou/issues/53049)) ([cec0451](https://github.com/okou-ai/okou/commit/cec0451eae12b9f11405b712fa9ea4948ea7e464))
* **api:** backfill legacy workflow bundles from cron ([#52059](https://github.com/okou-ai/okou/issues/52059)) ([c15dc68](https://github.com/okou-ai/okou/commit/c15dc6802f4eda806f212b52cc8c094157da9838))
* **api:** index event workflow automations and optimize github webhooks ([#52942](https://github.com/okou-ai/okou/issues/52942)) ([dcabf0a](https://github.com/okou-ai/okou/commit/dcabf0a4af18b8a233cc03c4e691425bb8b16464))
* **api:** prune presigned url cache hourly with a single indexed query ([#52964](https://github.com/okou-ai/okou/issues/52964)) ([e391a66](https://github.com/okou-ai/okou/commit/e391a66016240ab08e8d99163c7823feec81d098))
* keep hidden threads out of chat search and the sidebar ([#52859](https://github.com/okou-ai/okou/issues/52859)) ([9b6bf20](https://github.com/okou-ai/okou/commit/9b6bf20786e46c5423f7c5daa4b6bcae8d7be55a))
* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
</details>

<details><summary>host-worker: 1.10.82</summary>

## [1.10.82](https://github.com/okou-ai/okou/compare/host-worker-v1.10.81...host-worker-v1.10.82) (2026-12-03)


### Refactoring

* **host:** retire the headerless site delivery lookup ([#53106](https://github.com/okou-ai/okou/issues/53106)) ([624de02](https://github.com/okou-ai/okou/commit/624de0273fb33bf402ba14e4301c3a237cc12c7c))


### Performance Improvements

* **host:** cache immutable browser assets until their grant expires ([#53035](https://github.com/okou-ai/okou/issues/53035)) ([513363a](https://github.com/okou-ai/okou/commit/513363ae23bcd43106f661a8d7734b29340c7023))
* **host:** reuse deployment-scoped asset grants for one hour ([#52921](https://github.com/okou-ai/okou/issues/52921)) ([938efaa](https://github.com/okou-ai/okou/commit/938efaa06afd3267cdefe4b1bd3745a5abb95b6f))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/ui bumped to 1.24.0
</details>

<details><summary>pi-agent-runtime: 1.52.149</summary>

## [1.52.149](https://github.com/okou-ai/okou/compare/pi-agent-runtime-v1.52.148...pi-agent-runtime-v1.52.149) (2026-12-03)


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
  * devDependencies
    * @okouai/core bumped to 8.906.0
</details>

<details><summary>ui: 1.24.0</summary>

## [1.24.0](https://github.com/okou-ai/okou/compare/ui-v1.23.11...ui-v1.24.0) (2026-12-03)


### Features

* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))


### Bug Fixes

* **app:** keep remote access dialogs stable across setup steps ([#52324](https://github.com/okou-ai/okou/issues/52324)) ([537ac33](https://github.com/okou-ai/okou/commit/537ac336a5784c69c677266318b21260a031a19c))
* **platform:** align artifacts page with sibling main tabs and shared tile spec ([#52927](https://github.com/okou-ai/okou/issues/52927)) ([28f0377](https://github.com/okou-ai/okou/commit/28f03771eb6af309aed7c2858ff30a11aabdb5b3))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/core bumped to 8.906.0
</details>

<details><summary>api: 2.167.0</summary>

## [2.167.0](https://github.com/okou-ai/okou/compare/api-v2.166.0...api-v2.167.0) (2026-12-03)


### Features

* add account selection to the google drive picker ([#53103](https://github.com/okou-ai/okou/issues/53103)) ([413f7c1](https://github.com/okou-ai/okou/commit/413f7c17f3d0f287afd26b305085d3f34339524a))
* add gated chat response feedback ([#52347](https://github.com/okou-ai/okou/issues/52347)) ([39f526b](https://github.com/okou-ai/okou/commit/39f526ba649e73cc0d8433c43664965ad93cbeec))
* add pptx delivery actions to chat ([#52334](https://github.com/okou-ai/okou/issues/52334)) ([31abda8](https://github.com/okou-ai/okou/commit/31abda8df3f7e59a3af54675ab0b19534aca8820))
* aggregate voice clips into single composer slot across web, ios, and api ([#52030](https://github.com/okou-ai/okou/issues/52030)) ([b507f40](https://github.com/okou-ai/okou/commit/b507f407c0f81744c208ab4e8a612b427b9145ba))
* **api:** accept atom member usage pack grants on free plans ([#52061](https://github.com/okou-ai/okou/issues/52061)) ([04d3f3d](https://github.com/okou-ai/okou/commit/04d3f3decceb21b7dd362fab9526b25e7dcc8682))
* **api:** atomically accept a new chat's project and first input ([#52269](https://github.com/okou-ai/okou/issues/52269)) ([9892acf](https://github.com/okou-ai/okou/commit/9892acf6bfef36273f55f48ea3b71606a2d894d3))
* **api:** deliver workflow completions independently to atom ([#52063](https://github.com/okou-ai/okou/issues/52063)) ([ce8388b](https://github.com/okou-ai/okou/commit/ce8388b89fcc4858c38e2d25c77c05becc439f83))
* **api:** force app.vm0.ai clients to upgrade to v0.1204.0 ([#52060](https://github.com/okou-ai/okou/issues/52060)) ([40ef99e](https://github.com/okou-ai/okou/commit/40ef99e65816cfd892d4b4f75c58c7d0b38b9a6c))
* **api:** force app.vm0.ai clients to upgrade to v0.1211.0 ([#52858](https://github.com/okou-ai/okou/issues/52858)) ([6c7f718](https://github.com/okou-ai/okou/commit/6c7f718817450f0dc6059ff6cab673f365cecdab))
* **api:** include unread count in the feed summary ([#52006](https://github.com/okou-ai/okou/issues/52006)) ([7606923](https://github.com/okou-ai/okou/commit/76069233a7d397cbaabcaff653de7f2f158ac2d6))
* **api:** provision stripe customers when workspaces are created ([#52077](https://github.com/okou-ai/okou/issues/52077)) ([01bc78f](https://github.com/okou-ai/okou/commit/01bc78f77104ff7e3082f115f825518bb5526163))
* **api:** report saved chat response feedback to posthog ([#52894](https://github.com/okou-ai/okou/issues/52894)) ([375a3d0](https://github.com/okou-ai/okou/commit/375a3d07dc60148642ea79b3c36234e25834b65d))
* **app:** add a gated official google drive picker demo ([#52346](https://github.com/okou-ai/okou/issues/52346)) ([316fb55](https://github.com/okou-ai/okou/commit/316fb5522020ed050feef971b22a061c284e5684))
* authorize desktop shell through remote devices ([#52840](https://github.com/okou-ai/okou/issues/52840)) ([21263eb](https://github.com/okou-ai/okou/commit/21263eb4ddcf856b6b35cc06f4c58a61c35be922))
* **billing:** redeem standalone member usage packs ([#53116](https://github.com/okou-ai/okou/issues/53116)) ([e60f4f7](https://github.com/okou-ai/okou/commit/e60f4f78bfb84d9cfa4e17593acec6401fa2a812))
* **chat:** suggest one follow-up per completed turn on demand ([#52880](https://github.com/okou-ai/okou/issues/52880)) ([8a4e9b4](https://github.com/okou-ai/okou/commit/8a4e9b43e3cd7a2cd0fe82de0dcf54f365e35af0))
* **connectors:** make custom connector cloudflare access generally available ([#52312](https://github.com/okou-ai/okou/issues/52312)) ([467908a](https://github.com/okou-ai/okou/commit/467908aace707f05efe0c7dfcc4ec14fa91f9d32))
* enable presentation conversion and output format for all users ([#52886](https://github.com/okou-ai/okou/issues/52886)) ([d3eff2e](https://github.com/okou-ai/okou/commit/d3eff2e00c930677d87f65a5725d0e573b7f1f52))
* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))
* **mail:** group email drafts in one review card ([#52911](https://github.com/okou-ai/okou/issues/52911)) ([553cd8a](https://github.com/okou-ai/okou/commit/553cd8a65b5cf524be9c2fdf6cafcf1062b8a492))
* **mcp:** add list_subscriptions tool ([#51963](https://github.com/okou-ai/okou/issues/51963)) ([fb3d76a](https://github.com/okou-ai/okou/commit/fb3d76abf8ace6204452326ff998a80f2d7f517d))
* remind members before purchased credits expire ([#52247](https://github.com/okou-ai/okou/issues/52247)) ([bbd698a](https://github.com/okou-ai/okou/commit/bbd698a55c0f97acdc100e3c0dc614334bf20a14))
* retire google slides artifact conversion ([#52896](https://github.com/okou-ai/okou/issues/52896)) ([8762912](https://github.com/okou-ai/okou/commit/8762912e0e8b9493fcc343b3ea4985d91df46f81))
* review private marketing prefills before sending ([#52936](https://github.com/okou-ai/okou/issues/52936)) ([65374d2](https://github.com/okou-ai/okou/commit/65374d2f960208d93113f6ff27eb23d0796242db))
* roll out custom connector reconnect cards to all workspaces ([#53027](https://github.com/okou-ai/okou/issues/53027)) ([3f04fc9](https://github.com/okou-ai/okou/commit/3f04fc96ffbd3401c4be1c7e73fd065f4767cd1d))
* roll out hosted site custom domains ([#52342](https://github.com/okou-ai/okou/issues/52342)) ([8c0a526](https://github.com/okou-ai/okou/commit/8c0a526089f7d4d5b87247f027091a6866cb3f26))
* roll out member-wide connector account access ([#52321](https://github.com/okou-ai/okou/issues/52321)) ([05a9370](https://github.com/okou-ai/okou/commit/05a9370cd5961e38f41d0356224d8eb49c740d2c))
* serve atom gifts with workspace-bound redemption ([#53012](https://github.com/okou-ai/okou/issues/53012)) ([c86bb13](https://github.com/okou-ai/okou/commit/c86bb13f08fc2792867ca1e8bc87ccd78a13b979))
* support lossless flac voice clips for device clients ([#52323](https://github.com/okou-ai/okou/issues/52323)) ([919fd3f](https://github.com/okou-ai/okou/commit/919fd3f83480ea1c0efa9693b5526d9891487b91))
* support reconnect cards for custom connector accounts ([#52822](https://github.com/okou-ai/okou/issues/52822)) ([f58c1b3](https://github.com/okou-ai/okou/commit/f58c1b3256fa15236ec55ab42318da398b9d179a))


### Bug Fixes

* **antigravity:** request the ai code scope and pin agy to cloud code ([#52827](https://github.com/okou-ai/okou/issues/52827)) ([cae1a7e](https://github.com/okou-ai/okou/commit/cae1a7eceb69a540100f5d961455d348815df2a6))
* **api:** add bounded automatic chat read acknowledgments ([#52828](https://github.com/okou-ai/okou/issues/52828)) ([5598f8c](https://github.com/okou-ai/okou/commit/5598f8cfeca7056e4728f4588329a12350e78527))
* **api:** apply sharing buttons in one click and batch channel grants ([#53039](https://github.com/okou-ai/okou/issues/53039)) ([b538ccf](https://github.com/okou-ai/okou/commit/b538ccfb311b5e8dd19075d65bd239e60666fd53))
* **api:** enable workflow attachment cleanup without reaping in-flight saves ([#52870](https://github.com/okou-ai/okou/issues/52870)) ([9b2af2b](https://github.com/okou-ai/okou/commit/9b2af2b971f96e8a9ea2ac1232adf18a5f932eb7))
* **api:** enforce mcp scopes per tool ([#52105](https://github.com/okou-ai/okou/issues/52105)) ([8348c67](https://github.com/okou-ai/okou/commit/8348c67b2f8d7ed54ab81350820334bcacf88c3f))
* **api:** limit response feedback telemetry to downvotes ([#53083](https://github.com/okou-ai/okou/issues/53083)) ([9a0974a](https://github.com/okou-ai/okou/commit/9a0974a6b7ca211f19e580603ada4f65a906fe92))
* **api:** make concurrent run upload completion idempotent ([#52149](https://github.com/okou-ai/okou/issues/52149)) ([774262e](https://github.com/okou-ai/okou/commit/774262e19d6568d27c4e86d598778ebc51c26336))
* **api:** publish firewall oauth refresh results atomically ([#52202](https://github.com/okou-ai/okou/issues/52202)) ([0d8b942](https://github.com/okou-ai/okou/commit/0d8b942a104fb09715822d914f8d3da327f11a9c))
* **api:** put thread id last in browser action urls ([#53030](https://github.com/okou-ai/okou/issues/53030)) ([f70ed1a](https://github.com/okou-ai/okou/commit/f70ed1a7fa7c45962e5f83a575f5025e8a0e82ed))
* **api:** require iOS 0.75.0 for TestFlight clients ([#52066](https://github.com/okou-ai/okou/issues/52066)) ([d2c7861](https://github.com/okou-ai/okou/commit/d2c7861de80f9aa476b5b84b9aecc7b74e7fff8d))
* **api:** scope the first-input model to its new chat ([#52540](https://github.com/okou-ai/okou/issues/52540)) ([64b2972](https://github.com/okou-ai/okou/commit/64b29723364dc8009433f0b2fe7997115f680667))
* **api:** skip unfunded workflow loops before enqueue ([#52959](https://github.com/okou-ai/okou/issues/52959)) ([56d9432](https://github.com/okou-ai/okou/commit/56d9432a95cbac56e601a9f1ef374c0d0db13346))
* **api:** stop using the www origin for api urls and oauth callbacks ([#52893](https://github.com/okou-ai/okou/issues/52893)) ([b9efb97](https://github.com/okou-ai/okou/commit/b9efb97dc4c41c6bdcd7305d56cb8a395a29dfce))
* **api:** use recordings for voice chat titles with source metadata ([#52368](https://github.com/okou-ai/okou/issues/52368)) ([7fb9b27](https://github.com/okou-ai/okou/commit/7fb9b2730b22721d52eac63ceaf00bb0731e23c1))
* **api:** use the app callback for Notion OAuth starts ([#52161](https://github.com/okou-ai/okou/issues/52161)) ([59b1e69](https://github.com/okou-ai/okou/commit/59b1e698454ebfb650f894d60f6309ed854a5003))
* **app:** stabilize response feedback and enable staff rollout ([#52913](https://github.com/okou-ai/okou/issues/52913)) ([beafb28](https://github.com/okou-ai/okou/commit/beafb28a7f82e071bcf6b068daaf9b0d3e5b78a9))
* **billing:** require a paid member package for legacy plan conversions ([#52239](https://github.com/okou-ai/okou/issues/52239)) ([cdf12f0](https://github.com/okou-ai/okou/commit/cdf12f0c35200a909b095471e680b581e4a0401e))
* **chat:** filter presentation actions by pptx content ([#52988](https://github.com/okou-ai/okou/issues/52988)) ([254a966](https://github.com/okou-ai/okou/commit/254a966f634801f4a96955b6a7cad6b5e79c758d))
* close the dns provider tab after domain setup ([#52831](https://github.com/okou-ai/okou/issues/52831)) ([fb037db](https://github.com/okou-ai/okou/commit/fb037db2c2d85c8aaaba301b05b9ccaf00f976bc))
* **deps:** resolve pnpm audit findings ([#52751](https://github.com/okou-ai/okou/issues/52751)) ([51edf51](https://github.com/okou-ai/okou/commit/51edf5196f21256b856032db4103212f399e6356))
* limit okou debug to entry points and default it off ([#52817](https://github.com/okou-ai/okou/issues/52817)) ([931eeb3](https://github.com/okou-ai/okou/commit/931eeb3061c871f5c308d0d44271c2365119c61d))
* **pi:** classify detail-free provider stream failures ([#52816](https://github.com/okou-ai/okou/issues/52816)) ([ae8c380](https://github.com/okou-ai/okou/commit/ae8c380ec8f41ce9c3220fc04a6810426d24178a))
* preserve agentphone send rate limits and partial receipts ([#53127](https://github.com/okou-ai/okou/issues/53127)) ([984d65d](https://github.com/okou-ai/okou/commit/984d65dbc8918c96094f7da61ca30d14e4fc7931))
* preserve run finalization failure reasons ([#52127](https://github.com/okou-ai/okou/issues/52127)) ([918eace](https://github.com/okou-ai/okou/commit/918eace2223209bc6a6858504127967302879b62))
* recover desktop authorization in both remote device modes ([#52005](https://github.com/okou-ai/okou/issues/52005)) ([048870f](https://github.com/okou-ai/okou/commit/048870fa6e7955cd64d190a9dee9bc94d6c2eb7f))
* rename remote device channels to connections ([#52036](https://github.com/okou-ai/okou/issues/52036)) ([abb127a](https://github.com/okou-ai/okou/commit/abb127ab126568bb89f3fd4f3be938c4051e6e1e))
* reuse connector authorization for google drive picker ([#52850](https://github.com/okou-ai/okou/issues/52850)) ([f430000](https://github.com/okou-ai/okou/commit/f430000dc0dd58781e3a82f22e685cd0d36a826b))
* separate presentation context from generation intent ([#52082](https://github.com/okou-ai/okou/issues/52082)) ([a7b42e2](https://github.com/okou-ai/okou/commit/a7b42e294f9370dc5b08b52116446734857b18a9))
* show retry guidance for rate-limited workspace invitations ([#53114](https://github.com/okou-ai/okou/issues/53114)) ([9310643](https://github.com/okou-ai/okou/commit/9310643aeb97191e27acb828491ef24babba3251))
* show the current invitation status when revoking a stale invite ([#53112](https://github.com/okou-ai/okou/issues/53112)) ([529ce65](https://github.com/okou-ai/okou/commit/529ce659d1ccef8cc8c49a29c62aa4430e2276d8))
* target remote channels and recover device access ([#51984](https://github.com/okou-ai/okou/issues/51984)) ([3a61865](https://github.com/okou-ai/okou/commit/3a6186550bbc788226e2ef50fc7e9a2c32c47866))
* upgrade clerk-js for clock skew, stop presence retries and log auth rejections ([#52862](https://github.com/okou-ai/okou/issues/52862)) ([92f7305](https://github.com/okou-ai/okou/commit/92f7305de00988b50fabc3fc8f4dc58c4c544289))


### Documentation

* rotate api and app changelogs for 2026-12 ([#52195](https://github.com/okou-ai/okou/issues/52195)) ([8bac3ee](https://github.com/okou-ai/okou/commit/8bac3ee3b97ca112d0eb7ceaa16b667132f355e2))


### Refactoring

* **api:** remove debug event forwarding remnants ([#53137](https://github.com/okou-ai/okou/issues/53137)) ([cb9161d](https://github.com/okou-ai/okou/commit/cb9161db07e2217a327707436ad5886250cf9097))
* **api:** remove official workflow bundles from execution preparation ([#52832](https://github.com/okou-ai/okou/issues/52832)) ([3fe5a25](https://github.com/okou-ai/okou/commit/3fe5a25923f0f8fae9661fe513660a24f0dbada5))
* **api:** remove retired workflow storage cache pruning ([#52945](https://github.com/okou-ai/okou/issues/52945)) ([1f2f79b](https://github.com/okou-ai/okou/commit/1f2f79b0c2cc2884a95eb5dfb8cce6aeacf4c635))
* **api:** retire debug agent event forwarding ([#53069](https://github.com/okou-ai/okou/issues/53069)) ([46b22bb](https://github.com/okou-ai/okou/commit/46b22bb04527ffcc1dec43358518d0a45fa0101c))
* **api:** retire incremental storage prepare ([#52808](https://github.com/okou-ai/okou/issues/52808)) ([5832726](https://github.com/okou-ai/okou/commit/5832726c386c948b2dac9f7efecc1bead8c085f5))
* **api:** retire official workflow run provenance reads ([#52843](https://github.com/okou-ai/okou/issues/52843)) ([676f97d](https://github.com/okou-ai/okou/commit/676f97d52edb965adf523c871bde08f98a29c128))
* **api:** retire the run completion volume snapshot ([#52355](https://github.com/okou-ai/okou/issues/52355)) ([56475ab](https://github.com/okou-ai/okou/commit/56475abdfb14cbfd1169dce71c875d287f3901dd))
* **api:** retire the storage prepare force flag ([#52369](https://github.com/okou-ai/okou/issues/52369)) ([bca617f](https://github.com/okou-ai/okou/commit/bca617fb5e4249ed933f68a1821f73567f219848))
* **api:** retire the storage prepare parent version field ([#52607](https://github.com/okou-ai/okou/issues/52607)) ([85775b1](https://github.com/okou-ai/okou/commit/85775b1e8fe76598e5d231addaaa34d884c26dce))
* **api:** use the run identity for proactive pi callbacks ([#52821](https://github.com/okou-ai/okou/issues/52821)) ([2a4e72e](https://github.com/okou-ai/okou/commit/2a4e72ed7f56e190bce7eb6be86d25af11b61b49))
* **artifacts:** consolidate favorites under the library switch ([#52119](https://github.com/okou-ai/okou/issues/52119)) ([72c7375](https://github.com/okou-ai/okou/commit/72c73751a150668be57e7b1910183e1f1ddfe6b1))
* **connectors:** finish cloudflare access switch cleanup ([#52330](https://github.com/okou-ai/okou/issues/52330)) ([63cdb84](https://github.com/okou-ai/okou/commit/63cdb84069ba1c931b31fcdda7c5ba9e5d9cf79b))
* **connectors:** require a definition version for network admission ([#52354](https://github.com/okou-ai/okou/issues/52354)) ([06639d3](https://github.com/okou-ai/okou/commit/06639d323a1e5e49ee27b9e068959c2a5b34bd80))
* **connectors:** require a prepared network binding decision ([#52343](https://github.com/okou-ai/okou/issues/52343)) ([62f886b](https://github.com/okou-ai/okou/commit/62f886b3c153d007524849151a64a25de5b63d75))
* **connectors:** require network intent in custom runtime firewalls ([#52338](https://github.com/okou-ai/okou/issues/52338)) ([b1b34c5](https://github.com/okou-ai/okou/commit/b1b34c58361d1d9faf492de51d98b5bdb2e83e58))
* consolidate feature switch cleanup and defaults ([#52495](https://github.com/okou-ai/okou/issues/52495)) ([1ddf4ca](https://github.com/okou-ai/okou/commit/1ddf4cae3dea85cb389042ed5bd17281923dd67f))
* **db:** drop retired run activity and output columns ([#52741](https://github.com/okou-ai/okou/issues/52741)) ([e5c5f6c](https://github.com/okou-ai/okou/commit/e5c5f6cd8dfe29677c1897fa3e29d7b4e1052e3a))
* **db:** omit legacy chat eligibility from connector runtime queries ([#52940](https://github.com/okou-ai/okou/issues/52940)) ([d189526](https://github.com/okou-ai/okou/commit/d18952606b0d07685744293192d3628025ff5d55))
* **db:** retire claimed workflow attachment references ([#53120](https://github.com/okou-ai/okou/issues/53120)) ([7c7ecc6](https://github.com/okou-ai/okou/commit/7c7ecc63da2ce8987828f1d184c151cbe1c428ce)) [#46783](https://github.com/okou-ai/okou/issues/46783)
* **db:** retire legacy connector account eligibility storage ([#52494](https://github.com/okou-ai/okou/issues/52494)) ([4e45a5b](https://github.com/okou-ai/okou/commit/4e45a5bfae6e8804dcb4ddc1ff2721f798cb5138))
* decouple connector defaults from legacy chat eligibility ([#52898](https://github.com/okou-ai/okou/issues/52898)) ([e25cd34](https://github.com/okou-ai/okou/commit/e25cd34b9b0ab3feb48b7cc5ed7c514e0e1f2a9d))
* remove tiktok oauth connector feature switch ([#52229](https://github.com/okou-ai/okou/issues/52229)) ([b2a9ccc](https://github.com/okou-ai/okou/commit/b2a9ccca11a564fec1a586f41b998c161c824671))
* retire legacy connector access paths ([#52528](https://github.com/okou-ai/okou/issues/52528)) ([ae6bd49](https://github.com/okou-ai/okou/commit/ae6bd49322521cc28721e7c4ece63f4527cebd44))
* retire release 1 run event compatibility bridges ([#52510](https://github.com/okou-ai/okou/issues/52510)) ([869c6fe](https://github.com/okou-ai/okou/commit/869c6fef77ebcc8093fc7a921bc653a4c0037abb))
* retire unused connector access paths ([#52812](https://github.com/okou-ai/okou/issues/52812)) ([167f10c](https://github.com/okou-ai/okou/commit/167f10c886b47db8c71c79541cf659a8fb97a301))
* **runner:** require the run debug flag ([#53110](https://github.com/okou-ai/okou/issues/53110)) ([83be711](https://github.com/okou-ai/okou/commit/83be7110f987d34967677c3afefb0a1d3c6e0048))
* **storage:** retire legacy startup compatibility ([#52274](https://github.com/okou-ai/okou/issues/52274)) ([bdea7fa](https://github.com/okou-ai/okou/commit/bdea7fa7dfda4f915238ec36ec7bcc36d1eba1cb))


### Performance Improvements

* **api,app,db:** optimize chat indicators queries and realtime triggers ([#52982](https://github.com/okou-ai/okou/issues/52982)) ([62952ff](https://github.com/okou-ai/okou/commit/62952ff0b6fd60ccc8fa081ab63942d12c52f5c9))
* **api,db:** backfill last_terminal_at and read unread indicators from chat_threads ([#53049](https://github.com/okou-ai/okou/issues/53049)) ([cec0451](https://github.com/okou-ai/okou/commit/cec0451eae12b9f11405b712fa9ea4948ea7e464))
* **api:** attribute global model catalog read latency ([#52143](https://github.com/okou-ai/okou/issues/52143)) ([83f9732](https://github.com/okou-ai/okou/commit/83f97323de84807374c98baa782e2f5fcca163d8))
* **api:** attribute runner dispatch connection reuse ([#52288](https://github.com/okou-ai/okou/issues/52288)) ([8fff4dd](https://github.com/okou-ai/okou/commit/8fff4dd7062c759a95fa5f184fbce0d43ce74294))
* **api:** attribute startup tail latency ([#52115](https://github.com/okou-ai/okou/issues/52115)) ([f040cd8](https://github.com/okou-ai/okou/commit/f040cd817d28d360bc2885c6e20fc37c1b897f17))
* **api:** backfill legacy workflow bundles from cron ([#52059](https://github.com/okou-ai/okou/issues/52059)) ([c15dc68](https://github.com/okou-ai/okou/commit/c15dc6802f4eda806f212b52cc8c094157da9838))
* **api:** batch personal subscription ciphertext reads before usage fan-out ([#52935](https://github.com/okou-ai/okou/issues/52935)) ([b1107d9](https://github.com/okou-ai/okou/commit/b1107d94dbdea5a5d7be4f5bbb70e9af4e11cdcb))
* **api:** bind connector catalog slugs as arrays ([#52027](https://github.com/okou-ai/okou/issues/52027)) ([8f1ff66](https://github.com/okou-ai/okou/commit/8f1ff66db283c094439281828620a1c9d37fd17f))
* **api:** bound pending chat input scans with terminal watermark ([#52900](https://github.com/okou-ai/okou/issues/52900)) ([6accc22](https://github.com/okou-ai/okou/commit/6accc225d241e8f4db3b4c726c53e9f9f31b7be1))
* **api:** index event workflow automations and optimize github webhooks ([#52942](https://github.com/okou-ai/okou/issues/52942)) ([dcabf0a](https://github.com/okou-ai/okou/commit/dcabf0a4af18b8a233cc03c4e691425bb8b16464))
* **api:** prune presigned url cache hourly with a single indexed query ([#52964](https://github.com/okou-ai/okou/issues/52964)) ([e391a66](https://github.com/okou-ai/okou/commit/e391a66016240ab08e8d99163c7823feec81d098))
* **api:** reclaim stale Runner registrations only from cron ([#53121](https://github.com/okou-ai/okou/issues/53121)) ([7b1e4f7](https://github.com/okou-ai/okou/commit/7b1e4f7715c9cc216f0a424a835a023a7921b770))
* **api:** reduce runner dispatch gzip worker submissions ([#52003](https://github.com/okou-ai/okou/issues/52003)) ([7e98f0c](https://github.com/okou-ai/okou/commit/7e98f0c8a39a84930712e8d16569752cdf655682))
* **api:** remove per-minute search convergence full-table count ([#52308](https://github.com/okou-ai/okou/issues/52308)) ([2739dac](https://github.com/okou-ai/okou/commit/2739dac34e5f9ac263212dcde3733eb6bf65ce15))
* **api:** serve proactive suggestions daily after a day without manual use ([#52813](https://github.com/okou-ai/okou/issues/52813)) ([05cdf74](https://github.com/okou-ai/okou/commit/05cdf74b85c090509979ba70dcd7f449d0f2ce0e))
* **api:** sign isolated bundle URL misses locally ([#52146](https://github.com/okou-ai/okou/issues/52146)) ([d587ae6](https://github.com/okou-ai/okou/commit/d587ae60873fa43909538a4521c28b68cd01c408))
* **api:** skip typing checks for runs without delivery targets ([#52291](https://github.com/okou-ai/okou/issues/52291)) ([1ab373d](https://github.com/okou-ai/okou/commit/1ab373d8079efb8ef4819ce7bcaa8546d5b61469))
* **api:** time chat source run authorization reads ([#52919](https://github.com/okou-ai/okou/issues/52919)) ([90d8841](https://github.com/okou-ai/okou/commit/90d884194558478a6e483149b4caf215cc94af92))
* **chat:** coalesce in-flight chat event syncs and honor syncThroughSeqId ([#53029](https://github.com/okou-ai/okou/issues/53029)) ([e0534f5](https://github.com/okou-ai/okou/commit/e0534f501b587f65b9074100242e0a4975d5a1d3))
* **host:** reuse deployment-scoped asset grants for one hour ([#52921](https://github.com/okou-ai/okou/issues/52921)) ([938efaa](https://github.com/okou-ai/okou/commit/938efaa06afd3267cdefe4b1bd3745a5abb95b6f))
* keep hidden threads out of chat search and the sidebar ([#52859](https://github.com/okou-ai/okou/issues/52859)) ([9b6bf20](https://github.com/okou-ai/okou/commit/9b6bf20786e46c5423f7c5daa4b6bcae8d7be55a))
* retire legacy workflow bundle compatibility ([#52168](https://github.com/okou-ai/okou/issues/52168)) ([9649aa2](https://github.com/okou-ai/okou/commit/9649aa26baf363f575e45ab98c81a891ea7cbdec))


### Dependencies

* The following workspace dependencies were updated
  * dependencies
    * @okouai/api-contracts bumped to 2.161.0
    * @okouai/core bumped to 8.906.0
    * @okouai/db bumped to 2.80.0
    * @okouai/pi-agent-runtime bumped to 1.52.149
</details>

<details><summary>runner-rs: 0.256.0</summary>

## [0.256.0](https://github.com/okou-ai/okou/compare/runner-rs-v0.255.15...runner-rs-v0.256.0) (2026-12-03)


### Features

* implement release 1 run events, activity pull, and integration heartbeat ([#52348](https://github.com/okou-ai/okou/issues/52348)) ([a5bfba1](https://github.com/okou-ai/okou/commit/a5bfba1551a7147bfbec409df8e2fff9fbf3fc0b))


### Bug Fixes

* **python:** honor break exits for statically true while loops ([#52406](https://github.com/okou-ai/okou/issues/52406)) ([d4c17cf](https://github.com/okou-ai/okou/commit/d4c17cf432cb1989d3c62cfc47db86fd16c6e2ab))
* **python:** honor evaluation order in flow metadata defaults ([#52978](https://github.com/okou-ai/okou/issues/52978)) ([69bd70e](https://github.com/okou-ai/okou/commit/69bd70e2d655e3c7fa972cd3a97e54dba8fc07f0))
* **runner:** add the python command to sandbox templates ([#52050](https://github.com/okou-ai/okou/issues/52050)) ([afd9084](https://github.com/okou-ai/okou/commit/afd908479ea1ada81f0d2ab7a928433f5ee531a0))
* **runner:** hold the base-directory lock through status writes ([#52533](https://github.com/okou-ai/okou/issues/52533)) ([25be3b1](https://github.com/okou-ai/okou/commit/25be3b111fd8e989506afdff9cc13e20f0119c92))
* **runner:** ignore superseded usage flush timers ([#52409](https://github.com/okou-ai/okou/issues/52409)) ([4b559f3](https://github.com/okou-ai/okou/commit/4b559f38251d3d0b27496b23cfff4285cec2e8a8))
* **runner:** retain snapshots referenced by attached config arguments ([#52433](https://github.com/okou-ai/okou/issues/52433)) ([41558b8](https://github.com/okou-ai/okou/commit/41558b8f43d0f600f6a33d7bf00e1d30c80ba9e1))
* **runner:** return completed responses from retired HTTP pools ([#52997](https://github.com/okou-ai/okou/issues/52997)) ([b054bf2](https://github.com/okou-ai/okou/commit/b054bf204d3d7d7352ab593625717f865ffe2c19))
* **runner:** skip directories during job log gc ([#53011](https://github.com/okou-ai/okou/issues/53011)) ([db79260](https://github.com/okou-ai/okou/commit/db79260ded2b259c4cece6e33bb2e0489088ff93))
* **runner:** skip gc accounting for logs already removed ([#53008](https://github.com/okou-ai/okou/issues/53008)) ([3c8d85c](https://github.com/okou-ai/okou/commit/3c8d85c6d34dc8136805db40a70d5ed98ddbbf20))
* **runner:** unblock local submit exit when active input is disabled ([#53020](https://github.com/okou-ai/okou/issues/53020)) ([079facb](https://github.com/okou-ai/okou/commit/079facbd5df0f0a3534d37a5ae7eae35bb090a84))


### Documentation

* **mitm-addon:** clarify the content-length fallback limit ([#52973](https://github.com/okou-ai/okou/issues/52973)) ([13cee6a](https://github.com/okou-ai/okou/commit/13cee6abe5dc75d24ff2bca39da85e9e2f51187e))
* **python:** clarify auth.base admission handoff at coroutine entry ([#52407](https://github.com/okou-ai/okou/issues/52407)) ([8a2a976](https://github.com/okou-ai/okou/commit/8a2a976b1f4acaee54933322c45fa05b16a538c1))
* **python:** clarify websocket usage reporting lifecycle ([#52972](https://github.com/okou-ai/okou/issues/52972)) ([acbac07](https://github.com/okou-ai/okou/commit/acbac072002d4dfd53ee782cd29f691e5036e25c))


### Refactoring

* **python:** decode connector intent from the validated raw header value ([#52992](https://github.com/okou-ai/okou/issues/52992)) ([bcfdedc](https://github.com/okou-ai/okou/commit/bcfdedc9f7abaf57486551a55a8c1e9d195431cc))
* **python:** keep model json transport selection in the response dispatcher ([#52994](https://github.com/okou-ai/okou/issues/52994)) ([616862c](https://github.com/okou-ai/okou/commit/616862c927bc6c17e7a00c073513e18f58283d8d))
* **python:** own metadata alias stack scopes ([#52846](https://github.com/okou-ai/okou/issues/52846)) ([cc15ffe](https://github.com/okou-ai/okou/commit/cc15ffe0e04380cdd72db08e4b7caa5fa3f1d0a0))
* **python:** own metadata exception collector scopes ([#52360](https://github.com/okou-ai/okou/issues/52360)) ([01c33bb](https://github.com/okou-ai/okou/commit/01c33bbba9665eb1a1180f929fc3152cff81c7fa))
* **python:** own metadata loop control collector scopes ([#52735](https://github.com/okou-ai/okou/issues/52735)) ([751bb37](https://github.com/okou-ai/okou/commit/751bb3786dd92948957f3c56c8d16105513d0e6e))
* **python:** read content encoding once during usage inspector setup ([#52999](https://github.com/okou-ai/okou/issues/52999)) ([5fd88f4](https://github.com/okou-ai/okou/commit/5fd88f424716fa05e4956d21505676f67c6158bc))
* **python:** restore metadata comprehension traversal state ([#52877](https://github.com/okou-ai/okou/issues/52877)) ([ff75c0a](https://github.com/okou-ai/okou/commit/ff75c0af019e147630c1f64cc159a6e18ad76135))
* **python:** restore metadata definition expression shadows on exit ([#53033](https://github.com/okou-ai/okou/issues/53033)) ([0aafce6](https://github.com/okou-ai/okou/commit/0aafce698785a6ff21af2e528a0af1fb4c140eaa))
* **python:** restore metadata visitor traversal state ([#52922](https://github.com/okou-ai/okou/issues/52922)) ([dd6e1ef](https://github.com/okou-ai/okou/commit/dd6e1ef24f562fe4fc0aa5ed69844add10b84ca8))
* **python:** reuse validated catalog response headers ([#52414](https://github.com/okou-ai/okou/issues/52414)) ([dfe629d](https://github.com/okou-ai/okou/commit/dfe629d60fda616ae3471b05c39da89f557951b8))
* **python:** reuse validated firewall rule paths during proof compilation ([#53004](https://github.com/okou-ai/okou/issues/53004)) ([ffbd238](https://github.com/okou-ai/okou/commit/ffbd238d004a00642b0de6ced13c255a5c45f381))
* **python:** share abandoned model inspection coverage ([#52660](https://github.com/okou-ai/okou/issues/52660)) ([f3fe9a4](https://github.com/okou-ai/okou/commit/f3fe9a443a8c84abbe3b7baaa04fbb1cecaf403f))
* **python:** share definition expression alias restoration ([#52232](https://github.com/okou-ai/okou/issues/52232)) ([6a0ff08](https://github.com/okou-ai/okou/commit/6a0ff08a51a4657a64d579f4d583961cf5f18b6f))
* **python:** share finally transfer for metadata loop exits ([#53094](https://github.com/okou-ai/okou/issues/53094)) ([8d5e83d](https://github.com/okou-ai/okou/commit/8d5e83ddcc5470b501fd024fd4ada62fa4b1cf31))
* **python:** share metadata assignment expression target scope ([#53080](https://github.com/okou-ai/okou/issues/53080)) ([ef9bc1b](https://github.com/okou-ai/okou/commit/ef9bc1b4ec047f3046055fd5985da016c16794b8))
* **python:** share metadata truth test traversal ([#53139](https://github.com/okou-ai/okou/issues/53139)) ([956cbe8](https://github.com/okou-ai/okou/commit/956cbe876d2b8d93931067c5a2485cde2e02f0a8))
* **python:** share required json number suffix scanning ([#52319](https://github.com/okou-ai/okou/issues/52319)) ([0143126](https://github.com/okou-ai/okou/commit/014312639f4cd802e2ef51fa94d0d50f4b138c55))
* **python:** share usage webhook json encoding ([#52503](https://github.com/okou-ai/okou/issues/52503)) ([d8c3bdc](https://github.com/okou-ai/okou/commit/d8c3bdc3ea1011f396141b59b16ac86ea87b86ea))
* **python:** share x billing endpoint classification ([#52266](https://github.com/okou-ai/okou/issues/52266)) ([104e0c2](https://github.com/okou-ai/okou/commit/104e0c231b1fefb2b512f644ff7e4bb1b1f4b9fb))
* **python:** unify rejected idle connection cleanup ([#53062](https://github.com/okou-ai/okou/issues/53062)) ([461f120](https://github.com/okou-ai/okou/commit/461f120d93f5b3943e7387826b29d8485a183ef2))
* **runner:** centralize catalog result publication ([#52167](https://github.com/okou-ai/okou/issues/52167)) ([c3d877f](https://github.com/okou-ai/okou/commit/c3d877fe58fb227971919e91e91590c6ee1d5871))
* **runner:** make websocket inference admission explicit ([#52144](https://github.com/okou-ai/okou/issues/52144)) ([f35926b](https://github.com/okou-ai/okou/commit/f35926b4b8b79340e7ad809687869a1722f20fdf))
* **runner:** own managed json slicing in the preset document ([#52081](https://github.com/okou-ai/okou/issues/52081)) ([281393b](https://github.com/okou-ai/okou/commit/281393bf70996fb02be6c035ccd442c08f35151a))
* **runner:** own retryable usage batch identity in delivery state ([#52182](https://github.com/okou-ai/okou/issues/52182)) ([822d7d2](https://github.com/okou-ai/okou/commit/822d7d2946f3a7b55bad60d5fe64e23a37305ab0))
* **runner:** share guarded idle interrupted transition validation ([#52026](https://github.com/okou-ai/okou/issues/52026)) ([fea9ced](https://github.com/okou-ai/okou/commit/fea9ced40ef7f1e63b5eb0719e7ac771617bac5a))
* **runner:** share guarded idle monotonic tail checks ([#52175](https://github.com/okou-ai/okou/issues/52175)) ([e386933](https://github.com/okou-ai/okou/commit/e386933a56123608c6445f72f1e0cf838edc5fb4))
* **runner:** share http zlib wrapper modes ([#52191](https://github.com/okou-ai/okou/issues/52191)) ([b5d70af](https://github.com/okou-ai/okou/commit/b5d70afa951b3e5c2520810ae4ee70df4ccc5731))
* **runner:** share oversized websocket history filtering ([#52126](https://github.com/okou-ai/okou/issues/52126)) ([f9f9719](https://github.com/okou-ai/okou/commit/f9f9719ca81b6b76d80cc1b48349da2d72e0d3d2))
* **runner:** share required service instance lookup ([#52135](https://github.com/okou-ai/okou/issues/52135)) ([646b6dc](https://github.com/okou-ai/okou/commit/646b6dcf056711a68ab5cf695f2f4ccb041d1f4b))


### Performance Improvements

* **python:** index firewall authorities before path analysis ([#52430](https://github.com/okou-ai/okou/issues/52430)) ([13acc57](https://github.com/okou-ai/okou/commit/13acc5739cb7b86462405b0d06d5bd32f0d9aad1))
* **runner:** defer outlook identity lookup to graph batches ([#52426](https://github.com/okou-ai/okou/issues/52426)) ([e389a4c](https://github.com/okou-ai/okou/commit/e389a4cbbc7e317a90610450569625a88db72b5d))
* **runner:** send debug agent events directly to axiom ([#52868](https://github.com/okou-ai/okou/issues/52868)) ([cf4792e](https://github.com/okou-ai/okou/commit/cf4792e3f581b65a691a24eaaa89a535e7a737d4))
* **runner:** skip exact depth scans for shallow codex model catalogs ([#53000](https://github.com/okou-ai/okou/issues/53000)) ([302c8d9](https://github.com/okou-ai/okou/commit/302c8d943da55879d4d010fdbd349b76c8f46cc9))

### Release Dependencies

* Release of `turbo/apps/cli`
</details>

---
This PR was generated with [Release Please](https://github.com/googleapis/release-please). See [documentation](https://github.com/googleapis/release-please#release-please).