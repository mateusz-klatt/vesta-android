package ie.klatt.vesta

import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs

/** An axis-aligned box in normalized image coordinates with its origin at the bottom left. */
internal data class ReceiptTextBox(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX: Double get() = x
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midX: Double get() = x + width / 2
    val midY: Double get() = y + height / 2

    companion object {
        val zero = ReceiptTextBox(0.0, 0.0, 0.0, 0.0)
    }
}

internal data class TextFragment(
    val text: String,
    val box: ReceiptTextBox,
    /** Rise over run of the upper text edge in normalized image coordinates. */
    val rowSlope: Double? = null,
) {
    val hasFiniteBox: Boolean
        get() = box.x.isFinite() && box.y.isFinite() &&
            box.width.isFinite() && box.height.isFinite() &&
            box.width >= 0 && box.height >= 0 && box.maxX.isFinite() && box.maxY.isFinite()
}

/** Groups receipt fragments into bands, top to bottom and left to right. */
internal object ReceiptLineOrdering {
    const val bandTolerance = 0.5
    private const val slopeNeighborhood = 0.075
    private const val priceColumnTolerance = 0.03
    private const val tilingAspectRatio = 3.0
    private const val maxStripAspectRatio = 0.75
    private val smallTaxedDepositLimit = BigDecimal.ONE

    data class Ordering(val lines: List<TextFragment>, val needsReview: Boolean)

    fun lines(from: List<TextFragment>, imageAspectRatio: Double = 1.0): List<String> =
        ordering(from, imageAspectRatio).lines.map(TextFragment::text)

    fun ordering(from: List<TextFragment>, imageAspectRatio: Double = 1.0): Ordering {
        val usable = mutableListOf<TextFragment>()
        val held = mutableListOf<TextFragment>()
        var invalidSlope = false
        for (fragment in from) {
            val text = fragment.text.trimReceiptWhitespace()
            if (text.isEmpty()) continue
            if (!fragment.hasFiniteBox) {
                held += TextFragment(text, ReceiptTextBox.zero)
                continue
            }
            val slope = fragment.rowSlope?.takeIf(Double::isFinite)
            invalidSlope = invalidSlope || (fragment.rowSlope != null && slope == null)
            usable += fragment.copy(text = text, rowSlope = slope)
        }
        if (usable.isEmpty()) return Ordering(held, held.isNotEmpty())

        val heights = usable.map { it.box.height }.sorted()
        val verticalScale = orderingScale(imageAspectRatio)
        val tolerance = maxOf(heights[heights.size / 2] * bandTolerance, 0.002 * verticalScale)
        val text = usable.map(TextFragment::text)
        val centers = alignRows(usable, verticalScale)
        val (discountRows, hasRefusedRepair) = discountRows(usable, text, centers, tolerance)
        // A column fit cannot override an ambiguity found by the discount repair.
        val (rows, needsReview) = if (hasRefusedRepair) {
            discountRows to true
        } else {
            curvedRows(usable, text, discountRows, centers, tolerance, verticalScale)
        }
        val lines = rows.map { row ->
            val ordered = row.sortedWith { a, b -> compareReceiptCoordinates(usable[a].box.minX, usable[b].box.minX) }
            // Anchor on the label at photo seams, even if a price sits a row lower.
            TextFragment(ordered.joinToString(" ") { text[it] }, usable[ordered.first()].box)
        }
        return Ordering(lines + held, invalidSlope || held.isNotEmpty() || needsReview)
    }

    // ReceiptOCRStrip.orderingScale on iOS also applies to whole-image ordering.
    private fun orderingScale(aspectRatio: Double): Double =
        if (aspectRatio > tilingAspectRatio) maxStripAspectRatio / aspectRatio else 1.0

    private fun bands(centers: List<Double>, tolerance: Double): List<List<Int>> {
        val sorted = centers.indices.sortedWith { a, b -> compareReceiptCoordinates(centers[b], centers[a]) }
        val bands = mutableListOf<MutableList<Int>>()
        var bandMid = 0.0
        for (index in sorted) {
            val last = bands.lastOrNull()
            if (last != null && abs(centers[index] - bandMid) <= tolerance) {
                last += index
                bandMid = last.sumOf { centers[it] } / last.size
            } else {
                bands += mutableListOf(index)
                bandMid = centers[index]
            }
        }
        return bands
    }

    private val signedPrice = receiptRegex("""^[-−][0-9]{1,9}[.,][0-9]{2}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?$""", ignoreCase = true)
    private val amountTail = receiptRegex("""(?:^|\s)[+−-]?[0-9]{1,9}[.,][0-9]{2}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?\z""", ignoreCase = true)
    private val discountName = receiptRegex("""^(?:[O0U]PU[S5]T|RABAT)(?:\s+(.+))?$""", ignoreCase = true)
    private val discountPrefix = receiptRegex("""^(?:[O0U]PU[S5]T|RABAT)\b""", ignoreCase = true)
    private val calculation = receiptRegex(
        """^(?:[0-9]{1,6}(?:[.,][0-9]{1,4})?|I(?=\s*SZT\b))\s*(?:L|SZT|KG|G|M)?\s*[*×X=]\s*[0-9]{1,9}[.,][0-9]{2}\s+[0-9]{1,9}[.,][0-9]{2}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?$""",
        ignoreCase = true,
    )

