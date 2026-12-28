package com.najeemfasil.expense.feature.review

import com.najeemfasil.expense.core.Direction
import com.najeemfasil.expense.core.jsTrim
import com.najeemfasil.expense.data.db.Conn
import com.najeemfasil.expense.feature.categories.Category
import com.najeemfasil.expense.feature.categories.CategoryKind
import com.najeemfasil.expense.feature.categories.TYPE_CATEGORIES
import com.najeemfasil.expense.feature.categories.learnRule
import com.najeemfasil.expense.feature.categories.merchantKey
import com.najeemfasil.expense.feature.sms.smsSnippet
import com.najeemfasil.expense.feature.transactions.Transaction
import java.util.Locale

/**
 * One line of the bulk categorise prompt: every uncategorised Review entry with the same shop
 * (and direction), or a single entry when the SMS named no shop. Amounts are never included.
 */
data class BulkItem(
    val number: Int,
    val name: String,
    val direction: Direction,
    /** The shop name as stored, learned as a rule once categorised; null for SMS-only entries. */
    val merchant: String?,
    val transactionIds: List<String>
)

data class BulkFailure(val line: String, val reason: String)

data class BulkResult(
    /** Lines (shops) that got a category. */
    val categorised: Int,
    /** Review entries those lines covered. */
    val transactions: Int,
    /** Lines the AI marked as skip. */
    val skipped: Int,
    val failures: List<BulkFailure>,
    /** Shops in the list that the reply didn't mention. */
    val missing: Int
)

/** Uncategorised Review entries grouped by shop, newest first, numbered from 1. */
fun bulkItems(pending: List<Transaction>): List<BulkItem> {
    val groups = LinkedHashMap<String, MutableList<Transaction>>()
    for (tx in pending) {
        if (tx.categoryId != null) continue
        val key = tx.merchant?.let(::merchantKey).orEmpty()
        val group = if (key.isNotEmpty()) "m|${tx.direction.db}|$key" else "t|${tx.id}"
        groups.getOrPut(group) { mutableListOf() }.add(tx)
    }
    return groups.values.mapIndexed { i, txs ->
        val first = txs.first()
        val merchant = first.merchant?.takeIf { merchantKey(it).isNotEmpty() }
        val name = merchant ?: first.smsBody?.let(::smsSnippet)?.takeIf { it.isNotBlank() } ?: "Unknown payment"
        BulkItem(i + 1, clean(name), first.direction, merchant, txs.map { it.id })
    }
}

/** Categories an AI may pick: refunds, card payments and cash come from the SMS wording, not the shop. */
fun bulkCategories(categories: List<Category>): List<Category> = categories.filter { it.id !in TYPE_CATEGORIES }

/** The text to paste into any AI chat. */
fun bulkPrompt(items: List<BulkItem>, categories: List<Category>): String = buildString {
    appendLine("I track my spending in a budgeting app (UAE and India, bank SMS). These payments came in without a category.")
    appendLine("The names are what the bank SMS shows: often a payment machine, terminal or company name rather than the shop's sign,")
    appendLine("for example \"NNPC 1023 DXB\" or \"ENOC 112\" is a petrol station and \"LULU HYPERMARKET LLC\" is groceries.")
    appendLine("Pick the best category for each payment from the list below.")
    appendLine()
    appendLine("CATEGORIES (use the id before the = sign):")
    for (cat in bulkCategories(categories)) {
        val kind = if (cat.kind == CategoryKind.INCOME) "money in only" else "spending"
        appendLine("${cat.id} = ${cat.name} ($kind)")
    }
    appendLine()
    appendLine("PAYMENTS (number | name | money in or out):")
    for (item in items) appendLine("${item.number} | ${item.name} | ${if (item.direction == Direction.CREDIT) "in" else "out"}")
    appendLine()
    appendLine("REPLY FORMAT. Reply with one line per payment and nothing else (no heading, no notes, no code block):")
    appendLine("number | name | category id")
    appendLine()
    appendLine("Example:")
    appendLine("1 | CARREFOUR CITY CENTRE | groceries")
    appendLine()
    appendLine("Rules:")
    appendLine("- Copy the number and name exactly as given.")
    appendLine("- Use only a category id from the list. Money out never takes a \"money in only\" category.")
    append("- If you can't tell what a payment is, use skip as the category id.")
}

