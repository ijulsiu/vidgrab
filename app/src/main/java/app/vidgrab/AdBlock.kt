package app.vidgrab

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Stops the player page from loading ads: requests to known ad, pop-up and tracking networks get an empty answer.
 * Video hosts and the sites themselves are never on the list, so finding the video isn't affected.
 */
object AdBlock {
    /** Matched against the request's host and every parent domain (ads.example.com matches example.com). */
    private val HOSTS = setOf(
        // Google ad serving
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "imasdk.googleapis.com", "pagead2.googlesyndication.com", "googletagservices.com",
        // Pop-under and redirect networks common on file and stream hosts
        "popads.net", "popcash.net", "propellerads.com", "propellerclick.com", "onclickads.net", "onclkds.com",
        "adsterra.com", "adsterratech.com", "highperformanceformat.com", "profitablegatecpm.com", "effectivegatecpm.com",
        "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net", "hilltopads.net", "hilltopads.com",
        "clickadu.com", "adcash.com", "admaven.com", "ad-maven.com", "monetag.com", "galaksion.com",
        "pushails.com", "realsrv.com", "a-ads.com", "bidvertiser.com", "revcontent.com", "mgid.com",
        "taboola.com", "outbrain.com", "zeropark.com", "richpush.co", "evadav.com", "rollerads.com",
        "adskeeper.com", "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net", "criteo.com", "criteo.net",
        "amazon-adsystem.com", "advertising.com", "yieldmo.com", "smartadserver.com", "33across.com",
        // Trackers that slow the page down
        "scorecardresearch.com", "quantserve.com", "hotjar.com", "mc.yandex.ru",
    )

    fun isAd(host: String?): Boolean {
        var h = host?.lowercase()?.trimEnd('.') ?: return false
        while (true) {
            if (h in HOSTS) return true
            val dot = h.indexOf('.')
            if (dot < 0 || h.indexOf('.', dot + 1) < 0) return false // stop at "example.com"
            h = h.substring(dot + 1)
        }
    }

    /** What the page gets instead of the ad: an empty, successful response. */
    fun empty(): WebResourceResponse = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
