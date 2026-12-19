package app.autplay.application.artist

import java.text.Normalizer
import java.util.Locale

private val spaces = Regex("[\\s\\p{Z}]+")
private const val site = """(?:https?://)?(?:www\.)?(?:muzmo\.ru|hitmos?(?:\.(?:ru|me|top|net|com|fm))?|lightaudio\.ru|mp3on\.net|zaycev\.net)/?"""
private val siteHint = Regex("muzmo|hitmo|lightaudio|mp3on|zaycev", RegexOption.IGNORE_CASE)
private val siteGroup = Regex("""\[\s*$site\s*]|\(\s*$site\s*\)""", RegexOption.IGNORE_CASE)
private val siteTag = "(?:${siteGroup.pattern}|$site)"
private const val siteJoin = """(?:\s*[,;|_]\s*|\s+[-–—]\s+|\s+)"""
private val siteEdges = Regex("""^(?:$siteTag(?:$siteJoin|$))+|(?:(?:$siteJoin)$siteTag)+$""", RegexOption.IGNORE_CASE)

private val siteBetween = Regex("""$siteJoin$siteTag(?=$siteJoin)""", RegexOption.IGNORE_CASE)

internal fun stripSourceSite(value: String): String {
    if (!siteHint.containsMatchIn(value)) return value
    val name = value.trim()
    val extension = audioExtension.find(name)?.value.orEmpty()
    val stem = name.removeSuffix(extension).replace(siteEdges, "").replace(siteBetween, "").replace(siteGroup, " ")
    return musicDisplayTitle(stem).let { if (it.isEmpty()) it else it + extension }
}
private val bandAlias = Regex("""25\s*(?:[/‐‑–—-]|\s)\s*17""")
private val bandInCredit = Regex("""(?<![\p{L}\p{N}_])25\s*(?:[/‐‑–—-]|\s)\s*17(?![\p{L}\p{N}_])""")
private val featuredJoin = Regex("""\s+(?:feat(?:uring)?|ft)\.?\s+""", RegexOption.IGNORE_CASE)
private const val enclosedGuest = """([(\[])\s*(?:feat(?:uring)?|ft)\.?\s+([^()\[\]]+)([)\]])"""
private val finalGuest = Regex(enclosedGuest + "$", RegexOption.IGNORE_CASE)
private val guestBlock = Regex("""$enclosedGuest(?=\s*(?:$|;|[(\[]))""", RegexOption.IGNORE_CASE)

private fun validGuest(match: MatchResult): Boolean =
    match.range.first > 0 && (match.groupValues[1] == "(") == (match.groupValues[3] == ")")

internal fun trailingGuest(credit: String): MatchResult? = finalGuest.find(credit)?.takeIf(::validGuest)

private val tsoiKinoCredit = Regex("""Виктор Цой\s*/\s*группа Кино""", RegexOption.IGNORE_CASE)
private val adjacentPartner = Regex("""^(25/17)\s*/\s*(.+)$|^(.+?)\s*/\s*(25/17)$""")

private val featuredCredit = Regex("""\b(?:feat(?:uring)?|ft)\.?\s+([^()\[\]]+)""", RegexOption.IGNORE_CASE)
private val creditBoundary = Regex("""[,;]|${featuredJoin.pattern}""", RegexOption.IGNORE_CASE)
private val guestSeparator = Regex("""\s*,\s*|\s+(?:&|and|x|×)\s+""", RegexOption.IGNORE_CASE)

private fun expandArtist(part: String, evidence: CommaArtistCredits?): List<String> {
    val name = part.trim().replace(bandInCredit, "25/17")
    if (evidence?.isVerifiedName(name) == true) return listOf(name)
    if (tsoiKinoCredit.matches(name)) return listOf("Виктор Цой", "Кино")
    val pair = adjacentPartner.matchEntire(name) ?: return listOf(name)
    return pair.groupValues.drop(1).filter { it.isNotEmpty() }
}

