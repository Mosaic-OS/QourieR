package app.mosaicos.qourier.ui

import androidx.annotation.StringRes
import app.mosaicos.qourier.R
import app.mosaicos.qourier.core.Preset
import app.mosaicos.qourier.core.Presets

/** What the screens call a preset. Kept out of [Preset], which knows nothing of Android. */
private class PresetText(@param:StringRes val label: Int, @param:StringRes val description: Int)

private val PRESET_TEXT = mapOf(
    Presets.SAFE.id to PresetText(R.string.preset_safe, R.string.preset_safe_description),
    Presets.BALANCED.id to PresetText(R.string.preset_balanced, R.string.preset_balanced_description),
    Presets.TURBO.id to PresetText(R.string.preset_turbo, R.string.preset_turbo_description)
)

@get:StringRes
val Preset.labelRes: Int
    get() = PRESET_TEXT.getValue(id).label

@get:StringRes
val Preset.descriptionRes: Int
    get() = PRESET_TEXT.getValue(id).description
