package nook.app.root

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import nook.app.pip.BeneathCallAndFilm
import nook.app.update.UpdateCardHost
import nook.app.update.UpdateViewModel
import nook.core.common.result.Outcome
import nook.core.designsystem.component.CaptureNoticeBanner
import nook.core.designsystem.component.CoverAndLock
import nook.core.designsystem.component.CoverAndLockTab
import nook.core.designsystem.component.LocalCoverAndLock
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.theme.Nook
import nook.core.history.RestoreDelay
import nook.core.history.RestoreDelayChange
import nook.core.history.RestoreEngine
import nook.core.history.RestoreStatus
import nook.core.media.LockFreshness
import nook.core.media.reauthenticate
import nook.core.protocol.history.RestoreScope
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
import nook.feature.call.PartnerVideoBubble
import nook.feature.call.RoomCallPanel
import nook.feature.call.companion.CompanionOffer
import nook.feature.call.mode.CallModeOption
import nook.feature.call.presence
import nook.feature.call.rememberCallPermissions
import nook.feature.chat.ChatChrome
import nook.feature.chat.ChatMenuEntry
import nook.feature.chat.ChatScreen
import nook.feature.chat.ChatStickers
import nook.feature.chat.ChatViewModel
import nook.feature.intimacy.ui.JustUsCallBar
import nook.feature.intimacy.ui.JustUsScreen
import nook.feature.intimacy.ui.JustUsSettingsSection
import nook.feature.intimacy.ui.JustUsTile
import nook.feature.location.LocationBanner
import nook.feature.location.LocationIcons
import nook.feature.location.LocationScreen
import nook.feature.location.LocationStatusCard
import nook.feature.lock.AppLockController
import nook.feature.lock.PanicLock
import nook.feature.lock.PanicSettings
import nook.feature.lock.PanicSettingsSection
import nook.feature.lock.PanicTrigger
import nook.feature.onboarding.OnboardingRoute
import nook.feature.pairing.PairingCoordinator
import nook.feature.pairing.PairingPhase
import nook.feature.pairing.ui.PairingRoute
import nook.feature.planner.countdown.CountdownScreen
import nook.feature.planner.countdown.NextCountdownCard
import nook.feature.planner.dates.DateAction
import nook.feature.planner.doodle.DoodleScreen
import nook.feature.planner.lists.ListsScreen
import nook.feature.planner.plans.PlansScreen
import nook.feature.play.daily.DailyQuestionCard
import nook.feature.play.games.PlayScreen
import nook.feature.qualitylab.QualityLabPanel
import nook.feature.restore.ArchiveScreen
import nook.feature.restore.RestoreBanner
import nook.feature.room.RoomScreen
import nook.feature.sealed.SealedScreen
import nook.feature.settings.AboutSection
import nook.feature.settings.PartnerSummary
import nook.feature.settings.PrivacySettings
import nook.feature.settings.RestoreDelaySetting
import nook.feature.settings.SettingsScreen
import nook.feature.settings.UpdateSettings
import nook.feature.settings.UpdateStatus
import nook.feature.stickers.SaveToPackHost
import nook.feature.stickers.StickerMakeHost
import nook.feature.stickers.StickerTrayHost
import nook.feature.together.TogetherPanel
import nook.feature.together.skies.SkiesViewModel
import nook.feature.together.skies.TwoSkiesCard
import nook.feature.vault.MakeSticker
import nook.feature.vault.VaultScreen
import nook.feature.watch.TogetherIcons
import nook.feature.watch.WatchBanner
import nook.feature.watch.WatchScreen
import nook.feature.watch.WatchSettingsSection
import nook.feature.watch.WatchViewModel
import nook.feature.watch.fullScreen
import nook.feature.watch.listen.ListenBar
import nook.feature.watch.listen.rememberListenStarter
import nook.feature.watch.look.LookBanner
import nook.feature.watch.look.LookViewModel
import nook.feature.watch.look.rememberLookStarter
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
    private val panicLock: PanicLock,
    /** Settings' "Shake to lock" switch (ADR-098). */
    val panicSettings: PanicSettings,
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

    /** ADR-103: what this phone gives a restore, while nothing went yet. */
    fun chooseRestoreScope(scope: RestoreScope) = restoreEngine.chooseScope(scope)

    /** ADR-103: the security delay before this phone gives a restore, in hours from the Settings choices. */
    val restoreDelay: StateFlow<RestoreDelay> = restoreEngine.delay

    /** ADR-103 amendment: a shorter delay waits for the current one to pass first. */
    val restoreDelayChange: StateFlow<RestoreDelayChange?> = restoreEngine.delayChange

    fun chooseRestoreDelay(hours: Int) {
        RestoreDelay.entries.firstOrNull { it.hours == hours }?.let(restoreEngine::chooseDelay)
    }

    /** The vault asks the lock whether the person authenticated recently (UX_SPEC.md 3.7). */
    val lockFreshness = LockFreshness(isFresh = lock::authenticatedWithin, onAuthenticated = lock::noteAuthenticated)

    /** FR-MEDIA-16: locks at once; the lock gate then stops composing every private screen. */
    fun lockNow() {
        viewModelScope.launch { lock.lockNow() }
    }

    /** FR-SEC-6 (ADR-098): pressing and holding the Lock tab covers, locks and leaves at once. */
    fun panic() {
        panicLock.trigger(PanicTrigger.LongPress)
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
    val panicLabel = stringResource(R.string.cover_and_lock_panic)
    val cover = remember(idle, armed, panicLabel, call, viewModel) {
        CoverAndLock(
            idle,
            armed,
            action = {
                call.cover()
                viewModel.lockNow()
            },
            panicLabel = panicLabel,
            panic = viewModel::panic,
        )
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
    val pictureInPicture = LocalPictureInPicture.current
    Box(Modifier.fillMaxSize()) {
        // Under a call the screens stay composed (their state survives the call) but are hidden from accessibility
        // services, so TalkBack never reads or offers the room behind the call. In picture in picture they are never
        // drawn, and a blank covers them once neither the call nor the film does (ADR-097 item 3).
        BeneathCallAndFilm(pictureInPicture, covered = inCall || watching) {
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
            // ADR-113: during a video call the partner's camera floats over the film as a bubble (the call's own
            // renderer; never covered, private or in picture in picture, which the watch screen's rules check).
            WatchScreen(
                watch,
                callVideo = rememberWatchCallVideo(call, inCall),
                partnerVideo = { modifier -> PartnerVideoBubble(call, modifier) },
            ) {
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
            // ADR-121: over an Intimacy call, the consent bar (Pause, Stop, lights low, End and lock) on both phones.
            // It shows only while Just us is open with a call activity; never in picture in picture (refused anyway).
            if (!pictureInPicture) JustUsCallBar(Modifier.align(Alignment.TopCenter).padding(top = 56.dp))
        }
        // ADR-101: a screenshot or recording Android reports is told here, over every unlocked screen and a call.
        // Not in picture in picture, which shows the picture alone (ADR-097).
        val partner by viewModel.partner.collectAsStateWithLifecycle()
        if (!pictureInPicture) {
            CaptureNoticeBanner(
                partnerTold = (partner as? PartnerStatus.Paired)?.verified == true,
                modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding(),
            )
        }
        // FR-MEDIA-16: above everything, a running call included. Not in picture in picture, which shows the picture
        // alone and is refused while covered (ADR-097).
        if (!pictureInPicture) CoverAndLockTab(cover)
    }
}

/**
 * The pages opened over home (the conversation, or Our space). [verified] pages need a verified partner and close when
 * the pairing is no longer verified.
 */
private enum class Page(val verified: Boolean = false) {
    Settings,
    Archive,
    Vault,
    Countdowns(true),
    Sealed(true),
    Lists(true),
    Play(true),

    /** ADR-106: live location rides the session's location channel with a verified partner only. */
    Location(true),
    Plans(true),

    /** Intimacy Mode, "Just us" (ADR-109): its own lock, pages and secure window inside the page. */
    JustUs(true),
    Doodle(true),
}

/**
 * The open pages, newest last. Bounded by the number of pages: opening a page already open returns to it, dropping
 * what was opened after it, so the stack never holds a page twice. O(pages) per change.
 */
private class Pages(initial: List<Page>) {
    var stack by mutableStateOf(initial)
        private set

    val top: Page? get() = stack.lastOrNull()

    fun open(page: Page) {
        val at = stack.indexOf(page)
        stack = if (at >= 0) stack.subList(0, at + 1).toList() else stack + page
    }

    fun close() {
        stack = stack.dropLast(1)
    }

    fun keep(predicate: (Page) -> Boolean) {
        stack = stack.filter(predicate)
    }

    companion object {
        val Saver = listSaver<Pages, Int>(
            save = { pages -> pages.stack.map { it.ordinal } },
            restore = { saved -> Pages(saved.mapNotNull { Page.entries.getOrNull(it) }.distinct()) },
        )
    }
}

@Composable
private fun Screens(viewModel: AppRootViewModel, updates: UpdateViewModel, call: CallViewModel) {
    val hasIdentity by viewModel.hasIdentity.collectAsStateWithLifecycle()
    val partner by viewModel.partner.collectAsStateWithLifecycle()
    val pairing by viewModel.pairing.collectAsStateWithLifecycle()
    val pairingActive = pairing !is PairingPhase.Idle && pairing !is PairingPhase.Locked
    when {
        // The flag stays false through the last onboarding step: onboardingDone re-reads it.
        hasIdentity == false -> OnboardingRoute(
            createIdentity = viewModel::createIdentity,
            onDone = viewModel::onboardingDone,
        )
        hasIdentity == null -> Blank()
        pairingActive -> PairingRoute()
        partner is PartnerStatus.Paired ->
            PairedScreens(viewModel, updates, call, verified = (partner as PartnerStatus.Paired).verified)
        partner is PartnerStatus.None -> PairingRoute()
        else -> Blank()
    }
}

/**
 * Everything once paired: home (ADR-074: the conversation once verified, Our space until then or when asked for)
 * and the pages opened over it. Leaving the pairing composes this away, so nothing stays open for the next one.
 */
@Composable
private fun PairedScreens(
    viewModel: AppRootViewModel,
    updates: UpdateViewModel,
    call: CallViewModel,
    verified: Boolean,
) {
    val pages = rememberSaveable(saver = Pages.Saver) { Pages(emptyList()) }
    var space by rememberSaveable { mutableStateOf(false) }
    val watch: WatchViewModel = hiltViewModel()
    LaunchedEffect(verified) { if (!verified) pages.keep { !it.verified } }
    // Registered before the pages, so a page's own back handling (the archive, a page's inner step) comes first.
    // ADR-122: on Android 14 and later the page previews going back while the gesture is held.
    NookPredictiveBackPage(enabled = pages.top != null, onBack = pages::close) {
        when (pages.top) {
            Page.Archive -> ArchiveScreen(hiltViewModel(), onBack = pages::close)
            Page.Countdowns -> CountdownScreen(hiltViewModel(), onBack = pages::close)
            Page.Sealed -> SealedScreen(hiltViewModel(), onBack = pages::close)
            Page.Lists -> ListsScreen(hiltViewModel(), onBack = pages::close)
            Page.Play -> PlayScreen(hiltViewModel(), onBack = pages::close)
            Page.Location -> LocationScreen(hiltViewModel(), onBack = pages::close)
            // ADR-110: a due date starts the matching call mode or Watch together, and the planner closes behind it.
            Page.Plans -> PlansScreen(
                hiltViewModel(),
                hiltViewModel(),
                onBack = pages::close,
                onAction = rememberDateStarter(call, watch, onStarted = pages::close),
            )
            Page.JustUs -> JustUsScreen(onBack = pages::close)
            Page.Doodle -> DoodleScreen(hiltViewModel(), onBack = pages::close)
            Page.Vault ->
                VaultScreen(hiltViewModel(), viewModel.lockFreshness, onBack = pages::close, makeSticker = vaultSticker)
            Page.Settings -> {
                val context = LocalContext.current
                val reauthTitle = stringResource(R.string.restore_reauth_title)
                val delay by viewModel.restoreDelay.collectAsStateWithLifecycle()
                val delayChange by viewModel.restoreDelayChange.collectAsStateWithLifecycle()
                SettingsScreen(
                    partner = if (verified) PartnerSummary.Verified else PartnerSummary.Unverified,
                    connection = { ConnectionSection(hiltViewModel()) },
                    revokePartner = viewModel::revokePartner,
                    updates = updateSettings(updates),
                    privacy = privacySettings(hiltViewModel(), hiltViewModel()),
                    onBack = pages::close,
                    helpRestore = { viewModel.helpRestore(context, reauthTitle) },
                    archive = { pages.open(Page.Archive) },
                    quickLock = {
                        PanicSettingsSection(viewModel.panicSettings)
                        // ADR-109: Settings, Privacy, "Just us" (Intimacy Mode), off by default.
                        JustUsSettingsSection()
                    },
                    watch = { WatchSettingsSection(hiltViewModel()) },
                    about = { AboutSection(hiltViewModel()) },
                    restoreDelay = RestoreDelaySetting(
                        delay.hours,
                        viewModel::chooseRestoreDelay,
                        delayChange?.to?.hours,
                        delayChange?.at,
                    ),
                )
            }
            null -> if (verified && !space) {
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
                        onVault = { pages.open(Page.Vault) },
                        onSealed = { pages.open(Page.Sealed) },
                        onLocation = { pages.open(Page.Location) },
                    ) {
                        pages.open(Page.Settings)
                    },
                )
            } else {
                OurSpace(viewModel, call, watch, pages, verified, onBack = { space = false })
            }
        }
    }
}

