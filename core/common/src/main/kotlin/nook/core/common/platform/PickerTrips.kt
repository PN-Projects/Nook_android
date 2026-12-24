package nook.core.common.platform

/**
 * Nook is about to open a system picker (the platform's file chooser) for the person, in one of its own flows
 * (ADR-077). The app lock counts that one trip as still being in Nook, for at most a short bound, so choosing a film
 * does not lock storage and end the session the choice is for. Implemented by the app lock; features only announce.
 */
interface PickerTrips {
    /** Call immediately before launching the picker. */
    fun opening()

    /** Call from the picker's result callback, whatever the result. */
    fun returned()
}
