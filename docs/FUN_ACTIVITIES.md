# FUN ACTIVITIES — Play, Dates and Challenges for Long-Distance Couples

A dedicated **Play** tab with a game and activity engine. Everything is content bundled with the app or created by the couple; nothing needs an online service. Activities work asynchronously whenever possible because the partners are often in different time zones.

## 1. Engine Design (modular, scalable)

- **Game module contract:** each activity is a module registered in a registry. A module declares its identifier, display info, player count (always two), whether it is turn-based, real-time or solo-in-parallel, the content decks it uses, capability flags, and a deterministic **state reducer**: given the current state and an ordered move, it produces the next state and any events. Both phones run the same reducer, so state is derived, not trusted.
- **Turn-based and asynchronous games** exchange moves through the shared collections engine (an ordered move log per game). Each move carries a sequence number; the reducer validates legality; both phones compute a state hash after each move and exchange it so divergence is detected and repaired by replaying the log.
- **Real-time games** (drawing, touch, quick reflex) use the overlay channel for ephemeral events and write a final result into the move log.
- **Hidden information** (private answers, secret picks) uses commit-reveal: a hash of the answer plus a random salt is committed first, plaintext is revealed after both have committed, and the reducer verifies the reveal against the commit.
- **Content decks** are plain data files (title, level, cards) with a schema, so decks can be added, localized or imported without code changes. The couple can create their own cards.
- **Scoring, streaks and stats** are optional and off by default; scores are local derived data.
- **Game history** is stored as part of shared history and restorable.

## 2. Activity Catalog

### 2.1 Conversation and Connection
- Daily question (commit-reveal) with a bundled deck of 400 or more questions across Fun, Deep, Memories, Future, Values, Long-distance.
- Would you rather (both pick secretly, then reveal and discuss).
- Never have I ever (clean and playful by default).
- Two truths and a lie.
- How well do you know me: each answers about themselves and about the partner, then compare with a scoreboard.
- 36 questions for closeness: a sequenced deck with timed turn-taking.
- Weekly relationship check-in: gentle structured prompts (appreciations, wishes, worries) with sealed reveal.
- Love language and communication style quiz with a shared result summary.
- Story together: alternate sentences, one writes a line and the other continues, saved as a keepsake.
- Letter exchange: slow-paced weekly letters with sealed delivery.

### 2.2 Classic Games
- Tic-tac-toe, Connect four, Dots and boxes, Battleship, Checkers, Chess (turn-based, asynchronous friendly), Ludo and Snakes and ladders (dice via commit-reveal so neither can cheat), Housie (tambola) with tickets generated from a shared seed, Word guess (a Wordle-style game with shared puzzles and daily puzzle), Hangman, Anagram race.
- Card games: Rummy-style and Uno-style variants using commit-reveal shuffling (P2).

### 2.3 Creative
- Drawing guess (real-time canvas, word deck, scoring).
- Draw it together: a shared canvas where each adds strokes in turns.
- Emoji story guess.
- Caption this: both caption a shared photo; reveal and vote.
- Sticker challenge: make a sticker from a prompt and swap packs.
- Playlist swap: each lists favorite songs by name with a note (no streaming service access) and reveals together.
- Photo scavenger hunt: a list of things to find in each person's surroundings, with timed photo exchange.

### 2.4 Virtual Dates (guided activities)
A library of about 150 date ideas, each a card with duration, needs, how to run it in the app, and optional timers:
- Cook the same recipe at the same time (the shared timer and list tools help).
- Movie or episode night (launches Watch Together), double feature with a vote.
- Stargazing night and sunset together: the app computes each person's local sunset or night sky time from the city and shows a countdown.
- Virtual museum or travel hour (the couple opens a site themselves; the app provides the shared timer and discussion prompts).
- Dress up dinner, candlelight dinner with Dinner date mode.
- Learn together: shared flashcards and a mini language lesson deck with turns.
- Workout together (timers and challenges).
- Book club: shared reading log and discussion prompts.
- Blind date night: audio-only call with a conversation script.
- Dream home planner: shared mood board and room list.
- Plan a trip: shared itinerary and budget (links to the visit planner).
- Time capsule: sealed letters and photos that open in a year.
- Photo dump swap; memory lane night using timeline and journal items.
- Game night with a leaderboard.