    private fun isSignedPrice(text: String): Boolean = text.startsWithMinus() && signedPrice.matches(text)

    private fun hasAmountTail(text: String): Boolean = amountTail.containsMatchIn(text)

    private fun isBareDiscountLabel(text: String): Boolean = discountName.matches(text) && !hasAmountTail(text)

    private fun discountRows(
        fragments: List<TextFragment>, text: List<String>, centers: List<Double>, tolerance: Double,
    ): Pair<List<List<Int>>, Boolean> {
        var positions = centers
        val originalRows = bands(positions, tolerance)
        var rows = originalRows
        var hasRefusedRepair = false
        val signedPrices = text.indices.filter { isSignedPrice(text[it]) }
        if (signedPrices.isEmpty()) return rows to false
        val singletonRows = originalRows.filter { it.size == 1 }.map { it[0] }.toSet()

        val boxes = fragments.map(TextFragment::box)
        val discountLabels = text.indices.filter { isBareDiscountLabel(text[it]) }
        fun rawAligned(label: Int, amount: Int): Boolean =
            boxes[label].maxX <= boxes[amount].minX && abs(boxes[amount].midY - boxes[label].midY) <= tolerance

        for (row in originalRows.filter { it.size == 2 }) {
            val (label, item) = row.sortedWith { a, b -> compareReceiptCoordinates(boxes[a].minX, boxes[b].minX) }
            if (label !in discountLabels || !calculation.matches(text[item]) ||
                boxes[label].maxX > boxes[item].minX ||
                abs(boxes[label].midY - boxes[item].midY) <= tolerance
            ) continue
            val signedInColumn = signedPrices.filter { candidate ->
                rawAligned(label, candidate) && abs(boxes[candidate].maxX - boxes[item].maxX) <= priceColumnTolerance
            }
            // A grouped signed amount is evidence but cannot be moved by this repair.
            if (signedInColumn.isEmpty()) continue
            if (signedInColumn.size > 1) hasRefusedRepair = true
            val discount = signedInColumn.filter { it in singletonRows }.singleOrNull()
            if (discount == null || discountLabels.any { it != label && rawAligned(it, discount) } ||
                listOf(discount) !in rows
            ) {
                hasRefusedRepair = true
                continue
            }

            // Use raw offsets from the label for this pair only.
            val proposed = positions.toMutableList()
            for (index in listOf(item, discount)) {
                proposed[index] = positions[label] + (boxes[index].midY - boxes[label].midY)
            }
            val columnAmounts = boxes.indices.filter {
                abs(boxes[it].maxX - boxes[item].maxX) <= priceColumnTolerance && hasAmountTail(text[it])
            }
            if (columnAmounts.sortedWith { a, b -> compareReceiptCoordinates(positions[b], positions[a]) } !=
                columnAmounts.sortedWith { a, b -> compareReceiptCoordinates(proposed[b], proposed[a]) }
            ) {
                hasRefusedRepair = true
                continue
            }

            val candidate = bands(proposed, tolerance)
            fun otherRows(groups: List<List<Int>>): List<List<Int>> =
                groups.map { row -> row.filter { it != item && it != discount } }.filter { it.isNotEmpty() }

            val itemRow = candidate.firstOrNull { item in it }
            if (candidate.none { it.size == 2 && label in it && discount in it } ||
                itemRow == null || !itemRow.all {
                    it == item || (boxes[it].maxX <= boxes[item].minX &&
                        abs(boxes[it].midY - boxes[item].midY) <= tolerance &&
                        !hasAmountTail(text[it]) && !discountPrefix.containsMatchIn(text[it]))
                } || otherRows(rows) != otherRows(candidate)
            ) {
                hasRefusedRepair = true
                continue
            }
            positions = proposed
            rows = candidate
        }
        return rows to hasRefusedRepair
    }

    private data class PriceCandidate(val label: Int, val rise: Double, val run: Double) {
        fun residual(slope: Double): Double = abs(rise - slope * run)
    }

    private data class CompetingOwners(val price: Int, val labels: List<Int>, val requiresUnpricedDeposit: Boolean)
    private data class DepositSubtotal(val label: Int, val price: Int, val value: BigDecimal)
    private data class LabelGeometry(val x: Double, val y: Double, val right: Double)
    private data class Anchor(val y: Double, val slope: Double)

    private val rightAmount = receiptRegex(
        """^(?=[+−-]?[0-9]|I(?=\s*SZT\b)).*[0-9][.,][0-9]{2}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?$""",
        ignoreCase = true,
    )
    private val quantityOnly = receiptRegex(
        """^(?:[0-9]{1,6}(?:[.,][0-9]{1,4})?|I(?=\s*SZT\b))\s*(?:L|SZT|KG|G|M)?\s*[*×X=]\s*[0-9]{1,9}[.,][0-9]{2,4}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?$""",
        ignoreCase = true,
    )
    private val vatLetter = receiptRegex("""^[A-G]$""", ignoreCase = true)
    private val taxedAmount = receiptRegex("""[0-9][.,][0-9]{2}(?:\s*P[L1IŁ]N)?\s*[A-G]\z""", ignoreCase = true)
    private val lineTotal = receiptRegex("""^[0-9]{1,9}[.,][0-9]{2}(?:\s*P[L1IŁ]N)?(?:\s*[A-G])?$""", ignoreCase = true)

