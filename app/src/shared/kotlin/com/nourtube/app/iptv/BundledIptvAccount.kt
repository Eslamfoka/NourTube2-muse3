package com.nourtube.app.iptv

/**
 * Muse 3 variant: no bundled IPTV line in any flavour. The shared flavour of the original
 * repo carried a pre-configured account; it was removed from this variant so no original
 * credentials ship in its source or APK. Sign in with your own subscription.
 */
object BundledIptvAccount {
    fun credentialsOrNull(): IptvCredentials? = null
    val isPreconfigured: Boolean = false
}
