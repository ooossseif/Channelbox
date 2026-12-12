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
        // Sport and news
        "beinsports1" to "international/beinsports/old/stacked/bein-sports-1-int.png",
        "beinsports2" to "international/beinsports/old/stacked/bein-sports-2-int.png",
        "beinsports3" to "international/beinsports/old/stacked/bein-sports-3-int.png",
        "beinsports4" to "international/beinsports/old/stacked/bein-sports-4-int.png",
        "beinsports5" to "international/beinsports/old/stacked/bein-sports-5-int.png",
        "dubaisports1" to "united-arab-emirates/dubai-sports-tv-ae.png",
        "skynewsarabic" to "world-middle-east/sky-news-arabia-mea.png",
        "skynewsarabia" to "world-middle-east/sky-news-arabia-mea.png",
        "alhadath" to "united-arab-emirates/al-arabiya-al-hadath-ae.png",
        "alarabiya" to "united-arab-emirates/al-arabiya-ae.png",
        "france24arabic" to "international/france-24-int.png",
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

/**
 * Free TV guides (XMLTV) for the Lebanese, MBC and Nat Geo Abu Dhabi channels, added once on first
 * start (they can be removed in Settings → TV guide sources), and extra names that link a channel
 * to its guide when the provider's name differs ("ALJADEED TV HD" ~ "Al Jadeed").
 */
object KnownGuides {
    /** name → link. epgshare01 is rebuilt daily; elCinema (via daoudeddy/xmltv-epg) adds a few Lebanese channels. */
    val sources: List<Pair<String, String>> = listOf(
        "Arabic (epgshare01 AE)" to "https://epgshare01.online/epgshare01/epg_ripper_AE1.xml.gz",
        "Saudi (epgshare01 SA)" to "https://epgshare01.online/epgshare01/epg_ripper_SA2.xml.gz",
        "elCinema Arabic" to "https://github.com/daoudeddy/xmltv-epg/releases/latest/download/epg-elcinema-ar.xml",
    )

    private val aliases: Map<String, List<String>> = mapOf(
        "aljadeed" to listOf("Al Jadeed", "الجديد"),
        "mtvlebanon" to listOf("MTV Lebanon", "إم تي في"),
        "lbc" to listOf("LBC Sat"),
        "lbcsat" to listOf("LBC Sat"),
        "lbcinternational" to listOf("LBCI", "إل بي سي آي"),
        "almanar" to listOf("Al Manar", "Al-Manar", "المنار"),
        "almayadeen" to listOf("Al Mayadeen"),
        "teleliban" to listOf("Tele Liban", "تلفزيون لبنان"),
        "mbcmasr1" to listOf("MBC Masr", "MBC1 Masr"),
        "natgeoabudhabi" to listOf("National Geographic Abu Dhabi"),
    )

    /** Extra guide names to try for this channel. */
    fun extraNames(channelName: String): List<String> = KnownLogos.key(channelName)?.let { aliases[it] }.orEmpty()
}

/**
 * Personal exceptions for show pictures on channels named after a show: short channel names, a
 * channel whose show in the library is a different one, and a presenter's channel (any of his shows).
 */
object MyShows {
    val aliases: Map<String, String> = mapOf("طاش" to "طاش ما طاش")
    val noPoster: Set<String> = setOf("عمر")
    val anyStartingWith: Set<String> = setOf("رامز")
}