private val SKIP_WORDS = setOf("skip", "unknown", "none", "-", "?", "n/a", "na")
private val LEADING_JUNK = Regex("^[\\s>*`#\\-•]+")
private val NUMBER = Regex("^#?(\\d+)[.)]?$")

/**
 * Reads the AI's reply and puts each named Review entry in its category (they stay in Review to
 * approve), remembering the shop for future SMS. Lines without a "|" are treated as chatter and
 * ignored. Items are matched by name first, so a reply still lands right if new SMS arrived and
 * the numbering moved; a line with only a number uses the number.
 */
fun applyBulkReply(db: Conn, items: List<BulkItem>, categories: List<Category>, reply: String): BulkResult {
    val allowed = bulkCategories(categories)
    val byNumber = items.associateBy { it.number }
    val chosen = LinkedHashMap<BulkItem, Category>()
    val skipped = mutableSetOf<BulkItem>()
    val failures = mutableListOf<BulkFailure>()

    for (raw in reply.lines()) {
        val line = raw.replace(LEADING_JUNK, "").jsTrim()
        if (!line.contains('|')) continue
        val parts = line.split('|').map { clean(it) }.filter { it.isNotEmpty() }
        if (parts.size < 2) {
            failures += BulkFailure(line, "Expected number | name | category")
            continue
        }
        val number = NUMBER.find(parts[0])?.groupValues?.get(1)?.toIntOrNull()
        val name = if (number != null) parts.subList(1, parts.size - 1).joinToString(" | ") else parts.subList(0, parts.size - 1).joinToString(" | ")
        val answer = parts.last()
        if (name.equals("name", true) && answer.equals("category id", true)) continue // the format line echoed back

        val item = findItem(items, byNumber, number, name)
        if (item == null) {
            failures += BulkFailure(line, "Not in the Review list any more")
            continue
        }
        if (answer.lowercase(Locale.ROOT) in SKIP_WORDS) {
            chosen.remove(item)
            skipped += item
            continue
        }
        val category = findCategory(allowed, answer)
        when {
            category == null -> failures += BulkFailure(line, "No category called \"$answer\"")
            category.kind == CategoryKind.INCOME && item.direction == Direction.DEBIT ->
                failures += BulkFailure(line, "\"${category.name}\" is for money in, but this is money out")
            else -> {
                skipped -= item
                chosen[item] = category
            }
        }
    }

    db.transaction {
        val now = System.currentTimeMillis()
        for ((item, category) in chosen) {
            for (chunk in item.transactionIds.chunked(500)) {
                db.run(
                    "UPDATE transactions SET category_id = ?, updated_at = ? WHERE status = 'pending' AND id IN (${chunk.joinToString(",") { "?" }})",
                    category.id,
                    now,
                    *chunk.toTypedArray()
                )
            }
            learnRule(db, item.merchant, category.id)
        }
    }

    val answered = chosen.keys + skipped
    return BulkResult(
        categorised = chosen.size,
        transactions = chosen.keys.sumOf { it.transactionIds.size },
        skipped = skipped.size,
        failures = failures,
        missing = items.count { it !in answered }
    )
}

private fun findItem(items: List<BulkItem>, byNumber: Map<Int, BulkItem>, number: Int?, name: String): BulkItem? {
    val numbered = number?.let(byNumber::get)
    if (name.isEmpty()) return numbered
    if (numbered != null && sameName(numbered, name)) return numbered
    return items.firstOrNull { sameName(it, name) }
}

private fun sameName(item: BulkItem, name: String): Boolean {
    if (item.name.equals(name, ignoreCase = true)) return true
    val key = merchantKey(name)
    return key.isNotEmpty() && key == merchantKey(item.name)
}

private fun findCategory(categories: List<Category>, answer: String): Category? {
    val a = answer.removeSuffix(".").jsTrim()
    return categories.firstOrNull { it.id.equals(a, true) } ?: categories.firstOrNull { it.name.equals(a, true) }
}

/** Keeps a name on one line of the prompt and strips the quotes and backticks AIs add. */
private fun clean(text: String): String = text.replace('|', '/').replace(Regex("\\s+"), " ").trim().trim('"', '\'', '`', '*').trim()
