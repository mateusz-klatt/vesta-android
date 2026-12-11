package ie.klatt.vesta

import java.math.BigDecimal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Hestia contract of the device group read. Only that read and the check that Hestia offers it send this, so every
 * other receipt request keeps its own.
 */
internal const val HestiaReceiptGroupContract = "0.81.0"

/** Like iOS, the list of grouped receipts asks for no more than the review queue does. */
internal const val HestiaReceiptGroupListContract = "0.65.0"
internal const val HestiaReceiptGroupDetailPath = "/api/budget/receipts/device-token/group-detail"

/** The group a receipt says it is in. */
internal data class HestiaReceiptGroupReference(val id: String, val version: Int, val memberCount: Int)

internal data class HestiaReceiptGroupMember(
    val id: String,
    val shopName: String? = null,
    val date: String? = null,
    /** Negative for a refund. Null when Hestia sent no amount or kind this app can read. */
    val amount: BigDecimal? = null,
    val currency: String? = null,
)

/** The masked bank transaction a group is linked to. Hestia sends it only to an owner who may see it. */
internal data class HestiaReceiptGroupPayment(
    val accountLabel: String,
    val bookingDate: String? = null,
    val amount: String? = null,
    val currency: String? = null,
)

internal data class HestiaReceiptGroup(
    val members: List<HestiaReceiptGroupMember>,
    val evidence: HestiaReceiptGroupMember? = null,
    val payment: HestiaReceiptGroupPayment? = null,
    /** Hestia left out receipts this user cannot see, so neither the total nor the payment would add up. */
    val partial: Boolean = false,
) {
    /** The sum and its currency, or null unless every amount is known in one currency. */
    val total: Pair<BigDecimal, String>?
        get() {
            val currency = members.firstOrNull()?.currency
            if (partial || currency == null || members.any { it.currency != currency || it.amount == null }) return null
            return members.mapNotNull { it.amount }.fold(BigDecimal.ZERO) { sum, amount -> sum + amount } to currency
        }
}

/** What Hestia's reply means for the receipt it was opened from. */
internal sealed interface HestiaReceiptGroupRead {
    data class Loaded(val group: HestiaReceiptGroup) : HestiaReceiptGroupRead

    /** No receipt in the group can be shown. */
    data object Empty : HestiaReceiptGroupRead

    /** The group is no longer the one the receipt named. */
    data object Changed : HestiaReceiptGroupRead
}

internal class HestiaReceiptGroupPage(val receipts: List<HestiaReceiptInboxSummary>, val nextCursor: String?)

/** Reads receipt groups with the paired device's token. It changes nothing on Hestia. */
internal class HestiaReceiptGroupsApi(private val inbox: HestiaReceiptInboxApi) {
    /** Whether Hestia advertises the device group read. An older Hestia omits the flag. */
    suspend fun offered(scope: HestiaReceiptInboxScope, isCurrent: () -> Boolean): Boolean =
        scope.canReview &&
            inbox.featureDocument(scope, HestiaReceiptGroupContract, isCurrent)
                ?.get("receipt_device_group_detail") == JsonPrimitive(true)

    /** One page of the saved receipts that are in a group. */
    suspend fun list(scope: HestiaReceiptInboxScope, cursor: String?, isCurrent: () -> Boolean): HestiaReceiptGroupPage {
        val body = buildJsonObject {
            put("status", "confirmed")
            put("linked", true)
            cursor?.let { put("cursor", it) }
        }
        val document = inbox.execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "POST",
                path = ReceiptListPath,
                bearerToken = scope.deviceBearer,
                body = body.toString(),
                contractVersion = HestiaReceiptGroupListContract,
            ),
            isCurrent,
        ) { searchFailure(cursor != null) }
        val rows = document["receipts"] as? JsonArray
            ?: throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.InvalidResponse)
        return HestiaReceiptGroupPage(
            receipts = rows.mapNotNull { (it as? JsonObject)?.receiptSummaryOrNull() }
                .filter { it.status == HestiaReceiptInboxStatus.Confirmed && it.linked && it.group != null }
                // Like iOS, this list does not repeat each receipt's bank link.
                .map { it.copy(linked = false, hasLinkedTransaction = false) },
            nextCursor = document.groupText("next_cursor")?.takeIf { it.isNotEmpty() && it.length <= MaxCursorLength },
        )
    }

    /** Reads [reference] for the receipt it was opened from. */
    suspend fun read(
        scope: HestiaReceiptInboxScope,
        reference: HestiaReceiptGroupReference,
        receiptId: String,
        isCurrent: () -> Boolean,
    ): HestiaReceiptGroupRead {
        val document = inbox.execute(
            scope,
            HestiaRequest(
                origin = scope.origin,
                method = "GET",
                path = HestiaReceiptGroupDetailPath,
                bearerToken = scope.deviceBearer,
                query = mapOf("group_id" to reference.id),
                contractVersion = HestiaReceiptGroupContract,
            ),
            isCurrent,
        )
        return document.receiptGroup(reference, receiptId)
    }
}

