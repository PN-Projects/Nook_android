package nook.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.secure.SecureWindow
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.NookTheme

/**
 * Single activity. The secure window policy is applied before any content is set, so no frame of the app can be
 * captured or shown in recents (FR-SEC-2).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        SecureWindow.apply(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            NookTheme {
                FoundationScreen()
            }
        }
    }
}

/** M0 placeholder: the themed, empty room. Replaced by the lock screen and Room in later milestones. */
@Composable
private fun FoundationScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .padding(horizontal = Nook.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        UsMotif(closeness = 1f, contentDescription = stringResource(R.string.m0_us_description))
        Spacer(Modifier.height(Nook.spacing.xl))
        Text(
            text = stringResource(R.string.m0_room_title),
            style = Nook.type.display,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        Text(
            text = stringResource(R.string.m0_room_body),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}
