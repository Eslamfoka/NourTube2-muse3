package com.nourtube.app

/**
 * Who this build is for. See the shared flavour's copy for the full explanation of why this exists
 * separately from `BundledIptvAccount.isPreconfigured`.
 */
object BuildAudience {
    // Muse 3 variant: not the owner's build. This keeps the owner dashboard closed and
    // every owner-only bundled key inactive in this variant.
    const val ID: String = "muse3"
    val isOwnerBuild: Boolean = false
}
