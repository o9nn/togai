package org.ninelym.layla.billing

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

/**
 * The products the app sells, configured in `res/values/billing.xml`:
 * - `billing_subscription_ids`: subscription product ids (each one grants premium),
 * - `billing_inapp_ids`: one-time product ids,
 * - `billing_consumable_ids`: the subset of in-app ids that are consumed after purchase,
 * - `billing_public_key`: the Play Console licensing key (Base64) used to verify purchase signatures.
 * The ids must match products created in the Play Console for this app's package.
 */
data class BillingCatalog(
    val subscriptionIds: List<String>,
    val inAppIds: List<String>,
    val consumableIds: Set<String> = emptySet(),
    /** Base64 RSA public key from Play Console -> Monetization setup; null/blank = not configured. */
    val base64PublicKey: String? = null
) {
    companion object {
        /** The catalog configured in the app's resources. */
        fun fromResources(context: Context): BillingCatalog {
            val res = context.resources
            fun array(name: String): List<String> {
                val id = res.getIdentifier(name, "array", context.packageName)
                return if (id == 0) emptyList() else res.getStringArray(id).filter { it.isNotBlank() }
            }
            val keyId = res.getIdentifier("billing_public_key", "string", context.packageName)
            return BillingCatalog(
                subscriptionIds = array("billing_subscription_ids"),
                inAppIds = array("billing_inapp_ids"),
                consumableIds = array("billing_consumable_ids").toSet(),
                base64PublicKey = if (keyId == 0) null else context.getString(keyId).takeIf { it.isNotBlank() }
            )
        }
    }
}

/**
 * Billing Service
 *
 * Google Play Billing for in-app purchases and subscriptions through a [BillingGateway]
 * ([PlayBillingGateway] on a device):
 * - connects with retries and reconnects when Play drops the connection,
 * - loads product details for the [catalog] ids,
 * - restores entitlements on start with `queryPurchasesAsync`, so [subscriptions],
 *   [purchases] and [hasPremiumSubscription] reflect what the user owns,
 * - launches purchase flows from an Activity, acknowledges or consumes completed purchases,
 * - upgrades/downgrades subscriptions with `SubscriptionUpdateParams`,
 * - verifies purchase signatures with the licensing key when one is configured.
 * Cancelling a subscription and redeeming promo codes happen in the Play Store; this service
 * returns the deep links to open.
 */