    /**
     * Fit a steady tilt, then a slope that can change down the column. Prices
     * outside the window stay visible. Keep the bands when the fit is ambiguous.
     */
    private fun curvedRows(
        fragments: List<TextFragment>, text: List<String>, bands: List<List<Int>>, centers: List<Double>,
        tolerance: Double, verticalScale: Double,
    ): Pair<List<List<Int>>, Boolean> {
        val boxes = fragments.map(TextFragment::box)
        val active = bands.flatten().toSet()
        val ordered = boxes.indices.filter { it in active }
            .sortedWith { a, b -> compareReceiptCoordinates(boxes[b].midY, boxes[a].midY) }
        val quantities = ordered.filter { boxes[it].minX >= 0.45 && quantityOnly.matches(text[it]) }.toSet()
        val columnAmounts = ordered.filter {
            boxes[it].minX >= 0.45 && it !in quantities && rightAmount.matches(text[it])
        }
        val labels = ordered.filter { boxes[it].minX < 0.45 && text[it].hasReceiptLetter() }
        val columnAmountSet = columnAmounts.toSet()
        val labelSet = labels.toSet()
        if (columnAmounts.isEmpty() && quantities.isEmpty()) return bands to false

        val roles = labelRoles(labels.map { text[it] })
        val depositLabels = labels.indices.filter { roles[it] == LabelRole.Deposit }
        val labelIndexByFragment = labels.withIndex().associate { it.value to it.index }
        val slopeWindow = 0.14 * verticalScale
        fun insideColumnWindow(rise: Double, run: Double, labelRight: Double, priceLeft: Double): Boolean =
            run > 0 && labelRight <= priceLeft && abs(rise) <= slopeWindow * run

        fun plausible(price: Int, label: Int): Boolean {
            val name = boxes[label]
            val amount = boxes[price]
            return insideColumnWindow(amount.midY - name.midY, amount.midX - name.midX, name.maxX, amount.minX)
        }

        val hasDetachedAmount = bands.any { row ->
            val prices = row.filter { it in columnAmountSet }
            if (prices.isEmpty()) return@any false
            val names = row.filter { it in labelSet }
            prices.size != 1 || names.size != 1 ||
                (abs(centers[prices[0]] - centers[names[0]]) > tolerance &&
                    abs(boxes[prices[0]].midY - boxes[names[0]].midY) > tolerance)
        }
        val vatByAmount = mutableMapOf<Int, Int>()
        if (depositLabels.isNotEmpty() || (hasDetachedAmount && quantities.isEmpty())) {
            for (row in bands) {
                val vat = row.singleOrNull { boxes[it].minX >= 0.45 && vatLetter.matches(text[it]) } ?: continue
                val price = row.singleOrNull {
                    it in columnAmountSet && !taxedAmount.containsMatchIn(text[it]) &&
                        boxes[it].maxX <= boxes[vat].minX &&
                        boxes[vat].minX - boxes[it].maxX <= 0.07 &&
                        abs(centers[vat] - centers[it]) <= tolerance
                }
                if (price != null) vatByAmount[price] = vat
            }
        }

        val unsignedOwners = labels.indices.filter { roles[it].couldOwnUntaxedNonItemAmount }
        val signedOwners = labels.indices.filter { roles[it].takesDiscount }
        val competingOwners = columnAmounts.mapNotNull { price ->
            val reading = text[price]
            val negative = reading.startsWithMinus()
            var owners = if (negative) signedOwners else unsignedOwners
            if (owners.isEmpty()) return@mapNotNull null
            // VAT normally excludes untaxed roles. Small taxed amounts can
            // still flag an unpriced deposit for review.
            val requiresUnpricedDeposit = !negative && taxedAmount.containsMatchIn(reading)
            if (requiresUnpricedDeposit) {
                if (depositLabels.isEmpty()) return@mapNotNull null
                val number = reading.dropLast(1).trimReceiptWhitespace()
                val amount = depositDecimal(bareAmount.matchEntire(number)?.groups?.get(1)?.value)
                if (amount == null || amount.signum() <= 0 || amount > smallTaxedDepositLimit) return@mapNotNull null
                owners = depositLabels
            }
            val nearby = owners.filter { plausible(price, labels[it]) }
            if (nearby.isEmpty()) null else CompetingOwners(price, nearby, requiresUnpricedDeposit)
        }

        fun amountOwnershipNeedsReview(rows: List<List<Int>>): Boolean {
            if (unsignedOwners.isEmpty() && signedOwners.isEmpty()) return false
            val settled = mutableMapOf<Int, Int>()
            val depositValues = mutableListOf<BigDecimal>()
            val subtotals = mutableListOf<DepositSubtotal>()
            val itemPrices = mutableSetOf<Int>()
            for (row in rows) {
                val names = row.mapNotNull { labelIndexByFragment[it] }
                val prices = row.filter { it in columnAmountSet }
                if (names.any { roles[it] == LabelRole.Item }) itemPrices += prices
                val name = names.singleOrNull() ?: continue
                val price = prices.singleOrNull() ?: continue
                when (roles[name]) {
                    is LabelRole.Discount, LabelRole.DiscountTotal -> {
                        if (isSignedPrice(text[price])) settled[name] = price
                    }
                    LabelRole.Deposit -> {
                        val bare = bareAmount.matchEntire(text[price])?.groups?.get(1)?.value
                        val value = depositDecimal(bare ?: depositCalculation.matchEntire(text[price])?.groups?.get(1)?.value)
                        if (vatByAmount[price] == null && value != null) {
                            settled[name] = price
                            depositValues += value
                        }
                    }
                    LabelRole.DepositTotal -> {
                        val value = depositDecimal(bareAmount.matchEntire(text[price])?.groups?.get(1)?.value)
                        if (vatByAmount[price] == null && value != null) subtotals += DepositSubtotal(name, price, value)
                    }
                    LabelRole.Total -> {
                        if (vatByAmount[price] == null && bareAmount.matches(text[price])) settled[name] = price
                    }
                    LabelRole.Item, LabelRole.Footer, LabelRole.Other -> Unit
                }
            }
            val subtotal = subtotals.singleOrNull()
            if (subtotal != null && depositLabels.isNotEmpty() && depositValues.size == depositLabels.size) {
                if (depositValues.sumOf { it }.compareTo(subtotal.value) != 0) return true
                settled[subtotal.label] = subtotal.price
            }
            val settledPrices = settled.values.toSet()
            return competingOwners.any { (price, owners, requiresUnpricedDeposit) ->
                if (price in settledPrices) return@any false
                val hasUnpricedOwner = owners.any { it !in settled }
                if (price in itemPrices) return@any !requiresUnpricedDeposit || hasUnpricedOwner
                !requiresUnpricedDeposit && hasUnpricedOwner &&
                    labels.indices.any { roles[it] == LabelRole.Item && plausible(price, labels[it]) }
            }
        }

        if (quantities.isNotEmpty()) {
            // Keep split calculations in their bands. Missing labels or
            // inconsistent slopes still need review.
            val paired = mutableMapOf<Int, Int>()
            for (row in bands) {
                val prices = row.filter { it in columnAmountSet }
                val units = row.filter { it in quantities }
                if (prices.isEmpty() && units.isEmpty()) continue
                val name = row.singleOrNull { it in labelSet } ?: return bands to true
                val price = prices.singleOrNull() ?: return bands to true
                if (units.isNotEmpty() && (units.size != 1 || !lineTotal.matches(text[price]) ||
                        boxes[units[0]].maxX > boxes[price].minX)
                ) return bands to true
                paired[name] = price
            }
            val pricedNames = labels.indices.filter { labels[it] in paired }
            val first = pricedNames.firstOrNull() ?: return bands to true
            val last = pricedNames.last()
            if ((first..last).any { roles[it] == LabelRole.Item && labels[it] !in paired }) return bands to true
            val pricedItems = pricedNames.filter { roles[it] == LabelRole.Item }
            if (pricedItems.isNotEmpty()) {
                // The nearest purchase or recognized footer ends each walk.
                val firstItem = pricedItems.first()
                val lastItem = pricedItems.last()
                val before = (firstItem - 1 downTo 0).firstOrNull { roles[it].endsPurchaseEdgeScan }
                val after = (lastItem + 1 until roles.size).firstOrNull { roles[it].endsPurchaseEdgeScan }
                for ((edge, row) in listOf(firstItem to before, lastItem to after)) {
                    val price = paired[labels[edge]]
                    if (row != null && roles[row] == LabelRole.Item && price != null && plausible(price, labels[row])) {
                        return bands to true
                    }
                }
            }
            val slopes = paired.mapNotNull { (label, price) ->
                val run = boxes[price].midX - boxes[label].midX
                if (run > 0) (centers[price] - centers[label]) / run else null
            }.sorted()
            if (slopes.size != paired.size) return bands to true
            val slope = slopes[slopes.size / 2]
            val consistent = paired.all { (label, price) ->
                val run = boxes[price].midX - boxes[label].midX
                abs(centers[price] - centers[label] - slope * run) <= tolerance
            }
            return bands to (!consistent || amountOwnershipNeedsReview(bands))
        }

        if (!hasDetachedAmount) return bands to amountOwnershipNeedsReview(bands)

        // Prices with no label inside the slope window stay on their own line.
        val labelGeometry = labels.map { index ->
            val box = boxes[index]
            LabelGeometry(box.midX, box.midY, box.maxX)
        }
        val furthestPrice = columnAmounts.maxOfOrNull { boxes[it].midX } ?: 0.0
        val leftmostLabel = labelGeometry.minOfOrNull { it.x } ?: 0.0
        val maxRise = slopeWindow * maxOf(0.0, furthestPrice - leftmostLabel)
        var start = 0
        var end = 0
        val eligible = columnAmounts.mapNotNull { amount ->
            val price = boxes[amount]
            // Both columns are sorted by y. Slide a conservative window down
            // the label column before checking each exact run.
            while (start < labelGeometry.size && labelGeometry[start].y - price.midY > maxRise) start++
            end = maxOf(start, end)
            while (end < labelGeometry.size && price.midY - labelGeometry[end].y <= maxRise) end++
            val candidates = (start until end).mapNotNull { index ->
                val label = labelGeometry[index]
                val run = price.midX - label.x
                val rise = price.midY - label.y
                if (insideColumnWindow(rise, run, label.right, price.minX)) PriceCandidate(index, rise, run) else null
            }
            if (candidates.isEmpty()) null else amount to candidates
        }
        val amounts = eligible.map { it.first }
        val hasOrphan = amounts.size != columnAmounts.size
        // Smaller sets do not constrain the fit well enough to revise a band.
        if (amounts.size < 4 || labels.size < amounts.size) return bands to true
        val amountSet = amounts.toSet()
        val priceTexts = amounts.map { amount -> vatByAmount[amount]?.let { text[amount] + " " + text[it] } ?: text[amount] }
        val candidates = compatibleCandidates(eligible.map { it.second }, priceTexts, roles)
        if (candidates == null) {
            // Keep the deposit section in its bands. Repair the prefix only
            // when no candidate crosses the split.
            fun isDepositLabel(index: Int): Boolean =
                roles[index] == LabelRole.Deposit || roles[index] == LabelRole.DepositTotal

            val depositFragments = labels.indices.filter(::isDepositLabel).map { labels[it] }.toSet()
            val depositAmounts = eligible.mapNotNull { (price, choices) ->
                price.takeIf { choices.any { isDepositLabel(it.label) } }
            }
            val held = depositFragments + depositAmounts
            val split = bands.indexOfFirst { row -> row.any { it in held } }
            if (split <= 0) return bands to true
            val prefix = bands.take(split)
            val prefixFragments = prefix.flatten().toSet()
            if (eligible.any { (price, choices) ->
                    choices.any { (price in prefixFragments) != (labels[it.label] in prefixFragments) }
                }
            ) return bands to true
            val (repaired) = curvedRows(fragments, text, prefix, centers, tolerance, verticalScale)
            return (repaired + bands.drop(split)) to true
        }
        if (candidates.any { it.isEmpty() }) return bands to true
        fun error(amountIndex: Int, labelIndex: Int, slope: Double): Double {
            val label = boxes[labels[labelIndex]]
            val amount = boxes[amounts[amountIndex]]
            return abs(amount.midY - label.midY - slope * (amount.midX - label.midX))
        }

        // A fit is one-to-one and monotone, so prices cannot cross nor share a label.
        fun monotoneAssignment(slopeAt: (Int) -> Double): List<Int>? {
            val matches = ArrayList<Int>(amounts.size)
            for (index in amounts.indices) {
                val label = bestLabel(candidates[index], slopeAt(index)) ?: return null
                if (label <= (matches.lastOrNull() ?: -1)) return null
                matches += label
            }
            return matches
        }

        val steps = (-12..12).map { it * 0.01 * verticalScale }
        val constantAssignments = steps.mapNotNull { slope -> monotoneAssignment { slope } }.toSet()

        // Measure the walk along the price column before assigning names.
        fun piecewiseAssignments(): Set<List<Int>> {
            val reachable = candidates.flatMap { choices -> choices.map(PriceCandidate::label) }.toSet()
            if (reachable.size < amounts.size) return emptySet()
            if (reachable.size == amounts.size) {
                val matches = reachable.sorted()
                // The only increasing assignment that uses all reachable labels.
                return if (candidates.zip(matches).all { (choices, match) -> choices.any { it.label == match } }) {
                    setOf(matches)
                } else {
                    emptySet()
                }
            }
            val topY = boxes[amounts.first()].midY
            val bottomY = boxes[amounts.last()].midY
            val span = topY - bottomY
            if (span == 0.0) return emptySet()
            val progress = amounts.map { (topY - boxes[it].midY) / span }
            val lastIndex = amounts.lastIndex
            val lastLabels = steps.map { bestLabel(candidates[lastIndex], it) }
            val found = mutableSetOf<List<Int>>()
            for (startSlope in steps) {
                val first = bestLabel(candidates[0], startSlope) ?: continue
                for ((endSlope, lastLabel) in steps.zip(lastLabels)) {
                    // There must be enough labels between the seed's endpoints.
                    if (lastLabel == null || lastLabel - first < lastIndex) continue
                    val matches = monotoneAssignment {
                        if (it == lastIndex) endSlope else startSlope + (endSlope - startSlope) * progress[it]
                    }
                    if (matches != null) found += matches
                }
            }
            return found
        }

        fun score(matches: List<Int>, amountIndices: List<Int>): Fit? {
            if (matches.size < 3) return null
            val ys = matches.map { boxes[labels[it]].midY }
            val observedSlopes = matches.zip(amountIndices).map { (labelIndex, amountIndex) ->
                val label = boxes[labels[labelIndex]]
                val amount = boxes[amounts[amountIndex]]
                val run = amount.midX - label.midX
                if (run <= 0) return null
                (amount.midY - label.midY) / run
            }

            val localSlopes = mutableListOf<Double>()
            val residuals = mutableListOf<Double>()
            for (index in matches.indices) {
                // Interpolate from adjacent rows or extrapolate at either end.
                val (first, second) = when (index) {
                    0 -> 1 to 2
                    ys.lastIndex -> (index - 2) to (index - 1)
                    else -> (index - 1) to (index + 1)
                }
                val span = ys[second] - ys[first]
                if (span == 0.0) return null
                val slope = observedSlopes[first] +
                    (observedSlopes[second] - observedSlopes[first]) * (ys[index] - ys[first]) / span
                if (!slope.isFinite()) return null
                localSlopes += slope
                residuals += error(amountIndices[index], matches[index], slope)
            }
            return Fit(
                matches, localSlopes, residuals, residuals.sum() / matches.size,
                observedSlopes.sorted()[observedSlopes.size / 2],
            )
        }

        val amountIndexByFragment = amounts.withIndex().associate { it.value to it.index }
        val bandLabels = arrayOfNulls<Int>(amounts.size)
        val detached = mutableListOf<Int>()
        var hasAmbiguousBand = false
        for (row in bands) {
            val names = row.mapNotNull { labelIndexByFragment[it] }
            val prices = row.mapNotNull { amountIndexByFragment[it] }
            if (names.isEmpty()) {
                detached += prices
            } else if (names.size == 1) {
                for (price in prices) bandLabels[price] = names[0]
            } else if (prices.isNotEmpty()) {
                hasAmbiguousBand = true
            }
        }

        // Predict the slope from prices the bands did not already pair.
        fun corroborates(fit: Fit, margin: Double, requiresProgression: Boolean): Boolean {
            if (hasAmbiguousBand) return false
            val movesExistingPair = amounts.indices.any { bandLabels[it]?.let { label -> label != fit.matches[it] } ?: false }
            if (!movesExistingPair && !requiresProgression) return true
            if (detached.size < 3) return false
            val anchors = detached.map { index ->
                val name = boxes[labels[fit.matches[index]]]
                val price = boxes[amounts[index]]
                Anchor(name.midY, (price.midY - name.midY) / (price.midX - name.midX))
            }
            val meanY = anchors.sumOf { it.y } / anchors.size
            val meanSlope = anchors.sumOf { it.slope } / anchors.size
            val variance = anchors.sumOf { anchor ->
                val delta = anchor.y - meanY
                delta * delta
            }
            if (variance <= 0) return false
            val trend = anchors.sumOf { (it.y - meanY) * (it.slope - meanSlope) } / variance
            if (requiresProgression) {
                val low = anchors.minOf { it.y }
                val high = anchors.maxOf { it.y }
                if (abs(trend * (high - low)) < 0.01 * verticalScale) return false
            }
            return amounts.indices.all { index ->
                val label = fit.matches[index]
                val slope = meanSlope + trend * (boxes[labels[label]].midY - meanY)
                val residual = error(index, label, slope)
                val previous = bandLabels[index]
                residual <= tolerance && (previous == null || previous == label ||
                    error(index, previous, slope) - residual > margin)
            }
        }

        // Rank alternatives before accepting any fit. Even a bad row can
        // provide evidence against a deceptively smooth shift.
        fun repairedRows(assignments: Set<List<Int>>, requiresProgression: Boolean): List<List<Int>>? {
            val allAmounts = amounts.indices.toList()
            val fits = assignments.mapNotNull { score(it, allAmounts) }.sortedBy(Fit::meanResidual)
            val margin = tolerance * 0.25
            val best = fits.firstOrNull() ?: return null
            val runnerUp = fits.getOrNull(1)
            if (abs(best.medianSlope) < 0.01 * verticalScale ||
                (runnerUp != null && !(runnerUp.meanResidual - best.meanResidual > margin))
            ) return null

            // The seed grid can miss an alternative, including a label
            // currently assigned to a different price.
            for (index in allAmounts) {
                val match = best.matches[index]
                val slope = best.localSlopes[index]
                val residual = best.residuals[index]
                if (!(residual <= tolerance) || candidates[index].any {
                        it.label != match && !(it.residual(slope) - residual > margin)
                    }
                ) return null
            }
            if (!corroborates(best, margin, requiresProgression)) return null

            // Fit each one-row shift over the same rows it shares with the winner.
            for (offset in listOf(-1, 1)) {
                val shared = allAmounts.filter { best.matches[it] + offset in labels.indices }
                val referenceMatches = shared.map { best.matches[it] }
                val reference = score(referenceMatches, shared) ?: return null
                val shifted = score(referenceMatches.map { it + offset }, shared) ?: return null
                if (!(shifted.meanResidual - reference.meanResidual > margin)) return null
            }

            for (amount in allAmounts) {
                val label = bandLabels[amount] ?: continue
                if (best.matches[amount] == label) continue
                val previousResidual = error(amount, label, best.localSlopes[amount])
                if (!(previousResidual - best.residuals[amount] > margin)) return null
            }

            val signedAmounts = allAmounts.filter { isSignedPrice(priceTexts[it]) }
            val discountLabels = if (signedAmounts.isEmpty()) emptyList() else roles.indices.filter {
                roles[it] is LabelRole.Discount
            }
            for (amount in signedAmounts.filter { best.matches[it] in discountLabels }) {
                val label = best.matches[amount]
                val role = roles[label] as? LabelRole.Discount ?: return null
                // The preceding item must also have a resolved purchase.
                if (role.item !in best.matches) return null
                val slope = best.localSlopes[amount]
                fun aligns(labelIndex: Int, amountIndex: Int): Boolean =
                    boxes[labels[labelIndex]].maxX <= boxes[amounts[amountIndex]].minX &&
                        error(amountIndex, labelIndex, slope) <= tolerance

                val amountRight = boxes[amounts[amount]].maxX
                if (signedAmounts.any {
                        it != amount && abs(boxes[amounts[it]].maxX - amountRight) <= priceColumnTolerance &&
                            aligns(label, it)
                    } || discountLabels.any { it != label && aligns(it, amount) }
                ) return null
            }

            val amountByLabel = best.matches.map { labels[it] }.zip(amounts).toMap()
            val movedParts = amountSet + amounts.mapNotNull { vatByAmount[it] }
            val leftAndOther = bands.map { row -> row.filter { it !in movedParts } }
            // Keep already grouped fragments and refuse attaching a price to
            // a band with multiple candidate names.
            if (leftAndOther.any { row -> row.count { it in labelSet } > 1 && row.any { it in amountByLabel } } ||
                bands.any { row ->
                    row.any { it !in movedParts && it !in labelSet } && row.any { it in movedParts }
                }
            ) return null
            val repaired = leftAndOther.filter { it.isNotEmpty() }.map { row ->
                row + row.flatMap { label ->
                    val price = amountByLabel[label] ?: return@flatMap emptyList()
                    val vat = vatByAmount[price]
                    if (vat == null) listOf(price) else listOf(price, vat)
                }
            }
            // Include prices outside the fit so a moved price cannot cross one.
            val priceColumn = boxes.indices.filter { index ->
                boxes[index].minX >= 0.45 && hasAmountTail(text[index]) &&
                    columnAmounts.any { abs(boxes[it].maxX - boxes[index].maxX) <= priceColumnTolerance }
            }.toSet()
            fun priceOrder(rows: List<List<Int>>): List<Int> = rows.flatMap { row ->
                row.filter { it in priceColumn }
                    .sortedWith { a, b -> compareReceiptCoordinates(boxes[a].minX, boxes[b].minX) }
            }
            if (priceOrder(bands) != priceOrder(repaired) || amountOwnershipNeedsReview(repaired)) return null
            return repaired
        }

        repairedRows(constantAssignments, requiresProgression = false)?.let { return it to hasOrphan }
        val assignments = piecewiseAssignments()
        repairedRows(constantAssignments + assignments, requiresProgression = true)?.let { return it to hasOrphan }
        return bands to true
    }

