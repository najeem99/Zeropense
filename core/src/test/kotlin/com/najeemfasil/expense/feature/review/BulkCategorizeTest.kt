package com.najeemfasil.expense.feature.review

import com.najeemfasil.expense.data.db.Conn
import com.najeemfasil.expense.data.db.testDb
import com.najeemfasil.expense.feature.categories.MerchantRule
import com.najeemfasil.expense.feature.categories.listCategories
import com.najeemfasil.expense.feature.categories.listRules
import com.najeemfasil.expense.feature.transactions.getTransaction
import com.najeemfasil.expense.feature.transactions.listPending
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun Conn.pending(id: String, merchant: String?, at: Long, direction: String = "debit", category: String? = null, body: String = "Purchase of AED 12.50 at SHOP") {
    run(
        """INSERT INTO transactions (id, status, source, amount_minor, currency, direction, merchant, occurred_at, category_id,
             sms_hash, sms_sender, sms_body, created_at, updated_at)
           VALUES (?, 'pending', 'sms', 1250, 'AED', ?, ?, ?, ?, ?, 'ENBD', ?, 1, 1)""",
        id,
        direction,
        merchant,
        at,
        category,
        "hash-$id",
        body
    )
}

class BulkCategorizeTest {
    private fun setUp(): Conn = testDb().apply {
        pending("a1", "NNPC 1023 DXB", 50)
        pending("a2", "nnpc 77 dxb", 40)
        pending("b", "LULU HYPERMARKET LLC", 30)
        pending("c", "CARREFOUR", 20, category = "groceries")
        pending("d", null, 10, body = "Your a/c was debited AED 99.00 on 01/12 ref 55443")
    }

    @Test
    fun groupsUncategorisedShopsAndLeavesAmountsOutOfThePrompt() {
        val db = setUp()
        val items = bulkItems(listPending(db))
        assertEquals(listOf("NNPC 1023 DXB", "LULU HYPERMARKET LLC"), items.take(2).map { it.name })
        assertEquals(listOf("a1", "a2"), items[0].transactionIds)
        assertEquals(3, items.size) // CARREFOUR already has a category
        assertNull(items[2].merchant)

        val prompt = bulkPrompt(items, listCategories(db))
        assertTrue("1 | NNPC 1023 DXB | out" in prompt)
        assertTrue("groceries = Groceries (spending)" in prompt)
        assertTrue("salary = Salary (money in only)" in prompt)
        assertFalse("card-payment =" in prompt)
        assertFalse("12.50" in prompt || "99" in prompt || "1250" in prompt)
    }

    @Test
    fun appliesTheReplyCountsFailuresAndLearnsTheShop() {
        val db = setUp()
        val items = bulkItems(listPending(db))
        val reply = """
            Sure! Here you go:
            ```
            1 | NNPC 1023 DXB | fuel
            2 | LULU HYPERMARKET LLC | Groceries
            3 | ${items[2].name} | skip
            9 | SOMETHING ELSE | fuel
            ```
        """.trimIndent()
        val r = applyBulkReply(db, items, listCategories(db), reply)
        assertEquals(2, r.categorised)
        assertEquals(3, r.transactions)
        assertEquals(1, r.skipped)
        assertEquals(0, r.missing)
        assertEquals(listOf("Not in the Review list any more"), r.failures.map { it.reason })

        assertEquals("fuel", getTransaction(db, "a2")!!.categoryId)
        assertEquals("groceries", getTransaction(db, "b")!!.categoryId)
        assertNull(getTransaction(db, "d")!!.categoryId)
        assertTrue(MerchantRule("NNPC DXB", "fuel") in listRules(db))
        assertTrue(MerchantRule("LULU HYPERMARKET", "groceries") in listRules(db))
    }

    @Test
    fun rejectsUnknownAndWrongDirectionCategoriesAndMatchesByNameWhenNumbersMoved() {
        val db = setUp()
        val items = bulkItems(listPending(db))
        val reply = "5 | LULU HYPERMARKET LLC | groceries\n1 | NNPC 1023 DXB | salary\n3 | x | snacks\n2 | groceries"
        val r = applyBulkReply(db, items, listCategories(db), reply)
        // Line 1 matched by name despite the wrong number; line 4 by number only.
        assertEquals(1, r.categorised)
        assertEquals(2, r.failures.size)
        assertTrue(r.failures[0].reason.contains("for money in"))
        assertTrue(r.failures[1].reason.contains("Not in the Review list"))
        assertEquals(2, r.missing)
        assertEquals("groceries", getTransaction(db, "b")!!.categoryId)
    }
}
