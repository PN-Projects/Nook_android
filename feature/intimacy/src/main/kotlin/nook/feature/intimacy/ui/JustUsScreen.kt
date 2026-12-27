package nook.feature.intimacy.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.reauthenticate
import nook.feature.intimacy.Link
import nook.feature.intimacy.OpenView
import nook.feature.intimacy.Phase
import nook.feature.intimacy.R
import nook.feature.intimacy.SpaceState
import nook.feature.intimacy.wire.ActivityKind

/** The section's own pages (its navigation graph, ADR-109 item 9): Home at the root, one level below it. */
internal enum class JustUsPage { Home, Cards, Notes, Boundaries, Comfort, Call, OurCards, Gallery }

/**
 * Intimacy Mode, entered from Our space (ADR-109 item 9). The secure flag is held for as long as any of it is composed
 * (ADR-059: always protected, whatever the screenshot setting); leaving the page, the app going to the background, the
 * app lock, Cover and the panic lock all lock it again. Nothing here posts a notification.
 */
@Composable
fun JustUsScreen(onBack: () -> Unit, viewModel: JustUsViewModel = hiltViewModel()) {
    // First, unconditionally: the window is secure before anything of the section is drawn.
    ProtectFromCapture()
    LockWhenLeft(viewModel)
    val state by viewModel.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(JustUsPage.Home) }
    BackHandler { if (page != JustUsPage.Home) page = JustUsPage.Home else onBack() }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.justus_title),
            onBack = { if (page != JustUsPage.Home) page = JustUsPage.Home else onBack() },
            backLabel = stringResource(R.string.justus_back),
            actions = {
                if (state is SpaceState.Open) {
                    NookIconButton(
                        NookIcons.Lock,
                        stringResource(R.string.justus_lock_now),
                        onClick = viewModel::lockNow,
                    )
                }
            },
        )
        when (val current = state) {
            is SpaceState.Off -> Centered {
                NookEmptyState(stringResource(R.string.justus_title), stringResource(R.string.justus_off_body))
            }
            SpaceState.Locked -> LockedPage(viewModel)
            is SpaceState.Open -> OpenPages(viewModel, current.view, page) { page = it }
        }
    }
}

/** Locks the section when it leaves the screen or the app stops (INTIMACY_MODE.md section 2: relock on leaving). */
@Composable
private fun LockWhenLeft(viewModel: JustUsViewModel) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, viewModel) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) viewModel.lockNow() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            viewModel.lockNow()
        }
    }
}

/**
 * Whether a prompt that [passed] may unlock the section: only while the page is still at least started (re-review
 * L1). The app can stop between the credential's success and this coroutine resuming; its ON_STOP lock already ran,
 * so an unlock then would read the moved lock counter as current and open the section in the background.
 */
internal fun mayUnlockAfterPrompt(passed: Boolean, state: Lifecycle.State): Boolean =
    passed && state.isAtLeast(Lifecycle.State.STARTED)

@Composable
private fun LockedPage(viewModel: JustUsViewModel) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val prompt = stringResource(R.string.justus_unlock_prompt)
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    // Checked on the main thread right after the prompt returns; unlock() then reads the lock counter before it first
    // suspends (viewModelScope is Main.immediate), so no ON_STOP can land between the check and that read.
    val unlock: () -> Unit = {
        scope.launch {
            val passed = reauthenticate(context, prompt)
            if (mayUnlockAfterPrompt(passed, lifecycle.currentState)) viewModel.unlock()
        }
    }
    // Its own lock prompt, once when the page opens; Unlock asks again.
    LaunchedEffect(Unit) { unlock() }
    Centered {
        NookEmptyState(
            headline = stringResource(R.string.justus_locked_title),
            caption = stringResource(R.string.justus_locked_body),
            action = stringResource(R.string.justus_unlock),
            onAction = unlock,
        )
        if (problem != null) Problem(problem)
    }
}

@Composable
private fun OpenPages(viewModel: JustUsViewModel, view: OpenView, page: JustUsPage, go: (JustUsPage) -> Unit) {
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    Page {
        PauseBar(viewModel, view.activity.phase)
        Proposal(view, page, go)
        if (problem != null) Problem(problem)
        when {
            view.link != Link.Together -> LinkCard(viewModel, view.link)
            page == JustUsPage.Cards -> CardsPage(viewModel, view)
            page == JustUsPage.Notes -> NotesPage(viewModel, view)
            page == JustUsPage.Boundaries -> BoundariesPage(viewModel, view)
            page == JustUsPage.Comfort -> ComfortPage(viewModel, view)
            page == JustUsPage.Call -> CallPage(view)
            page == JustUsPage.OurCards -> OurCardsPage(view)
            page == JustUsPage.Gallery -> GalleryPage(view.link)
            else -> HomePage(viewModel, go)
        }
        Text(
            stringResource(R.string.justus_secure_note),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            modifier = Modifier.padding(top = Nook.spacing.lg),
        )
    }
}