    private fun bestLabel(candidates: List<PriceCandidate>, slope: Double): Int? {
        var best: Int? = null
        var residual = Double.POSITIVE_INFINITY
        for (candidate in candidates) {
            val distance = candidate.residual(slope)
            if (distance < residual) {
                best = candidate.label
                residual = distance
            } else if (distance == residual) {
                best = null
            }
        }
        return best
    }

    private data class Fit(
        val matches: List<Int>,
        val localSlopes: List<Double>,
        val residuals: List<Double>,
        val meanResidual: Double,
        val medianSlope: Double,
    )

    private sealed interface LabelRole {
        data object Item : LabelRole
        data class Discount(val item: Int) : LabelRole
        data object DiscountTotal : LabelRole
        data object Deposit : LabelRole
        data object DepositTotal : LabelRole
        data object Total : LabelRole
        data object Footer : LabelRole
        data object Other : LabelRole

        val takesDiscount: Boolean get() = this is Discount || this == DiscountTotal
        val endsPurchaseEdgeScan: Boolean get() = this == Item || this == Footer
        val couldOwnUntaxedNonItemAmount: Boolean get() = this == Deposit || this == DepositTotal || this == Total
    }

    private val discountTotal = receiptRegex("""^[S5]UMA\s+(?:[O0U]PU[S5]T|RABAT)""", ignoreCase = true)
    private val deposit = receiptRegex("""\b(?:DR[S5]|KAUCJA)\b""", ignoreCase = true)
    private val depositTotal = receiptRegex("""^[O0]PAK[O0]WAN[I1L]A\s+ZWR[O0]TNE\s+[S5]UMA$""", ignoreCase = true)
    private val returnHeading = receiptRegex("""^[O0]PAK[O0]WAN[I1L]A\s+ZWR[O0]TNE\b""", ignoreCase = true)
    private val footer = receiptRegex("""^(?:DZI[ĘE]KUJEMY|ZAPRASZAMY|DO\s+ZOBACZENIA)\b""", ignoreCase = true)
    private val total = receiptRegex("""^(?:[S5]UMA\s+P[L1IŁ]N|D[O0]\s+ZAP[L1IŁ]ATY)$""", ignoreCase = true)

