package nook.feature.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.theme.Nook

private enum class Step { Private, Identity, Lock }

/**
 * Onboarding (UX_SPEC.md 3.1): what stays private and what does not, making the identity, and how the lock works.
 * No account is created anywhere. [createIdentity] returns true once the identity exists; [onDone] leaves.
 * The step is saveable: it is not secret.
 */
@Composable
fun OnboardingRoute(createIdentity: suspend () -> Boolean, onDone: () -> Unit) {
    var step by rememberSaveable { mutableStateOf(Step.Private) }
    var busy by rememberSaveable { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Page {
        when (step) {
            Step.Private -> {
                Title(stringResource(R.string.onb_private_title))
                Body(stringResource(R.string.onb_private_body))
                Spacer(Modifier.height(Nook.spacing.lg))
                Title(stringResource(R.string.onb_limits_title), small = true)
                listOf(
                    R.string.onb_limits_ip,
                    R.string.onb_limits_partner,
                    R.string.onb_limits_screenshot,
                    R.string.onb_limits_new,
                ).forEach { Point(stringResource(it)) }
                Spacer(Modifier.height(Nook.spacing.xl))
                NookPrimaryButton(
                    text = stringResource(R.string.onb_next),
                    onClick = { step = Step.Identity },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Step.Identity -> {
                Title(stringResource(R.string.onb_identity_title))
                Body(stringResource(R.string.onb_identity_body))
                Spacer(Modifier.height(Nook.spacing.xl))
                NookPrimaryButton(
                    text = stringResource(R.string.onb_identity_action),
                    enabled = !busy,
                    onClick = {
                        busy = true
                        failed = false
                        scope.launch {
                            val created = createIdentity()
                            busy = false
                            if (created) step = Step.Lock else failed = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (failed) {
                    Spacer(Modifier.height(Nook.spacing.md))
                    Text(
                        text = stringResource(R.string.onb_identity_failed),
                        style = Nook.type.body,
                        color = Nook.colors.textPrimary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            Step.Lock -> {
                Title(stringResource(R.string.onb_lock_title))
                Body(stringResource(R.string.onb_lock_body))
                Spacer(Modifier.height(Nook.spacing.xl))
                NookPrimaryButton(
                    text = stringResource(R.string.onb_done),
                    onClick = onDone,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            Modifier.widthIn(max = PAGE_MAX_WIDTH),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content
        )
    }
}

@Composable
private fun Title(text: String, small: Boolean = false) {
    Text(
        text = text,
        style = if (small) Nook.type.title else Nook.type.headline,
        color = Nook.colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(Nook.spacing.sm))
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = Nook.type.body, color = Nook.colors.textSecondary, textAlign = TextAlign.Center)
}

@Composable
private fun Point(text: String) {
    Text(
        text = text,
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Nook.spacing.xs)
            .background(Nook.colors.surface, Nook.shapes.input)
            .padding(Nook.spacing.sm),
    )
}

private val PAGE_MAX_WIDTH = 480.dp
