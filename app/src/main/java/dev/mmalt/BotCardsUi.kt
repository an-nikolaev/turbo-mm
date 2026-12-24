package dev.mmalt

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun BotCards(post: ChatPost) {
    val cards = remember(post.cardsJson) { post.botCards() }
    if (cards.isEmpty()) {
        if (post.messageText(LocalStrings.current).isEmpty()) Text(LocalStrings.current.attachment)
        return
    }
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val shape = RoundedCornerShape(6.dp)
    val gallery = remember(cards) {
        cards.flatMap { listOf(it.imageUrl, it.thumbUrl) }.filter(String::isNotEmpty).distinct()
    }
    val message = post.text.trim()
    cards.forEachIndexed { index, card ->
        if (card.pretext.isNotBlank() && card.pretext != message) MarkdownMessage(card.pretext)
        val empty = card.author.isBlank() && card.title.isBlank() && card.text.isBlank() &&
            card.fields.isEmpty() && card.footer.isBlank()
        val showFallback = empty && card.fallback.isNotBlank() && card.fallback != message
        val showImage = card.imageUrl.isNotEmpty()
        val showThumb = card.thumbUrl.isNotEmpty() && card.thumbUrl != card.imageUrl
        if (empty && !showFallback && card.actions.isEmpty() && !showImage && !showThumb) return@forEachIndexed
        val stripe = when (card.color) {
            "good", "success" -> Color(0xff1baf69)
            "warning" -> Color(0xffd9ad15)
            "danger" -> colors.error
            "primary" -> colors.primary
            "default" -> colors.onSurfaceVariant
            else -> card.color.takeIf { it.length == 7 && it.startsWith('#') }
                ?.drop(1)?.toIntOrNull(16)?.let { Color(0xff000000.toInt() or it) }
        }
        Column(
            Modifier.fillMaxWidth().padding(top = 6.dp).testTag("bot-card-${post.id}-$index")
                .clip(shape).border(1.dp, colors.onBackground.copy(alpha = .14f), shape)
                .drawBehind { if (stripe != null) drawRect(stripe, size = Size(4.dp.toPx(), size.height)) }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showFallback) MarkdownMessage(card.fallback)
            if (card.author.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (card.authorIcon.isNotBlank()) CardIcon(card.authorIcon, "card-author-icon")
                    CardLabel(card.author, card.authorLink, type.labelLarge)
                }
            }
            val besideText = card.title.isNotBlank() || card.text.isNotBlank()
            if (showThumb && besideText && LocalDensity.current.fontScale <= 1.3f) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) { CardBody(card) }
                    CardPicture(card.thumbUrl, gallery, small = true)
                }
            } else {
                CardBody(card)
                if (showThumb) CardPicture(card.thumbUrl, gallery, small = showImage || besideText)
            }
            if (card.fields.isNotEmpty()) CardFields(card.fields)
            if (showImage) CardPicture(card.imageUrl, gallery, small = false)
            if (empty && !showFallback && message.isEmpty() && card.pretext.isEmpty() &&
                card.actions.isEmpty() && LocalMedia.current == null) Text(LocalStrings.current.attachment)
            if (card.actions.isNotEmpty()) BotCardActions(post, card)
            if (card.footer.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (card.footerIcon.isNotBlank()) CardIcon(card.footerIcon, "card-footer-icon")
                    MarkdownCardLabel(card.footer, type.bodySmall, colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun CardBody(card: BotCard) {
    if (card.title.isNotBlank()) {
        CardLabel(card.title, card.titleLink, MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    }
    if (card.text.isNotBlank()) MarkdownMessage(card.text)
}

@Composable
private fun CardLabel(text: String, link: String, style: TextStyle) {
    val colors = MaterialTheme.colorScheme
    val url = remember(link) { safeUrl(link) }
    val target = when {
        channelTarget.matches(link) -> ChatLink.Channel(link.drop(1).lowercase())
        else -> url?.chatLink()
    }
    if (url == null && target == null) {
        MarkdownCardLabel(text, style, colors.onBackground)
        return
    }
    val follow = LocalChatLink.current
    val ui = LocalStrings.current
    val tap = if (target == null) Modifier else Modifier.clickable(
        onClickLabel = if (target is ChatLink.Channel) ui.channelText("Открыть канал", "Open channel") else ui.goToMessage,
    ) { follow(target) }
    MarkdownCardLabel(text, style, colors.primary, tap, wholeLink = true,
        external = if (target == null) url?.toString() else null)
}

@Composable
private fun CardFields(fields: List<BotField>) {
    val pairShort = LocalDensity.current.fontScale <= 1.3f
    var index = 0
    while (index < fields.size) {
        val field = fields[index++]
        if (pairShort && field.short && fields.getOrNull(index)?.short == true) {
            val next = fields[index++]
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CardField(field, Modifier.weight(1f))
                CardField(next, Modifier.weight(1f))
            }
        } else CardField(field)
    }
}

@Composable
private fun CardField(field: BotField, modifier: Modifier = Modifier) {
    Column(modifier) {
        if (field.title.isNotBlank()) {
            MarkdownCardLabel(field.title, MaterialTheme.typography.titleSmall, MaterialTheme.colorScheme.onBackground)
        }
        if (field.value.isNotBlank()) MarkdownMessage(field.value)
    }
}