    private fun labelRoles(names: List<String>): List<LabelRole> {
        var item: Int? = null
        return names.mapIndexed { index, name ->
            val discount = discountName.matchEntire(name)
            if (discount != null && !hasAmountTail(name)) {
                // A run of discount rows can refer to the same purchase.
                val purchase = item
                val label = discount.groups[1]?.value
                if (purchase == null || (label != null && label.foldReceiptName() != names[purchase].foldReceiptName())) {
                    item = null
                    return@mapIndexed LabelRole.Other
                }
                return@mapIndexed LabelRole.Discount(purchase)
            }
            item = null
            when {
                footer.containsMatchIn(name) -> LabelRole.Footer
                ('.' in name || ',' in name) && hasAmountTail(name) -> LabelRole.Other
                discountTotal.containsMatchIn(name) -> LabelRole.DiscountTotal
                depositTotal.matches(name) -> LabelRole.DepositTotal
                deposit.containsMatchIn(name) -> LabelRole.Deposit
                total.matches(name) -> LabelRole.Total
                returnHeading.containsMatchIn(name) || name.uppercase(Locale.ROOT) == "PARAGON FISKALNY" -> LabelRole.Other
                else -> {
                    item = index
                    LabelRole.Item
                }
            }
        }
    }

    private val bareAmount = receiptRegex("""^\+?([0-9]{1,9}[.,][0-9]{2})(?:\s*P[L1IŁ]N)?$""", ignoreCase = true)
    private val depositCalculation = receiptRegex(
        """^[0-9]{1,6}(?:[.,][0-9]{1,4})?\s*[*×X=]\s*[0-9]{1,9}[.,][0-9]{2}\s+([0-9]{1,9}[.,][0-9]{2})(?:\s*P[L1IŁ]N)?$""",
        ignoreCase = true,
    )

