package com.watermarkhu.mijn3park

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.widget.ArrayAdapter
import android.widget.TextView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.MaterialAutoCompleteTextView

/**
 * Shared license-plate field + plate chips used by the Park screen and the
 * planned-session editor. The host inflates `view_plate_picker.xml` and hands
 * the views to this picker, which fills the field when a chip is tapped and
 * renders the selected [PlateThemes] style.
 *
 * Optional callbacks wire the Park screen's favorite management; the editor
 * leaves them null and gets selection-only chips.
 */
class PlatePicker(
    private val context: Context,
    private val plateInput: MaterialAutoCompleteTextView,
    private val plateChips: ChipGroup,
    private val plateCountryStrip: TextView,
    private val plateCountryStripEnd: TextView,
) {

    /** Long-press on a local chip: promote it to a named account favorite. */
    var onAddFavorite: ((String?) -> Unit)? = null

    /** Long-press on an account plate chip: edit that favorite. */
    var onEditFavorite: ((Member) -> Unit)? = null

    /** Close icon on a local chip: forget the locally saved plate. */
    var onRemoveLocal: ((String) -> Unit)? = null

    private val stylePrefs = context.applicationContext
        .getSharedPreferences(ThemePrefs.PREFS_NAME, Context.MODE_PRIVATE)
    private val inputPaddingTop = plateInput.paddingTop
    private val inputPaddingBottom = plateInput.paddingBottom
    private var listening = false

    private val styleListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ThemePrefs.KEY_PLATE_THEME) applyTheme()
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = registerStyleListener()
        override fun onViewDetachedFromWindow(v: View) = unregisterStyleListener()
    }

    init {
        plateInput.addOnAttachStateChangeListener(attachListener)
        if (plateInput.isAttachedToWindow) registerStyleListener()
        applyTheme()
    }

    private fun registerStyleListener() {
        if (listening) return
        stylePrefs.registerOnSharedPreferenceChangeListener(styleListener)
        listening = true
    }

    private fun unregisterStyleListener() {
        if (!listening) return
        stylePrefs.unregisterOnSharedPreferenceChangeListener(styleListener)
        listening = false
    }

    /** Apply the saved plate style; also refreshes live when Settings changes it. */
    fun applyTheme(theme: PlateTheme = PlateThemes.find(ThemePrefs(context).plateTheme)) {
        val background = if (theme.isMaterial) {
            materialColor(com.google.android.material.R.attr.colorSurfaceContainerHighest, 0xFFECE6F0.toInt())
        } else {
            theme.background
        }
        val foreground = if (theme.isMaterial) {
            materialColor(com.google.android.material.R.attr.colorOnSurface, 0xFF1D1B20.toInt())
        } else {
            theme.foreground
        }
        val hint = if (theme.isMaterial) {
            materialColor(com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF49454F.toInt())
        } else {
            theme.hint
        }
        val border = if (theme.isMaterial) {
            materialColor(com.google.android.material.R.attr.colorOutline, 0xFF79747E.toInt())
        } else {
            theme.border
        }

        plateInput.background = roundedPlate(background, border)
        plateInput.setTextColor(foreground)
        plateInput.setHintTextColor(hint)

        val leftBand = theme.leftBand
        val rightBand = theme.rightBand
        renderBand(plateCountryStrip, leftBand, isLeft = true)
        renderBand(plateCountryStripEnd, rightBand, isLeft = false)

        val start = dp(
            if (leftBand == null) {
                TEXT_PADDING_DP
            } else {
                BAND_MARGIN_DP + bandWidthDp(leftBand) + BAND_GAP_DP
            },
        ).toInt()
        val end = dp(
            when {
                rightBand == null -> TEXT_PADDING_DP
                // Decorative bands have no glyphs to clear: rendered width + margin.
                rightBand.text.isNullOrEmpty() -> BAND_MARGIN_DP + bandWidthDp(rightBand)
                else -> BAND_MARGIN_DP + bandWidthDp(rightBand) + BAND_GAP_DP
            },
        ).toInt()
        plateInput.setPaddingRelative(start, inputPaddingTop, end, inputPaddingBottom)
    }

    private fun bandWidthDp(band: PlateBand): Float =
        if (band.text.isNullOrEmpty()) ACCENT_BAND_WIDTH_DP else TEXT_BAND_WIDTH_DP

    private fun renderBand(strip: TextView, band: PlateBand?, isLeft: Boolean) {
        if (band == null) {
            strip.visibility = View.GONE
            return
        }
        strip.visibility = View.VISIBLE
        val text = band.text.orEmpty()
        strip.text = text
        strip.setTextColor(band.textColor)
        strip.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            when {
                text.isEmpty() -> 1f
                text.length >= 4 -> 9f
                text.length == 3 -> 11f
                else -> 13f
            },
        )
        val width = dp(bandWidthDp(band)).toInt()
        strip.layoutParams?.let { params ->
            params.width = width
            strip.layoutParams = params
        }
        val radius = dp(8f)
        val radii = if (isLeft) {
            floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
        } else {
            floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        }
        strip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(band.color)
            cornerRadii = radii
        }
    }

    private companion object {
        const val TEXT_PADDING_DP = 16f
        const val BAND_MARGIN_DP = 2f
        const val BAND_GAP_DP = 14f
        const val TEXT_BAND_WIDTH_DP = 36f
        const val ACCENT_BAND_WIDTH_DP = 22f
    }

    private fun roundedPlate(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10f)
            setColor(fill)
            setStroke(dp(2f).toInt().coerceAtLeast(1), stroke)
        }

    private fun materialColor(attr: Int, fallback: Int): Int =
        MaterialColors.getColor(context, attr, fallback)

    private fun dp(value: Float): Float = value * context.resources.displayMetrics.density

    fun selectedPlate(): String =
        normalizePlate(plateInput.text?.toString().orEmpty())

    fun setText(plate: String) {
        plateInput.setText(plate, false)
    }

    fun setEnabled(enabled: Boolean) {
        plateInput.isEnabled = enabled
    }

    fun setSuggestions(plates: List<String>) {
        plateInput.setAdapter(
            ArrayAdapter(context, android.R.layout.simple_list_item_1, plates),
        )
    }

    fun render(members: List<Member>, fixedPlate: String?, savedPlates: List<String>) {
        plateChips.removeAllViews()

        // Fixed plate bound to the permit (FLPN products), always first.
        fixedPlate?.let { fixed ->
            plateChips.addView(
                chip(
                    text = context.getString(R.string.fixed_plate_chip, fixed),
                    onClick = { plateInput.setText(fixed, false) },
                )
            )
        }

        // Plates saved on the 2park account (with nickname when set).
        val serverPlates = members.asSequence().map { it.plate }.toSet() + setOfNotNull(fixedPlate)
        members.filter { it.plate != fixedPlate }.forEach { member ->
            plateChips.addView(
                chip(
                    text = member.nickname?.let { "$it · ${member.plate}" } ?: member.plate,
                    onClick = { plateInput.setText(member.plate, false) },
                    onLongClick = onEditFavorite?.let { cb -> { cb(member); true } },
                )
            )
        }

        // Locally remembered plates not already on the account (removable).
        savedPlates.filter { it !in serverPlates }.forEach { plate ->
            plateChips.addView(
                chip(
                    text = plate,
                    onClick = { plateInput.setText(plate, false) },
                    onLongClick = onAddFavorite?.let { cb -> { cb(plate); true } },
                    onClose = onRemoveLocal?.let { cb -> { cb(plate) } },
                )
            )
        }

        // "+" chip to save a new named plate to the account (Park screen only).
        if (onAddFavorite != null) {
            plateChips.addView(
                Chip(context).apply {
                    text = context.getString(R.string.add)
                    isCheckable = false
                    isClickable = true
                    isFocusable = true
                    setChipIconResource(R.drawable.ic_add)
                    isChipIconVisible = true
                    chipIconTint = ColorStateList.valueOf(
                        MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary),
                    )
                    contentDescription = context.getString(R.string.add_plate)
                    setOnClickListener { onAddFavorite?.invoke(null) }
                }
            )
        }
    }

    private fun chip(
        text: String,
        onClick: () -> Unit,
        onLongClick: (() -> Boolean)? = null,
        onClose: (() -> Unit)? = null,
    ): Chip = Chip(context).apply {
        this.text = text
        isCheckable = false
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        onLongClick?.let { listener -> setOnLongClickListener { listener() } }
        onClose?.let { listener ->
            isCloseIconVisible = true
            setOnCloseIconClickListener { listener() }
        }
    }
}
