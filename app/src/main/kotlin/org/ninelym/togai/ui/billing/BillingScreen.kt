package org.ninelym.togai.ui.billing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.ninelym.layla.billing.BillingState
import org.ninelym.layla.billing.ProductType
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import org.ninelym.togai.ui.findActivity
import org.ninelym.togai.ui.layla
import org.ninelym.togai.ui.openUrl

/**
 * The subscription destination: products from Google Play, purchase / upgrade / manage
 * subscriptions, restore purchases, promo-code redemption and license verification.
 */
@Composable
fun BillingScreen(screen: ScreenContext) {
    val context = LocalContext.current
    val billing = remember { context.layla.billingService }
    val scope = rememberCoroutineScope()
    val state by billing.billingState.collectAsState()
    val products by billing.products.collectAsState()
    val subscriptions by billing.subscriptions.collectAsState()
    val purchases by billing.purchases.collectAsState()
    val lastError by billing.lastError.collectAsState()
    val rejected by billing.rejectedPurchases.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var promo by remember { mutableStateOf("") }

    fun act(block: suspend () -> Result<*>) {
        message = null
        scope.launch { block().onFailure { message = it.message } }
    }

    LaunchedEffect(Unit) {
        if (billing.billingState.value == BillingState.DISCONNECTED) billing.initialize()
    }
    val activity = context.findActivity()

    Scaffold(topBar = {
        ScreenTopBar("Subscription", screen) {
            IconButton(onClick = { act { billing.initialize() } }) { Icon(Icons.Filled.Refresh, contentDescription = "Reconnect and restore purchases") }
        }
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ErrorText(message ?: lastError?.takeIf { state == BillingState.ERROR })
            SectionCard("Status") {
                Text("Google Play Billing: $state")
                val active = billing.getActiveSubscription()
                Text(if (active != null) "Premium: ${active.productId} (${active.status.name.lowercase()})" else "No premium subscription")
                if (rejected.isNotEmpty()) ErrorText("Purchases that failed signature verification: ${rejected.joinToString()}")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { act { billing.restorePurchases() } }) { Text("Restore purchases") }
                    OutlinedButton(onClick = {
                        scope.launch {
                            message = billing.verifyLicense().fold(
                                onSuccess = { if (it) "All purchases verified" else "No verified purchases" },
                                onFailure = { it.message }
                            )
                        }
                    }) { Text("Verify license") }
                }
            }
            SectionCard("Products") {
                if (products.isEmpty()) Text("No products loaded from Google Play.")
                products.forEachIndexed { i, product ->
                    if (i > 0) HorizontalDivider()
                    Text(product.title, style = MaterialTheme.typography.titleSmall)
                    Text(product.description, style = MaterialTheme.typography.bodySmall)
                    Text(product.price + (product.billingPeriod?.let { " / $it" } ?: ""))
                    val owned = subscriptions.firstOrNull()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            subscriptions.any { it.productId == product.id } ->
                                OutlinedButton(onClick = {
                                    billing.cancelSubscription(product.id).onSuccess { url -> message = context.openUrl(url) }
                                }) { Text("Manage / cancel") }
                            product.type == ProductType.SUBSCRIPTION && owned != null ->
                                Button(enabled = activity != null, onClick = {
                                    act { billing.changeSubscription(activity!!, owned.productId, product.id) }
                                }) { Text("Switch to this plan") }
                            else -> Button(enabled = activity != null && state != BillingState.PURCHASING, onClick = {
                                act { billing.purchase(activity!!, product.id) }
                            }) { Text("Buy") }
                        }
                    }
                }
            }
            SectionCard("Promo code") {
                OutlinedTextField(promo, { promo = it }, label = { Text("Code") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(enabled = promo.isNotBlank(), onClick = {
                    billing.applyPromoCode(promo).fold(onSuccess = { message = context.openUrl(it) }, onFailure = { message = it.message })
                }) { Text("Redeem in Google Play") }
            }
            if (purchases.isNotEmpty()) SectionCard("Purchases") {
                purchases.forEach { p ->
                    Text("${p.productId}: ${p.purchaseState.name.lowercase()}" + if (p.consumed) " (consumed)" else if (p.acknowledged) "" else " (not acknowledged)")
                }
            }
        }
    }
}