    private fun depositDecimal(text: String?): BigDecimal? = text?.receiptDecimal()

    /** A printed deposit subtotal pins a unique, ordered run of deposits. */
    private fun compatibleCandidates(
        candidates: List<List<PriceCandidate>>, prices: List<String>, roles: List<LabelRole>,
    ): List<List<PriceCandidate>>? {
        val depositLabels = roles.indices.filter { roles[it] == LabelRole.Deposit }
        val subtotalLabels = roles.indices.filter { roles[it] == LabelRole.DepositTotal }
        val hasUntaxedRoles = depositLabels.isNotEmpty() || subtotalLabels.isNotEmpty() || LabelRole.Total in roles
        val bare = if (hasUntaxedRoles) prices.map { bareAmount.matchEntire(it)?.groups?.get(1)?.value } else emptyList()
        var pinned = emptyMap<Int, Int>()
        val seesSubtotal = subtotalLabels.isNotEmpty() && candidates.indices.any { index ->
            bare[index] != null && candidates[index].any { roles[it.label] == LabelRole.DepositTotal }
        }
        if (seesSubtotal) {
            val subtotal = subtotalLabels.singleOrNull() ?: return null
            val firstDeposit = depositLabels.firstOrNull() ?: return null
            if (firstDeposit >= subtotal || depositLabels != (firstDeposit until subtotal).toList()) return null
            val values = prices.indices.map { index ->
                depositDecimal(bare[index] ?: depositCalculation.matchEntire(prices[index])?.groups?.get(1)?.value)
            }
            var foundSubtotal: Int? = null
            for (index in depositLabels.size until candidates.size) {
                val subtotalValue = depositDecimal(bare[index]) ?: continue
                if (candidates[index].none { it.label == subtotal }) continue
                val depositPrices = (index - depositLabels.size) until index
                val parts = depositPrices.mapNotNull { values[it] }
                if (parts.size != depositLabels.size || parts.sumOf { it }.compareTo(subtotalValue) != 0 ||
                    depositPrices.zip(depositLabels).any { (price, label) -> candidates[price].none { it.label == label } }
                ) continue
                if (foundSubtotal != null) return null
                foundSubtotal = index
            }
            val end = foundSubtotal ?: return null
            pinned = ((end - depositLabels.size)..end).zip(depositLabels + subtotal).toMap()
        }

        val pinnedLabels = pinned.values.toSet()
        return candidates.indices.map { index ->
            val price = prices[index]
            val signed = isSignedPrice(price)
            if (!signed && price.startsWithMinus()) return@map emptyList()
            val untaxed = hasUntaxedRoles && bare[index] != null
            val isDepositCalculation = depositLabels.isNotEmpty() && depositCalculation.matches(price)
            candidates[index].filter { candidate ->
                val label = pinned[index]
                if (label != null) return@filter candidate.label == label
                if (candidate.label in pinnedLabels) return@filter false
                val role = roles[candidate.label]
                if (signed) return@filter role.takesDiscount
                when (role) {
                    LabelRole.Item -> true
                    LabelRole.Total -> untaxed
                    LabelRole.Deposit -> untaxed || isDepositCalculation
                    is LabelRole.Discount, LabelRole.DiscountTotal, LabelRole.DepositTotal,
                    LabelRole.Footer, LabelRole.Other -> false
                }
            }
        }
    }

