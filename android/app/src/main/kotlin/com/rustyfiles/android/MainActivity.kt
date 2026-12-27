package com.rustyfiles.android

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val browser: Browser by viewModels()
    private var access by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            Theme {
                Surface(Modifier.fillMaxSize()) {
                    if (access) {
                        AskForNotifications()
                        BrowserScreen(browser) { finish() }
                        browser.viewing?.let { Viewer(browser, it) }
                    } else {
                        AccessScreen {
                            access = Storage.hasAccess(this)
                            if (access) FerryHost.shown()
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        FerryHost.hidden()
    }

    /** The user comes back from the settings, or from another app that changed files. */
    override fun onResume() {
        super.onResume()
        access = Storage.hasAccess(this)
        if (access) {
            browser.resume()
            FerryHost.shown()
        }
    }
}

/** The notification of a long job needs the user's word from Android 13 on: asked when there is the first one to show. */
@Composable
private fun AskForNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val running by Jobs.running.collectAsStateWithLifecycle()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val long = running.any { it.progress.totalBytes > 100_000_000uL }
    LaunchedEffect(long) { if (long) ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
}

@Composable
private fun AccessScreen(onAnswer: () -> Unit) {
    val context = LocalContext.current
    val old = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onAnswer() }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.access_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.access_text), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button({ if (Build.VERSION.SDK_INT >= 30) Storage.askForAccess(context) else old.launch(Storage.oldPermissions) }) {
            Text(stringResource(R.string.access_button))
        }
    }
}

@Composable
private fun Theme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val ember = Color(0xFFD9480F)
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(primary = Color(0xFFFF8A3D), primaryContainer = Color(0xFF6B2A08), onPrimaryContainer = Color(0xFFFFDBCC))
        else -> lightColorScheme(primary = ember, primaryContainer = Color(0xFFFFDBCC), onPrimaryContainer = Color(0xFF3A0F00))
    }
    MaterialTheme(colors, content = content)
}