class BillingService(
    /** Play Billing; null where there is no Android context (every call then fails clearly). */
    private val gateway: BillingGateway?,
    /** Product ids and licensing key. */
    val catalog: BillingCatalog,
    /** The app's package name, for Play Store deep links. */
    private val packageName: String = "org.ninelym.togai",
    private val retryDelayMs: Long = 1_000,
    private val maxConnectAttempts: Int = 3
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = Mutex()
    private val verifier: PurchaseVerifier? = catalog.base64PublicKey?.let { PurchaseVerifier(it) }

    private val _products = MutableStateFlow<List<Product>>(emptyList())

    /** Products loaded from Google Play for the [catalog] ids. */
    val products: StateFlow<List<Product>> = _products.asStateFlow()

    private val _subscriptions = MutableStateFlow<List<Subscription>>(emptyList())

    /** The user's entitled subscriptions, as Play reports them. */
    val subscriptions: StateFlow<List<Subscription>> = _subscriptions.asStateFlow()

    private val _purchases = MutableStateFlow<List<Purchase>>(emptyList())

    /** The user's purchases (purchased or pending) known to this session. */
    val purchases: StateFlow<List<Purchase>> = _purchases.asStateFlow()

    private val _billingState = MutableStateFlow(BillingState.DISCONNECTED)

    /** Connection / purchase state. */
    val billingState: StateFlow<BillingState> = _billingState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)

    /** The last billing error message, for the UI. */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _rejectedPurchases = MutableStateFlow<List<String>>(emptyList())

    /** Order ids/tokens of purchases whose signature failed verification (not granted). */
    val rejectedPurchases: StateFlow<List<String>> = _rejectedPurchases.asStateFlow()

    /** Raw Play purchases by token, for acknowledge/consume/upgrade. */
    private val storePurchases = mutableMapOf<String, StorePurchase>()
    private var pendingFlow: Pair<String, CompletableDeferred<Result<Purchase>>>? = null

    init {
        gateway?.setPurchasesListener { result -> scope.launch { onPurchasesUpdated(result) } }
        gateway?.setDisconnectListener {
            _billingState.value = BillingState.DISCONNECTED
            scope.launch { connectWithRetry() }
        }
    }

    /**
     * Connects to Google Play Billing (retrying), loads the product details and restores the
     * user's purchases.
     */
    suspend fun initialize(): Result<Unit> = runCatching {
        val g = requireGateway()
        if (catalog.subscriptionIds.isEmpty() && catalog.inAppIds.isEmpty()) {
            throw IllegalStateException("No products are configured (res/values/billing.xml)")
        }
        connectWithRetry().getOrThrow()
        val loaded = g.queryProducts(catalog.subscriptionIds, ProductType.SUBSCRIPTION) +
            g.queryProducts(catalog.inAppIds, ProductType.IN_APP)
        _products.value = loaded.map { Product(it.id, it.type, it.title, it.description, it.price, it.priceMicros, it.currencyCode, it.billingPeriod) }
        restorePurchases().getOrThrow()
    }.onFailure { fail(it) }

    private suspend fun connectWithRetry(): Result<Unit> {
        val g = gateway ?: return Result.failure(noGateway())
        var last: Exception? = null
        repeat(maxConnectAttempts) { attempt ->
            _billingState.value = BillingState.CONNECTING
            try {
                g.connect()
                _billingState.value = BillingState.CONNECTED
                return Result.success(Unit)
            } catch (e: BillingException) {
                last = e
                // Billing unavailable / developer errors won't improve by retrying
                if (e.code == 3 || e.code == 5) return Result.failure<Unit>(e).also { fail(e) }
                if (attempt < maxConnectAttempts - 1) delay(retryDelayMs shl attempt)
            }
        }
        return Result.failure<Unit>(last ?: IllegalStateException("Could not connect to Google Play Billing")).also { fail(it.exceptionOrNull()!!) }
    }

    /** Re-reads the user's purchases from Play (`queryPurchasesAsync`) and updates entitlements. */
    suspend fun restorePurchases(): Result<Unit> = runCatching {
        val g = requireGateway()
        if (!g.isReady) connectWithRetry().getOrThrow()
        val subs = g.queryPurchases(ProductType.SUBSCRIPTION)
        val inApp = g.queryPurchases(ProductType.IN_APP)
        lock.withLock {
            storePurchases.clear()
            _purchases.value = emptyList()
            _subscriptions.value = emptyList()
        }
        process(subs + inApp)
    }

    /**
     * Opens Play's purchase sheet for [productId] from [activity] and suspends until Play reports
     * the outcome; the returned purchase is already acknowledged (or consumed). A pending purchase
     * (e.g. cash payment) is returned with [PurchaseState.PENDING] and granted once it completes.
     */
    suspend fun purchase(activity: Activity, productId: String): Result<Purchase> =
        launchFlow(activity, productId, oldToken = null)

    private suspend fun launchFlow(activity: Activity, productId: String, oldToken: String?): Result<Purchase> = runCatching {
        val g = requireGateway()
        if (!g.isReady) connectWithRetry().getOrThrow()
        _products.value.find { it.id == productId } ?: throw IllegalArgumentException("Product not found: $productId")
        val outcome = CompletableDeferred<Result<Purchase>>()
        lock.withLock {
            check(pendingFlow == null) { "Another purchase is in progress" }
            pendingFlow = productId to outcome
        }
        _billingState.value = BillingState.PURCHASING
        try {
            g.launchPurchase(activity, productId, oldToken)
            outcome.await().getOrThrow()
        } finally {
            lock.withLock { if (pendingFlow?.second === outcome) pendingFlow = null }
            if (_billingState.value == BillingState.PURCHASING) _billingState.value = BillingState.CONNECTED
        }
    }.onFailure { if (!(it is BillingException && it.userCancelled)) fail(it) }

    private suspend fun onPurchasesUpdated(result: Result<List<StorePurchase>>) {
        val flow = lock.withLock { pendingFlow }
        result.fold(
            onSuccess = { list ->
                val processed = runCatching { process(list) }
                val mine = flow?.let { (productId, _) ->
                    _purchases.value.lastOrNull { it.productId == productId && list.any { p -> p.token == it.id } }
                }
                flow?.second?.complete(
                    processed.fold(
                        onSuccess = { mine?.let { Result.success(it) } ?: Result.failure(IllegalStateException("Play reported no purchase of ${flow.first}")) },
                        onFailure = { Result.failure(it) }
                    )
                )
            },
            onFailure = { error -> flow?.second?.complete(Result.failure(error)) ?: fail(error) }
        )
    }

    /** Verifies, acknowledges/consumes and records Play purchases. */
    private suspend fun process(list: List<StorePurchase>) {
        val g = requireGateway()
        var firstError: Exception? = null
        for (raw in list) {
            var p = raw
            if (p.state == PurchaseState.PURCHASED && verifier != null && !verifier.verify(p.originalJson, p.signature)) {
                _rejectedPurchases.value = _rejectedPurchases.value + (p.orderId ?: p.token)
                continue
            }
            if (p.state == PurchaseState.PURCHASED) {
                try {
                    if (p.productIds.any { it in catalog.consumableIds }) {
                        g.consume(p.token)
                        p = p.copy(acknowledged = true)
                    } else if (!p.acknowledged) {
                        g.acknowledge(p.token)
                        p = p.copy(acknowledged = true)
                    }
                } catch (e: Exception) {
                    // Not granted until it is acknowledged; it is retried on the next restore
                    firstError = firstError ?: e
                    continue
                }
            }
            record(p)
        }
        firstError?.let { throw it }
    }

    private suspend fun record(p: StorePurchase) = lock.withLock {
        storePurchases[p.token] = p
        val productId = p.productIds.first()
        val consumed = p.productIds.any { it in catalog.consumableIds } && p.state == PurchaseState.PURCHASED
        val purchase = Purchase(p.token, productId, p.orderId ?: "", p.purchaseTime, p.state, p.acknowledged, p.autoRenewing, consumed)
        _purchases.value = _purchases.value.filterNot { it.id == p.token } + purchase
        if (productId in catalog.subscriptionIds) {
            val subscription = Subscription(
                id = p.token, productId = productId, purchaseId = p.token, startTime = p.purchaseTime,
                autoRenewing = p.autoRenewing,
                status = when {
                    p.state == PurchaseState.PENDING -> SubscriptionStatus.PENDING
                    p.autoRenewing -> SubscriptionStatus.ACTIVE
                    else -> SubscriptionStatus.CANCELLED
                }
            )
            _subscriptions.value = _subscriptions.value.filterNot { it.id == p.token } + subscription
        }
    }

    /** Acknowledges a purchase that isn't acknowledged yet. */
    suspend fun acknowledgePurchase(purchaseId: String): Result<Unit> = runCatching {
        val p = lock.withLock { storePurchases[purchaseId] } ?: throw IllegalArgumentException("Unknown purchase $purchaseId")
        if (!p.acknowledged) requireGateway().acknowledge(p.token)
        record(p.copy(acknowledged = true))
    }

    /** Consumes a consumable purchase so it can be bought again. */
    suspend fun consumePurchase(purchaseId: String): Result<Unit> = runCatching {
        val p = lock.withLock { storePurchases[purchaseId] } ?: throw IllegalArgumentException("Unknown purchase $purchaseId")
        requireGateway().consume(p.token)
        lock.withLock {
            storePurchases.remove(purchaseId)
            _purchases.value = _purchases.value.map { if (it.id == purchaseId) it.copy(consumed = true) else it }
        }
    }

    /**
     * Upgrades or downgrades the user's [oldProductId] subscription to [newProductId] with
     * `SubscriptionUpdateParams` (time-prorated). Suspends until Play reports the outcome.
     */
    suspend fun changeSubscription(activity: Activity, oldProductId: String, newProductId: String): Result<Subscription> = runCatching {
        val old = _subscriptions.value.firstOrNull { it.productId == oldProductId }
            ?: throw IllegalStateException("No active $oldProductId subscription to change")
        require(newProductId in catalog.subscriptionIds) { "$newProductId isn't a subscription product" }
        val purchase = launchFlow(activity, newProductId, old.purchaseId).getOrThrow()
        _subscriptions.value.first { it.purchaseId == purchase.id }
    }

    /**
     * Play subscriptions can't be cancelled by the app: returns the Play Store page where the user
     * manages (cancels) the [productId] subscription, to open with ACTION_VIEW.
     */
    fun cancelSubscription(productId: String): Result<String> = runCatching {
        require(productId in catalog.subscriptionIds) { "$productId isn't a subscription product" }
        "https://play.google.com/store/account/subscriptions?sku=${enc(productId)}&package=${enc(packageName)}"
    }

    /**
     * Verifies the signatures of the user's purchased items with the licensing key from
     * [BillingCatalog.base64PublicKey]: true if at least one purchase exists and all verify.
     * Fails with "not configured" when no key is set, and when Play hasn't been reached.
     */
    suspend fun verifyLicense(): Result<Boolean> = runCatching {
        val v = verifier ?: throw IllegalStateException("License verification isn't configured: set billing_public_key to the Play Console licensing key")
        requireGateway()
        if (_billingState.value == BillingState.DISCONNECTED || _billingState.value == BillingState.ERROR) restorePurchases().getOrThrow()
        val owned = lock.withLock { storePurchases.values.filter { it.state == PurchaseState.PURCHASED } }
        owned.isNotEmpty() && owned.all { v.verify(it.originalJson, it.signature) } && _rejectedPurchases.value.isEmpty()
    }

    /** True when the user has an entitled subscription (renewing, or cancelled but still paid for). */
    fun hasPremiumSubscription(): Boolean = getActiveSubscription() != null

    /** The user's entitled subscription, or null. */
    fun getActiveSubscription(): Subscription? =
        _subscriptions.value.firstOrNull { it.status == SubscriptionStatus.ACTIVE || it.status == SubscriptionStatus.CANCELLED }

    /**
     * Promo codes are redeemed by Google Play, which then delivers the purchase to the purchases
     * listener. Returns the Play redeem page for [promoCode], to open with ACTION_VIEW.
     */
    fun applyPromoCode(promoCode: String): Result<String> = runCatching {
        require(promoCode.isNotBlank()) { "Enter a promo code" }
        "https://play.google.com/redeem?code=${enc(promoCode.trim())}"
    }

    /** Purchase history known to this session. */
    fun getPurchaseHistory(): List<Purchase> = _purchases.value

    /** The subscription with [subscriptionId] (its purchase token), or null. */
    fun getSubscription(subscriptionId: String): Subscription? = _subscriptions.value.find { it.id == subscriptionId }

    /** The loaded product with [productId], or null. */
    fun getProduct(productId: String): Product? = _products.value.find { it.id == productId }

    /** Disconnect from Play Billing. */
    fun disconnect() {
        gateway?.disconnect()
        _billingState.value = BillingState.DISCONNECTED
    }

    /** Disconnects and stops background work. */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    private fun requireGateway(): BillingGateway = gateway ?: throw noGateway()

    private fun noGateway() = IllegalStateException("Google Play Billing needs the Android app (no Context)")

    private fun fail(e: Throwable) {
        _billingState.value = BillingState.ERROR
        _lastError.value = e.message ?: e.javaClass.simpleName
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

// Data classes

/** A product loaded from Google Play. */
data class Product(
    val id: String,
    val type: ProductType,
    val title: String,
    val description: String,
    val price: String,
    val priceMicros: Long,
    val currencyCode: String,
    /** ISO-8601 billing period for subscriptions (e.g. `P1M`). */
    val billingPeriod: String? = null
)

/** Kind of Play product. */
enum class ProductType {
    IN_APP,
    SUBSCRIPTION
}

/** A purchase; [id] is Play's purchase token. */
data class Purchase(
    val id: String,
    val productId: String,
    val orderId: String,
    val purchaseTime: Long,
    val purchaseState: PurchaseState,
    val acknowledged: Boolean,
    val autoRenewing: Boolean,
    /** True for a consumable that has been consumed (the user received it). */
    val consumed: Boolean = false
)

/** Play purchase state. */
enum class PurchaseState {
    PURCHASED,
    PENDING,
    CANCELLED
}

/**
 * An entitled subscription. Play's client library doesn't report expiry dates; entitlement is
 * re-checked with `queryPurchasesAsync`, which only returns subscriptions the user still has.
 */
data class Subscription(
    val id: String,
    val productId: String,
    val purchaseId: String,
    val startTime: Long,
    val autoRenewing: Boolean,
    val status: SubscriptionStatus
)

/** Subscription status as far as the device can tell. */
enum class SubscriptionStatus {
    /** Paid and renewing. */
    ACTIVE,
    /** Cancelled (won't renew) but still within the paid period. */
    CANCELLED,
    /** Payment pending. */
    PENDING
}

/** Billing connection state. */
enum class BillingState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    PURCHASING,
    ERROR
}
