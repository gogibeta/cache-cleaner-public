package com.cachecleaner.app

/**
 * External links shown in the app.
 *
 * TODO(Play release): replace [PRIVACY_POLICY_URL] with the published
 * privacy-policy URL before submitting to Google Play. Play requires a
 * live, publicly accessible privacy policy for apps using the
 * AccessibilityService API. Until then the UI shows the row as
 * "Not published yet" and does not open a placeholder page.
 */
object AppLinks {
    const val PRIVACY_POLICY_URL: String =
        "TODO: replace with published privacy policy URL"

    /** True once a real https privacy-policy URL has been filled in. */
    val privacyPolicyPublished: Boolean
        get() = PRIVACY_POLICY_URL.startsWith("https://")
}