### 2.5 Challenges
Weekly or monthly challenges the couple can adopt: gratitude week, 30-day compliments, step challenge (self-reported), reading challenge, no-phone-dinner pledge, send-a-letter-a-week. Each is a template with milestones, progress for both, and a celebratory reveal on completion.

### 2.6 Activity Suggestions
A local suggestion engine picks an Activity of the week from the catalog using simple rules: the couple's overlap time, the last few activities, available duration, mood, and whether the partner is online. No network, no profiling beyond local rotation and the couple's explicit favorites.

## 3. UX Summary

The Play tab shows: Today (daily question and activity of the week), Games, Dates, Challenges, Decks, Our scores. Each activity has a start card with duration, whether it works asynchronously, and a button to invite the partner (a neutral card appears in their app). Every game screen has a pause, a rematch and a "send a sticker" shortcut. Sounds and haptics follow the couple identity system.

## 4. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-FUN-1 | Game engine with registry, deterministic reducers, move log, state-hash divergence detection | P0 |
| FR-FUN-2 | Commit-reveal primitive for hidden information and dice | P0 |
| FR-FUN-3 | Deck system with schema, levels, custom couple cards and import | P0 |
| FR-FUN-4 | Daily question, Would you rather, How well do you know me, Two truths and a lie | P0 |
| FR-FUN-5 | Tic-tac-toe, Connect four, Dots and boxes, Word guess, Hangman | P0 |
| FR-FUN-6 | Chess, Checkers, Battleship, Ludo, Snakes and ladders, Housie | P1 |
| FR-FUN-7 | Drawing guess and shared canvas games | P1 |
| FR-FUN-8 | Virtual dates library with timers and Date Mode launch | P1 |
| FR-FUN-9 | Challenges with progress and reveal | P1 |
| FR-FUN-10 | Story together, letter exchange, playlist swap, photo scavenger hunt, time capsule | P1 |
| FR-FUN-11 | Activity suggestions engine | P1 |
| FR-FUN-12 | Card games with commit-reveal shuffling | P2 |

*Status (2026-12-25, ADR-099): FR-FUN-1 is built in core:games (registry, pure reducers, replayed move log over shared collection 0x0302, a state hash carried by every move, catch-up by replay). FR-FUN-2 is the commit-reveal of ADR-095. From FR-FUN-4 and FR-FUN-5, "Would you rather" (bundled 60-card deck, commit-reveal picks) and tic-tac-toe are built, on a Play page reached from Our space. The other P0 games, custom and imported cards (FR-FUN-3), scores, invitations, pause and game history in shared history are not built yet. JVM tests only.*

*Status (2026-12-25, ADR-120): FR-FUN-4 is complete. "How well do you know me" (each seals their own answer and a guess of the partner's, then both are revealed and right guesses counted) and "Two truths and a lie" (the teller seals which statement is untrue before the guess; the reveal must open it) are built, with "On the same wavelength", a word and emoji association game from sections 2.1 and 2.3. Two bundled original decks for the deck schema ship with them: `know_me.tsv` (42 cards) and `wavelength.tsv` (40 cards). A reveal that does not open its commitment stops the game on both phones. Scores are shown during and at the end of a game, never stored. Still not built: Connect four, Dots and boxes, Word guess, Hangman (FR-FUN-5), custom and imported cards, invitations and game history. JVM tests only.*

## 5. Tests

Reducer determinism and legality tests for every game; fuzzed move sequences must never crash or diverge; commit-reveal tests prove the first reveal cannot be influenced and cheating (changed reveal) is detected; offline play on both phones converges; deck schema validation; performance with large decks; accessibility of game boards.
