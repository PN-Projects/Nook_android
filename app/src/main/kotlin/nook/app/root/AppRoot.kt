package nook.app.root

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.app.R
import nook.app.update.UpdateCardHost
import nook.app.update.UpdateViewModel
import nook.core.common.result.Outcome
import nook.core.designsystem.component.CoverAndLock
import nook.core.designsystem.component.CoverAndLockTab
import nook.core.designsystem.component.LocalCoverAndLock
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.theme.Nook
import nook.core.history.RestoreEngine
import nook.core.history.RestoreStatus
import nook.core.media.LockFreshness
import nook.core.media.reauthenticate
import nook.core.storage.StorageSession
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.sharing.SharedItem
import nook.core.update.UpdateState
import nook.feature.call.CallHeaderButtons
import nook.feature.call.CallPill
import nook.feature.call.CallPresence
import nook.feature.call.CallScreen
import nook.feature.call.CallStrip
import nook.feature.call.CallViewModel
import nook.feature.call.ConnectionSection
import nook.feature.call.RoomCallPanel
import nook.feature.call.companion.CompanionOffer
import nook.feature.call.presence
import nook.feature.chat.ChatChrome
import nook.feature.chat.ChatMenuEntry
import nook.feature.chat.ChatScreen
import nook.feature.chat.ChatStickers
import nook.feature.chat.ChatViewModel
import nook.feature.lock.AppLockController
import nook.feature.onboarding.OnboardingRoute
import nook.feature.pairing.PairingCoordinator
import nook.feature.pairing.PairingPhase
import nook.feature.pairing.ui.PairingRoute
import nook.feature.planner.countdown.CountdownScreen
import nook.feature.planner.countdown.NextCountdownCard
import nook.feature.qualitylab.QualityLabPanel
import nook.feature.restore.ArchiveScreen
import nook.feature.restore.RestoreBanner
import nook.feature.room.RoomScreen
import nook.feature.sealed.SealedScreen
import nook.feature.settings.PartnerSummary
import nook.feature.settings.PrivacySettings
import nook.feature.settings.SettingsScreen
import nook.feature.settings.UpdateSettings
import nook.feature.settings.UpdateStatus
import nook.feature.stickers.SaveToPackHost
import nook.feature.stickers.StickerMakeHost
import nook.feature.stickers.StickerTrayHost
import nook.feature.together.TogetherPanel
import nook.feature.vault.MakeSticker
import nook.feature.vault.VaultScreen
import nook.feature.watch.WatchBanner
import nook.feature.watch.WatchScreen
import nook.feature.watch.WatchViewModel
import nook.feature.watch.fullScreen
import nook.feature.watch.rememberWatchStarter
import javax.inject.Inject

/** Whether onboarding made the identity; null while storage is locked or not read yet. */
@HiltViewModel
class AppRootViewModel @Inject constructor(
    private val session: StorageSession,
    private val identities: IdentityStore,
    private val coordinator: PairingCoordinator,
    trust: PartnerTrust,
    private val lock: AppLockController,
    private val restoreEngine: RestoreEngine,
) : ViewModel() {
    private val identity = MutableStateFlow<Boolean?>(null)

    val hasIdentity: StateFlow<Boolean?> = identity.asStateFlow()
    val partner: StateFlow<PartnerStatus> = trust.status
    val pairing: StateFlow<PairingPhase> = coordinator.phase

    init {
        viewModelScope.launch {
            session.isUnlocked.collect { unlocked ->
                identity.value = if (unlocked) (identities.exists() as? Outcome.Success)?.value else null
            }
        }
    }

    /** Onboarding step 2. True once the identity exists (made now, or earlier). */
    suspend fun createIdentity(): Boolean {
        val created = identities.create()
        if (created is Outcome.Success) created.value.close()
        return (identities.exists() as? Outcome.Success)?.value == true
    }

    fun onboardingDone() {
        viewModelScope.launch { identity.value = (identities.exists() as? Outcome.Success)?.value }
    }

    suspend fun revokePartner(block: Boolean): Boolean = coordinator.revokePartner(block) is Outcome.Success

    /**
     * Settings, "Help your partner restore" (ADR-072 item 2): a fresh device credential or biometric check every time,
     * never a recent unlock, then a restore code. True once the code is out.
     */
    suspend fun helpRestore(context: Context, title: String): Boolean =
        reauthenticate(context, title) && coordinator.createRestoreInvitation() is Outcome.Success

    val restore: StateFlow<RestoreStatus> = restoreEngine.status

    fun cancelRestore() = restoreEngine.cancel()

    /** ADR-073 item 4: the person chose to fetch every restored photo and file. */
    fun restoreMedia() = restoreEngine.acceptAllMedia()

    /** ADR-073 item 6: this phone stops serving restored files to the partner's new phone. */
    fun stopServing() = restoreEngine.stopServing()

    /** The vault asks the lock whether the person authenticated recently (UX_SPEC.md 3.7). */
    val lockFreshness = LockFreshness(isFresh = lock::authenticatedWithin, onAuthenticated = lock::noteAuthenticated)

    /** FR-MEDIA-16: locks at once; the lock gate then stops composing every private screen. */
    fun lockNow() {
        viewModelScope.launch { lock.lockNow() }
    }
}

