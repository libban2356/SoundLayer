package com.soundlayer.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private const val PROJECT_URL = "https://github.com/libban2356/SoundLayer"

@Composable
internal fun AboutPage(onBack: () -> Unit, openLink: (String) -> Unit, onLicenses: () -> Unit) {
    SettingsScaffold(R.string.about, onBack) { modifier ->
        SettingsColumn(modifier) {
            Image(painterResource(R.drawable.ic_soundlayer), contentDescription = null, Modifier.size(72.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME))
            Text(stringResource(R.string.about_description))
            SettingsLink(stringResource(R.string.about_project, PROJECT_URL.removePrefix("https://"))) {
                openLink(PROJECT_URL)
            }
            SettingsLink(stringResource(R.string.about_project_license)) { openLink("$PROJECT_URL/blob/main/LICENSE") }
            SettingsLink(stringResource(R.string.about_licenses), onClick = onLicenses)
        }
    }
}

private data class LicenseLink(val label: Int, val url: String)

private val licenses = listOf(
    LicenseLink(R.string.license_androidx, "https://android.googlesource.com/platform/frameworks/support/+/androidx-main/LICENSE.txt"),
    LicenseLink(R.string.license_media3, "https://github.com/androidx/media/blob/1.7.1/LICENSE"),
    LicenseLink(R.string.license_kotlin, "https://github.com/JetBrains/kotlin/blob/v2.1.21/license/LICENSE.txt"),
    LicenseLink(R.string.license_coroutines, "https://github.com/Kotlin/kotlinx.coroutines/blob/1.9.0/LICENSE.txt"),
    LicenseLink(R.string.license_wrapper, "https://github.com/yausername/youtubedl-android/blob/0.18.1/LICENSE"),
    LicenseLink(R.string.license_ytdlp, "https://github.com/yt-dlp/yt-dlp/blob/2026.11.23/THIRD_PARTY_LICENSES.txt"),
    LicenseLink(R.string.license_python, "https://github.com/python/cpython/blob/v3.12.11/LICENSE"),
    LicenseLink(R.string.license_quickjs, "https://bellard.org/quickjs/quickjs.html#License"),
    LicenseLink(R.string.license_ejs, "https://github.com/yt-dlp/ejs/blob/0.8.0/README.md#licensing"),
    LicenseLink(R.string.license_openssl, "https://github.com/openssl/openssl/blob/openssl-3.5.2/LICENSE.txt"),
    LicenseLink(R.string.license_samples, "https://creativecommons.org/publicdomain/zero/1.0/"),
)

@Composable
internal fun LicensesPage(onBack: () -> Unit, openLink: (String) -> Unit) {
    SettingsScaffold(R.string.about_licenses, onBack) { modifier ->
        SettingsColumn(modifier) {
            Text(stringResource(R.string.license_scope))
            licenses.forEach { item ->
                SettingsLink(stringResource(item.label)) { openLink(item.url) }
            }
        }
    }
}
