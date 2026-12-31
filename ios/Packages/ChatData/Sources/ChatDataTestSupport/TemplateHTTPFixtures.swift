extension ChatHTTPResponse {
  /// Two choices for replacing a template, with a second theme for the first one.
  public static let presentationCatalog = ChatHTTPResponse(
    body: """
      {"presentations":[
        {"templateId":"sales","title":"Sales","slug":"sales","slideCount":2,
         "embedUrl":"https://example.invalid/sales","previewImage":"https://example.invalid/a",
         "previewImages":["https://example.invalid/a","https://example.invalid/b"],
         "cardPreviewImage":"https://example.invalid/a","colorSystemId":"color-system:ocean",
         "cardPreviewImagesByTheme":{"ocean":"https://example.invalid/a","desert":"https://example.invalid/y"},
         "supportedFormats":["html"]},
        {"templateId":"pitch","title":"Pitch","slug":"pitch","slideCount":1,
         "embedUrl":"https://example.invalid/pitch","previewImage":"https://example.invalid/c",
         "previewImages":["https://example.invalid/c"],"cardPreviewImage":"https://example.invalid/c",
         "colorSystemId":"color-system:ocean","cardPreviewImagesByTheme":{"ocean":"https://example.invalid/c"},
         "supportedFormats":["html"]}
      ],"illustrations":[],"documents":[],"websites":[],"workflows":[],
      "posters":[],"technicalImages":[],"productMaterialImages":[]}
      """)
}
