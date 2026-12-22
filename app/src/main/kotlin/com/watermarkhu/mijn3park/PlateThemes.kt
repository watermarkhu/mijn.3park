package com.watermarkhu.mijn3park

/**
 * One coloured side band on a license plate. [text] is null for decorative
 * bands that only carry a colour (for example the right bands used in France,
 * Italy and Portugal).
 */
data class PlateBand(
    val color: Int,
    val text: String? = null,
    val textColor: Int = 0xFFFFFFFF.toInt(),
)

/**
 * Visual look of the license-plate field. Country themes are purely cosmetic
 * and independent of the app's light/dark and Material You themes; the special
 * [PlateThemes.NONE] entry is rendered from the current Material colour roles.
 */
data class PlateTheme(
    val id: String,
    val name: String,
    /** ISO region code used to localise [name]; null for the neutral Material theme. */
    val region: String?,
    val background: Int,
    val foreground: Int,
    val hint: Int,
    val border: Int,
    val leftBand: PlateBand? = null,
    val rightBand: PlateBand? = null,
) {
    val isMaterial: Boolean get() = region == null
}

/**
 * Built-in plate themes: [NONE] plus the 44 UN-listed European countries and
 * Kosovo. Colours follow the common rear-plate design for each country.
 */
object PlateThemes {

    const val NONE = "none"
    const val DEFAULT_ID = "nl"

    private val WHITE = 0xFFFFFFFF.toInt()
    private val BLACK = 0xFF0F0F0F.toInt()
    private val BORDER = 0xFF000000.toInt()
    private val EU_BLUE = 0xFF003399.toInt()

    private fun faint(color: Int): Int = (color and 0x00FFFFFF) or 0x66000000

    private fun plate(
        id: String,
        name: String,
        region: String,
        code: String,
        background: Int = WHITE,
        foreground: Int = BLACK,
        hint: Int = faint(BLACK),
        border: Int = BORDER,
        leftBand: PlateBand? = PlateBand(EU_BLUE, code),
        rightBand: PlateBand? = null,
    ): PlateTheme = PlateTheme(
        id = id,
        name = name,
        region = region,
        background = background,
        foreground = foreground,
        hint = hint,
        border = border,
        leftBand = leftBand,
        rightBand = rightBand,
    )

    val none: PlateTheme = PlateTheme(
        id = NONE,
        name = "None",
        region = null,
        background = 0,
        foreground = 0,
        hint = 0,
        border = 0,
    )

    private val accentBlue = PlateBand(EU_BLUE)
    private val accentYellow = PlateBand(0xFFFFD700.toInt())

    val countries: List<PlateTheme> = listOf(
        plate("al", "Albania", "AL", "AL"),
        plate("ad", "Andorra", "AD", "AND"),
        plate("at", "Austria", "AT", "A"),
        plate("by", "Belarus", "BY", "BY"),
        plate(
            id = "be",
            name = "Belgium",
            region = "BE",
            code = "B",
            foreground = 0xFFC8102E.toInt(),
            hint = faint(0xFFC8102E.toInt()),
        ),
        plate("ba", "Bosnia and Herzegovina", "BA", "BIH"),
        plate("bg", "Bulgaria", "BG", "BG"),
        plate("hr", "Croatia", "HR", "HR"),
        plate("cz", "Czechia", "CZ", "CZ"),
        plate("dk", "Denmark", "DK", "DK"),
        plate("ee", "Estonia", "EE", "EST"),
        plate("fi", "Finland", "FI", "FIN"),
        plate("fr", "France", "FR", "F", rightBand = accentBlue),
        plate("de", "Germany", "DE", "D"),
        plate("gr", "Greece", "GR", "GR"),
        plate("hu", "Hungary", "HU", "H"),
        plate("is", "Iceland", "IS", "IS"),
        plate("ie", "Ireland", "IE", "IRL"),
        plate("it", "Italy", "IT", "I", rightBand = accentBlue),
        plate("xk", "Kosovo", "XK", "RKS"),
        plate("lv", "Latvia", "LV", "LV"),
        plate(
            id = "li",
            name = "Liechtenstein",
            region = "LI",
            code = "FL",
            background = 0xFF000000.toInt(),
            foreground = WHITE,
            hint = faint(WHITE),
            border = 0xFFB0B0B0.toInt(),
            leftBand = PlateBand(0xFF000000.toInt(), "FL"),
        ),
        plate("lt", "Lithuania", "LT", "LT"),
        plate("lu", "Luxembourg", "LU", "L", background = 0xFFFFE600.toInt()),
        plate("mt", "Malta", "MT", "M"),
        plate("md", "Moldova", "MD", "MD"),
        plate("mc", "Monaco", "MC", "MC"),
        plate("me", "Montenegro", "ME", "MNE"),
        plate(
            id = DEFAULT_ID,
            name = "Netherlands",
            region = "NL",
            code = "NL",
            background = 0xFFF6B600.toInt(),
            foreground = BLACK,
            hint = 0x80663D00.toInt(),
        ),
        plate("mk", "North Macedonia", "MK", "NMK"),
        plate("no", "Norway", "NO", "N"),
        plate("pl", "Poland", "PL", "PL"),
        plate("pt", "Portugal", "PT", "P", rightBand = accentYellow),
        plate("ro", "Romania", "RO", "RO"),
        plate(
            id = "ru",
            name = "Russia",
            region = "RU",
            code = "RUS",
            leftBand = null,
            rightBand = PlateBand(0xFF0039A6.toInt(), "RUS"),
        ),
        plate("sm", "San Marino", "SM", "RSM"),
        plate("rs", "Serbia", "RS", "SRB"),
        plate("sk", "Slovakia", "SK", "SK"),
        plate("si", "Slovenia", "SI", "SLO"),
        plate("es", "Spain", "ES", "E"),
        plate("se", "Sweden", "SE", "S"),
        plate(
            id = "ch",
            name = "Switzerland",
            region = "CH",
            code = "CH",
            leftBand = PlateBand(0xFFD52B1E.toInt(), "CH"),
        ),
        plate(
            id = "ua",
            name = "Ukraine",
            region = "UA",
            code = "UA",
            leftBand = PlateBand(0xFF0057B7.toInt(), "UA", 0xFFFFD700.toInt()),
        ),
        plate(
            id = "gb",
            name = "United Kingdom",
            region = "GB",
            code = "UK",
            background = 0xFFFFDD00.toInt(),
            leftBand = PlateBand(0xFF012169.toInt(), "UK"),
        ),
        plate(
            id = "va",
            name = "Vatican City",
            region = "VA",
            code = "V",
            leftBand = PlateBand(0xFFFFE100.toInt(), "V", BLACK),
        ),
    )

    /** All selectable themes, with [none] first and countries in name order. */
    val all: List<PlateTheme> = listOf(none) + countries

    val default: PlateTheme = countries.first { it.id == DEFAULT_ID }

    private val byId: Map<String, PlateTheme> = all.associateBy { it.id }

    /** Resolve a stored id; null or unknown values fall back to the Dutch default. */
    fun find(id: String?): PlateTheme = byId[id] ?: default
}