/**
 * What the unlocked app shows: onboarding until the identity exists; the pairing flow while one runs or no partner
 * exists; otherwise the room, with settings on top. Everything here sits behind the lock gate.
 */
@Composable
fun AppRoot(
    viewModel: AppRootViewModel = hiltViewModel(),
    updates: UpdateViewModel = hiltViewModel(),
    call: CallViewModel = hiltViewModel(),
) {
    val callView by call.view.collectAsStateWithLifecycle()
    val idle = stringResource(R.string.cover_and_lock_tab)
    val armed = stringResource(R.string.cover_and_lock_now)
    val cover = remember(idle, armed, call, viewModel) {
        CoverAndLock(idle, armed) {
            call.cover()
            viewModel.lockNow()
        }
    }
    // Dialogs (viewers, camera, previews) are windows of their own: they read the tab from here (security M5).
    val inCall = callView.presence() == CallPresence.InCall
    CompositionLocalProvider(LocalCoverAndLock provides cover) { RootContent(viewModel, updates, call, inCall, cover) }
}

@Composable
private fun RootContent(
    viewModel: AppRootViewModel,
    updates: UpdateViewModel,
    call: CallViewModel,
    inCall: Boolean,
    cover: CoverAndLock,
) {
    val watch: WatchViewModel = hiltViewModel()
    val watchUi by watch.ui.collectAsStateWithLifecycle()
    val watching = watchUi.fullScreen
    Box(Modifier.fillMaxSize()) {
        // Under a call the screens stay composed (their state survives the call) but are hidden from accessibility
        // services, so TalkBack never reads or offers the room behind the call.
        Box(if (inCall || watching) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
            Screens(viewModel, updates, call)
            // ADR-057: the update card sits over every unlocked screen, inside the same secure window.
            UpdateCardHost(updates)
        }
        if (watching) {
            // Watch together fills the screen (ADR-075); a running call shrinks to a pill whose Mute and End stay one
            // tap away (ADR-061). Nothing beneath takes a touch.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } },
            )
            WatchScreen(watch) {
                if (inCall) {
                    CallPill(
                        call,
                        Modifier
                            .align(Alignment.TopCenter)
                            .safeDrawingPadding()
                            .padding(top = 56.dp),
                    )
                }
            }
        } else if (inCall) {
            // ADR-061: an active call covers everything, so its controls (End above all) are always one tap away.
            // Nothing beneath a call takes a touch: a tap on the partner's video or a label must never open the
            // chat, the vault or Settings behind it. A layer with pointer input wins the hit test over its lower
            // siblings, so every touch the call screen does not use ends here.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } },
            )
            CallScreen(call, quality = { onClose -> QualityLabPanel(hiltViewModel(), onClose) })
        }
        // FR-MEDIA-16: above everything, a running call included.
        CoverAndLockTab(cover)
    }
}

