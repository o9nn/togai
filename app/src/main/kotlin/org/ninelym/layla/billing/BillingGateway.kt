package org.ninelym.layla.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** A product as Google Play describes it. */
data class StoreProduct(
    val id: String,
    val type: ProductType,
    val title: String,
    val description: String,
    /** Price formatted for the user's locale (first pricing phase for subscriptions). */
    val price: String,
    val priceMicros: Long,
    val currencyCode: String,
    /** ISO-8601 billing period of a subscription (e.g. `P1M`), null for one-time products. */
    val billingPeriod: String? = null
)

/** A purchase as Google Play reports it. */
data class StorePurchase(
    /** Play's purchase token (identifies the purchase for acknowledge/consume/upgrade). */
    val token: String,
    val productIds: List<String>,
    val orderId: String?,
    val purchaseTime: Long,
    val state: PurchaseState,
    val acknowledged: Boolean,
    val autoRenewing: Boolean,
    /** The signed purchase data (JSON) and its Base64 RSA signature, for [PurchaseVerifier]. */
    val originalJson: String,
    val signature: String
)

/** A Play Billing call that didn't succeed; [code] is a `BillingClient.BillingResponseCode`. */
class BillingException(val code: Int, message: String) : Exception(message) {
    /** True when the user closed the purchase dialog. */
    val userCancelled: Boolean get() = code == BillingClient.BillingResponseCode.USER_CANCELED
}

/**
 * The parts of Google Play Billing [BillingService] uses, behind an interface so its state logic
 * is unit-tested with a fake. [PlayBillingGateway] wraps the real `BillingClient`.
 */
interface BillingGateway {
    /** Connects to Play; throws [BillingException] if Play Billing is unavailable. */
    suspend fun connect()

    /** Whether the connection is up. */
    val isReady: Boolean

    /** Receives purchase updates (completed, pending, cancelled or failed purchase flows). */
    fun setPurchasesListener(listener: (Result<List<StorePurchase>>) -> Unit)

    /** Called when Play drops the connection. */
    fun setDisconnectListener(listener: () -> Unit)

    /** Product details for [ids] of [type]; unknown ids are simply missing from the result. */
    suspend fun queryProducts(ids: List<String>, type: ProductType): List<StoreProduct>

    /** The user's current purchases of [type] (for subscriptions: only those still entitled). */
    suspend fun queryPurchases(type: ProductType): List<StorePurchase>

    /**
     * Opens Play's purchase sheet for [productId] in [activity]. With [oldPurchaseToken] the
     * purchase replaces that subscription (upgrade/downgrade). The outcome arrives at the
     * purchases listener.
     */
    fun launchPurchase(activity: Activity, productId: String, oldPurchaseToken: String? = null)

    /** Acknowledges a non-consumable purchase (Play refunds unacknowledged ones after 3 days). */
    suspend fun acknowledge(token: String)

    /** Consumes a consumable purchase so it can be bought again. */
    suspend fun consume(token: String)

    /** Closes the connection. */
    fun disconnect()
}

/** [BillingGateway] over the real Play Billing library (`billing-ktx`). */
class PlayBillingGateway(context: Context) : BillingGateway {

