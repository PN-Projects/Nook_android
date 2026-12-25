package nook.feature.play.games

import nook.core.games.RatherState
import nook.core.games.TicTacToeState

/** What a game's line in the list and its turn indicator say (ADR-099, UX_SPEC.md section 3.14). */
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
    ;

    /** True when this person is asked to act: shown with a "Your turn" badge. */
    val asksMe: Boolean get() = this == YourTurn || this == YourPick

    companion object {
        /**
         * The status of [view], from its replayed state and this phone's own record. A refused move other than one
         * waiting for an earlier move, or a move of this phone gone from the log ([GameView.troubled]), stops the game
         * honestly; a move that waits shows "catching up". O(1).
         */
        fun of(view: GameView): GameStatus {
            val replayed = view.replayed
            val state = replayed.state
            return when {
                view.troubled -> Troubled
                state is TicTacToeState && state.finished -> when (state.winner) {
                    view.me -> YouWon
                    view.partner -> TheyWon
                    else -> Draw
                }
                state.finished -> RatherDone
                replayed.waiting > 0 -> CatchingUp
                state is RatherState -> rather(state, view.me)
                view.myTurn -> YourTurn
                else -> TheirTurn
            }
        }

        private fun rather(state: RatherState, me: Int): GameStatus = when {
            !state.committed(me) -> YourPick
            !state.committed(1 - me) -> WaitingPick
            else -> Revealing
        }
    }
}