/** A reference this app can open, or null. */
internal fun JsonElement?.receiptGroupReference(): HestiaReceiptGroupReference? {
    val group = this as? JsonObject ?: return null
    return HestiaReceiptGroupReference(
        id = group.groupText("group_id")?.takeIf(GroupId::matches) ?: return null,
        version = group.positive("group_version") ?: return null,
        memberCount = group.positive("member_count") ?: return null,
    )
}

private fun JsonObject.receiptGroup(reference: HestiaReceiptGroupReference, receiptId: String): HestiaReceiptGroupRead {
    val rows = this["members"] as? JsonArray
        ?: throw HestiaReceiptInboxFailure(HestiaReceiptInboxFailureKind.InvalidResponse)
    if (rows.isEmpty()) return HestiaReceiptGroupRead.Empty
    val group = this["group"].receiptGroupReference()
    val members = rows.mapNotNull { it.groupMember() }
    val evidence = this["evidence"].groupMember()
    val ids = members.map { it.id }.toSet()
    val sameGroup = group?.id == reference.id && group.version == reference.version
    val consistent = members.size == rows.size && ids.size == rows.size && evidence?.id !in ids
    val shown = receiptId in ids || evidence?.id == receiptId
    val complete = group?.memberCount == rows.size && rows.size <= reference.memberCount
    if (!(sameGroup && consistent && shown && complete)) return HestiaReceiptGroupRead.Changed
    // The receipt's own count includes receipts Hestia leaves out of a device read.
    val partial = rows.size < reference.memberCount
    val payment = if (partial) null else (this["linked_transaction"] as? JsonObject)?.groupPayment()
    return HestiaReceiptGroupRead.Loaded(HestiaReceiptGroup(members, evidence, payment, partial))
}

private fun JsonElement?.groupMember(): HestiaReceiptGroupMember? {
    val member = this as? JsonObject ?: return null
    val total = member.groupText("total_amount")?.takeIf(Money::matches)?.toBigDecimal()
    return HestiaReceiptGroupMember(
        id = member.groupText("receipt_id") ?: return null,
        shopName = listOf("display_shop_name", "raw_shop_name").firstNotNullOfOrNull { member.groupText(it)?.trimmed() },
        date = listOf("receipt_date", "due_date").firstNotNullOfOrNull { member.groupText(it)?.takeIf(Day::matches) },
        amount = when (member.groupText("receipt_kind")) {
            "purchase" -> total
            "refund" -> total?.negate()
            else -> null
        },
        currency = member.groupText("currency")?.takeIf(CurrencyCode::matches),
    )
}

private fun JsonObject.groupPayment(): HestiaReceiptGroupPayment? = HestiaReceiptGroupPayment(
    accountLabel = groupText("account_label")?.trimmed() ?: return null,
    bookingDate = groupText("booking_date"),
    amount = groupText("amount"),
    currency = groupText("currency"),
)

private fun JsonObject.groupText(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.positive(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }

private fun String.trimmed(): String? = trim().takeUnless(String::isEmpty)

private const val ReceiptListPath = "/api/budget/receipts/list"
private const val MaxCursorLength = 8_192
private val GroupId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val Money = Regex("[0-9]{1,32}(\\.[0-9]{1,32})?")
private val Day = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val CurrencyCode = Regex("[A-Z]{3}")
