package nook.app.a11y

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.app.a11y.A11yChecks.assertControlsLabelledAndLarge
import nook.app.a11y.A11yChecks.assertNoClippedText
import nook.app.a11y.A11yChecks.setNookContent
import nook.core.common.error.ErrorCode
import nook.feature.onboarding.OnboardingRoute
import nook.feature.room.RoomScreen
import nook.feature.settings.PartnerSummary
import nook.feature.settings.PrivacySettings
import nook.feature.settings.SettingsScreen
import nook.feature.settings.UpdateSettings
import nook.feature.settings.UpdateStatus
import nook.feature.vault.VaultActions
import nook.feature.vault.VaultContent
import nook.feature.vault.VaultFilter
import nook.feature.vault.VaultGrid
import nook.feature.vault.VaultProblemActions
import nook.feature.vault.VaultSelectionActions
import nook.feature.vault.VaultUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ADR-122: four of the five most-used screens (Our space, Settings, the vault, onboarding; the conversation is tested
 * in feature:chat) render in the Nook theme, every control has a TalkBack name and a 48 dp target, and at 200 percent
 * text nothing that may wrap is cut off. Rendered from their stateless entry points, with no view model, network or
 * storage.
 */
@RunWith(AndroidJUnit4::class)
class ScreenAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun ourSpaceRendersWithLabelledLargeControls() {
        compose.setNookContent { OurSpace() }
        compose.onNodeWithText("Our space").assertExists()
        compose.assertControlsLabelledAndLarge(expectAtLeast = 4)
    }

    @Test
    fun ourSpaceAtTwiceTheTextSizeClipsNothing() {
        compose.setNookContent(fontScale = 2f) { OurSpace() }
        compose.assertNoClippedText()
    }

    @Test
    fun settingsRendersWithLabelledLargeControls() {
        compose.setNookContent { Settings() }
        compose.onNodeWithText("Settings").assertExists()
        compose.assertControlsLabelledAndLarge(expectAtLeast = 3)
    }

    @Test
    fun settingsAtTwiceTheTextSizeClipsNothing() {
        compose.setNookContent(fontScale = 2f) { Settings() }
        compose.assertNoClippedText()
    }

    @Test
    fun vaultEmptyLoadingAndErrorStatesRenderWithLabelledLargeControls() {
        val variants = listOf(
            VaultGrid(loading = false) to null,
            VaultGrid(loading = true) to null,
            VaultGrid(loading = false) to ErrorCode.STORAGE_IO,
        )
        var shown by mutableIntStateOf(0)
        compose.setNookContent { variants[shown].let { (grid, problem) -> Vault(grid, problem) } }
        variants.indices.forEach { index ->
            shown = index
            compose.waitForIdle()
            compose.assertControlsLabelledAndLarge(expectAtLeast = 3)
        }
        // The error state offers the way out.
        compose.onNodeWithText("Try again").assertExists()
    }

    @Test
    fun vaultAtTwiceTheTextSizeClipsNothing() {
        compose.setNookContent(fontScale = 2f) { Vault(VaultGrid(loading = false), null) }
        compose.assertNoClippedText()
    }

    @Test
    fun onboardingRendersWithLabelledLargeControls() {
        compose.setNookContent { OnboardingRoute(createIdentity = { true }, onDone = {}) }
        compose.assertControlsLabelledAndLarge(expectAtLeast = 1)
    }

    @Test
    fun onboardingAtTwiceTheTextSizeClipsNothing() {
        compose.setNookContent(fontScale = 2f) { OnboardingRoute(createIdentity = { true }, onDone = {}) }
        compose.assertNoClippedText()
    }

    @Composable
    private fun OurSpace() {
        RoomScreen(
            verified = true,
            onOpenSettings = {},
            onBack = {},
            onOpenVault = {},
            onWatch = {},
            onSealed = {},
            onLists = {},
            onPlans = {},
            onPlay = {},
            onDoodle = {},
        )
    }

    @Composable
    private fun Settings() {
        SettingsScreen(
            partner = PartnerSummary.Verified,
            connection = {},
            revokePartner = { true },
            updates = UpdateSettings(
                currentVersion = "0.0.0",
                enabled = true,
                autoCheck = false,
                status = UpdateStatus.None,
                onAutoCheckChange = {},
                onCheckNow = {},
            ),
            privacy = PrivacySettings(screenCaptureAllowed = false, onScreenCaptureAllowedChange = {}),
            onBack = {},
            archive = {},
        )
    }

    @Composable
    private fun Vault(grid: VaultGrid, problem: ErrorCode?) {
        VaultContent(
            state = VaultUiState(VaultFilter(), grid, emptySet(), problem, exportAllowed = false),
            actions = VaultActions(
                onBack = {},
                onFilter = {},
                onOpen = {},
                onMore = {},
                onExportAllowed = {},
                selection = VaultSelectionActions(onSelect = {}, onClear = {}, onDelete = {}),
                problem = VaultProblemActions(onRetry = {}, onDismiss = {}),
            ),
        )
    }
}
