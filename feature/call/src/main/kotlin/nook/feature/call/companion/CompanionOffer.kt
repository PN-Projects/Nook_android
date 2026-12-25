package nook.feature.call.companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.theme.Nook
import nook.feature.call.R
import javax.inject.Inject

/** Whether to offer the Companion Link in the conversation (ADR-083): off, and the person has not said "Not now". */
@HiltViewModel
class CompanionOfferViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: CompanionSettings,
) : ViewModel() {
    val shown: StateFlow<Boolean> = combine(settings.enabled, settings.offerDismissed) { on, dismissed ->
        !on && !dismissed
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), false)

    fun turnOn() = CompanionLink.setEnabled(context, settings, true)

    fun notNow() = settings.dismissOffer()

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/**
 * The one-time offer under the conversation's header (ADR-083): rings and message alerts need the Companion Link, which
 * is off by default because it keeps a receiving key on a locked phone. It says what it costs before the person
 * chooses, as Settings does, and "Not now" hides it for good (Settings keeps the switch).
 *
 * A compact banner (ADR-085): the cost in one line, the full explanation behind "Details", and out of the way while
 * the keyboard is open, so the conversation always keeps room for its messages.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CompanionOffer(modifier: Modifier = Modifier, viewModel: CompanionOfferViewModel = hiltViewModel()) {
    val shown by viewModel.shown.collectAsStateWithLifecycle()
    if (!shown || WindowInsets.isImeVisible) return
    var details by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    // Without notifications nothing could ring or alert: the link stays off and the card says why (review M4).
    var refused by rememberSaveable { mutableStateOf(false) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.turnOn() else refused = true
    }
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
    ) {
        Text(
            text = stringResource(R.string.companion_offer_title),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(if (details) R.string.companion_offer_body else R.string.companion_offer_summary),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
        )
        if (refused) {
            Spacer(Modifier.height(Nook.spacing.xs))
            Text(
                text = stringResource(R.string.companion_offer_refused),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
            )
        }
        Spacer(Modifier.height(Nook.spacing.xs))
        // Sized to their labels and wrapping: three wide buttons in one row would squeeze below 48 dp.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            NookCompactButton(
                text = stringResource(R.string.companion_offer_on),
                onClick = {
                    when {
                        needsPermission(context) -> askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        // Notifications turned off in system settings, on any Android version (review L4).
                        !NotificationManagerCompat.from(context).areNotificationsEnabled() -> refused = true
                        else -> viewModel.turnOn()
                    }
                },
            )
            NookCompactButton(text = stringResource(R.string.companion_offer_not_now), onClick = viewModel::notNow)
            if (!details) {
                NookCompactButton(text = stringResource(R.string.companion_offer_details), onClick = { details = true })
            }
        }
    }
}

private fun needsPermission(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
    PackageManager.PERMISSION_GRANTED
