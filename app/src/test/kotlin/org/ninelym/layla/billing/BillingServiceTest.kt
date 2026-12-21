package org.ninelym.layla.billing

import android.app.Activity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** [BillingService]'s state logic against a fake Play Billing gateway. */
@RunWith(RobolectricTestRunner::class)
class BillingServiceTest {

    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).get()

    private class FakeGateway : BillingGateway {
        var connectFailures = 0
        var connectAttempts = 0
        override var isReady = false
        val products = mutableListOf<StoreProduct>()
        val owned = mutableMapOf<ProductType, MutableList<StorePurchase>>()
        val acknowledged = mutableListOf<String>()
        val consumed = mutableListOf<String>()
        val launches = mutableListOf<Pair<String, String?>>()
        var onLaunch: (String, String?) -> Result<List<StorePurchase>> = { _, _ -> Result.success(emptyList()) }
        private var listener: (Result<List<StorePurchase>>) -> Unit = {}

        override suspend fun connect() {
            connectAttempts++
            if (connectFailures-- > 0) throw BillingException(-1, "service timeout")
            isReady = true
        }
        override fun setPurchasesListener(listener: (Result<List<StorePurchase>>) -> Unit) { this.listener = listener }
        override fun setDisconnectListener(listener: () -> Unit) = Unit
        override suspend fun queryProducts(ids: List<String>, type: ProductType) = products.filter { it.type == type && it.id in ids }
        override suspend fun queryPurchases(type: ProductType) = owned[type].orEmpty().toList()
        override fun launchPurchase(activity: Activity, productId: String, oldPurchaseToken: String?) {
            launches += productId to oldPurchaseToken
            val outcome = onLaunch(productId, oldPurchaseToken)
            Thread { Thread.sleep(20); listener(outcome) }.start()
        }
        override suspend fun acknowledge(token: String) { acknowledged += token }
        override suspend fun consume(token: String) { consumed += token }
        override fun disconnect() { isReady = false }
    }

    private val catalog = BillingCatalog(
        subscriptionIds = listOf("premium_monthly", "premium_yearly"),
        inAppIds = listOf("coins"),
        consumableIds = setOf("coins")
    )

    private fun gatewayWithProducts() = FakeGateway().apply {
        products += StoreProduct("premium_monthly", ProductType.SUBSCRIPTION, "Monthly", "d", "$1", 1_000_000, "USD", "P1M")
        products += StoreProduct("premium_yearly", ProductType.SUBSCRIPTION, "Yearly", "d", "$10", 10_000_000, "USD", "P1Y")
        products += StoreProduct("coins", ProductType.IN_APP, "Coins", "d", "$0.5", 500_000, "USD")
    }

    private fun purchase(product: String, token: String, acknowledged: Boolean = false, autoRenewing: Boolean = true,
                         json: String = "{\"productId\":\"$product\"}", signature: String = "") =
        StorePurchase(token, listOf(product), "order-$token", 1L, PurchaseState.PURCHASED, acknowledged, autoRenewing, json, signature)

    @Test
    fun `without Play Billing nothing is reported`(): Unit = runBlocking {
        val billing = BillingService(null, catalog)
        assertTrue(billing.initialize().isFailure)
        assertTrue(billing.products.value.isEmpty())
        assertTrue(billing.purchase(activity, "premium_monthly").isFailure)
        assertFalse(billing.hasPremiumSubscription())
        assertEquals(BillingState.ERROR, billing.billingState.value)
    }

    @Test
    fun `start restores entitlements and acknowledges unacknowledged purchases`(): Unit = runBlocking {
        val gateway = gatewayWithProducts().apply {
            connectFailures = 2
            owned[ProductType.SUBSCRIPTION] = mutableListOf(purchase("premium_monthly", "t1"))
        }
        val billing = BillingService(gateway, catalog, retryDelayMs = 1)
        billing.initialize().getOrThrow()
        assertEquals(3, gateway.connectAttempts)
        assertEquals(3, billing.products.value.size)
        assertEquals(listOf("t1"), gateway.acknowledged)
        assertTrue(billing.hasPremiumSubscription())
        assertEquals(SubscriptionStatus.ACTIVE, billing.getActiveSubscription()!!.status)
    }

    @Test
    fun `purchase flow, cancellation and consumables`(): Unit = runBlocking {
        val gateway = gatewayWithProducts()
        val billing = BillingService(gateway, catalog)
        billing.initialize().getOrThrow()
        assertFalse(billing.hasPremiumSubscription())

        gateway.onLaunch = { _, _ -> Result.failure(BillingException(1, "user cancelled")) }
        val cancelled = billing.purchase(activity, "premium_monthly")
        assertTrue((cancelled.exceptionOrNull() as BillingException).userCancelled)
        assertEquals(BillingState.CONNECTED, billing.billingState.value)

        gateway.onLaunch = { id, _ -> Result.success(listOf(purchase(id, "t-$id"))) }
        val bought = billing.purchase(activity, "premium_monthly").getOrThrow()
        assertTrue(bought.acknowledged)
        assertTrue(billing.hasPremiumSubscription())

        val coins = billing.purchase(activity, "coins").getOrThrow()
        assertTrue(coins.consumed)
        assertEquals(listOf("t-coins"), gateway.consumed)
        assertTrue(billing.purchase(activity, "unknown").isFailure)
    }

    @Test
    fun `upgrade passes the old purchase token, cancel and promo open Play`(): Unit = runBlocking {
        val gateway = gatewayWithProducts().apply {
            owned[ProductType.SUBSCRIPTION] = mutableListOf(purchase("premium_monthly", "old", acknowledged = true))
            onLaunch = { id, _ -> Result.success(listOf(purchase(id, "new"))) }
        }
        val billing = BillingService(gateway, catalog, packageName = "org.ninelym.togai")
        billing.initialize().getOrThrow()
        val upgraded = billing.changeSubscription(activity, "premium_monthly", "premium_yearly").getOrThrow()
        assertEquals("premium_yearly" to "old", gateway.launches.last())
        assertEquals("premium_yearly", upgraded.productId)

        assertEquals(
            "https://play.google.com/store/account/subscriptions?sku=premium_yearly&package=org.ninelym.togai",
            billing.cancelSubscription("premium_yearly").getOrThrow()
        )
        assertEquals("https://play.google.com/redeem?code=SAVE+20", billing.applyPromoCode("SAVE 20").getOrThrow())
        assertTrue(billing.applyPromoCode(" ").isFailure)
    }

    @Test
    fun `signatures are verified with the licensing key and forged purchases are not granted`(): Unit = runBlocking {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        fun sign(data: String) = Base64.getEncoder().encodeToString(
            Signature.getInstance("SHA1withRSA").run { initSign(keys.private); update(data.toByteArray()); sign() }
        )
        val genuineJson = "{\"productId\":\"premium_monthly\",\"purchaseToken\":\"g\"}"
        val gateway = gatewayWithProducts().apply {
            owned[ProductType.SUBSCRIPTION] = mutableListOf(
                purchase("premium_monthly", "g", json = genuineJson, signature = sign(genuineJson)),
                purchase("premium_yearly", "forged", json = "{\"productId\":\"premium_yearly\"}", signature = sign("something else"))
            )
        }
        val withKey = catalog.copy(base64PublicKey = Base64.getEncoder().encodeToString(keys.public.encoded))
        val billing = BillingService(gateway, withKey)
        billing.initialize().getOrThrow()
        assertEquals(listOf("premium_monthly"), billing.subscriptions.value.map { it.productId })
        assertEquals(listOf("order-forged"), billing.rejectedPurchases.value)
        assertEquals(listOf("g"), gateway.acknowledged)
        assertEquals(false, billing.verifyLicense().getOrThrow())

        // Without a key, verification reports that it isn't configured
        val unconfigured = BillingService(gatewayWithProducts(), catalog)
        unconfigured.initialize().getOrThrow()
        assertTrue(unconfigured.verifyLicense().exceptionOrNull()!!.message!!.contains("isn't configured"))
    }
}
