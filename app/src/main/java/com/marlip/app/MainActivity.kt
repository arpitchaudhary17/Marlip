package com.marlip.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.addCallback
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Marlip — single WebView shell around the SPA in assets/index.html.
 *
 * Implements the exact bridge contract that index.html already expects on
 * window.MarlipNative (see the "ANDROID GOOGLE PLAY BILLING BRIDGE" section
 * near the bottom of the HTML file):
 *
 *   window.MarlipNative.isNativeApp()
 *   window.MarlipNative.purchasePremium()
 *   window.MarlipNative.purchaseBoostProfile()
 *   window.MarlipNative.purchaseVerifiedBadge()
 *   window.MarlipNative.restorePurchases()
 *   window.MarlipNative.getPrice(sku)
 *
 * ...and calls these JS callbacks back into the page after Play Billing
 * responds (names must match exactly what index.html defines):
 *
 *   window.MarlipBillingReady()
 *   window.MarlipBillingError(type, message)
 *   window.MarlipPurchaseSuccess(sku, purchaseToken)
 *   window.MarlipPurchasesRestored(skus)      // array
 *   window.MarlipPurchasePending(sku)
 *   window.MarlipPurchaseFailed(message)
 *   window.MarlipPurchaseCancelled()
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var billingClient: BillingClient

    private var filePickerCallback: ((Array<Uri>?) -> Unit)? = null
    private lateinit var filePickerLauncher: ActivityResultLauncher<Intent>

    // sku -> human readable formatted price ("$4.99", "₹399.00", ...), filled in once
    // queryProductDetails() returns from Play. getPrice() reads from this cache so it
    // can return synchronously to JS, since billing's own APIs are all async.
    private val priceCache = ConcurrentHashMap<String, String>()
    private val productDetailsCache = ConcurrentHashMap<String, ProductDetails>()

    companion object {
        private const val SKU_PREMIUM = "marlip_premium_monthly"
        private const val SKU_BOOST = "marlip_boost_profile"
        private const val SKU_VERIFIED = "marlip_verified_badge"

        // Consumable products must be consumeAsync()'d, not just acknowledged,
        // so the user is able to buy them again later.
        private val CONSUMABLE_SKUS = setOf(SKU_BOOST)

        private val PRODUCT_TYPES = mapOf(
            SKU_PREMIUM to BillingClient.ProductType.SUBS,
            SKU_BOOST to BillingClient.ProductType.INAPP,
            SKU_VERIFIED to BillingClient.ProductType.INAPP
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        filePickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            val uris: Array<Uri>? = when {
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                }
                data?.data != null -> arrayOf(data.data!!)
                else -> null
            }
            filePickerCallback?.invoke(uris)
            filePickerCallback = null
        }

        webView = findViewById(R.id.webview)
        setupWebView()
        setupBilling()

        onBackPressedDispatcher.addCallback(this) {
            if (webView.canGoBack()) webView.goBack() else finish()
        }
    }

    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        webView.addJavascriptInterface(WebAppInterface(), "MarlipNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                // Keep the SPA itself inside the app; send anything else to an
                // external browser (e.g. links opened from chat messages).
                return if (url.startsWith("file:///android_asset/")) {
                    false
                } else {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: android.webkit.ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePickerCallback = { uris -> callback.onReceiveValue(uris) }
                val intent = params.createIntent()
                try {
                    filePickerLauncher.launch(intent)
                } catch (e: Exception) {
                    filePickerCallback = null
                    return false
                }
                return true
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun runJs(script: String) {
        webView.post { webView.evaluateJavascript(script, null) }
    }

    private fun jsString(s: String?): String =
        org.json.JSONObject.quote(s ?: "")

    // ───────────────────────── Billing setup ─────────────────────────

    private fun setupBilling() {
        val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
            when (billingResult.responseCode) {
                BillingClient.BillingResponseCode.OK -> {
                    purchases?.forEach { handlePurchase(it, fromRestore = false) }
                }
                BillingClient.BillingResponseCode.USER_CANCELED -> {
                    runJs("window.MarlipPurchaseCancelled && window.MarlipPurchaseCancelled();")
                }
                else -> {
                    runJs("window.MarlipPurchaseFailed && window.MarlipPurchaseFailed(${jsString(billingResult.debugMessage)});")
                }
            }
        }

        billingClient = BillingClient.newBuilder(this)
            .setListener(purchasesUpdatedListener)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .build()

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(billingResult: BillingResult) {
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryAllProductDetails()
                } else {
                    runJs("window.MarlipBillingError && window.MarlipBillingError('setup', ${jsString(billingResult.debugMessage)});")
                }
            }

            override fun onBillingServiceDisconnected() {
                // Play will reconnect automatically on the next billingClient call;
                // nothing to do here for a simple wrapper app.
            }
        })
    }

    private fun queryAllProductDetails() {
        val products = PRODUCT_TYPES.map { (sku, type) ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(sku)
                .setProductType(type)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()

        billingClient.queryProductDetailsAsync(params) { result, productDetailsList ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                productDetailsList.forEach { details ->
                    productDetailsCache[details.productId] = details
                    val formattedPrice = when (details.productType) {
                        BillingClient.ProductType.SUBS ->
                            details.subscriptionOfferDetails
                                ?.firstOrNull()
                                ?.pricingPhases?.pricingPhaseList?.firstOrNull()
                                ?.formattedPrice
                        else -> details.oneTimePurchaseOfferDetails?.formattedPrice
                    }
                    if (formattedPrice != null) priceCache[details.productId] = formattedPrice
                }
            }
            // Tell the page billing is ready regardless, so price labels refresh
            // with whatever we did manage to fetch, and Restore Purchases shows up.
            runJs("window.MarlipBillingReady && window.MarlipBillingReady();")
        }
    }

    private fun launchPurchase(sku: String) {
        val details = productDetailsCache[sku]
        if (details == null) {
            runJs("window.MarlipPurchaseFailed && window.MarlipPurchaseFailed(${jsString("Store is still loading — try again in a moment.")});")
            return
        }

        val productDetailsParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)

        if (details.productType == BillingClient.ProductType.SUBS) {
            val offerToken = details.subscriptionOfferDetails?.firstOrNull()?.offerToken
            if (offerToken != null) productDetailsParamsBuilder.setOfferToken(offerToken)
        }

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productDetailsParamsBuilder.build()))
            .build()

        billingClient.launchBillingFlow(this, flowParams)
    }

    private fun handlePurchase(purchase: Purchase, fromRestore: Boolean, onDone: (() -> Unit)? = null) {
        when (purchase.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> {
                val sku = purchase.products.firstOrNull() ?: run { onDone?.invoke(); return }

                fun notifySuccess() {
                    if (!fromRestore) {
                        runJs(
                            "window.MarlipPurchaseSuccess && window.MarlipPurchaseSuccess(" +
                                "${jsString(sku)}, ${jsString(purchase.purchaseToken)});"
                        )
                    }
                    onDone?.invoke()
                }

                if (purchase.isAcknowledged) {
                    notifySuccess()
                    return
                }

                if (sku in CONSUMABLE_SKUS) {
                    val consumeParams = ConsumeParams.newBuilder()
                        .setPurchaseToken(purchase.purchaseToken)
                        .build()
                    billingClient.consumeAsync(consumeParams) { _, _ -> notifySuccess() }
                } else {
                    val ackParams = AcknowledgePurchaseParams.newBuilder()
                        .setPurchaseToken(purchase.purchaseToken)
                        .build()
                    billingClient.acknowledgePurchase(ackParams) { notifySuccess() }
                }
            }
            Purchase.PurchaseState.PENDING -> {
                val sku = purchase.products.firstOrNull()
                if (!fromRestore) {
                    runJs("window.MarlipPurchasePending && window.MarlipPurchasePending(${jsString(sku)});")
                }
                onDone?.invoke()
            }
            else -> onDone?.invoke()
        }
    }

    private fun restoreAllPurchases() {
        val restoredSkus = java.util.Collections.synchronizedList(mutableListOf<String>())
        val typesToQuery = listOf(BillingClient.ProductType.INAPP, BillingClient.ProductType.SUBS)
        val pendingQueries = AtomicInteger(typesToQuery.size)

        fun finishIfDone() {
            if (pendingQueries.decrementAndGet() == 0) {
                if (restoredSkus.isEmpty()) {
                    runJs("window.MarlipPurchasesRestored && window.MarlipPurchasesRestored([]);")
                } else {
                    val arr = JSONArray(restoredSkus.toList())
                    runJs("window.MarlipPurchasesRestored && window.MarlipPurchasesRestored($arr);")
                }
            }
        }

        typesToQuery.forEach { type ->
            val params = QueryPurchasesParams.newBuilder().setProductType(type).build()
            billingClient.queryPurchasesAsync(params) { result, purchases ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    val pendingPurchases = AtomicInteger(purchases.size)
                    if (purchases.isEmpty()) {
                        finishIfDone()
                    } else {
                        purchases.forEach { purchase ->
                            handlePurchase(purchase, fromRestore = true) {
                                purchase.products.firstOrNull()?.let { restoredSkus.add(it) }
                                if (pendingPurchases.decrementAndGet() == 0) finishIfDone()
                            }
                        }
                    }
                } else {
                    finishIfDone()
                }
            }
        }
    }

    // ───────────────────────── JS bridge ─────────────────────────

    /** Exposed to the page as window.MarlipNative — method names/signatures must match index.html exactly. */
    inner class WebAppInterface {

        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun purchasePremium() {
            uiThread { launchPurchase(SKU_PREMIUM) }
        }

        @JavascriptInterface
        fun purchaseBoostProfile() {
            uiThread { launchPurchase(SKU_BOOST) }
        }

        @JavascriptInterface
        fun purchaseVerifiedBadge() {
            uiThread { launchPurchase(SKU_VERIFIED) }
        }

        @JavascriptInterface
        fun restorePurchases() {
            uiThread { restoreAllPurchases() }
        }

        @JavascriptInterface
        fun getPrice(sku: String): String = priceCache[sku] ?: ""
    }

    private fun uiThread(action: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) action()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(action)
    }

    override fun onDestroy() {
        if (::billingClient.isInitialized) billingClient.endConnection()
        super.onDestroy()
    }
}