@Composable
private fun Screens(viewModel: AppRootViewModel, updates: UpdateViewModel, call: CallViewModel) {
    val hasIdentity by viewModel.hasIdentity.collectAsStateWithLifecycle()
    val partner by viewModel.partner.collectAsStateWithLifecycle()
    val pairing by viewModel.pairing.collectAsStateWithLifecycle()
    var settings by rememberSaveable { mutableStateOf(false) }
    var space by rememberSaveable { mutableStateOf(false) }
    var vault by rememberSaveable { mutableStateOf(false) }
    var archive by rememberSaveable { mutableStateOf(false) }
    var countdowns by rememberSaveable { mutableStateOf(false) }
    var sealed by rememberSaveable { mutableStateOf(false) }
    val watch: WatchViewModel = hiltViewModel()
    LaunchedEffect(partner) {
        if (partner !is PartnerStatus.Paired) {
            settings = false
            space = false
            vault = false
            countdowns = false
            sealed = false
        }
    }
    val pairingActive = pairing !is PairingPhase.Idle && pairing !is PairingPhase.Locked
    when {
        // The flag stays false through the last onboarding step: onboardingDone re-reads it.
        hasIdentity == false -> OnboardingRoute(
            createIdentity = viewModel::createIdentity,
            onDone = viewModel::onboardingDone,
        )
        hasIdentity == null -> Blank()
        pairingActive -> PairingRoute()
        partner is PartnerStatus.Paired -> {
            val verified = (partner as PartnerStatus.Paired).verified
            if (archive) {
                ArchiveScreen(hiltViewModel(), onBack = { archive = false })
            } else if (countdowns && verified) {
                // ADR-088: countdowns and special dates, reached from Our space's next-countdown card.
                BackHandler { countdowns = false }
                CountdownScreen(hiltViewModel(), onBack = { countdowns = false })
            } else if (settings) {
                val context = LocalContext.current
                val reauthTitle = stringResource(R.string.restore_reauth_title)
                SettingsScreen(
                    partner = if (verified) PartnerSummary.Verified else PartnerSummary.Unverified,
                    connection = { ConnectionSection(hiltViewModel()) },
                    revokePartner = viewModel::revokePartner,
                    updates = updateSettings(updates),
                    privacy = privacySettings(hiltViewModel()),
                    onBack = { settings = false },
                    helpRestore = { viewModel.helpRestore(context, reauthTitle) },
                    archive = { archive = true },
                )
            } else if (sealed && verified) {
                // ADR-089: sealed letters, from Our space.
                BackHandler { sealed = false }
                SealedScreen(hiltViewModel(), onBack = { sealed = false })
            } else if (vault) {
                BackHandler { vault = false }
                VaultScreen(
                    hiltViewModel(),
                    viewModel.lockFreshness,
                    onBack = { vault = false },
                    makeSticker = vaultSticker,
                )
            } else if (verified && !space) {
                // ADR-074: the conversation is home. Chat runs only with a verified partner, like calls (the ratchet
                // is bound to that pairing); until then Our space is home, with verification as its first line.
                ChatScreen(
                    hiltViewModel(),
                    viewModel.lockFreshness,
                    onOpenSpace = { space = true },
                    stickers = chatStickers,
                    chrome = chatChrome(
                        viewModel,
                        call,
                        watch,
                        onSpace = { space = true },
                        onVault = { vault = true }
                    ) {
                        settings = true
                    },
                )
            } else {
                if (verified) BackHandler { space = false }
                val startWatch = rememberWatchStarter(watch)
                RoomScreen(
                    verified = verified,
                    onOpenSettings = { settings = true },
                    onBack = if (verified) ({ space = false }) else null,
                    onOpenVault = { vault = true },
                    onWatch = if (verified) startWatch else null,
                    onSealed = if (verified) ({ sealed = true }) else null,
                    callPanel = { RoomCallPanel(call, enabled = verified) },
                    // Pulses and "Can you talk?" ride the chat ratchet, which runs only with a verified partner.
                    together = { if (verified) TogetherPanel(hiltViewModel()) },
                    banners = { Restoring(viewModel) },
                    countdown = if (verified) {
                        { NextCountdownCard(hiltViewModel(), onOpen = { countdowns = true }) }
                    } else {
                        null
                    },
                )
            }
        }
        partner is PartnerStatus.None -> PairingRoute()
        else -> Blank()
    }
}

/** The restore banner (ADR-072, ADR-073): progress, the media offer, and the helping phone's Stop. */
@Composable
private fun Restoring(viewModel: AppRootViewModel) {
    val restoring by viewModel.restore.collectAsStateWithLifecycle()
    RestoreBanner(
        restoring,
        onCancel = viewModel::cancelRestore,
        onRestoreMedia = viewModel::restoreMedia,
        onStopServing = viewModel::stopServing,
    )
}

/**
 * What the conversation shows from other features (ADR-074 item 2): the voice and video call buttons, a ringing call
 * and the restore banner under the header, and the overflow's ways to Our space, the vault and Settings.
 */
