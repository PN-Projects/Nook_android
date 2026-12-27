package nook.feature.play.games

import nook.core.games.PickState
import nook.core.games.RatherState
import nook.core.games.TicTacToeState
import nook.core.games.TruthsState

/** What a game's line in the list and its turn indicator say (ADR-099, ADR-120, UX_SPEC.md section 3.14). */
enum class GameStatus {
    YourTurn,
    TheirTurn,
    YourPick,
    WaitingPick,
    Revealing,
    YouWon,
    TheyWon,
    Draw,
    RatherDone,
    CatchingUp,
    Troubled,

    /** "Two truths and a lie": this person writes their three statements. */
    YourTell,

    /** "Two truths and a lie": the partner is writing theirs. */
    WaitingTell,

    /** "Two truths and a lie": this person guesses the partner's lie. */
    YourGuess,

    /** "Two truths and a lie": the partner is guessing this person's lie. */
    WaitingGuess,

    /** An ADR-120 game is over: its own summary is shown. */
    Finished,
    ;

    /** True when this person is asked to act: shown with a "Your turn" badge. */
    val asksMe: Boolean get() = this == YourTurn || this == YourPick || this == YourTell || this == YourGuess

    companion object {
        /**
         * The status of [view], from its replayed state and this phone's own record. A refused move other than one
         * waiting for an earlier move, or a move of this phone gone from the log ([GameView.troubled]), stops the game
         * honestly; a move that waits shows "catching up". O(1).
         */
        fun of(view: GameView): GameStatus = when {
            view.troubled -> Troubled
            view.replayed.state.finished -> finished(view)
            view.replayed.waiting > 0 -> CatchingUp
            else -> playing(view)
        }

        private fun finished(view: GameView): GameStatus = when (val state = view.replayed.state) {
            is TicTacToeState -> when (state.winner) {
                view.me -> YouWon
                view.partner -> TheyWon
                else -> Draw
            }
            is RatherState -> RatherDone
            else -> Finished
        }

        private fun playing(view: GameView): GameStatus = when (val state = view.replayed.state) {
            is RatherState -> sealed(state.committed(view.me), state.committed(view.partner))
            is PickState -> sealed(state.committed(view.me), state.committed(view.partner))
            is TruthsState -> truths(state, view.me)
            else -> if (view.myTurn) YourTurn else TheirTurn
        }

        private fun sealed(mine: Boolean, theirs: Boolean): GameStatus = when {
            !mine -> YourPick
            !theirs -> WaitingPick
            else -> Revealing
        }

        private fun truths(state: TruthsState, me: Int): GameStatus {
            val telling = state.teller() == me
            return when {
                !state.told -> if (telling) YourTell else WaitingTell
                state.guess() < 0 -> if (telling) WaitingGuess else YourGuess
                else -> Revealing
            }
        }
    }
}
