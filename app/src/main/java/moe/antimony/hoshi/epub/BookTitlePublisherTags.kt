package moe.antimony.hoshi.epub

import java.io.File

data class BookTitleTagCleanupCandidate(
    val bookId: String,
    val root: File,
    val beforeTitle: String,
    val afterTitle: String,
)

data class BookTitleTagCleanupFailure(
    val title: String,
    val reason: String,
)

data class BookTitleTagCleanupResult(
    val updatedCount: Int,
    val skippedCount: Int = 0,
    val failures: List<BookTitleTagCleanupFailure> = emptyList(),
)

/**
 * Returns this EPUB title without store edition tags and publisher label tags, such as
 * `【電子特別版】`, `(電撃文庫)` or `BOOK☆WALKER限定特典`, or `null` when nothing was removed
 * or only tags remain.
 *
 * Bracketed text is removed only when it names an edition/store bonus or ends in a label
 * suffix, so volume markers such as `(1)`, `（上）` and titles such as `【推しの子】` are kept.
 */
internal fun String.withoutPublisherTags(): String? {
    var stripped = this
    // Loop bracket stripping so nested tags such as `【電子限定版 (特典SS付き)】` collapse cleanly.
    repeat(MAX_BRACKET_PASSES) {
        val next = BRACKET_TAG_PATTERN.replace(stripped, "")
        if (next == stripped) return@repeat
        stripped = next
    }
    stripped = LOOSE_TAG_PATTERN.replace(stripped, "")
    if (stripped == this) return null
    return stripped
        .replace(TITLE_WHITESPACE_RUN, " ")
        .trim()
        .takeIf { it.isNotEmpty() && it != trim() }
}

/**
 * Resolves `renamedTitle` when importing an EPUB into a book directory that may already hold
 * synced metadata (e.g. a cloud placeholder). Preserves an existing rename or synced display
 * title that differs from the EPUB title; otherwise strips publisher tags from [epubTitle].
 */
internal fun resolveImportedRenamedTitle(epubTitle: String, previous: BookMetadata?): String? =
    previous?.renamedTitle?.takeIf { it.isNotBlank() }
        ?: previous?.title?.takeIf { it.isNotBlank() && it != epubTitle }
        ?: epubTitle.withoutPublisherTags()

/**
 * Resolves `(cleanedDisplayTitle, nextRenamedTitle)` for an already-imported book without mutating
 * [BookMetadata.title]. Returns `null` when [BookMetadata.displayTitle] has no removable tags;
 * clears `renamedTitle` to `null` if the cleaned title matches [BookMetadata.title].
 */
internal fun BookMetadata.cleanedRenamedTitleOrNull(): Pair<String, String?>? {
    val current = displayTitle.takeIf { it.isNotBlank() } ?: return null
    val cleaned = current.withoutPublisherTags() ?: return null
    val nextRenamedTitle = cleaned.takeUnless { it == title }
    return cleaned to nextRenamedTitle
}

internal fun BookEntry.publisherTagCleanupCandidate(): BookTitleTagCleanupCandidate? {
    val (afterTitle, _) = metadata.cleanedRenamedTitleOrNull() ?: return null
    return BookTitleTagCleanupCandidate(
        bookId = metadata.id,
        root = root,
        beforeTitle = metadata.displayTitle,
        afterTitle = afterTitle,
    )
}

private const val MAX_BRACKET_PASSES = 4

private const val BRACKET_CHARACTERS = """【】〈〉〔〕《》\[\]［］()（）"""
private const val BRACKET_INNER = "[^$BRACKET_CHARACTERS]*"

// Words that mark a store edition or bonus content rather than part of the work's title.
private const val EDITION_KEYWORD =
    """(?:電子(?:書籍)?(?:版|特|限定|オリジナル)|特典|限定|特別版|特装版|書き下ろし|書下ろし|描き下ろし|小冊子|BOOK\s*[☆★]?\s*WALKER)"""

// Publisher label suffixes, optionally followed by a Latin series marker such as MF文庫J.
private const val LABEL_SUFFIX =
    """(?:文庫|ノベル[スズ]?|ブックス|BOOKS|ラノベ|新文芸|サーガフォレスト|コミックス|COMICS|NOVELS?)[A-Za-zＡ-Ｚａ-ｚ]*"""

private val BRACKET_PAIRS = listOf(
    "【" to "】",
    "〈" to "〉",
    "〔" to "〕",
    "《" to "》",
    """[\[［]""" to """[\]］]""",
    "[(（]" to "[)）]",
)

private const val TAG_SEPARATOR = """[-–—/／:：]"""

private val LOOSE_TAG_BODY = listOf(
    """(?:小冊子|特典|SS|ドラマCD)付き?特装版""",
    """BOOK\s*[☆★]?\s*WALKER\s*(?:限定(?:特典|版)?(?:付き|付)?|special\s+edition|スペシャルエディション)""",
    """電子(?:書籍)?(?:限定)?(?:特別|特装)版""",
    """電子(?:書籍)?(?:限定)?(?:(?:書き下ろし|書下ろし|描き下ろし)SS|特典)(?:付き|付)?""",
).joinToString("|")

private val TITLE_WHITESPACE_RUN = Regex("""[\s\u00A0\u3000]+""")

private val BRACKET_TAG_PATTERN: Regex = run {
    val bracketBodies = "(?:$BRACKET_INNER$EDITION_KEYWORD$BRACKET_INNER|$BRACKET_INNER$LABEL_SUFFIX\\s*)"
    Regex(
        BRACKET_PAIRS.joinToString("|") { (open, close) -> "$open$bracketBodies$close" },
        RegexOption.IGNORE_CASE,
    )
}

// Match an optional separator before a loose tag, or a trailing separator when the tag is at the start.
private val LOOSE_TAG_PATTERN = Regex(
    """^\s*(?:$LOOSE_TAG_BODY)(?:\s*$TAG_SEPARATOR\s*)?|(?:\s*$TAG_SEPARATOR\s*)?(?:$LOOSE_TAG_BODY)""",
    RegexOption.IGNORE_CASE,
)