    private data class SlopeSample(val y: Double, val slope: Double, val weight: Double)

    private fun alignRows(fragments: List<TextFragment>, verticalScale: Double): List<Double> {
        // Longer text edges give more reliable slopes than short price boxes.
        val samples = fragments.mapNotNull { fragment ->
            val width = fragment.box.width
            val slope = fragment.rowSlope ?: return@mapNotNull null
            if (width > 0.11 && abs(slope) < 0.25 * verticalScale) {
                SlopeSample(fragment.box.midY, slope, width * width)
            } else {
                null
            }
        }
        return fragments.map { fragment ->
            val nearby = samples.filter { abs(it.y - fragment.box.midY) < slopeNeighborhood * verticalScale }
            val weight = nearby.sumOf { it.weight }
            if (!(weight > 0)) return@map fragment.box.midY
            val slope = nearby.sumOf { it.slope * it.weight } / weight
            // A single tilted title should not shift otherwise level rows.
            val agreeingEdges = nearby.count { abs(it.slope) >= 0.01 * verticalScale && it.slope * slope > 0 }
            if (agreeingEdges < 2) return@map fragment.box.midY
            val rise = slope * (fragment.box.midX - 0.5)
            fragment.box.midY - rise
        }
    }
}

private fun String.startsWithMinus(): Boolean = startsWith('-') || startsWith('−')

// Swift's comparisons treat positive and negative zero as equal.
private fun compareReceiptCoordinates(a: Double, b: Double): Int = if (a == b) 0 else a.compareTo(b)
