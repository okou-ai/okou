package ai.okou.android

/** Mock only the two authenticated catalog responses. All edits and sends use the app. */
internal object ComposerTemplateFixture {
    const val CustomId = "94275ba7-29a4-41c4-8248-b623171b1301"

    const val Workspace =
        """[{
      "id":"$CustomId","title":"周报","kind":"document","ownerDisplayName":"Lin",
      "sourceFilename":"report.docx","coverUrl":"https://example.org/private?token=temporary",
      "visibility":"organization","ownerUserId":"user","canManage":false,
      "coverHasMorePages":false,"pageCount":1,"previewAssets":[],
      "createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"
    }]"""

    private fun style(id: String) =
        """{
      "slug":"$id","title":"$id","illustrationStyleId":"style:$id","width":800,"height":800,
      "previewImages":[],"previewImage":"cover","cardPreviewImage":"cover"
    }"""

    val Builtins =
        """{
      "presentations":[{
        "slug":"ambient-review","title":"Ambient Weekly Review","templateId":"deck:review",
        "embedUrl":"https://example.org/deck","previewImage":"cover","previewImages":[],
        "slideCount":3,"cardPreviewImage":"cover","colorSystemId":"color-system:ink",
        "cardPreviewImagesByTheme":{"warm-sand":"sand","ink":"ink"}
      }],
      "documents":[{
        "id":"doc:brief","slug":"brief","title":"Project brief","description":"Product",
        "category":"report","previewImageUrl":"image","previewPages":[]
      }],
      "illustrations":[${style("Watercolor")}],"posters":[${style("Poster")}],
      "technicalImages":[${style("Blueprint")}],"productMaterialImages":[${style("Product")}],
      "websites":[{
        "id":"site:landing","slug":"landing","title":"Landing page","description":"Site",
        "templateId":"internal","previewUrl":"https://example.org/site","previewImageUrl":"image"
      }],
      "workflows":[{
        "id":"flow:daily","title":"Daily digest","description":"Daily","shortDescription":"Daily",
        "category":"productivity","connectorSlugs":["calendar"]
      }]
    }"""

    fun install(fixture: ComposerApiFixture) {
        fixture.chats.interceptCommandPath("/api/builtin-templates", "GET") {
            Builtins.toJsonResponse()
        }
        fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
            Workspace.toJsonResponse()
        }
    }
}