@Composable
private fun HomePage(viewModel: JustUsViewModel, go: (JustUsPage) -> Unit) {
    var leaving by rememberSaveable { mutableStateOf(false) }
    NookGroup {
        HomeRow(R.string.justus_call, R.string.justus_call_hint) { go(JustUsPage.Call) }
        HomeRow(R.string.justus_cards, R.string.justus_cards_hint) { go(JustUsPage.Cards) }
        HomeRow(R.string.justus_our_cards, R.string.justus_our_cards_hint) { go(JustUsPage.OurCards) }
        HomeRow(R.string.justus_gallery, R.string.justus_gallery_hint) { go(JustUsPage.Gallery) }
        HomeRow(R.string.justus_notes, R.string.justus_notes_hint) { go(JustUsPage.Notes) }
        HomeRow(R.string.justus_boundaries, R.string.justus_boundaries_hint) { go(JustUsPage.Boundaries) }
        HomeRow(R.string.justus_comfort, R.string.justus_comfort_hint) { go(JustUsPage.Comfort) }
    }
    NookQuietButton(
        stringResource(R.string.justus_leave),
        onClick = { leaving = true },
        modifier = Modifier.padding(top = Nook.spacing.md),
    )
    if (leaving) {
        NookConfirmDialog(
            title = stringResource(R.string.justus_leave_title),
            body = stringResource(R.string.justus_leave_body),
            confirmText = stringResource(R.string.justus_leave_confirm),
            dismissText = stringResource(R.string.justus_leave_cancel),
            onConfirm = {
                leaving = false
                viewModel.leave()
            },
            onDismiss = { leaving = false },
            danger = true,
        )
    }
}

/**
 * A partner's proposal shows on every page, with a way to the page where it is joined (ADR-121): a private call is
 * joined from its own page (with the camera and lights choices), cards from the cards page.
 */
@Composable
private fun Proposal(view: OpenView, page: JustUsPage, go: (JustUsPage) -> Unit) {
    val phase = view.activity.phase
    if (phase !is Phase.Proposed || phase.byMe) return
    val call = view.activity.session?.kind == ActivityKind.Call
    val target = if (call) JustUsPage.Call else JustUsPage.Cards
    if (page == target) return
    NookBanner(
        text = stringResource(if (call) R.string.justus_call_invite else R.string.justus_proposal),
        action = stringResource(R.string.justus_proposal_open),
        onAction = { go(target) },
        modifier = Modifier.padding(bottom = Nook.spacing.xs),
    )
}

@Composable
private fun HomeRow(title: Int, hint: Int, onClick: () -> Unit) {
    NookListRow(
        title = stringResource(title),
        supporting = stringResource(hint),
        icon = NookIcons.Heart,
        iconTint = Nook.colors.us,
        onClick = onClick,
        trailing = { NookChevron() },
    )
}

/** Mutual enablement (INTIMACY_MODE.md section 2): invite, join, or wait; nothing opens until both have joined. */
@Composable
private fun LinkCard(viewModel: JustUsViewModel, link: Link) {
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val (title, body) = when (link) {
        Link.Invited -> R.string.justus_invited_title to R.string.justus_invited_body
        Link.Waiting -> R.string.justus_waiting_title to R.string.justus_waiting_body
        else -> R.string.justus_invite_title to R.string.justus_invite_body
    }
    Column(
        Modifier.fillMaxWidth().background(Nook.colors.surface, Nook.shapes.card).padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Text(stringResource(title), style = Nook.type.title, color = Nook.colors.textPrimary)
        Text(stringResource(body), style = Nook.type.body, color = Nook.colors.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            when (link) {
                Link.Invited ->
                    NookPrimaryButton(stringResource(R.string.justus_join), viewModel::share, enabled = !busy)
                Link.Waiting ->
                    NookQuietButton(stringResource(R.string.justus_withdraw), viewModel::leave, enabled = !busy)
                else ->
                    NookPrimaryButton(stringResource(R.string.justus_invite_action), viewModel::share, enabled = !busy)
            }
        }
    }
}

/**
 * Pause and Stop, on every page while an activity is proposed, running or paused (INTIMACY_MODE.md section 3.3). Both
 * are always enabled: consent tools never wait behind another action.
 */
@Composable
internal fun PauseBar(viewModel: JustUsViewModel, phase: Phase) {
    val active = phase is Phase.Running || phase is Phase.Paused || phase is Phase.Proposed
    if (!active) return
    Row(
        Modifier.fillMaxWidth().padding(bottom = Nook.spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            phase is Phase.Paused && phase.byMe ->
                NookCompactButton(stringResource(R.string.justus_resume), { viewModel.consent(Consent.Resume) })
            phase is Phase.Running || phase is Phase.Paused ->
                NookCompactButton(stringResource(R.string.justus_pause), { viewModel.consent(Consent.Pause) })
            else -> Unit
        }
        NookCompactButton(stringResource(R.string.justus_stop), { viewModel.consent(Consent.Stop) })
    }
}

@Composable
internal fun Problem(code: ErrorCode?) {
    val text = if (code == ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED) {
        stringResource(R.string.justus_problem_auth)
    } else {
        stringResource(R.string.justus_problem)
    }
    NookBanner(text = text, modifier = Modifier.padding(vertical = Nook.spacing.xs))
}

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            // ADR-122: the notes field stays above the keyboard (layout only; the page's secure window is unchanged).
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth(), content = content)
    }
}

@Composable
private fun Centered(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(Nook.spacing.lg),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

private val PAGE_MAX_WIDTH = 480.dp
