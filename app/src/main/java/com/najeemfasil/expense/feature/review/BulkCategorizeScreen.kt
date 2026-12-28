package com.najeemfasil.expense.feature.review

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.najeemfasil.expense.data.LocalDb
import com.najeemfasil.expense.data.rememberDbQuery
import com.najeemfasil.expense.feature.categories.listCategories
import com.najeemfasil.expense.feature.debts.shareText
import com.najeemfasil.expense.feature.transactions.listPending
import com.najeemfasil.expense.ui.components.Body
import com.najeemfasil.expense.ui.components.Button
import com.najeemfasil.expense.ui.components.ButtonVariant
import com.najeemfasil.expense.ui.components.Card
import com.najeemfasil.expense.ui.components.Empty
import com.najeemfasil.expense.ui.components.Field
import com.najeemfasil.expense.ui.components.Label
import com.najeemfasil.expense.ui.components.Screen
import com.najeemfasil.expense.ui.navigation.LocalNavigator
import com.najeemfasil.expense.ui.theme.Radius
import com.najeemfasil.expense.ui.theme.Spacing
import com.najeemfasil.expense.ui.theme.colors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun plural(n: Int, one: String, many: String = "${one}s") = "$n ${if (n == 1) one else many}"

/**
 * Bulk categorise the Review queue with any AI chat: copy a prompt that lists the shops (never
 * amounts) and the reply format, paste the answer back, and see how many lines worked.
 */
@Composable
fun BulkCategorizeScreen() {
    val c = colors
    val context = LocalContext.current
    val db = LocalDb.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val pending by rememberDbQuery { listPending(it) }
    val categories by rememberDbQuery { listCategories(it) }
    var reply by rememberSaveable { mutableStateOf("") }
    var showPrompt by rememberSaveable { mutableStateOf(false) }
    var result by remember { mutableStateOf<BulkResult?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    val list = pending
    val cats = categories
    if (list == null || cats == null) return Screen {}
    val items = bulkItems(list)
    val prompt = bulkPrompt(items, cats)

    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } }.getOrNull()
                }
                if (text == null) note = "Couldn't read that file." else reply = text
            }
        }
    }

    val apply = {
        busy = true
        scope.launch {
            try {
                // Re-read the queue so new SMS or entries approved meanwhile are handled.
                result = db.write { conn -> applyBulkReply(conn, bulkItems(listPending(conn)), listCategories(conn), reply) }
            } finally {
                busy = false
            }
        }
        Unit
    }

    Screen {
        Body(
            "Let any AI chat (ChatGPT, Claude, Gemini) categorise the shops the app didn't recognise. " +
                "The prompt lists shop names only, never amounts. Shops you categorise here are remembered for future SMS.",
            muted = true
        )

        val r = result
        if (r != null) ResultCard(r, onDone = { nav.back() })

        if (items.isEmpty()) {
            if (r == null) Empty("Nothing to categorise", "Every entry in Review already has a category.")
            return@Screen
        }

        Card {
            Label("1. Copy the prompt")
            val entries = items.sumOf { it.transactionIds.size }
            Body("${plural(items.size, "shop")} without a category (${plural(entries, "entry", "entries")} in Review).")
            Button("Copy prompt", {
                copyText(context, prompt)
                note = "Prompt copied. Paste it into your AI chat."
            })
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Button("Share to AI app", { shareText(context, prompt) }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
                Button(if (showPrompt) "Hide prompt" else "Show prompt", { showPrompt = !showPrompt }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
            }
            if (showPrompt) {
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.sm)).background(c.surfaceAlt).padding(Spacing.sm)) {
                    Label(prompt, uppercase = false)
                }
            }
        }

        Card {
            Label("2. Paste the AI's reply")
            Body("One line per shop: number | name | category id", muted = true, fontSize = 14.sp)
            Field("Reply", reply, {
                reply = it
                result = null
            }, placeholder = "1 | NNPC 1023 DXB | fuel", multiline = true)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Button("Paste", {
                    val text = pasteText(context)
                    if (text.isNullOrBlank()) note = "The clipboard is empty." else reply = text
                }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
                Button("Upload file", { openFile.launch("text/*") }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
            }
            Button(if (busy) "Applying…" else "Apply categories", apply, enabled = reply.isNotBlank() && !busy)
        }

        note?.let { Body(it, muted = true, fontSize = 14.sp) }
    }
}

@Composable
private fun ResultCard(r: BulkResult, onDone: () -> Unit) {
    val c = colors
    Card {
        Label("Result")
        Body(
            "${plural(r.categorised, "shop")} categorised (${plural(r.transactions, "entry", "entries")})",
            color = c.income,
            fontWeight = FontWeight.SemiBold
        )
        Body("${r.failures.size} failed", color = if (r.failures.isEmpty()) c.textMuted else c.expense, fontWeight = FontWeight.SemiBold)
        if (r.skipped > 0) Body("${r.skipped} skipped by the AI", muted = true)
        if (r.missing > 0) Body("${plural(r.missing, "shop")} not in the reply", muted = true)
        if (r.failures.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                for (f in r.failures.take(30)) {
                    Body(f.line, fontSize = 13.sp, maxLines = 2)
                    Body(f.reason, color = c.expense, fontSize = 13.sp)
                }
                if (r.failures.size > 30) Body("…and ${r.failures.size - 30} more", muted = true, fontSize = 13.sp)
            }
        }
        if (r.categorised > 0) {
            Body("They're still in Review with their new category. Approve them there.", muted = true, fontSize = 14.sp)
            Button("Back to Review", onDone, variant = ButtonVariant.Secondary)
        }
    }
}

private fun copyText(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Zeropense prompt", text))
}

private fun pasteText(context: Context): String? {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}