/** Our space (ADR-074): home until the partner is verified, then a page over the conversation. */
@Composable
private fun OurSpace(
    viewModel: AppRootViewModel,
    call: CallViewModel,
    watch: WatchViewModel,
    pages: Pages,
    verified: Boolean,
    onBack: () -> Unit,
) {
    if (verified) BackHandler(onBack = onBack)
    val startWatch = rememberWatchStarter(watch)
    RoomScreen(
        verified = verified,
        onOpenSettings = { pages.open(Page.Settings) },
        onBack = if (verified) onBack else null,
        onOpenVault = { pages.open(Page.Vault) },
        onWatch = if (verified) startWatch else null,
        onSealed = if (verified) ({ pages.open(Page.Sealed) }) else null,
        onLists = if (verified) ({ pages.open(Page.Lists) }) else null,
        // ADR-110: dates and Our story ride the shared engine (chat ratchet), so only with a verified partner.
        onPlans = if (verified) ({ pages.open(Page.Plans) }) else null,
        // ADR-099: games ride the shared engine (chat ratchet), so only with a verified partner.
        onPlay = if (verified) ({ pages.open(Page.Play) }) else null,
        // ADR-115: doodle boards ride the shared engine (chat ratchet), so only with a verified partner.
        onDoodle = if (verified) ({ pages.open(Page.Doodle) }) else null,
        // ADR-096: the call modes' Movie night opens Watch together.
        callPanel = { RoomCallPanel(call, enabled = verified, onMovieNight = startWatch.takeIf { verified }) },
        // Pulses and "Can you talk?" ride the chat ratchet, which runs only with a verified partner. A partner's
        // "call me when you're free" calls through the same entry as the header's voice button (ADR-093).
        together = {
            if (verified) {
                TogetherPanel(hiltViewModel(), onCall = rememberVoiceCall(call))
                // ADR-106: what is shared in each direction, and the way to the Location page.
                Spacer(Modifier.height(Nook.spacing.md))
                LocationStatusCard(hiltViewModel(), onOpen = { pages.open(Page.Location) })
            }
        },
        banners = {
            Restoring(viewModel)
            // ADR-106: while any share runs, in either direction, with this phone's one-tap Stop.
            if (verified) LocationBanner(hiltViewModel(), onOpen = { pages.open(Page.Location) })
        },
        countdown = if (verified) {
            { NextCountdownCard(hiltViewModel(), onOpen = { pages.open(Page.Countdowns) }) }
        } else {
            null
        },
        // ADR-092: the partner's sky arrives over the shared engine, which runs with a verified partner.
        skies = if (verified) {
            { TwoSkiesCard(hiltViewModel()) }
        } else {
            null
        },
        // ADR-095: the daily question rides the chat ratchet too, so only with a verified partner.
        dailyQuestion = if (verified) ({ DailyQuestionCard(hiltViewModel()) }) else null,
        // ADR-109: the small "Just us" tile; mutual content rides the shared engine, so only once verified.
        justUs = if (verified) {
            { JustUsTile(onOpen = { pages.open(Page.JustUs) }, onOpenSettings = { pages.open(Page.Settings) }) }
        } else {
            null
        },
    )
}