    private var purchasesListener: (Result<List<StorePurchase>>) -> Unit = {}
    private var disconnectListener: () -> Unit = {}
    private val details = ConcurrentHashMap<String, ProductDetails>()

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases ->
            purchasesListener(
                if (result.responseCode == BillingClient.BillingResponseCode.OK) Result.success(purchases.orEmpty().map { it.toStore() })
                else Result.failure(result.toException("Purchase"))
            )
        }
        .enablePendingPurchases()
        .build()

    override val isReady: Boolean get() = client.isReady

    override suspend fun connect() {
        if (client.isReady) return
        val result = suspendCancellableCoroutine<BillingResult> { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    if (cont.isActive) cont.resume(result)
                }

                override fun onBillingServiceDisconnected() {
                    if (cont.isActive) {
                        cont.resume(BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)
                            .setDebugMessage("Disconnected while connecting").build())
                    } else disconnectListener()
                }
            })
        }
        if (result.responseCode != BillingClient.BillingResponseCode.OK) throw result.toException("Connecting to Google Play Billing")
    }

    override fun setPurchasesListener(listener: (Result<List<StorePurchase>>) -> Unit) {
        purchasesListener = listener
    }

    override fun setDisconnectListener(listener: () -> Unit) {
        disconnectListener = listener
    }

    override suspend fun queryProducts(ids: List<String>, type: ProductType): List<StoreProduct> {
        if (ids.isEmpty()) return emptyList()
        val params = QueryProductDetailsParams.newBuilder().setProductList(ids.map {
            QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type.playType).build()
        }).build()
        val result = client.queryProductDetails(params)
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) throw result.billingResult.toException("Querying products")
        return result.productDetailsList.orEmpty().mapNotNull { pd ->
            details[pd.productId] = pd
            pd.toStore(type)
        }
    }

    override suspend fun queryPurchases(type: ProductType): List<StorePurchase> {
        val result = client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type.playType).build())
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) throw result.billingResult.toException("Querying purchases")
        return result.purchasesList.map { it.toStore() }
    }

    override fun launchPurchase(activity: Activity, productId: String, oldPurchaseToken: String?) {
        val pd = details[productId] ?: throw IllegalStateException("Product $productId hasn't been loaded from Google Play")
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(pd).apply {
            pd.subscriptionOfferDetails?.firstOrNull()?.let { setOfferToken(it.offerToken) }
        }.build()
        val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams)).apply {
            if (oldPurchaseToken != null) {
                setSubscriptionUpdateParams(
                    BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                        .setOldPurchaseToken(oldPurchaseToken)
                        .setSubscriptionReplacementMode(BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION)
                        .build()
                )
            }
        }.build()
        val result = client.launchBillingFlow(activity, params)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) throw result.toException("Starting the purchase")
    }

    override suspend fun acknowledge(token: String) {
        val result = client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build())
        if (result.responseCode != BillingClient.BillingResponseCode.OK) throw result.toException("Acknowledging the purchase")
    }

    override suspend fun consume(token: String) {
        val result = client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(token).build())
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) throw result.billingResult.toException("Consuming the purchase")
    }

    override fun disconnect() = client.endConnection()

    private val ProductType.playType: String
        get() = if (this == ProductType.SUBSCRIPTION) BillingClient.ProductType.SUBS else BillingClient.ProductType.INAPP

    private fun BillingResult.toException(what: String) =
        BillingException(responseCode, "$what failed (Play Billing code $responseCode)" + debugMessage.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty())

    private fun ProductDetails.toStore(type: ProductType): StoreProduct? {
        oneTimePurchaseOfferDetails?.let {
            return StoreProduct(productId, type, title, description, it.formattedPrice, it.priceAmountMicros, it.priceCurrencyCode)
        }
        val phase = subscriptionOfferDetails?.firstOrNull()?.pricingPhases?.pricingPhaseList?.lastOrNull() ?: return null
        return StoreProduct(productId, type, title, description, phase.formattedPrice, phase.priceAmountMicros, phase.priceCurrencyCode, phase.billingPeriod)
    }

    private fun com.android.billingclient.api.Purchase.toStore() = StorePurchase(
        token = purchaseToken,
        productIds = products,
        orderId = orderId,
        purchaseTime = purchaseTime,
        state = when (purchaseState) {
            com.android.billingclient.api.Purchase.PurchaseState.PURCHASED -> PurchaseState.PURCHASED
            com.android.billingclient.api.Purchase.PurchaseState.PENDING -> PurchaseState.PENDING
            else -> PurchaseState.CANCELLED
        },
        acknowledged = isAcknowledged,
        autoRenewing = isAutoRenewing,
        originalJson = originalJson,
        signature = signature
    )
}

/**
 * Checks Play's signature on purchase data with the app's licensing public key (Play Console ->
 * Monetization setup -> Licensing, Base64 X.509 RSA key). Client-side verification only; a
 * server should verify with the Play Developer API for stronger guarantees.
 */
class PurchaseVerifier(base64PublicKey: String) {
    private val publicKey = KeyFactory.getInstance("RSA")
        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64PublicKey.filterNot { it.isWhitespace() })))

    /** True if [signature] (Base64) is Play's SHA1withRSA signature of [signedData]. */
    fun verify(signedData: String, signature: String): Boolean = try {
        Signature.getInstance("SHA1withRSA").run {
            initVerify(publicKey)
            update(signedData.toByteArray(Charsets.UTF_8))
            verify(Base64.getDecoder().decode(signature))
        }
    } catch (e: Exception) {
        false
    }
}