@Composable
private fun chatChrome(
    viewModel: AppRootViewModel,
    call: CallViewModel,
    watch: WatchViewModel,
    onSpace: () -> Unit,
    onVault: () -> Unit,
    onSettings: () -> Unit,
): ChatChrome {
    var microphoneDenied by rememberSaveable { mutableStateOf(false) }
    val startWatch = rememberWatchStarter(watch)
    val watchTogether = stringResource(nook.feature.watch.R.string.watch_entry)
    val space = stringResource(R.string.home_our_space)
    val vault = stringResource(R.string.home_vault)
    val settings = stringResource(R.string.home_settings)
    return ChatChrome(
        calls = {
            CallHeaderButtons(
                call,
                enabled = true,
                onMicrophoneDenied = { microphoneDenied = true },
                onStarted = { microphoneDenied = false },
            )
        },
        banners = {
            CallStrip(call, microphoneDenied)
            WatchBanner(watch)
            Restoring(viewModel)
            // One offer at a time (ADR-085): the Companion Link offer waits while a restore banner shows.
            val restoring by viewModel.restore.collectAsStateWithLifecycle()
            if (restoring == RestoreStatus.None) CompanionOffer()
        },
        menu = listOf(
            ChatMenuEntry(watchTogether, NookIcons.Watch, startWatch),
            ChatMenuEntry(space, NookIcons.Heart, onSpace),
            ChatMenuEntry(vault, NookIcons.Vault, onVault),
            ChatMenuEntry(settings, NookIcons.Settings, onSettings),
        ),
    )
}

/**
 * The Settings "Privacy" section: this phone's screenshot choice (ADR-059), message notifications (FR-CHAT-9) and
 * what is shared with the partner (COUPLE_FEATURES.md section 4).
 */
@Composable
private fun privacySettings(chat: ChatViewModel): PrivacySettings {
    val context = LocalContext.current
    val allowed by ScreenCapture.allowed.collectAsState()
    val hidden by chat.notificationsHidden.collectAsStateWithLifecycle()
    val typingAndRead by chat.typingAndReadShared.collectAsStateWithLifecycle()
    val presence by chat.presenceShared.collectAsStateWithLifecycle()
    val writeAlerts by chat.writeAlertsShared.collectAsStateWithLifecycle()
    val earlyTexts by chat.earlyTextsShared.collectAsStateWithLifecycle()
    return PrivacySettings(
        screenCaptureAllowed = allowed,
        onScreenCaptureAllowedChange = { ScreenCapture.setAllowed(context, it) },
        messageNotificationsShown = !hidden,
        onMessageNotificationsShownChange = { chat.setNotificationsHidden(!it) },
        typingAndReadShared = typingAndRead,
        onTypingAndReadSharedChange = { chat.setShared(SharedItem.TypingAndRead, it) },
        presenceShared = presence,
        onPresenceSharedChange = { chat.setShared(SharedItem.Presence, it) },
        writeAlertsShared = writeAlerts,
        onWriteAlertsSharedChange = { chat.setShared(SharedItem.WriteAlerts, it) },
        earlyTextsShared = earlyTexts,
        onEarlyTextsSharedChange = { chat.setShared(SharedItem.EarlyTexts, it) },
    )
}

/** The Settings "App updates" section, as plain values: feature:settings does not depend on core:update. */
@Composable
private fun updateSettings(updates: UpdateViewModel): UpdateSettings {
    val state by updates.state.collectAsStateWithLifecycle()
    val autoCheck by updates.autoCheck.collectAsStateWithLifecycle()
    return UpdateSettings(
        currentVersion = updates.currentVersion,
        enabled = updates.enabled,
        autoCheck = autoCheck,
        status = when (state) {
            UpdateState.Checking -> UpdateStatus.Checking
            is UpdateState.UpToDate -> UpdateStatus.UpToDate
            is UpdateState.Failed -> UpdateStatus.Failed
            UpdateState.Disabled, UpdateState.Idle -> UpdateStatus.None
            else -> UpdateStatus.Available
        },
        onAutoCheckChange = updates::setAutoCheck,
        onCheckNow = updates::checkNow,
    )
}

@Composable
private fun Blank() {
    Box(Modifier.fillMaxSize().background(Nook.colors.background))
}

/**
 * The sticker slots chat shows. feature:chat never imports feature:stickers (ARCHITECTURE.md section 3), so the
 * app module joins them here.
 */
private val chatStickers = ChatStickers(
    tray = { onSend, onClose -> StickerTrayHost(onSend, onClose) },
    saveToPack = { hash, onDone -> SaveToPackHost(hash, onDone) },
    make = { source, onSend, onClose -> StickerMakeHost(source.ref, source.gif, source.sensitive, onSend, onClose) },
)

/** Make sticker from the vault viewer: no conversation there, so Save to pack only. */
private val vaultSticker: MakeSticker = { ref, gif, sensitive, onClose ->
    StickerMakeHost(ref, gif, sensitive, onSend = null, onClose = onClose)
}
