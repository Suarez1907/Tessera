@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.WorkStep
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.TesseraMotion

/** What the user gives up by going back to a message, as far as it is code. */
internal data class WayBack(
    /** The message is the n-th of the user in its chat, from 0. */
    val turn: Int,
    /** Files that the chat changed since. */
    val files: List<String> = emptyList(),
    /** The pull requests that the chat worked on since, and what becomes of each. */
    val pulls: List<Pair<Int, Fate>> = emptyList(),
) {
    enum class Fate { GOES_BACK, IS_CLOSED, STAYS_MERGED }

    val changesCode: Boolean get() = files.isNotEmpty() || pulls.isNotEmpty()

    companion object {
        fun of(
            chat: List<ChatMessage>,
            turn: Int,
        ): WayBack {
            val at = placeOf(chat, turn) ?: return WayBack(turn)
            val gone = chat.drop(at)
            // What stands above a split was made in the other chat, and that one keeps its pull requests.
            val own = gone.drop(gone.indexOfLast { ChatMark.sourceOf(it) != null } + 1)
            if (own.none { it is ChatMessage.User }) return WayBack(turn)
            val before = deliveriesIn(chat.take(at)).map { it.prUrl }
            val pulls =
                deliveriesIn(own).associateBy { it.prUrl }.values.mapNotNull { delivery ->
                    val fate = fateOf(delivery, wasThere = delivery.prUrl in before)
                    if (fate == null) null else delivery.prNumber?.let { it to fate }
                }
            return WayBack(turn, gone.flatMap(::filesChangedIn).distinct(), pulls)
        }

        /** Where the user's message number [turn] stands in [chat]. */
        fun placeOf(
            chat: List<ChatMessage>,
            turn: Int,
        ): Int? = chat.indices.filter { chat[it] is ChatMessage.User }.getOrNull(turn)

        private fun deliveriesIn(messages: List<ChatMessage>) = messages.mapNotNull { (it as? ChatMessage.Assistant)?.delivery }.filter { it.prUrl.isNotEmpty() }

        /** Null for one that the chat opened later and closed again by itself. */
        private fun fateOf(
            delivery: Delivery,
            wasThere: Boolean,
        ): Fate? =
            when {
                delivery.merged -> Fate.STAYS_MERGED
                wasThere -> Fate.GOES_BACK
                delivery.closed -> null
                else -> Fate.IS_CLOSED
            }

        private fun filesChangedIn(m: ChatMessage): List<String> {
            val step = (m as? ChatMessage.Notice)?.step
            if (step != null) return listOf(step.target).filter { step.kind == WorkStep.Kind.EDIT && step.state == WorkStep.State.DONE }
            return (m as? ChatMessage.Assistant)?.delivery?.files.orEmpty().map { it.path }
        }
    }
}

private const val NAMED_FILES = 3

/** What becomes of the code when it goes back too, a line for each thing. */
internal fun wordsFor(way: WayBack): List<String> {
    if (way.pulls.isEmpty()) {
        val names = way.files.take(NAMED_FILES).joinToString(", ") { it.substringAfterLast('/') } + if (way.files.size > NAMED_FILES) " …" else ""
        return listOf("${way.files.size} dosyadaki değişiklik geri alınır: $names")
    }
    return way.pulls.map { (number, fate) ->
        when (fate) {
            WayBack.Fate.GOES_BACK -> "PR #$number o anki hâline döner."
            WayBack.Fate.IS_CLOSED -> "PR #$number o andan sonra açıldı, kapatılır."
            WayBack.Fate.STAYS_MERGED -> "PR #$number birleştirilmiş, değişikliği ana dalda kalır."
        }
    }
}

/** Asks whether the code goes back too. Only needed when the chat changed some since. */
@Composable
internal fun GoingBackDialog(
    way: WayBack,
    stopsWork: Boolean,
    onDismiss: () -> Unit,
    onGoBack: (withCode: Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Kod da geri dönsün mü?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Bu mesaj ve sonrası sohbetten çıkar, yazdığın yazı alanına gelir." + if (stopsWork) " Çalışan iş durur." else "")
                Text("Kod da dönerse:")
                wordsFor(way).forEach { Text("•  $it") }
            }
        },
        confirmButton = { TextButton(onClick = { onGoBack(true) }, modifier = Modifier.testTag("go_back_with_code")) { Text("Sohbet ve kod") } },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Vazgeç") }
            TextButton(onClick = { onGoBack(false) }, modifier = Modifier.testTag("go_back_talk_only")) { Text("Yalnız sohbet") }
        },
    )
}

/** The place to which the user went back, or where this chat was split off, and what became of the code. */
@Composable
internal fun ChatMarkLine(mark: ChatMessage.Notice) {
    val (place, code) = ChatMark.partsOf(mark)
    var open by rememberSaveable { mutableStateOf(false) }
    val detail = mark.detail
    Column(
        Modifier.fillMaxWidth().testTag("chat_mark").animateContentSize(TesseraMotion.expandSpring).clickable(enabled = detail != null) { open = !open },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = coder.border)
            Icon(if (ChatMark.isWayBack(mark)) Icons.Outlined.History else Icons.Outlined.AccountTree, null, tint = coder.muted, modifier = Modifier.size(14.dp))
            Text(place, style = MaterialTheme.typography.labelMedium, color = coder.muted, maxLines = 1)
            HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = coder.border)
        }
        if (code.isNotEmpty()) {
            val more = if (detail == null) "" else if (open) " ▴" else " ▾"
            Text(
                code + more,
                style = MaterialTheme.typography.bodySmall,
                color = if (mark.isError) coder.warn else coder.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        if (open && detail != null) Text(detail, style = Mono.micro, color = coder.muted, modifier = Modifier.padding(horizontal = 12.dp))
    }
}
