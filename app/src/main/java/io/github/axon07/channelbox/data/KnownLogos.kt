package io.github.axon07.channelbox.data

/**
 * Real logos for a few channels whose provider sends only a placeholder picture.
 * The pictures come from the open tv-logo/tv-logos collection on GitHub (made for dark backgrounds).
 * Matching is by the channel's name, so a rename in the provider's list may need a new line here.
 */
object KnownLogos {
    private const val BASE = "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/"

    /** Channel name, simplified (see [key]) → picture path in the collection. */
    private val byKey: Map<String, String> = mapOf(
        // Lebanon
        "lbc" to "lebanon/lbc-international-lb.png",
        "lbcinternational" to "lebanon/lbc-international-lb.png",
        "lbcsat" to "lebanon/lbc-international-lb.png",
        "mtvlebanon" to "lebanon/mtv-lebanon-lb.png",
        "aljadeed" to "lebanon/al-jadeed-lb.png",
        "almanar" to "lebanon/al-manar-lb.png",
        "otv" to "lebanon/otv-lb.png",
        "nbn" to "lebanon/nbn-lb.png",
        "teleliban" to "lebanon/tele-liban-lb.png",
        // MBC
        "mbc1" to "united-arab-emirates/mbc-1-ae.png",
        "mbc2" to "united-arab-emirates/mbc-2-ae.png",
        "mbc3" to "united-arab-emirates/mbc-3-ae.png",
        "mbc4" to "united-arab-emirates/mbc-4-ae.png",
        "mbc5" to "united-arab-emirates/mbc-5-ae.png",
        "mbcaction" to "united-arab-emirates/mbc-action-ae.png",
        "mbcbollywood" to "united-arab-emirates/mbc-bollywood-ae.png",
        "mbcdrama" to "united-arab-emirates/mbc-drama-ae.png",
        "mbcplusdrama" to "united-arab-emirates/mbc-plus-drama-ae.png",
        "mbciraq" to "united-arab-emirates/mbc-iraq-ae.png",
        "mbcmasr" to "united-arab-emirates/mbc-maser-ae.png",
        "mbcmasr1" to "united-arab-emirates/mbc-maser-ae.png",
        "mbcmasr2" to "united-arab-emirates/mbc-maser-2-ae.png",
        "mbcmax" to "united-arab-emirates/mbc-max-ae.png",
        // National Geographic
        "natgeoabudhabi" to "united-arab-emirates/national-geographic-abu-dhabi-ae.png",
        "nationalgeographicabudhabi" to "united-arab-emirates/national-geographic-abu-dhabi-ae.png",
    )

    private val countryPrefix = Regex("""^\s*[A-Za-z]{2,4}\s*[:|]""")
    private val quality = Regex("""\b(hd|fhd|uhd|sd|tv|extra|hevc)\b""")

    /** "MBC Drama+ HD" → "mbcplusdrama", "TELELIBAN TV" → "teleliban", "MBC 3 HD+" → "mbc3". */
    fun key(name: String): String? {
        if (countryPrefix.containsMatchIn(name)) return null // another country's channel ("RU: OTV")
        var s = name.lowercase().replace("drama+", "plusdrama").replace("+", " ")
        s = s.replace(quality, " ")
        return s.filter { it.isLetterOrDigit() }.takeIf { it.isNotEmpty() }
    }

    /** The real logo for this channel name, or null to keep the provider's picture. */
    fun forName(name: String): String? = key(name)?.let { byKey[it] }?.let { BASE + it }
}
