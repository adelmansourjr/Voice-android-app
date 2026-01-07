package com.example.voice.ads

import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.example.voice.R
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.nativead.AdChoicesView
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView

// composable that renders a native ad card using an android native ad view
// the goal is to show a compact sponsored card that looks integrated with the app design
// i choose to keep the ad loading logic inside the composable so the lifecycle ties to composition
// this keeps the implementation simple for the ui layer, and it avoids separate view models or services for this small feature
@Composable
fun NativeAdCard(
    slotKey: String,
    modifier: Modifier = Modifier,
    adUnitId: String = AdMobIds.TEST_NATIVE_AD_UNIT_ID
) {
    // get android context for ad loader and for android view inflation
    val context = LocalContext.current

    // native ad state holds the last successfully loaded native ad or null
    // slot key is part of remember so different placements do not share the same message
    var nativeAd by remember(slotKey, adUnitId) { mutableStateOf<NativeAd?>(null) }
    // failed flag tracks whether loading failed recently, and is used to suppress rendering when ads fail
    var failed by remember(slotKey, adUnitId) { mutableStateOf(false) }

    // disposable effect manages ad loader lifecycle in step with composition
    // when the composable enters composition it will start loading, when it leaves it will clean up resources
    DisposableEffect(slotKey, adUnitId) {
        // reset state when entering effect
        failed = false
        nativeAd?.destroy()
        nativeAd = null

        // build an ad loader, we only request native ads for this placement
        val loader = AdLoader.Builder(context, adUnitId)
            .forNativeAd { ad ->
                // if an ad arrives, destroy any previous ad and keep a reference to the new one
                nativeAd?.destroy()
                nativeAd = ad
            }
            .withAdListener(
                object : AdListener() {
                    // on failure we mark failed true so the composable can stop showing a stub area
                    override fun onAdFailedToLoad(adError: LoadAdError) {
                        failed = true
                    }
                }
            )
            .build()

        // start loading with a default ad request
        loader.loadAd(AdRequest.Builder().build())

        onDispose {
            // release the native ad when the composable leaves composition
            nativeAd?.destroy()
            nativeAd = null
        }
    }

    // if loading failed, do not render the card and leave space for other content
    if (failed) {
        return
    }

    // visual design values that are shared between the placeholder and the ad view
    val shape = RoundedCornerShape(22.dp)
    val hairline = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)
    val topGrad = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.16f),
            MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
        )
    )

    // container column for the ad card, styling matches app card style used elsewhere
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, hairline, shape)
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f))
    ) {
        // top content with gradient background and padding
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(topGrad)
                .padding(16.dp)
        ) {
            val ad = nativeAd
            if (ad == null) {
                // render a small placeholder while the native ad is loading
                // keeping this text small reduces layout shift when the ad arrives
                Text(
                    text = "Sponsored",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Loading…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(6.dp))
            } else {
                // convert the native ad into an android native ad view via android view interop
                // this approach avoids reimplementing all native ad rendering logic in compose
                val headlineColor = MaterialTheme.colorScheme.onSurface.toArgb()
                val bodyColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
                val badgeColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
                val ctaColor = MaterialTheme.colorScheme.primary.toArgb()

                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx ->
                        // inflate the native ad layout defined in res layout native_ad_card
                        val v = LayoutInflater.from(ctx)
                            .inflate(R.layout.native_ad_card, null, false) as NativeAdView
                        v
                    },
                    update = { v ->
                        // populate the inflated view with the native ad assets and color values
                        populateNativeAdView(
                            nativeAd = ad,
                            adView = v,
                            headlineColor = headlineColor,
                            bodyColor = bodyColor,
                            badgeColor = badgeColor,
                            ctaColor = ctaColor
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

// helper that wires native ad assets to the native ad view
// this function uses imperative view operations because the google ad sdk expects view objects
// i keep this logic separate so the composable remains focused on composition and styling
private fun populateNativeAdView(
    nativeAd: NativeAd,
    adView: NativeAdView,
    headlineColor: Int,
    bodyColor: Int,
    badgeColor: Int,
    ctaColor: Int
) {
    val headline: TextView = adView.findViewById(R.id.ad_headline)
    val body: TextView = adView.findViewById(R.id.ad_body)
    val cta: TextView = adView.findViewById(R.id.ad_call_to_action)
    val icon: ImageView = adView.findViewById(R.id.ad_app_icon)
    val badge: TextView = adView.findViewById(R.id.ad_badge)
    val adChoices: AdChoicesView = adView.findViewById(R.id.ad_choices)

    // assign the views that the sdk requires to connect asset values
    adView.headlineView = headline
    adView.bodyView = body
    adView.callToActionView = cta
    adView.iconView = icon
    adView.adChoicesView = adChoices

    // badge is a small visible label for ad disclosure, use the color supplied by the theme
    badge.text = "Sponsored"
    badge.setTextColor(badgeColor)

    // headline is required for native ad rendering, provide fallback empty string if missing
    headline.text = nativeAd.headline ?: ""
    headline.setTextColor(headlineColor)

    // body can be optional, hide the view when the ad does not contain body text
    val bodyText = nativeAd.body
    if (bodyText.isNullOrBlank()) {
        body.visibility = View.GONE
    } else {
        body.text = bodyText
        body.setTextColor(bodyColor)
        body.visibility = View.VISIBLE
    }

    // call to action is optional, when present it drives user interaction
    val ctaText = nativeAd.callToAction
    if (ctaText.isNullOrBlank()) {
        cta.visibility = View.GONE
    } else {
        cta.text = ctaText
        cta.setTextColor(ctaColor)
        cta.visibility = View.VISIBLE
    }

    // app icon may be missing for some ad assets, hide icon view when absent
    val drawable = nativeAd.icon?.drawable
    if (drawable == null) {
        icon.visibility = View.GONE
    } else {
        icon.setImageDrawable(drawable)
        icon.visibility = View.VISIBLE
    }

    // set the native ad on the view last to avoid partial render states
    adView.setNativeAd(nativeAd)
}
