package com.najeemfasil.expense.feature.debts

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.najeemfasil.expense.core.formatDate
import com.najeemfasil.expense.core.formatMoney
import java.io.ByteArrayOutputStream
import java.io.File

/** Longest side of a stored proof picture; enough to read a payment screenshot. */
private const val MAX_SIDE = 1600
private const val JPEG_QUALITY = 80

/**
 * Reads a picked picture and shrinks it to a JPEG (at most [MAX_SIDE] px, a few hundred KB),
 * so it fits in the database and its backups. Null when it can't be read as a picture.
 */
fun loadProofJpeg(context: Context, uri: Uri): ByteArray? = runCatching {
    val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(w, h))
            decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE * 2) sample *= 2
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(decoded.width, decoded.height))
        if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
        } else {
            decoded
        }
    }
    toJpeg(bitmap)
}.getOrNull()

private fun toJpeg(bitmap: Bitmap): ByteArray {
    // JPEG has no transparency: draw on white first.
    val opaque = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
    Canvas(opaque).apply {
        drawColor(Color.WHITE)
        drawBitmap(bitmap, 0f, 0f, null)
    }
    return ByteArrayOutputStream().also { opaque.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
}

fun decodeProof(bytes: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

private fun shareDir(context: Context): File = File(context.cacheDir, "share").apply { mkdirs() }

/** Puts bytes in the cache and returns a content URI other apps (WhatsApp) may read. */
fun shareableFile(context: Context, name: String, bytes: ByteArray): Uri {
    val file = File(shareDir(context), name)
    file.writeBytes(bytes)
    return FileProvider.getUriForFile(context, "${context.packageName}.files", file)
}

/** Clears pictures left from earlier shares. */
fun clearShared(context: Context) {
    shareDir(context).listFiles()?.forEach { it.delete() }
}

/**
 * A picture of the account with one person, like a printed statement: each entry with date,
 * amount and note, then the balance. Shared next to the same text.
 */
fun statementPng(
    person: DebtPerson,
    entries: List<DebtEntry>,
    balanceEntries: List<DebtEntry> = entries,
    from: String = "Zeropense"
): ByteArray {
    val width = 1080
    val pad = 56f
    val sorted = entries.sortedBy { it.occurredAt }
    val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 24, 39)
        textSize = 54f
        typeface = Typeface.DEFAULT_BOLD
    }
    val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(107, 114, 128)
        textSize = 34f
    }
    val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 24, 39)
        textSize = 38f
    }
    val gave = Paint(body).apply {
        color = Color.rgb(220, 38, 38)
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.RIGHT
    }
    val got = Paint(gave).apply { color = Color.rgb(22, 163, 74) }
    val line = Paint().apply {
        color = Color.rgb(229, 231, 235)
        strokeWidth = 2f
    }
    val rowH = 112f
    val balanceLines = balanceSentence(balancesOf(balanceEntries))
    val height = (pad * 2 + 70 + 50 + 40 + sorted.size * rowH + 140).toInt()
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(Color.WHITE)
    var y = pad + 54
    c.drawText(person.name, pad, y, title)
    y += 50
    c.drawText("Account with ${person.name.substringBefore(' ')} · ${formatDate(System.currentTimeMillis())}", pad, y, muted)
    y += 40
    c.drawLine(pad, y, width - pad, y, line)
    for (e in sorted) {
        val top = y
        c.drawText(formatDate(e.occurredAt), pad, top + 48, body)
        val what = if (e.kind == DebtKind.GAVE) "I gave you" else "You gave me"
        val note = listOfNotNull(what, e.note, if (e.hasProof) "screenshot attached" else null).joinToString(" · ")
        c.drawText(ellipsize(note, muted, width - pad * 2 - 280), pad, top + 92, muted)
        c.drawText(formatMoney(e.amountMinor, e.currency), width - pad, top + 48, if (e.kind == DebtKind.GAVE) gave else got)
        y += rowH
        c.drawLine(pad, y, width - pad, y, line)
    }
    y += 70
    val balance = Paint(body).apply { typeface = Typeface.DEFAULT_BOLD }
    c.drawText(ellipsize("Balance: $balanceLines", balance, width - pad * 2), pad, y, balance)
    y += 50
    c.drawText("Sent from $from", pad, y, muted)
    return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

private fun ellipsize(text: String, paint: Paint, max: Float): String {
    if (paint.measureText(text) <= max) return text
    var end = text.length
    while (end > 0 && paint.measureText(text.substring(0, end) + "…") > max) end--
    return text.substring(0, end) + "…"
}

/**
 * The pictures to send with a share: a statement picture of [entries] (balance from [all]),
 * then the proof screenshots of those entries.
 */
suspend fun sharePictures(
    context: Context,
    db: com.najeemfasil.expense.data.db.Db,
    person: DebtPerson,
    entries: List<DebtEntry>,
    all: List<DebtEntry>
): List<Uri> {
    val ids = entries.map { it.id }.toSet()
    val proofs = db.read { c -> listProofs(c, person.id).filter { it.first.id in ids } }
    return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        clearShared(context)
        val stamp = System.currentTimeMillis()
        buildList {
            add(shareableFile(context, "statement-$stamp.png", statementPng(person, entries, all)))
            proofs.forEachIndexed { i, (e, bytes) ->
                add(shareableFile(context, "proof-${formatDateFile(e.occurredAt)}-${i + 1}.jpg", bytes))
            }
        }
    }
}

private fun formatDateFile(ts: Long): String = com.najeemfasil.expense.core.toDateInput(ts)
