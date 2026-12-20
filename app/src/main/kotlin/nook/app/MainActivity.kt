package nook.app

import android.os.Bundle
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
import androidx.fragment.app.FragmentActivity
import dagger.hilt.android.AndroidEntryPoint
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.secure.SecureWindow
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.NookTheme
import nook.feature.lock.AppLockController
import nook.feature.lock.BiometricAuthenticator
import nook.feature.lock.LockGate
import javax.inject.Inject

/**
 * Single activity. The secure window policy is applied before any content is set, so no frame of the app can be
 * captured or shown in recents (FR-SEC-2).
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject
    lateinit var lockController: AppLockController

    override fun onCreate(savedInstanceState: Bundle?) {
        SecureWindow.apply(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Created in onCreate, as androidx.biometric requires, so prompt results survive configuration changes.
        val authenticator = BiometricAuthenticator(this, lockController::authenticationFinished)
        setContent {
            NookTheme {
                LockGate(lockController, authenticator) {
                    FoundationScreen()
                }
            }
        }
    }
}

/** Placeholder content behind the lock until the Room screen lands (M3/M4). */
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
