package ie.klatt.vesta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class HestiaReceiptConfirmLinesTest {
    @Test
    fun normalizesMoneyAsTheWebReviewDoes() {
        assertEquals("12.5", HestiaReceiptConfirmLines.normalizeDecimal(" 012,50 "))
        assertEquals("0", HestiaReceiptConfirmLines.normalizeDecimal("-0.00"))
        assertEquals("-0.5", HestiaReceiptConfirmLines.normalizeDecimal("-0.50"))
        assertNull(HestiaReceiptConfirmLines.normalizeDecimal("1.23456"))
        assertNull(HestiaReceiptConfirmLines.normalizeDecimal("1234567890"))
        assertNull(HestiaReceiptConfirmLines.normalizeDecimal("1".repeat(81)))
        assertNull(HestiaReceiptConfirmLines.normalizeDecimal("1e3"))
        // An 11-digit amount with a valid PESEL checksum would be redacted by Hestia.
        assertNull(HestiaReceiptConfirmLines.normalizeMoney("4405140.1359"))
        assertEquals("4405140.1358", HestiaReceiptConfirmLines.normalizeMoney("4405140.1358"))
        assertNull(HestiaReceiptConfirmLines.normalizeMoney("123456789.1234"))
        assertEquals("14.5", HestiaReceiptConfirmLines.normalizeTotal("14.50"))
        assertNull(HestiaReceiptConfirmLines.normalizeTotal("0.00"))
        assertNull(HestiaReceiptConfirmLines.normalizeTotal("-1"))
        assertNull(HestiaReceiptConfirmLines.normalizeTotal("abc"))
    }

    @Test
    fun keepsStoredLinesThatAddUpAndFillsAPartialRead() {
        val lines = listOf(line(net = "10.00"), line(kind = "deposit", gross = "0.50", net = "0.50"))
        assertEquals(HestiaReceiptConfirmLinePlan(null, null), plan("receipt", lines, "10.5"))

        val remainder = plan(null, lines, "12.75")
        assertEquals(HestiaReceiptTotalAdjustment.Remainder, remainder.adjustment)
        val added = requireNotNull(remainder.lines).last()
        assertEquals(
            listOf(HestiaReceiptLineKind.Item, "Pozostałe / nierozpoznane pozycje", "1", "2.25", "0", "2.25"),
            listOf(added.kind, added.name, added.quantity, added.gross, added.discount, added.net),
        )
        assertEquals(3, remainder.lines?.size)
    }

    @Test
    fun theNoteShowsWhatTheAddedLineIsWorth() {
        fun amount(lines: List<HestiaReceiptStoredLine>, total: String) =
            (planReceiptConfirm("receipt", lines, null, "Fixture shop", total) as HestiaReceiptInboxConfirmPlan.Ready).adjustmentAmount

        assertEquals("2.75", amount(listOf(line(net = "10.00")), "12.75"))
        // The items come to more than the total, so one line with the total replaces them.
        assertEquals("7.5", amount(listOf(line(net = "10.00")), "7.50"))
        assertNull(amount(listOf(line(net = "10.00")), "10"))
    }

    @Test
    fun cleansUsableLinesAndKeepsTheirOptionalFields() {
        val lines = listOf(
            line(name = " Fixture\titem ", ptu = null, unit = " kg ", unitPrice = "10,00"),
            line(name = "Fixture 123456789012", unit = "   "),
            line(name = "Fixture", unit = "123456789012"),
            line(kind = "other", gross = "-1.00", net = "-1.00"),
            line(kind = "deposit", gross = "-0.50", net = "-0.50"),
            line(kind = "basket_discount", gross = "-0.50", net = "-0.50"),
            line(name = "Na\u0301zwa", unit = "szt\r"),
            line(name = "Fixture\nline"),
        )
        val planned = requireNotNull(plan(null, lines, "50").lines)
        val first = planned.first()
        assertEquals(listOf("Fixture item", null, "kg", "10"), listOf(first.name, first.ptu, first.unit, first.unitPrice))
        assertNull(planned[1].unit)
        assertEquals("Pozostałe / nierozpoznane pozycje", planned.last().name)
        assertEquals(lines.size + 1, planned.size)
    }

    @Test
    fun confirmsByTheTotalWhenItemsCannotBeUsed() {
        val summaries = listOf(
            listOf(line(net = "20.00")),
            listOf(line(gross = "1.00", net = "1.00"), line(name = "[REDACTED]", gross = "1.00", net = "1.00")),
            listOf(line(kind = "future")),
            listOf(line(ptu = "Z")),
            listOf(line(name = null)),
            listOf(line(name = "́")),
            listOf(line(name = "Fixture\u0007")),
            listOf(line(unit = "u".repeat(17))),
            listOf(line(unit = "kg\u0000")),
            listOf(line(quantity = "x")),
            listOf(line(unitPrice = "x")),
            listOf(line(name = "Code 123456", unit = "789012")),
            listOf(line(gross = null)),
            listOf(line(gross = "10.00", discount = "1.00", net = "10.00")),
            listOf(line(kind = "item", gross = "-1", net = "-1")),
            listOf(line(kind = "deposit", gross = "0", net = "0")),
            listOf(line(kind = "basket_discount", gross = "1", net = "1")),
            listOf(line(kind = "other", gross = "2", discount = "1", net = "1")),
            listOf(line(kind = "item", gross = "1", discount = "-1", net = "2")),
            listOf(line(kind = "item", gross = "1", discount = "2", net = "-1")),
            listOf(line(kind = "deposit", gross = "2", discount = "1", net = "1")),
            listOf(line(kind = "basket_discount", gross = "-2", discount = "-1", net = "-1")),
            listOf(line(discount = "x")),
            listOf(line(discount = null)),
            listOf(line(net = null)),
            listOf(line(name = "Fix\u200Bture")),
            listOf(line(name = "Fix\uD800ture")),
            listOf(line(name = "Fix\u007Fture")),
            listOf(line(name = "x".repeat(129))),
            listOf(line(name = "\uAC00".repeat(128))),
            // The items exceed the total, or the missing remainder is too large to send.
            listOf(line(gross = "11.00", net = "11.00")),
            List(301) { line(net = "0.01", gross = "0.01") },
        )
        summaries.forEach { lines ->
            val result = plan("invoice", lines, "10")
            assertEquals(HestiaReceiptTotalAdjustment.Summary, result.adjustment)
            val total = requireNotNull(result.lines).single()
            assertEquals(listOf(HestiaReceiptLineKind.Other, "Tylko suma", "10"), listOf(total.kind, total.name, total.net))
        }
        assertEquals(
            HestiaReceiptTotalAdjustment.Summary,
            plan(null, List(MaxLines) { line(net = "0.01", gross = "0.01") }, "10").adjustment,
        )
        assertEquals(
            HestiaReceiptTotalAdjustment.Summary,
            plan(null, listOf(line(kind = "other", gross = "-1", net = "-1")), "999999999.5").adjustment,
        )
    }

    @Test
    fun paymentConfirmationsAndUnknownDocumentsMustAddUp() {
        for (kind in listOf("payment_confirmation", "future_kind")) {
            assertEquals(
                HestiaReceiptConfirmLineError.TotalMismatch,
                assertThrows(HestiaReceiptConfirmLineFailure::class.java) { plan(kind, listOf(line()), "11") }.error,
            )
            assertEquals(
                HestiaReceiptConfirmLineError.InvalidForm,
                assertThrows(HestiaReceiptConfirmLineFailure::class.java) { plan(kind, listOf(line(quantity = null)), "10") }.error,
            )
            assertEquals(
                HestiaReceiptConfirmLineError.InvalidForm,
                assertThrows(HestiaReceiptConfirmLineFailure::class.java) {
                    plan(kind, List(MaxLines + 1) { line() }, "10")
                }.error,
            )
            assertEquals(HestiaReceiptConfirmLinePlan(null, null), plan(kind, listOf(line()), "10"))
        }
    }

    @Test
    fun anEmptyInvoiceSendsOneSummaryLineNamedAfterTheDocument() {
        val empty = plan("invoice", emptyList(), "10")
        assertEquals(HestiaReceiptConfirmLinePlan(null, null), empty)
        fun name(invoice: String?, shop: String?) = requireNotNull(
            HestiaReceiptConfirmLines.linesForRequest(empty, "invoice", emptyList(), invoice, shop, "10"),
        ).single().also { assertEquals("10", it.net) }.name

        assertEquals("FV 1/2030", name(" FV 1/2030 ", "Fixture shop"))
        assertEquals("Fixture shop", name("[usunięto]", "Fixture shop"))
        assertEquals("Fixture shop", name("FV\u0007", "Fixture  shop"))
        assertEquals("Document", name(null, "[REDACTED]"))
        assertEquals("Document", name("\u0301", "\uAC00".repeat(128)))
        assertEquals("Document", name(null, null))
        assertNull(HestiaReceiptConfirmLines.linesForRequest(empty, "receipt", emptyList(), "FV", null, "10"))
        assertNull(HestiaReceiptConfirmLines.linesForRequest(empty, "invoice", listOf(line()), "FV", null, "10"))
        val summary = plan(null, listOf(line(kind = "future")), "10")
        assertEquals(summary.lines, HestiaReceiptConfirmLines.linesForRequest(summary, "invoice", emptyList(), "FV", null, "10"))
    }

    private fun plan(kind: String?, lines: List<HestiaReceiptStoredLine>, total: String) =
        HestiaReceiptConfirmLines.plan(kind, lines, total)

    private fun line(
        kind: String? = "item",
        name: String? = "Fixture item",
        quantity: String? = "1",
        gross: String? = "10.00",
        discount: String? = "0.00",
        net: String? = "10.00",
        ptu: String? = "A",
        unit: String? = null,
        unitPrice: String? = null,
    ) = HestiaReceiptStoredLine(kind, name, quantity, gross, discount, net, ptu, unit, unitPrice)

    private companion object {
        const val MaxLines = 300
    }
}
