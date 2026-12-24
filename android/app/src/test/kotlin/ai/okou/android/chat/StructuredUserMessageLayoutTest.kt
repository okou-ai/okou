package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.OkouTypography
import ai.okou.android.R
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.assertColorClose
import ai.okou.android.bounds
import ai.okou.android.containsColor
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.focus
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import ai.okou.android.setOkouContent
import ai.okou.android.testHistoryEvent
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StructuredUserMessageLayoutTest : ActivityComposeFixture() {
    private val suggestionId = "a1111111-1111-4111-8111-111111111111"
    private val artifactId = "12345678-1234-4234-8234-123456789abc"
    private val projectId = "22222222-2222-4222-8222-222222222222"
    private val originRunId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun suggestionFeedbackShowsSummaryAndUserNoteWithoutRawDiagnosticDump() {
        val rawQuote = "Raw agent diagnostic dump with internal line numbers 1283-1309."
        val title = "Fix image save permission recovery"
        val rationale = "Denied save permission should not restore on 404."
        val note = "Fix this with Option A"
        val context =
            """{"suggestionId":"$suggestionId","draftId":"$suggestionId","optionId":"custom","titleSnapshot":${JsonPrimitive(title)},"rationaleSnapshot":${JsonPrimitive(rationale)},"contextVersion":"v1","attachmentIds":[]}"""
        setMessage(
            """{"type":"additional_info","text":${JsonPrimitive("Okou suggestion context v1:\n$context")}}""",
            feedbackPart(rawQuote, note),
        )
        val heading = rawText("Suggestion").assertIsDisplayed()
        val summary = rawText("$title\n$rationale").assertIsDisplayed().assertHasNoClickAction()
        val userNote = rawText(note).assertIsDisplayed()
        rawText(rawQuote, substring = true).assertDoesNotExist()
        assertTrue(heading.bounds().bottom <= summary.bounds().top)
        assertTrue(summary.bounds().bottom <= userNote.bounds().top)
    }

    @Test
    fun multiQuoteAndDistinctSourceGroupsRenderMatchingLocalizedHeadingsAndNotes() {
        setMessage(
            feedbackPart("First reply line", "First note"),
            feedbackPart("Second reply line", "Second note"),
            feedbackPart(
                "Spec excerpt",
                "Tighten scope",
                """{"type":"artifact","fileId":"f-1","filenameSnapshot":"plan.md"}""",
            ),
            feedbackPart(
                "Draft sentence",
                source = """{"type":"mail","id":"m-1","status":"draft"}""",
            ),
            feedbackPart(
                "Sent sentence",
                source = """{"type":"mail","id":"m-2","status":"sent","sentId":"s-2"}""",
            ),
        )
        assertDisplayedTexts(
            "Quoted 2 parts of your reply",
            "First reply line",
            "First note",
            "Second reply line",
            "Second note",
            "Quoted from plan.md",
            "Spec excerpt",
            "Tighten scope",
            "Quoted from an email draft",
            "Draft sentence",
            "Quoted from a sent email",
            "Sent sentence",
        )
    }

    @Test
    fun bubbleWrapsOnlySelectedLabelsAndLeavesPrivateContextOut() {
        val context =
            "Internal note\n\n# Visualization Selection\n- User-selected output format: report\n- User-selected chart types: line, stacked-bar, private"
        setMessage(
            """{"type":"additional_info","text":${JsonPrimitive(context)}}""",
            textPart("季度 Q4"),
        )
        assertDisplayedTexts("季度 Q4", "Report · Line chart · Stacked bar chart")
        rawText("Internal note", substring = true).assertDoesNotExist()
        rawText("private", substring = true).assertDoesNotExist()
    }

    @Test
    fun forwardedNoteExposesItsOwnLinksAndKeepsTheUrlTitleBoundUnderFind() {
        val urlTitle = "https://example.test/spec"
        val url = "https://example.org/docs"
        val entry =
            entry(
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRunId","titleSnapshot":"Release review"}""",
                feedbackPart(
                    "Ship checklist",
                    noteParts =
                        listOf(
                                textPart("Check $url。"),
                                artifactPart(urlTitle),
                                textPart(" with "),
                                """{"type":"project","projectId":"$projectId","nameSnapshot":"Android"}""",
                            )
                            .joinToString(","),
                ),
                textPart("Follow up on "),
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Triage"}""",
                voicePart(),
            )
        val highlight =
            ConversationFindHighlight(
                ConversationFindTarget(entry.message.id, null, initiallyHighlighted = true),
                reveal = null,
            )
        val opened = mutableListOf<ConversationLink>()
        val artifacts = mutableListOf<String>()
        val actions =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                triggerLinks({ true }) { opened += it },
                ChatArtifactActions({ id, _ -> artifacts += id }, null, {}),
            ) {
                true
            }
        compose.setOkouContent {
            ConversationMessageRow(entry, findHighlight = highlight, userActions = actions)
        }

        assertDisplayedTexts(
            "Forwarded from “Release review”",
            "Ship checklist",
        )
        unmergedTag("voice-clip").assertIsDisplayed()
        val note = rawText("Check $url。Artifact $urlTitle with Project Android").assertIsDisplayed()
        val spoken = note.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        val links = spoken.getLinkAnnotations(0, spoken.length)
        assertEquals(
            listOf(url, "Artifact $urlTitle", "Project Android"),
            links.map { spoken.text.substring(it.start, it.end) },
        )
        assertTrue(opened.isEmpty() && artifacts.isEmpty())
        compose.runOnIdle {
            for (range in links) checkNotNull(range.item.linkInteractionListener)
                .onClick(range.item)
        }
        assertEquals(listOf(artifactId), artifacts)
        assertEquals(conversationLink(url), opened.first())
        assertEquals("/projects/$projectId", (opened[1] as ConversationLink.Web).url.encodedPath)
        val body = rawText("Follow up on Chat Triage")
        val layout = body.textLayoutResult()
        val point = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("Triage")).center
        body.performTouchInput { click(point) }
        assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened.last())
    }

    @Test
    fun mixedVoiceAndTextKeepSeparateTargetsAtLargeFontScale() {
        val entry = entry(voicePart(), textPart("Meeting notes"))
        compose.setOkouContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                Box(Modifier.width(320.dp).padding(horizontal = 24.dp)) {
                    ConversationMessageRow(entry)
                }
            }
        }
        val voice = desc("Play voice recording").assertIsDisplayed().assert(hasClickAction())
        val notes = text("Meeting notes").assertIsDisplayed().assertHasNoClickAction()
        val bounds = voice.bounds()
        assertTrue(bounds.height >= 48.dp)
        assertTrue(bounds.width <= 272.dp)
        assertTrue(bounds.bottom <= notes.bounds().top)
    }

    @Test
    fun interveningAttachmentsStayGroupedAndInlineInRtl() {
        setMessage(
            entry(
                feedbackPart("One"),
                """{"type":"file","fileId":"f-1","filenameSnapshot":"notes.txt","contentType":"text/plain"}""",
                feedbackPart("Two"),
                textPart("See "),
                """{"type":"file","fileId":"f-2","filenameSnapshot":"extra.txt","contentType":"text/plain"}""",
                artifactPart("Spec"),
            ),
            rtl = true,
        )
        assertDisplayedTexts("Quoted 2 parts of your reply", "One", "Two", "See Artifact Spec")
    }

    @Test
    fun shortMultiQuoteGroupStaysCompactAloneAndExpandsWithWiderContent() {
        val compact = entry(feedbackPart("One"), feedbackPart("Two"))
        val withWiderText =
            entry(
                feedbackPart("One"),
                feedbackPart("Two"),
                textPart("Combine both quoted items into the updated summary section below."),
            )
        compose.setOkouContent {
            Column {
                ConversationMessageRow(compact)
                ConversationMessageRow(
                    ConversationMessage(withWiderText.message.copy(id = "wider-bubble")),
                )
            }
        }
        val compactWidth = tag("message_body_${compact.message.id}").bounds().width
        val widerWidth = tag("message_body_wider-bubble").bounds().width
        assertTrue(compactWidth < 260.dp)
        assertTrue(widerWidth > 280.dp)
    }

    @Test
    fun rejectedUserMessageOmitsErrorMarkerAndKeepsNotSentIndicator() {
        val event =
            HistoryEvent.decode(
                historyEventWire(
                    HISTORY_RUN,
                    1,
                    type = "input.rejected",
                    run = null,
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]},"error":"insufficient_credits"}""",
                ),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
        val entry = ConversationMessage(transcript.messages.single())
        compose.setContent { OkouTheme { ConversationMessageRow(entry) } }
        unmergedText("Hello").assertIsDisplayed()
        compose
            .onNodeWithText("insufficient_credits", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        unmergedTag("message_delivery_failure").assertIsDisplayed()
        compose
            .onNode(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    compose.activity.getString(R.string.history_rejected),
                ),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
    }

    @Test
    fun shortReferencePreservesTheBodyLineAndPartialCopyKeepsLiteralText() {
        setMessage(
            textPart("Weekly"),
            feedbackPart("Excerpt", noteParts = artifactPart("Weekly")),
            textPart("Literal \u2060 "),
            """{"type":"project","projectId":"$projectId","nameSnapshot":"周报"}""",
        )
        val prose = rawText("Weekly").textLayoutResult()
        val note = rawText("Artifact Weekly").textLayoutResult()
        val excerpt = rawText("Excerpt").textLayoutResult()
        assertEquals(15.sp, excerpt.layoutInput.style.fontSize)
        assertEquals(16.sp, note.layoutInput.style.fontSize)
        assertEquals(24.sp, note.layoutInput.style.lineHeight)
        assertEquals(1, note.lineCount)
        assertEquals(prose.size.height, note.size.height)
        assertEquals(prose.firstBaseline, note.firstBaseline)
        // Measure the actual layout, including the space on both sides of each decoration.
        val text = note.layoutInput.text.text
        val typeStart = text.indexOf("Artifact")
        val typeEnd = typeStart + "Artifact".lastIndex
        val nameStart = text.indexOf("Weekly")
        val iconWidth = note.getBoundingBox(typeStart).left - note.getLineLeft(0)
        val dividerWidth = note.getBoundingBox(nameStart).left - note.getBoundingBox(typeEnd).right
        with(note.layoutInput.density) {
            assertEquals(24.dp.toPx(), iconWidth, 1.5.dp.toPx())
            assertEquals(12.dp.toPx(), dividerWidth, 2.dp.toPx())
        }
        val displayed = rawText("Literal \u2060 Project 周报").textLayoutResult().layoutInput.text
        assertEquals("Literal \u2060 周报", displayed.withoutReferenceDecorations())
        assertEquals(
            "周报",
            displayed
                .subSequence(displayed.text.indexOf("Project") + 1, displayed.length)
                .withoutReferenceDecorations(),
        )
    }

    @Test
    fun shortChineseReferencesKeepTheirSymbolsAndClosingPunctuationAtDoubleFontScale() {
        val activity = compose.activity
        val config =
            Configuration(activity.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags("zh-Hans"))
            }
        val resources = activity.createConfigurationContext(config).resources
        val message = entry(textPart("提取数据，更新"), artifactPart("周报"), textPart("。"))
        val project =
            entry(
                textPart("把结果放到"),
                """{"type":"project","projectId":"$projectId","nameSnapshot":"周报"}""",
                textPart("里。"),
                id = projectId,
            )
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                LocalConfiguration provides config,
                LocalResources provides resources,
            ) {
                // The narrowest phone, inside the transcript's 16 dp gutters.
                Column(Modifier.width(320.dp).padding(horizontal = 16.dp)) {
                    ConversationMessageRow(message)
                    ConversationMessageRow(project)
                }
            }
        }
        val layout = rawText("提取数据，更新成果 周报。").textLayoutResult()
        val rendered = layout.layoutInput.text
        assertEquals("提取数据，更新周报。", rendered.withoutReferenceDecorations())
        assertEquals(
            layout.getLineForOffset(rendered.text.indexOf('成')),
            layout.getLineForOffset(rendered.text.indexOf('。')),
        )
        val projectLayout = rawText("把结果放到项目 周报里。").textLayoutResult()
        val displayed = projectLayout.layoutInput.text.text
        val icon = displayed.indexOfFirst { Character.isSpaceChar(it) }
        val line = projectLayout.getLineForOffset(icon)
        assertEquals(line, projectLayout.getLineForOffset(displayed.indexOf('项')))
        assertEquals(line, projectLayout.getLineForOffset(displayed.indexOf('报')))
        assertEquals(
            projectLayout.getLineForOffset(displayed.indexOf('里')),
            projectLayout.getLineForOffset(displayed.indexOf('。')),
        )
    }

    @Test
    fun finalSkillDoesNotWrapItsDecorationOntoAnEmptyLineAtDoubleScale() {
        val message =
            entry(
                textPart("请用 "),
                """{"type":"workspace_skill","workspaceId":"$projectId","name":"review","path":"team/SKILL.md","scope":"workspace"}""",
                textPart(" "),
            )
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                Column(Modifier.width(320.dp).padding(horizontal = 20.dp)) {
                    ConversationMessageRow(message)
                }
            }
        }
        val layout = rawText("Skill /review", substring = true).textLayoutResult()
        val rendered = layout.layoutInput.text
        val end = rendered.text.lastIndexOf('w')
        assertTrue(end >= 0)
        assertEquals(layout.getLineForOffset(end), layout.lineCount - 1)
        assertEquals("请用 /review ", rendered.withoutReferenceDecorations())
    }

    @Test
    fun wrappedReferenceLeavesSpaceBetweenLinesAndBehindSurroundingProse() {
        val name = "Weekly project status and action items for next week"
        setMessage(textPart("Ordinary text\n"), artifactPart(name), textPart(" after"))
        val node = rawText("Ordinary text\nArtifact $name after")
        val layout = node.textLayoutResult()
        val text = layout.layoutInput.text.text
        val label = text.indexOf(name)
        val line = layout.getLineForOffset(label)
        assertTrue(line > 0)
        assertTrue(layout.getLineForOffset(label + name.lastIndex) > line)
        // Sample the empty space between the divider and the first letter, away from ink.
        val sample = layout.getBoundingBox(label - 1).center
        val pixels = node.captureToImage().toPixelMap()
        val scheme = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val bubble = OkouLightColors.tokens.gray200
        assertColorClose(pixels[sample.x.toInt(), sample.y.toInt()], scheme.primaryContainer, .01f)
        val bottom = layout.getLineBottom(line).toInt() - 1
        assertColorClose(pixels[sample.x.toInt(), bottom], bubble, .01f)
        val prose = layout.getBoundingBox(text.indexOf(" text")).center
        assertColorClose(pixels[prose.x.toInt(), prose.y.toInt()], bubble, .01f)
    }

    @Test
    fun findKeepsTheReferenceColorsWhenTheWorkspacePaletteChanges() {
        val message = entry(textPart("See "), artifactPart("Weekly"))
        val highlight =
            ConversationFindHighlight(
                ConversationFindTarget(message.message.id, null, initiallyHighlighted = true),
                reveal = null,
            )
        val palette = mutableStateOf(OkouColorPalette.DEEP_LAGOON)
        compose.setContent {
            OkouTheme(dark = true, palette = palette.value) {
                ConversationMessageRow(message, findHighlight = highlight)
            }
        }
        val label = rawText("See Artifact Weekly")
        for (choice in listOf(OkouColorPalette.DEEP_LAGOON, OkouColorPalette.BERRY_BLUSH)) {
            compose.runOnIdle { palette.value = choice }
            val colors = resolvePalette(choice, dark = true)
            val pixels = label.captureToImage().toPixelMap()
            assertTrue(pixels.containsColor(colors.secondaryContainer))
            assertTrue(pixels.containsColor(colors.primaryContainer, tolerance = .01f))
            assertEquals(
                colors.onPrimaryContainer,
                label.textLayoutResult().layoutInput.text.spanStyles.single().item.color,
            )
        }
    }

    @Test
    fun shortReferenceMovesItsIconAndNameToTheSameFreshLine() {
        val message = entry(textPart("Please review "), artifactPart("周报"))
        compose.setOkouContent {
            Box(Modifier.width(264.dp)) {
                ConversationMessageRow(message)
            }
        }
        val layout = rawText("Please review Artifact 周报").textLayoutResult()
        val reference = layout.layoutInput.text.spanStyles.single()
        // The soft break can land on the previous line. Locate the space reserved for
        // the icon independently of any tracking on invisible format characters.
        val icon =
            (reference.start until reference.end).first {
                Character.isSpaceChar(layout.layoutInput.text[it])
            }
        assertEquals(2, layout.lineCount)
        assertEquals(1, layout.getLineForOffset(icon))
        assertEquals(1, layout.getLineForOffset(layout.layoutInput.text.text.indexOf('报')))
    }

    @Test
    fun bodyAndFeedbackArtifactTitlesStayLiteralWithoutAPreviewHost() {
        val title = "https://example.test/report"
        val noteTitle = "**Report** [final](https://example.test/final)"
        val entry =
            entry(
                artifactPart(title),
                feedbackPart("Quoted passage", noteParts = artifactPart(noteTitle)),
            )
        val actions =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                triggerLinks({ true }),
                artifacts = null,
            ) {
                true
            }
        compose.setOkouContent { ConversationMessageRow(entry, userActions = actions) }
        for (label in listOf("Artifact $title", "Quoted passage", "Artifact $noteTitle")) {
            val text =
                rawText(label)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .first()
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        }
    }

    @Test
    fun triggerSourceExtendsIntoTheEndGutterAndRetainsFullText() {
        val title = "Release checklist with a long name that must fit beside the source icons"
        val body =
            "A new email arrived with subject \"This full subject remains accessible even when its line is too long\"."
        val id = HISTORY_RUN
        val entry = workflowTriggerMessage(id, title, body)
        val available = mutableStateOf(true)
        var opened: ConversationLink? = null
        compose.setContent {
            OkouTheme {
                LazyColumn(
                    Modifier.width(412.dp),
                    contentPadding = PaddingValues(horizontal = 24.dp),
                ) {
                    item {
                        ConversationMessageRow(
                            entry,
                            links =
                                ConversationLinkActions(
                                    open = { link, _ -> opened = link },
                                    restoreKey = null,
                                    restored = {},
                                    canOpenTrigger = { available.value },
                                ),
                        )
                    }
                }
            }
        }
        val sourceTag = "trigger_source_$id"
        val source = tag(sourceTag)
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.bounds()
        val bubbleBounds = bubble.bounds()
        assertEquals(bubbleBounds.right + 8.dp, sourceBounds.right)
        assertEquals(8.dp, bubbleBounds.top - sourceBounds.bottom)
        val messageBounds = compose.onNodeWithTag("message_$id").bounds()
        val cap = messageBounds.width * .85f + 1.dp
        assertTrue(sourceBounds.left >= messageBounds.right - cap)
        assertTrue(sourceBounds.width <= cap + 8.dp)
        assertTrue(bubbleBounds.width <= cap)
        source.assertTouchHeightIsEqualTo(48.dp)
        val label = "Event trigger · $title"
        val labelBounds = unmergedText(label).getUnclippedBoundsInRoot()
        // Leading 8dp action padding + 6dp caption inset + 16dp icon + 6dp gap = 36dp; trailing 6dp
        // gap + 16dp chevron + 6dp inset = 28dp.
        assertEquals(36.dp, labelBounds.left - sourceBounds.left)
        assertEquals(28.dp, bubbleBounds.right - labelBounds.right)
        for (text in listOf(label, body)) {
            val layout = unmergedText(text).textLayoutResult()
            assertEquals(1, layout.lineCount)
            assertTrue(layout.isLineEllipsized(0))
            val style = if (text == label) OkouTypography.labelMedium else OkouTypography.bodyLarge
            assertEquals(style.fontSize, layout.layoutInput.style.fontSize)
            assertEquals(style.lineHeight, layout.layoutInput.style.lineHeight)
        }
        source.performTouchInput { down(Offset(right - 2f, centerY)) }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(null, opened) }
        source.performTouchInput {
            down(Offset(right - 2f, centerY))
            up()
        }
        compose.runOnIdle {
            assertEquals(ConversationLink.Workflow(WORKFLOW_RELEASE), opened)
            available.value = false
        }
        compose.onNode(hasTestTag(sourceTag) and hasClickAction()).assertDoesNotExist()
        val staticBounds = source.bounds()
        assertEquals(bubbleBounds.right, staticBounds.right)
        // iOS `UserMessageAnnotation`: a 16dp line with 4dp above and below.
        assertEquals(24.dp, staticBounds.height)
        unmergedText(label).assertIsDisplayed()
    }

    @Test
    fun messageSourceMarksKeepTheAppsOwnColorsAsOnIos() {
        // Kind, the solid colors of its mark, and whether the mark takes the label's color instead.
        val marks =
            listOf(
                Triple("discord", listOf(0xFF5865F2), false),
                Triple("wechat", listOf(0xFF07C160), false),
                Triple("feishu", listOf(0xFF00D6B9), false),
                Triple("telegram", listOf(0xFF2AABEE, 0xFFFFFFFF), false),
                Triple("agentphone", listOf(0xFF34C759, 0xFFFFFFFF), false),
                Triple("teams", emptyList<Long>(), false),
                Triple("slack", emptyList<Long>(), true),
                Triple("github", emptyList<Long>(), true),
            )
        val shown = mutableStateOf(marks.first().first)
        var label = Color.Unspecified
        compose.setOkouContent {
            label = MaterialTheme.colorScheme.onSurfaceVariant
            Column(Modifier.background(Color.White)) {
                ConversationTriggerSource(
                    messageId = shown.value,
                    origin =
                        HistoryTriggerOrigin.Integration(
                            ChatResourceOrigin.External(shown.value, null, null),
                        ),
                    links = null,
                )
            }
        }
        for ((kind, solids, tinted) in marks) {
            updateAndSettle { shown.value = kind }
            val image = compose.onNodeWithTag("trigger_source_$kind").captureToImage()
            // The mark leads the row in a 16 dp slot.
            val slot = with(compose.density) { 16.dp.roundToPx() }
            val pixels = image.toPixelMap()
            val colors =
                (0 until slot).flatMap { x -> (0 until image.height).map { y -> pixels[x, y] } }
            fun chroma(color: Color) =
                maxOf(color.red, color.green, color.blue) -
                    minOf(color.red, color.green, color.blue)
            if (tinted) {
                assertTrue(kind, colors.any { it.toArgb() == label.toArgb() })
                assertTrue(kind, colors.all { chroma(it) < 0.05f })
            } else {
                assertTrue(kind, colors.any { chroma(it) > 0.3f })
            }
            for (solid in solids) assertTrue(kind, colors.any { it.toArgb() == solid.toInt() })
        }
    }

    @Test
    fun triggerSourceMirrorsEndGutterExtensionInRtl() {
        val id = HISTORY_RUN
        val title = "Release checklist"
        val entry = workflowTriggerMessage(id, title, "This workflow started on schedule.")
        val available = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme {
                    LazyColumn(
                        Modifier.width(412.dp),
                        contentPadding = PaddingValues(horizontal = 24.dp),
                    ) {
                        item {
                            ConversationMessageRow(
                                entry,
                                links =
                                    ConversationLinkActions(
                                        open = { _, _ -> },
                                        restoreKey = null,
                                        restored = {},
                                        canOpenTrigger = { available.value },
                                    ),
                            )
                        }
                    }
                }
            }
        }
        val source = compose.onNodeWithTag("trigger_source_$id")
        val bubble = compose.onNodeWithTag("message_body_$id")
        val sourceBounds = source.bounds()
        val bubbleBounds = bubble.bounds()
        assertEquals(bubbleBounds.left - 8.dp, sourceBounds.left)
        val label = "Scheduled trigger · $title"
        val labelBounds = rawText(label).bounds()
        assertEquals(36.dp, sourceBounds.right - labelBounds.right)
        assertEquals(28.dp, labelBounds.left - bubbleBounds.left)
        compose.runOnIdle { available.value = false }
        val staticBounds = source.bounds()
        assertEquals(bubbleBounds.left, staticBounds.left)
    }

    @Test
    fun focusedTriggerRetainsFocusWhenBecomingUnavailableWithoutGrabbingUnfocusedTrigger() =
        compose.withKeyboardInput {
            val focusedId = HISTORY_RUN
            val unfocusedId = "22222222-2222-4222-8222-222222222222"
            val focusedEntry = workflowTriggerMessage(focusedId, "First", "First body")
            val unfocusedEntry = workflowTriggerMessage(unfocusedId, "Second", "Second body")
            val available = mutableStateOf(true)
            compose.setOkouContent {
                Column(Modifier.width(412.dp).padding(horizontal = 24.dp)) {
                    val links = triggerLinks(available = { available.value })
                    ConversationMessageRow(focusedEntry, links = links)
                    ConversationMessageRow(unfocusedEntry, links = links)
                    Box(Modifier.size(16.dp).focusable().testTag("other_focus"))
                }
            }
            val focusedTag = "trigger_source_$focusedId"
            val unfocusedTag = "trigger_source_$unfocusedId"
            val focusedNode = tag(focusedTag)
            val unfocusedNode = tag(unfocusedTag)
            focusedNode.focus(assertSuccess = false).assertIsFocused()
            unfocusedNode.assertIsNotFocused()
            compose.runOnIdle { available.value = false }
            node(hasTestTag(focusedTag) and hasClickAction()).assertDoesNotExist()
            focusedNode.assertIsFocused()
            unfocusedNode.assert(isNotFocusable())
            tag("other_focus").focus(assertSuccess = false).assertIsFocused()
            focusedNode.assert(isNotFocusable())
        }

    @Test
    fun narrowEndAlignedInlineActionAlignsContentToEndEdgeWithinMinimumTouchWidth() {
        compose.setOkouContent {
            Box(Modifier.width(200.dp).padding(horizontal = 24.dp)) {
                Column(
                    Modifier.width(152.dp).testTag("end_column"),
                    horizontalAlignment = Alignment.End,
                ) {
                    ConversationTextAction(
                        onClick = {},
                        modifier = Modifier.testTag("narrow_end_action"),
                        endAligned = true,
                    ) {
                        Box(Modifier.size(16.dp).testTag("narrow_content"))
                    }
                }
            }
        }
        val columnBounds = tag("end_column").bounds()
        val action = tag("narrow_end_action")
        val actionBounds = action.bounds()
        val contentBounds = unmergedTag("narrow_content").bounds()
        action.assertHeightIsEqualTo(48.dp)
        assertEquals(48.dp, actionBounds.width)
        assertEquals(columnBounds.right + 8.dp, actionBounds.right)
        assertEquals(columnBounds.right, contentBounds.right)
    }

    private fun setMessage(vararg parts: String) = setMessage(entry(*parts))

    private fun setMessage(
        entry: ConversationMessage,
        findHighlight: ConversationFindHighlight? = null,
        rtl: Boolean = false,
    ) = compose.setOkouContent {
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            ConversationMessageRow(entry, findHighlight = findHighlight)
        }
    }

    private fun assertDisplayedTexts(vararg labels: String) = labels.forEach {
        rawText(it).assertIsDisplayed()
    }

    private fun triggerLinks(available: () -> Boolean, onOpen: (ConversationLink) -> Unit = {}) =
        ConversationLinkActions(
            { link, _ -> onOpen(link) },
            null,
            {},
            canOpenTrigger = { available() },
        )

    private fun renderTriggerInLazyColumn(
        entry: ConversationMessage,
        available: () -> Boolean,
        rtl: Boolean = false,
        onOpen: (ConversationLink) -> Unit = {},
    ) = compose.setOkouContent {
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            LazyColumn(Modifier.width(412.dp), contentPadding = PaddingValues(horizontal = 24.dp)) {
                item { ConversationMessageRow(entry, links = triggerLinks(available, onOpen)) }
            }
        }
    }

    private fun workflowTriggerMessage(id: String, title: String, body: String) =
        entry(
            """{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":${JsonPrimitive(title)}}""",
            textPart(body),
            id = id,
            type = "input.automation",
        )

    private fun artifactPart(title: String) =
        """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":${JsonPrimitive(title)}}"""

    private fun voicePart() = """{"type":"voice","clips":[{"fileId":"$projectId"}]}"""

    private fun feedbackPart(
        quote: String,
        note: String? = null,
        source: String? = null,
        noteParts: String = note?.let(::textPart).orEmpty(),
    ): String {
        val sourceField = source?.let { ""","source":$it""" }.orEmpty()
        return """{"type":"feedback","quote":${JsonPrimitive(quote)}$sourceField,"note":[$noteParts]}"""
    }
}

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TemplateMessageLayoutTest : ActivityComposeFixture() {
    private val weeklyReview =
        """{"type":"template","titleSnapshot":"Weekly Review","template":{"type":"presentation","selection":{"templateId":"deck:review","outputFormat":"pptx"}}}"""

    @Test
    fun multiwordTemplateMovesTogetherWhenItFitsOnAFreshLine() {
        val message = entry(textPart("Use this "), weeklyReview)
        compose.setOkouContent {
            Box(Modifier.width(328.dp)) { ConversationMessageRow(message) }
        }
        val layout = rawText("Use this Template Weekly Review").textLayoutResult()
        val rendered = layout.layoutInput.text
        val reference = rendered.spanStyles.single()
        val icon =
            (reference.start until reference.end).first { Character.isSpaceChar(rendered[it]) }
        assertEquals(2, layout.lineCount)
        assertEquals(1, layout.getLineForOffset(icon))
        assertEquals(1, layout.getLineForOffset(rendered.text.indexOf("Review")))
        assertEquals("Use this Weekly Review", rendered.withoutReferenceDecorations())
    }

    @Test
    fun templateOnlyBubbleStartsOnTheFirstLineAtDoubleFontScale() {
        val message = entry(weeklyReview)
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                Box(Modifier.width(288.dp)) { ConversationMessageRow(message) }
            }
        }
        val layout = rawText("Template Weekly Review").textLayoutResult()
        val rendered = layout.layoutInput.text
        assertEquals(0, layout.getLineForOffset(rendered.text.indexOf("Template")))
        assertTrue(layout.lineCount > 1)
        assertEquals("Weekly Review", rendered.withoutReferenceDecorations())
    }
}

private fun ActivityComposeFixture.rawText(label: String, substring: Boolean = false) =
    text(label, substring = substring, useUnmergedTree = true)

private fun textPart(value: String) = """{"type":"text","text":${JsonPrimitive(value)}}"""

private fun entry(
    vararg parts: String,
    id: String = HISTORY_RUN,
    type: String = "input.prompt",
    run: String? = HISTORY_RUN,
    extraFields: String = "",
): ConversationMessage {
    val suffix = if (extraFields.isEmpty()) "}" else ",$extraFields}"
    val payload = """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}""" + suffix
    val event = testHistoryEvent(id, 1, type = type, run = run, payload = payload)
    return ConversationMessage(projectEvents(event).messages.single())
}