internal fun hasFeaturedCredit(name: String, vararg labels: String?, performers: List<String> = emptyList()): Boolean {
    val wanted = artistSearchKey(name)
    return labels.filterNotNull().any { label ->
        featuredCredit.findAll(label).any { match ->
            // Use the same names that generated the links. A band can contain "&" or commas.
            val evidence = performers.takeIf { it.isNotEmpty() }?.let { CommaArtistCredits(it, emptyList()) }
            val guests = StageCredits.guests(creditSpelling(match.groupValues[1]))
            val parts = guestArtists(guests, evidence).flatMap { guest ->
                if (evidence == null) guestSeparator.split(guest) else listOf(guest)
            }
            evidence?.isVerifiedName(label) != true &&
                parts.any { part -> expandArtist(part, evidence).any { artistSearchKey(it) == wanted } }
        }
    }
}

internal const val ARTIST_25_17_MBID = "3e7108b0-91a7-4599-8313-38594939c8b5"

internal fun musicDisplayTitle(raw: String): String =
    Normalizer.normalize(raw, Normalizer.Form.NFC).replace(spaces, " ").trim()

internal fun musicSearchKey(raw: String): String =
    musicDisplayTitle(Normalizer.normalize(raw, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
        .replace('’', '\'').replace('‘', '\'').replace('‐', '-').replace('‑', '-')
        .replace('–', '-').replace('—', '-')

internal fun artistDisplayName(raw: String): String {
    val name = musicDisplayTitle(raw)
    return if (bandAlias.matches(name)) "25/17" else name
}

internal fun creditSpelling(raw: String): String = musicDisplayTitle(raw).replace(bandInCredit, "25/17")

internal fun musicDisplayCredit(raw: String): String = StageCredits.display(creditSpelling(raw))

internal fun artistSearchKey(raw: String): String = musicSearchKey(raw).replace(bandInCredit, "25/17")

// Bare commas may belong to a band. A long list of complete stage names is
// stronger evidence than a pair or a sequence of single words.
private val fullStageName = Regex("""[\p{Lu}\p{Lt}][\p{L}\p{M}'’.-]+(?: [\p{Lu}\p{Lt}][\p{L}\p{M}'’.-]+)+""")

internal fun displayArtists(credit: String, commaArtists: CommaArtistCredits? = null): List<String> {
    if (credit.isNotBlank() && commaArtists?.isVerifiedName(credit) == true) return listOf(artistDisplayName(credit))
    val display = musicDisplayCredit(Normalizer.normalize(credit, Normalizer.Form.NFKC))
    // Resolve complete guest blocks before splitting the outer credits. A verified
    // guest can contain a semicolon that belongs to the name itself.
    val parts = buildList<String> {
        var start = 0
        if ('(' in display || '[' in display) for (block in guestBlock.findAll(display)) {
            if (!validGuest(block)) continue
            addAll(bareArtists(display.substring(start, block.range.first), commaArtists))
            addAll(guestArtists(block.groupValues[2], commaArtists))
            start = block.range.last + 1
        }
        addAll(bareArtists(display.substring(start), commaArtists))
    }
    return parts.flatMap { expandArtist(it, commaArtists) }
        .map(String::trim).filter(String::isNotEmpty).distinctBy(::musicSearchKey)
}

private fun guestArtists(credit: String, evidence: CommaArtistCredits?): List<String> {
    if (evidence?.isVerifiedName(credit) == true) return listOf(credit)
    return featuredJoin.split(credit).flatMap { group -> evidence?.guests(group) ?: group.split(',', ';') }
}

private fun bareArtists(display: String, commaArtists: CommaArtistCredits?): List<String> {
    if (display.isBlank()) return emptyList()
    val labels = commaArtists?.labels(display) ?: display.split(';')
    return labels.flatMap { label ->
        if (commaArtists?.isVerifiedName(label) == true) return@flatMap listOf(label)
        val parts = featuredJoin.split(label, limit = 2)
        val primary = parts.first().trim()
        val listed = commaArtists?.primaryNames(primary) ?: primary.split(',').map(String::trim)
        val finalPair = listed.last().split(" & ")
        val leads = when {
            commaArtists?.isVerifiedName(primary) == true -> listOf(primary)
            "25/17" in listed -> listed
            listed.size >= 3 && listed.all(fullStageName::matches) -> listed
            listed.size >= 3 && finalPair.size == 2 && commaArtists?.isVerifiedName(listed.last()) != true &&
                listed.all(String::isNotEmpty) &&
                finalPair.all(String::isNotBlank) -> listed.dropLast(1) + finalPair
            else -> commaArtists?.members(listed) ?: listOf(primary)
        }
        leads + parts.drop(1).flatMap { guest -> guestArtists(guest, commaArtists) }
    }
}

/** Uses independent names and recurring collaborations to resolve ambiguous legacy pairs. */
internal class CommaArtistCredits(verifiedNames: Collection<String>, credits: Collection<String>) {
    private val verified = verifiedNames.mapTo(hashSetOf(), ::artistSearchKey)
    private val guestWidths = verified.asSequence().filter { ',' in it || ';' in it }
        .groupBy({ it.substringBefore(',').substringBefore(';').trim() }, { name -> name.count { it == ',' || it == ';' } + 1 })
        .mapValues { (_, widths) -> widths.distinct().sortedDescending() }
    private val parsed = credits.asSequence().distinct().filterNot(::isVerifiedName)
        .flatMap { displayArtists(it).asSequence() }
        .map(::artistSearchKey).toSet()
    private val independent = verified + parsed.filterNot { ',' in it }
    private val recurringLeads = parsed.asSequence()
        .filterNot { it in verified }
        .map { it.split(',').map(String::trim) }
        .filter { it.size == 2 && it[0] in independent && it[1].isNotEmpty() && '&' !in it[1] }
        .groupingBy { it[0] }.eachCount().filterValues { it > 1 }.keys

    fun isVerifiedName(credit: String): Boolean = artistSearchKey(credit) in verified

    fun labels(credit: String): List<String> =
        if (';' !in credit || guestWidths.isEmpty()) credit.split(';') else splitNames(credit, outer = true)

    fun primaryNames(credit: String): List<String> =
        if (',' !in credit) listOf(credit) else splitNames(credit, outer = false).map(String::trim)

    // Match the longest known name first. Only external semicolons start a new credit.
    private fun splitNames(credit: String, outer: Boolean): List<String> {
        if (guestWidths.isEmpty()) return credit.split(',', ';')
        val cuts = creditBoundary.findAll(credit).map { it.range }.toList() + listOf(credit.length..credit.length)
        return buildList {
            var index = 0
            var start = 0
            var labelStart = 0
            while (index < cuts.size) {
                val key = artistSearchKey(credit.substring(start, cuts[index].first))
                val width = guestWidths[key].orEmpty().firstOrNull { count ->
                    index + count <= cuts.size && isVerifiedName(credit.substring(start, cuts[index + count - 1].first))
                } ?: 1
                index += width
                val end = cuts[index - 1]
                start = end.last + 1
                if (!outer || end.first == credit.length || credit[end.first] == ';') {
                    add(credit.substring(labelStart, end.first))
                    labelStart = start
                }
            }
        }
    }

    fun guests(credit: String): List<String> {
        if (isVerifiedName(credit)) return listOf(credit)
        // "&" and "and" also occur in band names. Require evidence for each partner.
        return splitNames(credit, outer = false).flatMap { item ->
            val parts = guestSeparator.split(item.trim())
            if (parts.size > 1 && !isVerifiedName(item) && parts.all { artistSearchKey(it) in independent }) parts
            else listOf(item)
        }
    }

    fun members(parts: List<String>): List<String>? {
        if (parts.size < 2 || parts.any(String::isBlank)) return null
        if (parts.size >= 3) return parts.takeIf { names -> names.all { artistSearchKey(it) in independent } }
        val lead = artistSearchKey(parts[0])
        val partner = artistSearchKey(parts[1])
        return parts.takeIf {
            lead in independent && (partner in independent || (lead in recurringLeads && '&' !in partner))
        }
    }
}

internal data class TrackNames(val title: String?, val artist: String?)

private val audioExtension = Regex("""\.(?:mp3|flac|m4a|aac|ogg|oga|opus|wav|aif|aiff|alac|wma|aifc)$""", RegexOption.IGNORE_CASE)
private val possibleDecoration = Regex("""[_@|–—\[\]()"”»-]""")
private const val premiereLabel =
    "(?:(?:официальная )?премьера (?:трека|песни|сингла|клипа)|официальная премьера|official track premiere)"
private const val videoLabel = "(?:официальное аудио|официальный видеоклип|лирик[-–—]видео|текст песни|видео с текстом)"
private const val promoLabel = "(?:новый трек|новая песня|новинка (?:19|20)[0-9]{2}|new song)"
private const val titleNoticeSeparator = """(?:\s*[–—|]\s*|\s+(?:-|//)\s+)"""
private val auditedTitleNotices = requireNotNull(TrackNames::class.java.getResourceAsStream("/autplay-title-notices.tsv"))
    .bufferedReader(Charsets.UTF_8).useLines { lines ->
        lines.map { it.split('\t', limit = 2) }.groupBy({ it[0] }, { it[1] })
    }

private fun titleNoticePattern(rules: List<String>, allowMixedGroups: Boolean): Regex {
    val label = rules.joinToString("|", "(?:", ")")
    val groupSeparator = """(?:\s*[/|,]\s*|$titleNoticeSeparator)"""
    val group = if (allowMixedGroups) """$label(?:$groupSeparator$label)*""" else label
    return Regex(
        """(?:$titleNoticeSeparator)?(?:\(\s*$group\s*[!.]*\s*\)|\[\s*$group\s*[!.]*\s*])|""" +
            """(?:$titleNoticeSeparator$label|(?:\s*-\s*|\s+)$premiereLabel|(?<leadingPremiere>^$premiereLabel))""" +
            """\s*[!.]*(?:\s*\|(?=\s*$))?(?=\s*(?:$|[\[(]|$titleNoticeSeparator))""",
        RegexOption.IGNORE_CASE,
    )
}

private val sourceTitleNotices = listOf(premiereLabel, videoLabel, promoLabel) + auditedTitleNotices.getValue("source")
private val titleNotice = titleNoticePattern(sourceTitleNotices, allowMixedGroups = false)
private val displayTitleNotice = titleNoticePattern(
    sourceTitleNotices + auditedTitleNotices.getValue("display"), allowMixedGroups = true,
)
private val encodedSeparator = Regex("_[-–—]_")
private val channelVideoCredit = Regex(
    """\s+[-–—|]\s*HC WORLDWIDE\s*\(OFFICIAL (?:FULL HD|HD|4K) VERSION HCWW\)\s*$""", RegexOption.IGNORE_CASE)
private val explicitVideoCredit = Regex(
    """([\[(])(uncensored|censored|explicit|clean)\s+official\s+(?:music\s+)?video([\])])""", RegexOption.IGNORE_CASE)
// A bare @handle can be part of a title. Only a known venue or explicit live label identifies a show.
private val venueCredit = Regex("""\s+(?:live\s+@\s*([^@|()\[\]]{1,80})|@\s*(16\s+тонн))$""", RegexOption.IGNORE_CASE)
private val sessionCredit = Regex(
    """(?:\s*[|–—]\s*|\s+-\s+|\s*([(\[])\s*)((?:[\p{L}\p{N}][\p{L}\p{N} '&’.-]{0,60}\s+)?(?:session|ssesion)s?)\s*([)\]]?)$""", RegexOption.IGNORE_CASE)
private val misspelledSession = Regex("""\bssesions?$""", RegexOption.IGNORE_CASE)

internal fun sessionTitle(value: String): String = sessionCredit.replace(value) { match ->
    val (opening, session, closing) = match.destructured
    val expectedClose = when (opening) { "(" -> ")"; "[" -> "]"; else -> "" }
    if (match.range.first == 0 || expectedClose != closing) match.value
    else " (" + session.replace(misspelledSession) { if (it.value.endsWith("s", true)) "Sessions" else "Session" } + ")"
}
private val titleSeparator = Regex("""\s+[-–—]\s+|_[-–—]_""")
private val unknownCredit = setOf("unknown artist", "<unknown>")
internal fun isPlaceholderArtist(artist: String?): Boolean = artist?.let(::artistSearchKey) in unknownCredit

private val versionOnlyLabel = Regex(
    """(?:live(?: version| session| performance| (?:at|in|from|on) .+)?|""" +
        """(?:acoustic|instrumental|demo|radio edit)(?: version)?|(?:.+ )?remix|""" +
        """(?:\d{4} )?remaster(?:ed)?(?: \d{4})?|(?:part|pt\.?) [0-9ivx]+)""",
    RegexOption.IGNORE_CASE,
)
private val snakeWord = Regex("""[\p{L}\p{N}]+(?:[-’'][\p{L}\p{N}]+)*""")
private const val officialNotice = "(?:official (?:music video|audio|video|lyrics? video|visualizer)|mood video|официальный клип|официальное видео)"
private const val noticeDetail = """(?:19|20)\d{2}|remaster(?:ed)?(?: \d{4})?|hd|4k|with lyrics|feat\.? [^\[\]()]+"""
private val groupNotice = Regex(
    """(?:\s+[|–—-]\s*)?([\[(])\s*""" + officialNotice +
        """(?:\s*[-–—/|:,]\s*([^\[\]()]+?)|\s+(""" + noticeDetail + """))?\s*!?\s*([\])])""", RegexOption.IGNORE_CASE)
private val groupNoticeAfterDetail = Regex("""([\[(])\s*([^\[\]()]+?)\s*(?:[/|,]|\s[-–—]\s)\s*""" +
    officialNotice + """\s*([\])])""", RegexOption.IGNORE_CASE)
private val separateNotice = Regex("""(?:\s+[-–—]\s*|\s*\|\s*|(?<=[)\]"”»])\s+)""" + officialNotice +
    """(?:\s+((?:19|20)\d{2}))?(?:\s+(?:HD|4K))?(?:\s*\|(?=\s*$))?(?=\s*(?:$|[\[(|]|\s[-–—]\s))""", RegexOption.IGNORE_CASE)

private fun retainedNoticeDetail(match: MatchResult): String {
    val groups = match.groupValues
    val open = groups[1]
    val close = groups.last()
    if ((open == "(") != (close == ")")) return match.value
    val detail = groups.subList(2, groups.lastIndex).firstOrNull { it.isNotBlank() }?.trim()
    return if (detail == null || detail.lowercase(Locale.ROOT) in setOf("hd", "4k", "with lyrics")) " "
        else " $open$detail$close "
}

internal fun isAudioFilename(name: String): Boolean = audioExtension.containsMatchIn(name.trim())

private fun unpackWords(label: String): String {
    if ('_' !in label) return label
    val words = label.split('_')
    if (words.size < 2 || words.any { !snakeWord.matches(it) && it.lowercase(Locale.ROOT) !in setOf("feat.", "ft.") }) return label
    if (words.size == 2 && words.any { word ->
        word.length < 2 || !word.all(Char::isLetter) || word.all(Char::isUpperCase)
    }) return label
    return if (words.count { it.any(Char::isLetter) } >= 2) words.joinToString(" ") else label
}

private val captionedLyrics = Regex(
    """(\(\s*lyrics?\s*\)|\[\s*lyrics?\s*])\s*\[\s*cc\s*]""", RegexOption.IGNORE_CASE,
)

private fun stripTitleNotices(title: String, pattern: Regex = titleNotice): String {
    val normalized = musicDisplayTitle(title)
    var current = normalized
    while (true) {
        val withoutCaptionTag = captionedLyrics.replace(current) { it.groupValues[1] }
        val stripped = musicDisplayTitle(pattern.replace(withoutCaptionTag) { match ->
            if (match.groups["leadingPremiere"] != null) match.value else " "
        })
        if (stripped.isEmpty()) return title
        if (stripped == current) return if (current == normalized) title else current
        current = stripped
    }
}

private fun sourceNames(raw: String?, artist: String?, inferArtist: Boolean): TrackNames {
    val name = raw?.let(::musicDisplayTitle)?.let(::stripSourceSite)?.takeIf { it.isNotEmpty() }
    var credit = artist?.let(::stripSourceSite)?.takeIf { it.isNotBlank() }?.let(::musicDisplayCredit)
    if (name.isNullOrEmpty()) return TrackNames(name, credit)
    val file = isAudioFilename(name)
    var stage = StageCredits.single(credit) ?: StageCredits.declared(artist)
    var stem = if (file) stripSourceSite(musicDisplayTitle(name.replace(audioExtension, "").replace('_', ' '))) else name
    if (stem.isEmpty()) return TrackNames(null, credit)
    if (!file && encodedSeparator.containsMatchIn(stem)) {
        stem = stem.split(encodedSeparator).joinToString(" - ", transform = ::unpackWords)
    }
    val withoutLabels = stripTitleNotices(stem)
    if (withoutLabels != stem && (credit == null ||
            (stage?.matches(withoutLabels) != true && artistSearchKey(withoutLabels) != artistSearchKey(credit)))
    ) {
        stem = withoutLabels
    }
    if (stage == null && !file && !possibleDecoration.containsMatchIn(name)) return TrackNames(sourceEditTitle(stem), credit)
    stem = stem.replace(channelVideoCredit, "").ifEmpty { stem }
    stem = explicitVideoCredit.replace(stem) { it.groupValues[1] + it.groupValues[2] + it.groupValues[3] }
    val groups = groupNoticeAfterDetail.replace(groupNotice.replace(stem, ::retainedNoticeDetail), ::retainedNoticeDetail)
    val withoutNotice = separateNotice.replace(groups) { match ->
        match.groups[1]?.value?.let { " ($it) " } ?: " "
    }
    stem = musicDisplayTitle(withoutNotice).ifEmpty { stem }
    val creditKey = credit?.let(::artistSearchKey)
    val untagged = creditKey in unknownCredit
    var known = creditKey?.takeIf { it.isNotBlank() && !untagged }
    while (true) {
        val separator = titleSeparator.find(stem) ?: break
        val prefix = stem.substring(0, separator.range.first)
        val rest = stem.substring(separator.range.last + 1)
        val matches = known != null && (stage?.matches(prefix) == true || artistSearchKey(StageCredits.display(prefix)) == known || artistSearchKey(StageCredits.display(unpackWords(prefix))) == known)
        val infer = known == null && inferArtist && !titleSeparator.containsMatchIn(rest) &&
            (file || (untagged && prefix.any(Char::isLetter) && !versionOnlyLabel.matches(rest)))
        if (prefix.isEmpty() || rest.isEmpty() || !(matches || infer)) break
        if (infer) {
            credit = musicDisplayCredit(prefix)
            stage = StageCredits.single(credit)
            known = artistSearchKey(credit)
        }
        stem = rest
    }
    if (!file && artistSearchKey(stem) != known) stem = unpackWords(stem)
    val cleanTitle = stage?.trimTitle(stem)
        ?: credit?.takeIf { known != null }?.let { trimRepeatedCredit(stem, it) } ?: stem
    val performance = venueCredit.replace(cleanTitle) { " (Live at " + (it.groups[1] ?: it.groups[2])!!.value + ")" }
    return TrackNames(sourceEditTitle(sessionTitle(performance)), credit)
}

internal fun trackNames(
    rawTitle: String?, artist: String?, title: String? = rawTitle,
    hasTitle: Boolean = false, hasArtist: Boolean = false, cleanSourceTitle: Boolean = false, cleanSourceArtist: Boolean = false,
    projectedSourceTitle: Boolean = false,
    displayOnly: Boolean = false,
): TrackNames {
    val inferArtist = !hasArtist || artist.isNullOrBlank() || cleanSourceArtist
    val fallback = sourceNames(rawTitle, artist, inferArtist)
    val source = when {
        !hasTitle -> fallback
        !cleanSourceTitle || title == null -> TrackNames(
            if (projectedSourceTitle) title?.let(::stripTitleNotices) else title,
            fallback.artist,
        )
        title == rawTitle -> fallback
        else -> sourceNames(title, artist, inferArtist)
    }
    val names = source.copy(artist = if (hasArtist && !cleanSourceArtist) artist else
        source.artist?.takeUnless { artistSearchKey(it) in unknownCredit } ?: fallback.artist)
    val credited = if (hasTitle && !cleanSourceTitle) names else names.withFeaturedArtists(!hasArtist || cleanSourceArtist)
    return if (displayOnly && (!hasTitle || cleanSourceTitle || projectedSourceTitle)) {
        credited.copy(title = credited.title?.let { stripTitleNotices(it, displayTitleNotice) })
    } else credited
}
