import {
  findColorSystem,
  findDesignSystem,
  findImageStyle,
  findPresentationReverseTemplateResource,
  findPresentationRunbookResource,
  findSkill,
  findTemplate,
  findWebsiteTemplateResource,
  type RegistryEntry,
} from "./resource-registry";

interface PrivateRegistryResourceArchive {
  readonly storageName: string;
  readonly versionId: string;
  readonly sha256: string;
}

const CURRENT_WEBSITE_TEMPLATE_ARCHIVE_VERSION_IDS = {
  "template:black-slabs":
    "037045074360d1e6b499fc37a4c5cad208dfd79e59a53bdea78910c5fbe9f2f9",
  "template:black-slabs-v2":
    "3a7ccdd16e0c710cf20a0deddbd02d3a58a8125d2b3542648bc261bbaf9c5c91",
  "template:blueprint-grid":
    "bbe1a91664e813adf179071713b159fbcd25c42fe9d06860f2ecaea907b06d2b",
  "template:blueprint-grid-v2":
    "c86f579ecca5f29d45eab19ae19157bdc9a9bc14c99cdbf8611b86aaae3aea70",
  "template:coastal-hotel":
    "dfcc93538a28f4dd902e82908991c3ed1ee4657f81b12e425ca3469b0bf67af0",
  "template:coastal-hotel-v2":
    "7c13e39abcabf4cb31bdecdac80e096d6e039367e23c55ca0c3e6647d8fb3583",
  "template:dot-matrix":
    "fe4915d7c67bfc7e259192072647f62cb064066b0854a84e7fa7cc85bff43112",
  "template:dot-matrix-v2":
    "9a8977088b02b43d15654674571a88c0128b29076bb8e837d47ddd3a6ea4fd6a",
  "template:frame-stack":
    "e9675a20ab0cc0c3970a21ef88716fd5f6f774bf7107739181d1545d6c39d466",
  "template:frame-stack-v2":
    "cb8cf528ebfce90e6f78081fbaee0029f2790ff5398ffa0642a6c30c8c1e0c1b",
  "template:frosted-scatter":
    "2954955f13a31eeb5a9b5cf69c6c170a92c328ed807eed8573bbac52685e2b16",
  "template:frosted-scatter-v2":
    "7cab5008dbe877dd5ac43e3511d06109d101dda389bbdcc4589396ff495d9d41",
  "template:gallery-wall":
    "8a2ca4ee5c50294cf54053fc29122196b4265fe5955eeec86bd0967778b86033",
  "template:gallery-wall-v2":
    "c208b3119387422c4487d1a9a6f3c8f1618d0ee77dcfd51cbe26e6b4092cb002",
  "template:glass-bloom":
    "ad5b00f8a2ceb176aa7de7906345d18ab798d0b6835d86ab1e58bfa033822dee",
  "template:glass-bloom-v2":
    "fe6ac8450b6f822707c3e38c2705b2b88828c9226befa090086dc53635d9f9b6",
  "template:serif-stack":
    "0dcd6eccf59e23d06c2f4653f001db9bb58b443a0ca0d4bfbd3e411a69ea781d",
  "template:serif-stack-v2":
    "e61f178818ccf31a0676ca0183fccbaef3019972adab592d8a5ba17287f54f65",
  "template:sticker-pop":
    "1435824e871307371108ca9176b8e67dfe1ba4538d52abbf6e6b7b196f5393ad",
  "template:sticker-pop-v2":
    "d358cbcd29fc725fc282f4675ebba533fd60af564038d8efa0d4a057a29aee5b",
  "template:warm-cards":
    "1ca8a11a520ed6225a32634fe3f2b0f443d10c28f64098f0f1bd0a795a62f16c",
  "template:culture-stickerbomb":
    "ca76b8c8ab2b4b061fa1b671041f3b7823bbf837870829d893cded5d43c919cf",
  "template:hotel-daylight":
    "65716cc552d027f76c097ce17c75e3f78ab56c32c62ca06046f5890a7b5687cf",
  "template:hotel-cumulus":
    "61abeb93c7b5f94a15071f54947bb1be9765a1af78c37575bbaf3265c9a51f7a",
  "template:restaurant-roundel":
    "d0dfaad74047b7d418c330cd61edf41d8c266b1f7f5167cc4b4deb94155e63e9",
  "template:beauty-riot":
    "c79bf26da6cc6d2a4a8e5075e9f5521509bc392b248163242a542d1db1184d9e",
  "template:health-monochrome":
    "e1b76f35516b12620ebf97d28b010cda9b532235464b4cad8d89ce882aab7d11",
  "template:professional-halftone":
    "9ab0fc24c9b67c66d09e87288a5b0d3453c06bf449175cd5c4fd5c01635bfd24",
  "template:realestate-axon":
    "076556354e9d1d639a9a15dd49fda50e9283b2adc2d46bbada23eb2e0237487e",
  "template:creative-orbit":
    "8754f933103f14d63d334126119f5305e5a205a26c07cc75b3ea7f852c79d104",
  "template:creator-signature":
    "05df014954b251975da457454ab3141fd0f932baf82778addf45616698e047f5",
  "template:consumer-ember":
    "ade5b6259f97638b7fc61191bf5256bcffdd528d9b3c0b78f0bb12042c02a227",
  "template:events-cobalt":
    "f7d18cf4c2fb93c2f67a24981a8f015c5f4b86022e55584de4562420baf919e6",
  "template:saas-glassline":
    "7fcd6ec935ad06d3ab02064cbf747fea94e02604ff4a427e80f2ee19a14dce60",
  "template:beauty-mistgallery":
    "bd9a86a6db4f1bdb84339559d6bba7fc2202a88d87dea701e802e3350057e380",
  "template:consumer-limelight":
    "c4daf0f1680886461e13e7b8283ff2fa5dce5b4945bec7fb9f1f0bb93da29646",
  "template:creative-driftwall":
    "dde1d5cf77942cc24b445579f6b453d526c698dd574cbdd04a892ba3e8f08158",
  "template:creative-tearline":
    "be1adf943e27d1d66e32cb5753f2a37dc7d94aaa4ea543b8470c97239a9ac709",
  "template:creator-posterfield":
    "b70b193d190bdfa191e54ab1cacf6f5acf06d46776455b5d771b37ce9fc7ba1d",
  "template:culture-stillwater":
    "1c4c2350ce7822520dbdd1d11bbe06a3166a1766edb810cdcbe355677ea336f0",
  "template:culture-understory":
    "1963531a0b1536a4e7cf49d5a215f6b5456ea3fa6eadd236c8b51ffa522826dc",
  "template:events-bigtop":
    "a187ebcd0238095ec513fdf6dd18766c803fdb5d614b42a5d2da676151247de0",
  "template:events-frieze":
    "871e425fee1d2f6f4f337e73c83d327654e2a779fba1d54a6cfcf1cc6506ebe4",
  "template:health-nimbus":
    "771e02234812c57faf046c896d37844403bb18df15cb27ca4b4c44066f13d26e",
  "template:professional-casefile":
    "87aaf1e9769b3b0dffc771e41920462a23f229b682544af3093a63c9408a2782",
  "template:professional-tessera":
    "acffeece69691052f5a1fc4d82f6b471eca67c5dff9027e65efe5455e8ed8a56",
  "template:restaurant-stacker":
    "b4922432d41be895740288f1852abbea1abe344d4ada83a0e2cc015f2310861c",
  "template:warm-cards-v2":
    "f587c890c6db593a4cd102cb863f2484868277200d5630b40712ee8b2ded3153",
} as const satisfies Record<string, string>;

