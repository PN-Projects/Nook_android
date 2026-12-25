package nook.feature.planner.lists

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import nook.feature.planner.R

/**
 * Starter templates (COUPLE_FEATURES.md D1, ADR-094 item 6): bundled string resources, so they are local, translated
 * with the app, and never fetched. Creating a list from one copies its items; the list is then an ordinary shared
 * list and the template is not referenced again. Each has at most [ListStore.MAX_TEMPLATE_ITEMS] items, so a list is
 * created from it in one change (a unit test reads the resource file to check).
 */
enum class ListTemplate(@StringRes val title: Int, @StringRes val hint: Int, @ArrayRes val items: Int) {
    Packing(
        R.string.lists_template_packing,
        R.string.lists_template_packing_hint,
        R.array.lists_template_packing_items,
    ),
    Groceries(
        R.string.lists_template_groceries,
        R.string.lists_template_groceries_hint,
        R.array.lists_template_groceries_items,
    ),
    DateIdeas(R.string.lists_template_dates, R.string.lists_template_dates_hint, R.array.lists_template_dates_items),
    Movies(R.string.lists_template_movies, R.string.lists_template_movies_hint, R.array.lists_template_movies_items),
}
