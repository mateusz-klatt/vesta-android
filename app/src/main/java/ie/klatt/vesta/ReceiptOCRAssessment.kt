package ie.klatt.vesta

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** Compares printed readings using arithmetic without reconstructing any amount. */
internal class ReceiptOCRAssessment(lines: List<String>) {
    private var fiscalTotal: BigDecimal? = null
    private var payableTotal: BigDecimal? = null
    private var itemTotal = BigDecimal.ZERO
    private var discountTotal = BigDecimal.ZERO
    private var balancedRows = 0
    private var namedBalancedRows = 0
    private var inconsistentRows = 0
    private var ambiguousDiscountRows = 0
    private val balancedAmounts = mutableMapOf<BigDecimal, Int>()
    private val discountAmounts = mutableMapOf<BigDecimal, Int>()
    private val unclassifiedAmounts = mutableMapOf<BigDecimal, Int>()

    init {
        for ((index, line) in lines.withIndex()) {
            val label = line.uppercase(Locale.ROOT).stripReceiptDiacritics().replace('Ł', 'L').trimReceiptWhitespace()
            val total = totalPattern.matchEntire(label)
            val printed = total?.groupValues?.get(2)?.receiptDecimal()
            if (printed != null) {
                if (total.groupValues[1] == "DO ZAPLATY") payableTotal = printed else fiscalTotal = printed
                continue
            }

            val discountItem = discountItemPattern.matchEntire(label)
            if (discountItem != null) {
                val (_, quantityText, unitText, totalText, suffix) = discountItem.groupValues
                val quantity = if (quantityText == "I") BigDecimal.ONE else quantityText.receiptDecimal()
                val unitPrice = unitText.receiptDecimal()
                val lineTotal = totalText.receiptDecimal()
                if (quantity != null && unitPrice != null && lineTotal != null &&
                    quantity.signum() > 0 && unitPrice.signum() > 0 && lineTotal.signum() > 0
                ) {
                    ambiguousDiscountRows++
                    // A joined discount label obscures the positive amount's role.
                    if (matchesProduct(quantity, unitPrice, lineTotal)) unclassifiedAmounts.record(lineTotal)
                    negativeAmount.findAll(suffix).mapNotNull { it.groupValues[1].receiptDecimal() }.forEach(::recordDiscount)
                    unsignedAmount.matchEntire(suffix)?.groupValues?.get(1)?.receiptDecimal()
                        ?.let { unclassifiedAmounts.record(it) }
                    // A lone signed amount can be a separate OCR fragment of the discount.
                    lines.getOrNull(index + 1)?.trimReceiptWhitespace()?.let(negativeAmount::matchEntire)
                        ?.groupValues?.get(1)?.receiptDecimal()?.let(::recordDiscount)
                    continue
                }
            }

            val discount = discountPattern.matchEntire(label)?.groupValues?.get(1)?.receiptDecimal()
            if (discount != null) {
                recordDiscount(discount)
                continue
            }

            val item = itemPattern.find(line) ?: continue
            val (_, quantityText, unitText, totalText) = item.groupValues
            val quantity = quantityText.receiptDecimal() ?: continue
            val unitPrice = unitText.receiptDecimal() ?: continue
            val lineTotal = totalText.receiptDecimal() ?: continue
            if (matchesProduct(quantity, unitPrice, lineTotal)) {
                balancedRows++
                balancedAmounts.record(lineTotal)
                itemTotal += lineTotal
                if (line.substring(0, item.range.first).hasReceiptLetter()) namedBalancedRows++
            } else {
                inconsistentRows++
            }
        }
    }

    private val printedTotal: BigDecimal? get() = payableTotal ?: fiscalTotal
    private val calculationRows: Int get() = balancedRows + inconsistentRows + ambiguousDiscountRows
    private val reconciles: Boolean
        get() {
            val total = printedTotal ?: return false
            return balancedRows > 0 && inconsistentRows == 0 && ambiguousDiscountRows == 0 &&
                (itemTotal - discountTotal).compareTo(total) == 0
        }

    val needsRetry: Boolean get() = printedTotal != null && calculationRows > 0 && !reconciles

