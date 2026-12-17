/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.schabi.newpipe.extractor.stream.Description

private val TIMESTAMP = Regex("""(?:\d{1,2}:)?\d{1,2}:\d{2}""")
private val LINK = Regex("""https?://[^\s<>"]*[^\s<>".,;:!?)\]]|(?<![\d:])${TIMESTAMP.pattern}(?![\d:])""")

/**
 * The text of a description or comment, where links and timestamps can be clicked.
 *
 * @param isPlaying whether the text belongs to the video in the player, where timestamps can jump to
 */
@Composable
fun rememberRichText(description: Description?, isPlaying: Boolean = true): AnnotatedString {
    val app = LocalApp.current
    val linkColor = MaterialTheme.colorScheme.primary
    return remember(description, linkColor) {
        RichText(linkColor) { target ->
            when {
                !TIMESTAMP.matches(target) -> if (!app.openLink(target)) app.openInBrowser(target)
                isPlaying -> app.player.seekTo(
                    target.split(':').fold(0L) { seconds, part -> seconds * 60 + part.toLong() } * 1000
                )
            }
        }.convert(description)
    }
}

private class RichText(linkColor: Color, private val onLink: (String) -> Unit) {
    private val styles = TextLinkStyles(SpanStyle(color = linkColor))

    fun convert(description: Description?): AnnotatedString = buildAnnotatedString {
        val content = description?.content.orEmpty()
        if (description?.type == Description.Type.HTML) {
            Jsoup.parseBodyFragment(content).body().childNodes().forEach { appendNode(it) }
        } else {
            appendText(content)
        }
    }

    private fun AnnotatedString.Builder.appendLink(text: String, target: String) =
        withLink(LinkAnnotation.Clickable(target, styles) { onLink(target) }) { append(text) }

    private fun AnnotatedString.Builder.appendText(text: String) {
        var end = 0
        LINK.findAll(text).forEach { match ->
            append(text.substring(end, match.range.first))
            appendLink(match.value, match.value)
            end = match.range.last + 1
        }
        append(text.substring(end))
    }

    private fun AnnotatedString.Builder.appendNode(node: Node) {
        when (node) {
            is TextNode -> appendText(node.text())
            is Element -> when (node.tagName()) {
                "br" -> append("\n")
                "a" -> {
                    val text = node.text()
                    val target = node.attr("href")
                    // The text of a link to a moment in the same video is just the timestamp
                    if (TIMESTAMP.matches(text)) appendLink(text, text) else appendLink(text, target)
                }

                "b", "strong" -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendChildren(node) }
                "i", "em" -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendChildren(node) }
                "li" -> {
                    append("\n• ")
                    appendChildren(node)
                }

                "p", "div", "ul", "ol" -> {
                    appendChildren(node)
                    append("\n")
                }

                else -> appendChildren(node)
            }
        }
    }

    private fun AnnotatedString.Builder.appendChildren(element: Element) =
        element.childNodes().forEach { appendNode(it) }
}