/**
 * Starting a due date (ADR-110 item 8): a Sleep or Private call through the call modes (ADR-096), Watch together, or a
 * voice call, each with the permissions it needs. [onStarted] runs once the action is under way.
 */
@Composable
private fun rememberDateStarter(
    call: CallViewModel,
    watch: WatchViewModel,
    onStarted: () -> Unit,
): (DateAction) -> Unit {
    val startWatch = rememberWatchStarter(watch)
    var mode by rememberSaveable { mutableStateOf(CallModeOption.Voice) }
    val start = rememberCallPermissions(
        onReady = { camera ->
            call.startMode(mode, camera)
            onStarted()
        },
        // Refused: nothing starts and the planner stays open.
        onDenied = {},
    )
    return { action ->
        when (action) {
            DateAction.WatchTogether -> {
                onStarted()
                startWatch()
            }
            DateAction.SleepCall -> {
                mode = CallModeOption.Sleep
                start()
            }
            DateAction.PrivateCall -> {
                mode = CallModeOption.PrivateVideo
                start()
            }
            DateAction.Call -> {
                mode = CallModeOption.Voice
                start()
            }
        }
    }
}

/** A voice call with the permissions a call needs, as the conversation header's voice button starts one. */
@Composable
private fun rememberVoiceCall(call: CallViewModel): () -> Unit = rememberCallPermissions(
    onReady = { camera -> call.startCall(video = false, cameraGranted = camera) },
    // Refused: nothing starts; the call request card stays, and the header's buttons explain the microphone.
    onDenied = {},
)