    fun improves(on: ReceiptOCRAssessment): Boolean {
        // Additional names alone cannot account for an ambiguous amount.
        if ((on.ambiguousDiscountRows != 0 && !reconciles) ||
            on.printedTotal == null || printedTotal != on.printedTotal ||
            (on.payableTotal != null && on.payableTotal != payableTotal) ||
            (on.fiscalTotal != null && on.fiscalTotal != fiscalTotal) ||
            inconsistentRows > on.inconsistentRows ||
            ambiguousDiscountRows != 0 ||
            calculationRows < on.calculationRows ||
            namedBalancedRows < on.namedBalancedRows ||
            on.balancedAmounts.any { (amount, count) -> balancedAmounts.getOrDefault(amount, 0) < count } ||
            on.discountAmounts.any { (amount, count) -> discountAmounts.getOrDefault(amount, 0) < count } ||
            on.unclassifiedAmounts.any { (amount, count) ->
                val classified = on.balancedAmounts.getOrDefault(amount, 0) + on.discountAmounts.getOrDefault(amount, 0)
                balancedAmounts.getOrDefault(amount, 0) + discountAmounts.getOrDefault(amount, 0) < classified + count
            }
        ) return false
        return (reconciles && !on.reconciles) || namedBalancedRows > on.namedBalancedRows ||
            (balancedRows > on.balancedRows && inconsistentRows < on.inconsistentRows)
    }

    private fun recordDiscount(amount: BigDecimal) {
        val magnitude = amount.abs()
        discountAmounts.record(magnitude)
        discountTotal += magnitude
    }

    private fun MutableMap<BigDecimal, Int>.record(amount: BigDecimal) {
        this[amount] = getOrDefault(amount, 0) + 1
    }

    private companion object {
        val itemPattern = receiptRegex(
            """(?:^|[^0-9.,\p{L}])([0-9]{1,6}(?:[.,][0-9]{1,4})?)\s*(?:L|SZT|KG|G|M)?\s*[*×X=]\s*([0-9]{1,9}[.,][0-9]{2,4})\s+([0-9]{1,9}[.,][0-9]{2}0{0,2})(?![0-9.,])""",
            ignoreCase = true,
        )
        val discountPattern = receiptRegex("""^(?:OPUST|RABAT)\b.*?([+-]?[0-9]{1,9}[.,][0-9]{2})(?:\s+PLN)?(?:\s+[A-G])?$""")
        val discountItemPattern = receiptRegex(
            """^(?:OPUST|RABAT)\b.*?[^0-9.,\p{L}]""" +
                """([0-9]{1,6}(?:[.,][0-9]{1,4})?|I(?=\s*SZT\b))\s*(?:L|SZT|KG|G|M)?\s*[*×X=]\s*""" +
                """([0-9]{1,9}[.,][0-9]{2,4})\s+([0-9]{1,9}[.,][0-9]{2}0{0,2})(?![0-9.,])""" +
                """(?:\s*PLN(?![\p{L}\p{N}]))?(?:\s*[A-G](?!\p{L}))?(.*)$""",
        )
        val negativeAmount = receiptRegex(
            """(?:^|[^\p{L}\p{N}.,])[-−–—]\s*([0-9]{1,9}[.,][0-9]{2})(?![0-9.,])""" +
                """(?:\s*PLN(?![\p{L}\p{N}]))?(?:\s*[A-G](?![\p{L}\p{N}]))?(?=$|[^\p{L}\p{N}.,])""",
            ignoreCase = true,
        )
        val unsignedAmount = receiptRegex("""^\s*\+?([0-9]{1,9}[.,][0-9]{2})(?:\s*PLN)?(?:\s*[A-G])?\s*$""")
        val totalPattern = receiptRegex("""^(SUMA PLN|DO ZAPLATY)\s+([0-9]{1,9}[.,][0-9]{2})\s*(?:PLN)?$""")

        fun matchesProduct(quantity: BigDecimal, unitPrice: BigDecimal, lineTotal: BigDecimal): Boolean {
            // Swift's NSDecimalRound .plain rounds ties away from zero.
            return (quantity * unitPrice).setScale(2, RoundingMode.HALF_UP).compareTo(lineTotal) == 0
        }
    }
}
