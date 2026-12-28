package com.najeemfasil.expense.feature.transactions

import com.najeemfasil.expense.core.addMonths
import com.najeemfasil.expense.core.localTime
import com.najeemfasil.expense.data.db.testDb
import com.najeemfasil.expense.feature.categories.CARD_PAYMENT_CATEGORY
import com.najeemfasil.expense.feature.insights.listInsightTxs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CountedMonthTest {
    private val jan = localTime(2027, 0, 1)
    private val feb = addMonths(jan, 1)
    private val sentJan20 = localTime(2027, 0, 20, 12)

    @Test
    fun aRemittanceForNextMonthCountsInThatMonthOnly() {
        val db = testDb()
        val id = saveTransaction(db, null, manual(amount = 500_00, merchant = "Aspora", categoryId = "remittance", at = sentJan20).copy(countedMonth = feb))
        saveTransaction(db, null, manual(amount = 20_00, merchant = "Lulu", categoryId = "groceries", at = sentJan20))

        assertEquals(listOf("Lulu"), listAccepted(db, jan, feb).map { it.merchant })
        assertEquals(listOf("Aspora"), listAccepted(db, feb, addMonths(feb, 1)).map { it.merchant })
        assertEquals(listOf(20_00L), listSummaryInputs(db, jan, feb).map { it.amountMinor })
        assertEquals(listOf(500_00L), listSummaryInputs(db, feb, addMonths(feb, 1)).map { it.amountMinor })
        assertEquals(feb, listInsightTxs(db).single { it.id == id }.occurredAt)

        val tx = getTransaction(db, id)!!
        assertEquals(sentJan20, tx.occurredAt)
        assertEquals(feb, tx.countedAt)

        // Moving it back to the month it was sent.
        saveTransaction(db, id, manual(amount = 500_00, merchant = "Aspora", categoryId = "remittance", at = sentJan20))
        assertEquals(2, listAccepted(db, jan, feb).size)
    }

    @Test
    fun cardPaymentsCanBeLeftOutOfTheList() {
        val db = testDb()
        saveTransaction(db, null, manual(merchant = "Card payment", categoryId = CARD_PAYMENT_CATEGORY, at = sentJan20))
        saveTransaction(db, null, manual(merchant = "Lulu", categoryId = "groceries", at = sentJan20))
        assertEquals(2, listAccepted(db, jan, feb).size)
        val list = listAccepted(db, jan, feb, includeCardPayments = false)
        assertEquals(listOf("Lulu"), list.map { it.merchant })
        assertTrue(list.none { it.categoryId == CARD_PAYMENT_CATEGORY })
    }
}
