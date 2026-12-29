package io.github.landwarderer.futon.links

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.databinding.HeaderSupportedLinksBinding

internal fun HeaderSupportedLinksBinding.bindSupportedLinksCard() {
    if (Build.VERSION.SDK_INT < 31) {
        guidance.setText(R.string.links_legacy_guidance)
    }
    openSettings.setOnClickListener { it.context.openSupportedLinksSettings() }
}

internal fun Context.openSupportedLinksSettings() {
    val uri = Uri.fromParts("package", packageName, null)
    if (Build.VERSION.SDK_INT >= 31) {
        try {
            startActivity(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, uri))
            return
        } catch (_: ActivityNotFoundException) {
            // Some devices only expose the app info page.
        }
    }
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
}