const PRIVATE_REGISTRY_RESOURCE_ARCHIVE_VERSION_IDS = {
  // Presentation reverse-template guide from okou-ai/Template-artifact@7daba24.
  "skill:presentation-reverse-template":
    "ec707d2338ddec36a4b413ba7fe58c35987b2b85b2a8ecd441add68dcc1472e7",
  "color-system:bauhaus-primary":
    "26c34a2a33a5c7b751b6741da5e4013020d5dbe138e60f5b3a444f4a5d3a351b",
  "color-system:berry-pop":
    "a9e00d18e3042262affb0d1396bd010aa8fa548f6b89e8ae1d634aec37a955b7",
  "color-system:carnival":
    "112848d050081ddca2d8ffc57a685906998a7073ddd7585cc4d94f9060b439b8",
  "color-system:citrus-fresh":
    "556f9d77f9aa835475b423639e8d642f6e63d5c66f7a4b5b954a37c058292b30",
  "color-system:coral-studio":
    "15103787a715de87210ed905a7e35e76694a7a33f3c1a2d734ea54239fba1280",
  "color-system:forest-editorial":
    "24cc3c0b4062114e877221d0f50bde4de00c90838d7a54f6013c9038bdd2e19d",
  "color-system:gold-luxe":
    "b4c5af7c9bddc8ef1e47d681fadd678852f3b4dc7a9eafd749eca54ba60acbe7",
  "color-system:mauve-dusk":
    "181f5d2ee8dfd765563b891693dc145f77a313013f788c799bfefadc231bbcf8",
  "color-system:midnight-mono":
    "a9cfc3533f23d04b48e7270a45f4577c5e055509bad35118a23a14ad8c52345b",
  "color-system:mint-tech":
    "19bf57aae59ef94b0cb18dcfed6d5ab6d55b3d38f7196c704e9301351820db8d",
  "color-system:mono-ink":
    "cc135f036e03e30773d2e01739ed93e0b578f501f44019114e4674bd6a05d932",
  "color-system:nordic-frost":
    "a1b0f1018d46dabfb004c933f6a557b43498e8c957e8d5fe1375ab8d1699a9aa",
  "color-system:ocean-deep":
    "c848d3aac65c0c9a8f749c61a5aad5f634cf5d7d75d78f1080a45530d3bfdc78",
  "color-system:pop-art":
    "82d9330442d86f9969748acf12fd964e9999cad0089b441f57df708cf43ccf79",
  "color-system:prism":
    "45c23078172e802ed40e81922b072407bb6a19bf839d5e5be2431d30cc9190c9",
  "color-system:slate-corporate":
    "c082c9a8e96aa2c29720e8b06eb827d56f10b0fa5db05112f65cd3a251b65b49",
  "color-system:sunset-maroon":
    "d2bde0b6b2dc8d23342040458315eab71fedebdfc4e278ca1de7255eeac6b7e0",
  "color-system:terracotta-clay":
    "f23a7edd4705fcf7b8086da55553a601194bcd857be15de7072128ff916a03ad",
  "color-system:warm-sand":
    "e9ea329a25491e347cb3c1156735201a4ff7f8a299dd8990b024d31854b49050",
  // Poster packages from okou-ai/okou-skills@3cb6341.
  "image-style:swiss-modernism-poster":
    "fa4261ce0de945767e4f699f6d249a1d2fe0f99aa8e10ca561e72d51600fd9c8",
  "image-style:bauhaus-poster":
    "1f2f7cbcd671ec74d4df0f31184d7e9fed377a57057b3c61e5254036c5301cd0",
  "image-style:brutalist-design-poster":
    "99c1458755e7da1fd6fa33946e7ef27b258fdc4084837f82691dd4008c46d64a",
  "image-style:risograph-poster":
    "0d7c8efa88c1fea0a2afc405ceff1a3d6462babb11f026d877af328b22d61295",
  "image-style:art-deco-poster":
    "ac1db9de9fc0851a7b9b890a253ee07d5fa50fd41e260db818fdecc4d99d0fa4",
  "image-style:mid-century-modern-poster":
    "459488a6782530f1264d4faf6d4789079c30c547646ae80adc800e33c1ac5853",
  // Poster packages from okou-ai/okou-skills@d0bde37.
  "image-style:punk-collage-poster":
    "e2d5a3f6937aed80af55e743498ed8a405ad2ab050d6e6949a8db76bba973b40",
  "image-style:pop-art-poster":
    "95998c6ab6fb823905189d00114e01239390be26e95e47b5b9ce80b00452002d",
  "image-style:japanese-minimalism-poster":
    "0cb1994718cf8edf71a120aef87063d2f6647265a8238ade4da9f76da3a7a52f",
  // Poster packages from okou-ai/okou-skills@17ce450.
  "image-style:ukiyo-e-poster":
    "ef3b18ef96d4b6af9ecf8161f8f6c4b6351a14089ff90f825744667d415af002",
  "image-style:surrealism-poster":
    "3afa97ba991d65483c82e9cb74cfa983c8517776c0f56e943bf40e4b1727093b",
  "image-style:dark-gothic-poster":
    "2528fb2727dd889c180dc409e98ac4b47f2d532ee4c73f2bf6e290f9040d64b0",
  "image-style:kinetic-type-poster":
    "553c48664299f5d9e59ec55e1bc2e04de2a897facff8f4df4055ed2623177334",
  "image-style:cyanotype-poster":
    "d5c14ca2a0e9d616229c789e79ef134b8d67fcc18c273185faad088b4341c1c7",
  // 3D & Technical from okou-ai/okou-skills@f0e0607.
  "image-style:exploded-view":
    "7078e2b1d5e0fa9663ef4d8b5550519610217bd423827bff4d8c987ecaf0d773",
  "image-style:technical-blueprint":
    "3711108ce36f4bcbb665e4c90b8a753e5766335a2819c1d4daaf418df691df83",
  "image-style:wireframe-3d":
    "b70ff6dc2ed3bdd365f19f457597473e42732ffc0a2efc17ab89d6cd72338b8f",
  "image-style:cutaway-view":
    "b178d2cae79b6e796b03bb06d4e3cd9da7235768c4ac113bd00f4ec3ecbc1853",
  "image-style:flow-visualization":
    "d413fc8ffffe154d578c091c0741c61b9b82243b7054ddad71e78c62e4d21985",
  // 3D & Technical (06-12) from okou-ai/okou-skills@98d5056.
  "image-style:point-cloud":
    "1881f7a14a1c4f8493dd300831aa7bbd6577e8d3da1a14bb0ba59f2024046f84",
  "image-style:clay-render":
    "402126a8c56143bf69bf3cbe1ed574242780d31a186f847e69b3118b51062b05",
  "image-style:x-ray-view":
    "5b5f9c43119a0b58698086661334076a6e16c3ce663915c0be822f718306ea7b",
  "image-style:parametric-design":
    "fefa3cbe26be0b13d4f1595de281aa6c10198dae38ae7f518f957dc08becd6a5",
  "image-style:low-poly":
    "b13601b81ee0272423a40575479081565bbdc14451bbc4e5e81dff5d72132796",
  "image-style:voxel-art":
    "1a5d4046dd5b0164537cdfe604878c3a6f184f27eb79a83fb04c2528136df45f",
  "image-style:topographic-map":
    "7b574c0aa5891384a5abe2d6c9728fd2bf00fa1accb31b281d221ada62b22006",
  // Product & Material from okou-ai/okou-skills@d523e1c.
  "image-style:precision-minimalism":
    "5452a73c64d1df3e59cc880688eafc3994d4c6240cd73acb36c7b186606a0a82",
  "image-style:functional-design":
    "fa68ab97021d58fdcf37d666b3e5827dd2cbc9bbdcf9bd727fe2e0ad293bd49b",
  "image-style:glassmorphism":
    "250c6c6a12bef514b49e79d47194f2cdc62f393af20d2ef599ef8973842106d1",
  "image-style:cyber-minimalism":
    "f30952edd6dc6a2023ca3ea21c73a8e1e92f12f9547e8f4aa236ffb72d6b636a",
  "image-style:screen-print":
    "6f563d0a8287e9537e8b2bf0c614a85aa8536f44a6ec0471c90b8e2ce6c942f9",
  // Material & Finish (Product & Material) from okou-ai/okou-skills@1b420f7.
  "image-style:liquid-metal":
    "4744cc9b4914268746e89e4dc054e679e2b17c77e07995307fdf74a6aeb99c1c",
  "image-style:anodized-aluminium":
    "936b8cc2d22426892c5928a8f95ee3e92595ada9d8d61c8479478bc746bc804b",
  "image-style:brushed-metal":
    "86176f6cddd45991f99436866a53f17130a4911ef44b5fae6de75050ca693c72",
  "image-style:glazed-ceramic":
    "8c2c19a049e091bf7e45b8546908b62277f882c1de4e1bc8e8743705047baad3",
  "image-style:translucent-resin":
    "5c8e4960c0fe56af86904b08eb719b25cfc97033bae10af081fed6ee8aa29f6b",
  "image-style:fluted-glass":
    "036f2c003b8d26344a37d1670055d5d736d4c9a56bb7db23b10c153eeb72993b",
  "image-style:soft-textile":
    "be97fd0ab8d3b3f72ae56d1c426dbe34330b9f0ba6886774e64848c111a70f81",
  "image-style:carbon-fiber":
    "eff8b92dfdffd82c73a1c25bed6f8e09fb1ca952e53ae7ad0f1f4547f753603f",
  // Material & Finish batch 3 (Product & Material) from okou-ai/okou-skills@c4a66a9.
  "image-style:natural-wood":
    "df6882bc2cda8be93509cac24afd8a754d66f4e1ad90e907e72936e395906490",
  "image-style:grained-leather":
    "2bea129a15943e97558c9a467d4dbe6dc59f00a7ef82bc5d1be4ec72fe89640b",
  "image-style:frosted-glass":
    "01d383d306d5b265684dd97bdd419aee28756fc34d2703c02fd3c72edf7949fe",
  "image-style:silk-satin":
    "fa16cb1c08a1e8abea4b8455d3d44bb89d6fb1e020e49088e58c6bc1890ea254",
  "image-style:pearlescent-finish":
    "ee982a90a7ce1f7985e4f555e70f29990771fe45723ff6c4d66425ec8c8f79a2",
  "image-style:embossed-paper":
    "972f67bdfdbc216b4c0d3f42263b464cdb5f04797feb45de3d1d28856ac46599",
  // Emboss & Deboss from vm0-ai/vm0-skills@e696652.
  "image-style:emboss-deboss":
    "e84748dd61e087cc15f12d9f9ecf19d68de790d747e0075b3f9bb6be38975e95",
  // Image style packages manually published from vm0-ai/vm0-skills@45e237a.
  "image-style:cozy-parlor":
    "b6ce5ecd7207360f6929616daea4c054aa9583ee24ca64eeb7d5aca5c9767db5",
  "image-style:crowd-ink":
    "3389f30fbdc8248c5885ab94edb667a3d7fb4a17018162233bf0ca6c4d5e72cc",
  "image-style:editorial-flatfolk":
    "d03620d739815baca2764e9fa3ea520a639d0487988c47f58bdb17fca61fd80a",
  "image-style:endpaper":
    "72f75194d1e27bf5b9222473a74c63fe27ca700e435c4e47cb7642d44d8f1297",
  "image-style:flat-poster":
    "73292de49674ba797b2f86b3babb14b899ba5e7047c9f13dc63fce52c81d04aa",
  "image-style:folk-muse":
    "3446e78cf337b24dd1a5a6530fe2926b7ca6b153b7393be338b782b633543cdc",
  "image-style:folk-storybook":
    "96a309a4bc6ddf6fdc30488a0a74e576a0a7f1ebbae2da14b08a0dd9cc02b9d7",
  "image-style:grain-poster":
    "771417220bcea158f9729e15b085de61aeb0d771d5dd39ca6e63711a8b47c4e5",
  "image-style:grainy-duotone":
    "21b5f3f0f6ec7d32ba3e1c8ff49048c481327f484807c093465824c0fbbf26c6",
  "image-style:iberian-vignette":
    "7e875c6fd6f154d87aa27d0aceb69dbb36fe084299642d2d3ec0c24fdb2dd730",
  "image-style:ink-mascot":
    "408ab314cc262395fbd6d257cb981976327a5b6a2742d62b3646b9dc49c7df07",
  "image-style:ink-storefront":
    "ec8d871a9739e6d276b058336904b6a95bdc0ec56de5de91b40bdd8cc910277b",
  "image-style:inkdab":
    "40e1663067c705935086ed61d8e7610da32b4dab707b92e3dc1a3a60fdc44dbe",
  "image-style:inkstomp":
    "035a7fe17aef573086f24552de23363adc39f51b28d2b5415a59da4fac83a98a",
  "image-style:iso-scene":
    "32b295fff8931cbc1db4754b481ee432e70119da22f32881ebab180479c7a6f8",
  "image-style:jade-blockprint":
    "5a1103c33434979c4ce997da0e2f66cb8f90ba598d20b319b09e47d8ec2af289",
  "image-style:light-pop-portrait":
    "77eafa06066c0f8ebfa11af0fe83eace551db5e008378f710d3264dba45e4b82",
  "image-style:loose-contour":
    "228ad875fdad30feb0101f48db70d58a7cdcf200c07510d256a539bea292ee1f",
  "image-style:mellow-pop":
    "32ce89482cc85dc27b20ccbf57756b814f9fae88bc7cf5f5979a7b26b5f0dc26",
  "image-style:mosaic-still-life":
    "db22e147647987a182e69fba0ce1864b2f5dff5c0b5e1a6db7487b0ce22c13a1",
  "image-style:notion-illustration":
    "82d5ab3a95484702df121449dda63c086cd7ef06e9240c6620846afd5bfea079",
  "image-style:op-ed-cover":
    "c5223ade7d86bef1691d71e95286558a5ff533ca604d51d360bea20c4f250f48",
  "image-style:painterly-botanical":
    "3c6f0874686d0e021680bf28dfd81e7eb81d0eaa6b355e4732c524c5bfac3d4a",
  "image-style:papernook":
    "aada3a4b40f0989d779ee1d3b1471addca557cafd8135d0cd061932d0e7e2314",
  "image-style:postcard-illustration":
    "1fd4876ba668a0b6ff5bff0c95610c6ba8f8a87dbcebe31d91c73955358a2aa4",
  "image-style:riso-relic":
    "b3c5bd37419a0f627ee7a4c8941a4a21c351e5d4f45cec82eefa7ddaf58adfd6",
  "image-style:shadow-pop":
    "5c1179938f3bb07ca84a11b2ea4e01c3bcdd72f0383d5549434fe4ffe37b8969",
  "image-style:soft-vector":
    "ede91c010b3ac2b5bd80df9dca436ce9006acd9ac5af7f33c5590309ca7c6f53",
  "image-style:sticker-sheet":
    "a5d1fbaeeb87247996c5b6d801fb135b4b6e5f5db9a4c22f4cb58269578c33f7",
  "image-style:sunlit-gouache":
    "9156b502d879ce3f8715ec3aa309d62e46ee691d5f86d5a8355f14aec90b4d3a",
  "image-style:tiny-wanderer":
    "f728fa4248d2da8ba9be92c14266059c613952e5d8d6e5b2e3a73fe8bacced55",
  "image-style:vm0-illustration":
    "820d2e2ce81805d935e4098d5b6f2899967c2ad5c0af4586f794010c6db66966",
  // Presentation runbook packages (self-contained per-template archives).
  "template:html-ppt-ambient-runbook":
    "0b6cd55883133129fdd54e2bc8877e649f1a1c5bd88d6674638d742db1f5bfae",
  "template:html-ppt-cmf-anodized-aluminium-runbook":
    "dca0ccccb0413f77f49a31306c2d2589c07cdc7cce8eb83d83f7f2216a7b3c5b",
  "template:html-ppt-cmf-brushed-steel-runbook":
    "6bcf76bafba48eec02c62d54320f6718a0613f49d7956587167074f05dcc5f30",
  "template:html-ppt-cmf-celadon-glaze-runbook":
    "bc509431f4d10b7059b2792626b1cf2713bf6b9389dd0f367f689e4fea825be2",
  "template:html-ppt-cmf-cnc-chamfer-runbook":
    "17afe0c7b9bb73986d4ef8ce4aa3b873bebe4b849b731489fdf038105dbc3b61",
  "template:html-ppt-cmf-fluted-glass-runbook":
    "dc7008d6078cdcca7abce790f33faaeca29de3cb457051cfdc6925b7ed976e42",
  "template:html-ppt-cmf-liquid-metal-runbook":
    "660728223039a1a56594414cb1e486af0db4ecccc759db9266bc3a1c6ed658d4",
  "template:html-ppt-cmf-smoked-titanium-runbook":
    "1b8591438ed94aded63bd304c2a06d7941483a7543c4eb0db5bc4fbf8275b347",
  "template:html-ppt-bold-signal-runbook":
    "3101b68feb79068ed08d451448c41833bb4033e28a30c1a006855098eb6705f9",
  "template:html-ppt-editorial-luxury-runbook":
    "0da5b85a90b02f93fa59af01a2ebdbfbdb8cc1a6afbc11ee256940bc96da1b91",
  "template:html-ppt-precision-minimal-runbook":
    "fd583fcf3f2168ca2a0419bb3ddbf0a9a873bfdbf5db1c4176682651162b6d05",
  "template:html-ppt-bloom-pitch-runbook":
    "a27d82cae6cdeb84103c70705e2a2f6193948cbdb894aaeee6d3638de949bb11",
  "template:html-ppt-blueprint-academy-runbook":
    "02077258dd6ba2d12271ffedc2d1cf6c0ac3a16f6eb9a92246a92a5419e176ed",
  "template:html-ppt-botane-organic-runbook":
    "07231d8f7259db331a7b21eb190e7d887d9e26fb1b7dcacac46c3ca018ebd9d6",
  "template:html-ppt-business-data-runbook":
    "c8b571a0e2033a8167578685431daa54ebd4e37349771a972c059eb4b18c80d2",
  "template:html-ppt-chalkboard-runbook":
    "c129f44699b067a2dcc2a80ed0bb8909ee6030471e02207b4327daa39c9bc20e",
  "template:html-ppt-crayon-runbook":
    "10d96f99628483c0316558e0e953ada3752a1081e8efa5cf5de2d7c80a535062",
  "template:html-ppt-creative-agency-runbook":
    "335fbaeab805a9a43d12aa76109b76967d068e3589abc583309bd91f46c57d06",
  "template:html-ppt-data-report-runbook":
    "7f12591d77e7f10370e719177d9bd6971bb39f70ee523db4d63f1903b5be1c58",
  "template:html-ppt-editorial-magazine-runbook":
    "cb9ab480b90d244bdad2a5558685e029179f0cbca24440f5b839645f56dba1e6",
  "template:html-ppt-landing-consulting-runbook":
    "51e83fa99ace1efecc4a9377fc568b5e0019570b0c41d07bc7e91b8dd23134fd",
  "template:html-ppt-lumina-runbook":
    "eb6caf4fef7a9c9a090619adaa9d519cfa07853ccf0187c606845f2ff45a05c2",
  "template:html-ppt-mediterranean-runbook":
    "fe5ce0928a16ba4a4648f6747ae799af84be0f168eb3d6d9df10005f24061dcc",
  "template:html-ppt-meridian-runbook":
    "0a2640e872d20da93b749b47fa530d910ae3767372de7a539e1da08fb9a86d0a",
  "template:html-ppt-mosaic-geometric-runbook":
    "c122104f5f40ab093ef7ff18fc9a7becbba21eda1834a7e4ae500e5be3bad012",
  "template:html-ppt-neo-brutalism-runbook":
    "6ef2724a5b511909c72e404b9fa6f67e0269a535eca6bd484bc73316bfd99cfe",
  "template:html-ppt-nocturne-runbook":
    "2a20b5307b01ca1ae43de4b8045dcd1be4d68c43123d34d77e10a770cc9e5092",
  "template:html-ppt-pixel-glitch-runbook":
    "109943a86459c9c1a3197d94124b7f96f85c71023f73fd9850ac3e9cc19ed3ce",
  "template:html-ppt-playful-launch-runbook":
    "e1a4b54088cf63a29f56780ca31dbfdba0ba39ff32c9a9ad14a4a470773862c0",
  "template:html-ppt-playful-pop-runbook":
    "87adf6d8063be6acd9a8aa044d2cd4359932c2dd238a6403aed03c32f11cfda7",
  "template:html-ppt-prospectus-runbook":
    "4b57858e10558e741c3577dafa7bfdef9b96a1ff9be4c7a8c3cfc6c4fc9266a2",
  "template:html-ppt-schoolhouse-runbook":
    "5968097de13a9a0dda66c464cdd744a53f2018442610775eef4630d21b74c403",
  "template:html-ppt-sticker-scrapbook-runbook":
    "16218ebefa4d55554f7db7e6d6e7f18ffe6c53e657b044db7ea69781b11c4906",
  "template:html-ppt-strata-runbook":
    "9f403b39dc7eab2db4d09ad74e1acd89201d6f982c654166af19ce6b69165fa6",
  "template:html-ppt-taped-consulting-runbook":
    "33b13adddfe94f558ed91ae235e69312b3f4fc5150ff77b6718253eaf6c69ff0",
  "template:html-ppt-vantage-runbook":
    "6e845f03b79a1c4683f9b9bfe8f018eb9808642d6cadbef9ab505d6892ab5adb",
} as const satisfies Record<string, string>;

