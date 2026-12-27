package nook.feature.intimacy.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.theme.Nook
import nook.feature.intimacy.CardView
import nook.feature.intimacy.OpenView
import nook.feature.intimacy.R
import nook.feature.intimacy.cards.ImportProblem
import nook.feature.intimacy.wire.CardWire
import nook.feature.intimacy.wire.HeatLevel

/**
 * Our cards (INTIMACY_MODE.md section 3.4, FR-INT-9, ADR-121 item 3): write a card at any level, import a deck file
 * from this phone, remove cards, and start a session of them. Cards are sealed under the pair key; the app never
 * reads them for meaning. The deck format is shown on the page.
 */
@Composable
internal fun OurCardsPage(view: OpenView, viewModel: JustUsCardsViewModel = hiltViewModel()) {
    val cards by viewModel.cards.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val refused by viewModel.importProblem.collectAsStateWithLifecycle()
    val field = rememberTextFieldState()
    var level by rememberSaveable { mutableStateOf(HeatLevel.Romantic) }
    var sessionLevel by rememberSaveable { mutableStateOf(view.agreed) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.import(uri)
    }
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (problem != null) Problem(problem)
        refused?.let { ImportRefused(it.problem, it.line, viewModel::dismissImport) }
        Quiet(stringResource(R.string.justus_our_cards_body))
        NookSectionHeader(stringResource(R.string.justus_our_cards_write))
        HeatChoice(selected = level, upTo = HeatLevel.Spicy) { level = it }
        NookTextField(
            state = field,
            label = stringResource(R.string.justus_our_cards_field),
            maxLength = CardWire.MAX_TEXT_CHARS,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        )
        val text = field.text.toString().trim()
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookCompactButton(
                stringResource(R.string.justus_our_cards_add),
                { viewModel.add(level, text) { field.clearText() } },
                enabled = !busy && CardWire.validText(text),
            )
            NookCompactButton(
                stringResource(R.string.justus_our_cards_import),
                { files.launch(arrayOf("text/plain", "text/tab-separated-values", "text/*")) },
                enabled = !busy,
            )
        }
        Small(stringResource(R.string.justus_our_cards_format))
        if (cards.isNotEmpty()) {
            NookSectionHeader(stringResource(R.string.justus_cards_level))
            HeatChoice(selected = sessionLevel, upTo = view.agreed) { sessionLevel = it }
            NookPrimaryButton(
                stringResource(R.string.justus_our_cards_start),
                { viewModel.propose(sessionLevel) },
                enabled = !busy,
            )
        }
        NookSectionHeader(stringResource(R.string.justus_our_cards_list, cards.size))
        if (cards.isEmpty()) Quiet(stringResource(R.string.justus_our_cards_empty))
        cards.forEach { card -> CardRow(card) { viewModel.remove(card.id) } }
    }
}

@Composable
private fun CardRow(card: CardView, onRemove: () -> Unit) {
    Panel {
        Small(
            stringResource(
                if (card.mine) R.string.justus_our_cards_by_you else R.string.justus_our_cards_by_partner,
                heatName(card.level),
            ),
        )
        Text(card.text, style = Nook.type.body, color = Nook.colors.textPrimary)
        NookQuietButton(stringResource(R.string.justus_our_cards_remove), onRemove)
    }
}

@Composable
private fun ImportRefused(problem: ImportProblem, line: Int, onDismiss: () -> Unit) {
    val reason = stringResource(
        when (problem) {
            ImportProblem.TooLarge -> R.string.justus_import_too_large
            ImportProblem.NotText -> R.string.justus_import_not_text
            ImportProblem.GraphicFlagged -> R.string.justus_import_graphic
            ImportProblem.TooManyCards -> R.string.justus_import_too_many
            ImportProblem.Empty -> R.string.justus_import_empty
            ImportProblem.Columns, ImportProblem.Level, ImportProblem.Text, ImportProblem.Tags ->
                R.string.justus_import_line
        },
    )
    val text = if (line > 0) stringResource(R.string.justus_import_at_line, reason, line) else reason
    NookBanner(text = text, action = stringResource(R.string.justus_import_ok), onAction = onDismiss)
}
