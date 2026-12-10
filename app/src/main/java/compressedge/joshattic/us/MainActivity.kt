package compressedge.joshattic.us

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import compressedge.joshattic.us.ui.CompressorApp
import compressedge.joshattic.us.ui.theme.CompressorTheme
import compressedge.joshattic.us.viewmodel.CompressorViewModel

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<CompressorViewModel>()

    private fun stringUris(intent: Intent): List<Uri> {
        val raw = intent.getStringArrayListExtra(Intent.EXTRA_STREAM)
            ?: intent.getStringArrayExtra(Intent.EXTRA_STREAM)?.toList()
        return raw.orEmpty()
            .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
            .filter { it.toString().isNotBlank() }
    }

    /**
     * CLI auto-start is allowed for adb shell (uid 2000) / root (uid 0). Some
     * ROMs report getLaunchedFromUid() as -1 inside onCreate, so a global flag
     * writable only by shell (WRITE_SECURE_SETTINGS) is accepted too:
     *   adb shell settings put global compressedge_cli 1
     */
    private fun isCliAllowed(): Boolean {
        val uid = launchedFromUid
        if (uid == 0 || uid == 2000) return true
        return runCatching {
            Settings.Global.getInt(contentResolver, "compressedge_cli", 0) == 1
        }.getOrDefault(false)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val wantsAutoStart = intent.getBooleanExtra("debug_start", false) ||
            intent.getBooleanExtra("cli_start", false)
        val autoStart = wantsAutoStart && isCliAllowed()
        android.util.Log.i(
            "CEFlow",
            "share action=${intent.action} debug_start=${intent.getBooleanExtra("debug_start", false)} " +
                "cli_start=${intent.getBooleanExtra("cli_start", false)} uid=$launchedFromUid autoStart=$autoStart",
        )

        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("video/") == true) {
            val uri = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                }
            }.getOrNull()
            if (uri != null) {
                viewModel.updateSelectedUris(this, listOf(uri), autoStart = autoStart)
            } else {
                // adb testing convenience: `am --esa android.intent.extra.STREAM <uris>`
                stringUris(intent).takeIf { it.isNotEmpty() }
                    ?.let { viewModel.updateSelectedUris(this, it, autoStart = autoStart) }
            }
        } else if (intent.action == Intent.ACTION_SEND_MULTIPLE && intent.type?.startsWith("video/") == true) {
            val uris = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }
            }.getOrNull()

            if (!uris.isNullOrEmpty()) {
                viewModel.updateSelectedUris(this, uris.filterNotNull(), autoStart = autoStart)
            } else {
                stringUris(intent).takeIf { it.isNotEmpty() }
                    ?.let { viewModel.updateSelectedUris(this, it, autoStart = autoStart) }
            }
        }
    }

    @SuppressLint("SourceLockedOrientationActivity")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        val isTablet = resources.getBoolean(R.bool.is_tablet)
        if (!isTablet) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        
        enableEdgeToEdge()

        // Handle the initial share intent. Later shares arrive through onNewIntent.
        handleShareIntent(intent)

        setContent {
            CompressorTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CompressorApp(viewModel)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }
}