// Temporary rollout compatibility for runners built before repinning the 26
// industry website templates to Template-artifact#230 (8c62a064). Remove once
// all older runner/CLI builds have drained after production deploy.
const RETAINED_PREVIOUS_WEBSITE_TEMPLATE_ARCHIVES: Readonly<
  Record<string, { readonly sha256: string; readonly versionId: string }>
> = {
  "template:beauty-mistgallery": {
    sha256: "37accaebf4a4116fe076baffa74e8d61ee66ca446f4de4624c961eab4795a159",
    versionId:
      "cc4bc5b9cf967b937d9caf3fd88410dd064e1f32cd10917ab7636a2cbd132de1",
  },
  "template:beauty-riot": {
    sha256: "c25e9df5995dccbe1617e422889ce819278f84b5576ef6d5393166824dfe05c1",
    versionId:
      "da8554c8d7f2253d53dd0229f0bb5a43b8911204c7bf5b9f0ee58efa3b25272d",
  },
  "template:consumer-ember": {
    sha256: "8b97795376a9122024cf072598cf871abef821b43a307a47bf421bfdd8d64f4a",
    versionId:
      "3d3d849dd521178ad547c10c92103a1d928b1e2e00024b41606e2368288280ce",
  },
  "template:consumer-limelight": {
    sha256: "42e1361c7484165acb64240d8cbabc7f443de6c3111966d4b1e19e287e7d61ff",
    versionId:
      "d73f03009217bd4572849e9b515f83e17e8c9ed37881355660b5d7fde7d13857",
  },
  "template:creative-driftwall": {
    sha256: "84c7bb7770b44b130273aa9a57022c3432547c3e523317379195002427798806",
    versionId:
      "505daa9995b1f70303206b7d3a9cfd98d7ae4a92b987ee23d698add596fbe294",
  },
  "template:creative-orbit": {
    sha256: "2028cbbfeac924e39473a7f7012a4894efce0ec6211304489f94de6132e79156",
    versionId:
      "ab142edc33d3968ca577a9ee626cb889934ae446229cd863aa29fda5e25f8c0c",
  },
  "template:creative-tearline": {
    sha256: "9699756d34e4d258784b0f6630b3eea80346ad3ab0577b77c015f6476e340345",
    versionId:
      "e27ab1d338902d87379a17d6f8051fe687e74b31215f5ea819f74d5d7e1ce428",
  },
  "template:creator-posterfield": {
    sha256: "32597279e2fc900b3c7be26fd70a206a55f39a5573c131e7dfde2a323f6e2c93",
    versionId:
      "1ff334f81051f3f5d272c3aa1331f02fbbc63259e04939e4a44fe65a3656c29e",
  },
  "template:creator-signature": {
    sha256: "13fba460a70655c1666e788fa35df1e277bec8b3c6d900f2cd8b4315934df40a",
    versionId:
      "61135fbeff24ab59f9cd61aef4f7d8cf08dc4c1c5290078195961b9b3d73a9a2",
  },
  "template:culture-stickerbomb": {
    sha256: "9cad09f5015b0435990b7d7311fd1fd7e76c09aa487b252039f64d3b6c9b5fac",
    versionId:
      "0912958b6a4cbd049a1c12fa214b07744125986716aecbe079d845004c1bdbd2",
  },
  "template:culture-stillwater": {
    sha256: "c53cdecfec129dfd2e27fb5116e2d7777fb431a75e0ec6a85cb891875d9999a1",
    versionId:
      "2c805bcf506f562ec69e5c2aa4ee664b01c0de732086c4c1d1c8bbe65e51c902",
  },
  "template:culture-understory": {
    sha256: "ac26381fce54b869140453a95b3d5953dcfd6592fe97af679b3430c8e8ac5793",
    versionId:
      "db1088a3ac0946d86ed6059c2988094c16b03f98b1ecdd27d7490526792f5267",
  },
  "template:events-bigtop": {
    sha256: "3010559e907a590fd5782667625ebec53d1c3bc2ef2462cea23cd25b8e959d32",
    versionId:
      "e1afeeec34c349746bc1fb9d36b900bafd3e79aaf038f8fe0a0cd4bf7f98bfe3",
  },
  "template:events-cobalt": {
    sha256: "2e7540e0a365b679edd9b7ed5524f369ebb15feec6b5eaaddd5183d4cf3be99c",
    versionId:
      "4416d354cb79ce3f444a2e8f9e22ba381b9da6f3e45e80ba8666ca68bca4b9a5",
  },
  "template:events-frieze": {
    sha256: "053b862b95fde5db01e78e821ab269ab902f6187ecb9e6951e202c7f210346a8",
    versionId:
      "501d5b7fa68c9b5f82438c278f8395dbc46a98fc7ebf17ae98f562c84b65e402",
  },
  "template:health-monochrome": {
    sha256: "405fbbabb8e64bd499bde21b15dcd8801b187ccd4125ad37c4342747c5a3c3b3",
    versionId:
      "e6040d6c5fc3983038635d82cc5348e8cd5c7032b35d2bfc5500bbea8715e9a4",
  },
  "template:health-nimbus": {
    sha256: "d3d55222356b08db5f8898a29c91749e1d4f847141553b848c08ff36a5b5ad76",
    versionId:
      "5e935eadc29ef4fc2ba2ac4479879bde5ad70edc4d9f755f0a5ea9f86d948a44",
  },
  "template:hotel-cumulus": {
    sha256: "29ad08cb608918d002fccc289408d8127c34994bf62912a81d214f2cb2c93b05",
    versionId:
      "c11458a2f32a7a3e34a801336bb406b7e8385cb8598476e2dc4d2752da1f4670",
  },
  "template:hotel-daylight": {
    sha256: "56282d8ed037a9bc76d85a5005b3e0707a550c4d092be50c227adea2f0ce7565",
    versionId:
      "9d9d9bf83bebb6d45609e244fc83d4751fb786ecffdb6191b749d0364aa08501",
  },
  "template:professional-casefile": {
    sha256: "02aa9d86d3ec4a446cac3e0eb605f6438730bf84c8ce4b3589823b37070f3398",
    versionId:
      "1ad0f3e0dbb1e84f5afe42b0540a948906913ab29e5f513017a1a966c982b389",
  },
  "template:professional-halftone": {
    sha256: "24b51a6d836554556105a0c140900670e77120001d87311ce262d8146dc26252",
    versionId:
      "6c13d4ae2d832de945802e6c9aff41e6e4d802433cb275b16a8263381cd7c728",
  },
  "template:professional-tessera": {
    sha256: "8b6ee4017822aea43b5ecd4eda06b36f715fc7ccfe9b5a70c2703217e5e4fad5",
    versionId:
      "ee9b547cce255e77ca19f4cdf597d1aa71b8a21d2145383e7a42aca9d2ecde2c",
  },
  "template:realestate-axon": {
    sha256: "5969b2f20b6b6845f2ca16fbe57dce024134445f643750e198b47f121af88855",
    versionId:
      "c6c57ed69ca7f19270c0710a361c4873babb601d64deb6f3995828a2dc8914ff",
  },
  "template:restaurant-roundel": {
    sha256: "c0d8a5d5ac01fdc687cf3f9da890ffca1df744a8ab51a4e2d13fc1ab3f075d2c",
    versionId:
      "166a07cdebc92fce8080dbe8afc9047007f40f4166d977688f69b3a4ca97b62a",
  },
  "template:restaurant-stacker": {
    sha256: "dd225c56ff917321005cc643a1977cacb0b65eb5a23d63128ebf30c6f81c5920",
    versionId:
      "33380f0fd02d46489c1255b7db3f619a63aef7e5884d4f85574211e1b43767fb",
  },
  "template:saas-glassline": {
    sha256: "76ce445dd74ecf8b2d09b41919c0fcb723b65582705f02bd4e767a532b70544f",
    versionId:
      "73f627409b81e036becb72f0a6ceaab70c6fd9d397dc2f1e437d6816d24d06f1",
  },
};