/** The restore banner (ADR-072, ADR-073): progress, the media offer, and the helping phone's Stop. */
@Composable
private fun Restoring(viewModel: AppRootViewModel) {
    val restoring by viewModel.restore.collectAsStateWithLifecycle()
    RestoreBanner(
        restoring,
        onCancel = viewModel::cancelRestore,
        onRestoreMedia = viewModel::restoreMedia,
        onStopServing = viewModel::stopServing,
        onChooseScope = viewModel::chooseRestoreScope,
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
    onSealed: () -> Unit,
    onLocation: () -> Unit,
    onSettings: () -> Unit,
): ChatChrome {
    var microphoneDenied by rememberSaveable { mutableStateOf(false) }
    val startWatch = rememberWatchStarter(watch)
    val watchTogether = stringResource(nook.feature.watch.R.string.watch_entry)
    // ADR-118: listen together and look at photos together, from the same overflow as Watch together.
    val look: LookViewModel = hiltViewModel()
    val startListen = rememberListenStarter(watch)
    val startLook = rememberLookStarter(look)
    val listenTogether = stringResource(nook.feature.watch.R.string.listen_entry)
    val lookTogether = stringResource(nook.feature.watch.R.string.look_entry)
    val space = stringResource(R.string.home_our_space)
    val vault = stringResource(R.string.home_vault)
    val settings = stringResource(R.string.home_settings)
    val sealed = stringResource(R.string.chat_attach_sealed)
    val location = stringResource(nook.feature.location.R.string.location_title)
    return ChatChrome(
        calls = {
            CallHeaderButtons(
                call,
                enabled = true,
                onMicrophoneDenied = { microphoneDenied = true },
                onStarted = { microphoneDenied = false },
                onMovieNight = startWatch,
            )
        },
        banners = {
            CallStrip(call, microphoneDenied)
            WatchBanner(watch)
            ListenBar(watch)
            LookBanner(look)
            // ADR-106: while any share runs, in either direction, with this phone's one-tap Stop.
            LocationBanner(hiltViewModel(), onOpen = onLocation)
            Restoring(viewModel)
            // One offer at a time (ADR-085): the Companion Link offer waits while a restore banner shows.
            val restoring by viewModel.restore.collectAsStateWithLifecycle()
            if (restoring == RestoreStatus.None) CompanionOffer()
        },
        menu = listOf(
            ChatMenuEntry(watchTogether, NookIcons.Watch, startWatch),
            ChatMenuEntry(listenTogether, TogetherIcons.Music, startListen),
            ChatMenuEntry(lookTogether, TogetherIcons.Photos, startLook),
            ChatMenuEntry(space, NookIcons.Heart, onSpace),
            ChatMenuEntry(location, LocationIcons.Pin, onLocation),
            ChatMenuEntry(vault, NookIcons.Vault, onVault),
            ChatMenuEntry(settings, NookIcons.Settings, onSettings),
        ),
        // ADR-100: a sealed letter from the attach sheet opens the sealed letters page (ADR-089).
        attach = listOf(ChatMenuEntry(sealed, NookIcons.Envelope, onSealed)),
    )
}

/**
 * The Settings "Privacy" section: this phone's screenshot choice (ADR-059), message notifications (FR-CHAT-9) and
 * what is shared with the partner (COUPLE_FEATURES.md section 4), with "Pause all sharing" (ADR-092).
 */
@Composable
private fun privacySettings(chat: ChatViewModel, skies: SkiesViewModel): PrivacySettings {
    val context = LocalContext.current
    val allowed by ScreenCapture.allowed.collectAsState()
    val hidden by chat.notificationsHidden.collectAsStateWithLifecycle()
    // The kept choices, not the effective values: under "Pause all sharing" each row shows what turning the pause
    // off would share again (ADR-092 item 4).
    val typingAndRead by chat.typingAndReadChoice.collectAsStateWithLifecycle()
    val presence by chat.presenceChoice.collectAsStateWithLifecycle()
    val writeAlerts by chat.writeAlertsChoice.collectAsStateWithLifecycle()
    val earlyTexts by chat.earlyTextsChoice.collectAsStateWithLifecycle()
    val localTime by skies.localTimeChoice.collectAsStateWithLifecycle()
    val sleepHours by skies.sleepChoice.collectAsStateWithLifecycle()
    val paused by skies.paused.collectAsStateWithLifecycle()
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
        localTimeShared = localTime,
        onLocalTimeSharedChange = skies::setLocalTimeShared,
        sleepHoursShared = sleepHours,
        onSleepHoursSharedChange = skies::setSleepShared,
        sharingPaused = paused,
        onSharingPausedChange = skies::setPaused,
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