export function resolvePrivateRegistryResourceArchive(
  id: string,
  expectedSha256: string,
  defaultSha256: string,
): PrivateRegistryResourceArchive | undefined {
  const websiteVersionId =
    expectedSha256 === defaultSha256
      ? (
          CURRENT_WEBSITE_TEMPLATE_ARCHIVE_VERSION_IDS as Readonly<
            Record<string, string>
          >
        )[id]
      : undefined;
  if (websiteVersionId) {
    return {
      storageName: `registry-resource@${id}`,
      versionId: websiteVersionId,
      sha256: expectedSha256,
    };
  }

  const retainedWebsiteArchive =
    RETAINED_PREVIOUS_WEBSITE_TEMPLATE_ARCHIVES[id];
  if (
    retainedWebsiteArchive &&
    expectedSha256 === retainedWebsiteArchive.sha256
  ) {
    return {
      storageName: `registry-resource@${id}`,
      versionId: retainedWebsiteArchive.versionId,
      sha256: expectedSha256,
    };
  }

  const defaultVersionId =
    PRIVATE_REGISTRY_RESOURCE_ARCHIVE_VERSION_IDS[
      id as keyof typeof PRIVATE_REGISTRY_RESOURCE_ARCHIVE_VERSION_IDS
    ];
  if (!defaultVersionId) {
    return undefined;
  }

  if (expectedSha256 !== defaultSha256) {
    return undefined;
  }

  return {
    storageName: `registry-resource@${id}`,
    versionId: defaultVersionId,
    sha256: expectedSha256,
  };
}

export function findRegistryArchiveEntry(
  id: string,
): RegistryEntry | undefined {
  return (
    findSkill(id) ??
    findTemplate(id) ??
    findDesignSystem(id) ??
    findColorSystem(id) ??
    findImageStyle(id) ??
    findPresentationReverseTemplateResource(id) ??
    findPresentationRunbookResource(id) ??
    findWebsiteTemplateResource(id)
  );
}
