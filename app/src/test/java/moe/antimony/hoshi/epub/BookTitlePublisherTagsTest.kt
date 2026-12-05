package moe.antimony.hoshi.epub

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookTitlePublisherTagsTest {
    @Test
    fun removesEditionAndLabelTagsWrittenAroundTheTitle() {
        val title = "ソードアート・オンライン1 アインクラッド"
        val tags = listOf(
            "【電子特別版】",
            "(電撃の新文芸)",
            "(MF文庫J)",
            "【電子特典付き】",
            "(電撃文庫)",
            "（サーガフォレスト）",
            "(オーバーラップ文庫)",
            "【電子書籍限定書き下ろしSS付き】",
            "(イーデスブックス)",
            "(カドカワBOOKS)",
            "(TOブックスラノベ)",
            "【BOOK☆WALKER限定】",
            "(GCノベルズ)",
            "小冊子付き特装版",
            "(角川スニーカー文庫)",
            "(ガガガ文庫)",
            "BOOK☆WALKER限定特典",
            "(アース・スターノベル)",
            "(講談社ノベルス)",
            "(富士見ファンタジア文庫)",
            "BOOK☆WALKER special edition",
            "〈電子特別版〉",
            "(PASH! ブックス)",
        )

        for (tag in tags) {
            assertEquals(tag, title, "$title $tag".withoutPublisherTags())
            assertEquals(tag, title, "$title$tag".withoutPublisherTags())
            assertEquals(tag, title, "$tag $title".withoutPublisherTags())
        }
    }

    @Test
    fun removesSeveralTagsAndCollapsesTheRemainingSpaces() {
        assertEquals(
            "魔法科高校の劣等生(1) 入学編〈上〉",
            "魔法科高校の劣等生(1)　入学編〈上〉 【電子特典付き】 (電撃文庫)".withoutPublisherTags(),
        )
        assertEquals(
            "本好きの下剋上 第五部 女神の化身XII",
            "本好きの下剋上 第五部 女神の化身XII（TOブックスラノベ） BOOK★WALKER special edition".withoutPublisherTags(),
        )
        assertEquals("ゼロから始める異世界生活 1", "ゼロから始める異世界生活 1 (mf文庫j)".withoutPublisherTags())
    }

    @Test
    fun removesNestedBracketsBareSsBonusesAndAdjacentSeparators() {
        assertEquals(
            "無職転生 1",
            "無職転生 1 【電子限定版 (特典SS付き)】".withoutPublisherTags(),
        )
        assertEquals(
            "転生したらスライムだった件 1",
            "転生したらスライムだった件 1 電子書籍限定書き下ろしSS付き".withoutPublisherTags(),
        )
        assertEquals(
            "転生したらスライムだった件 1",
            "転生したらスライムだった件 1 - BOOK☆WALKER限定特典".withoutPublisherTags(),
        )
        assertEquals(
            "転生したらスライムだった件 1",
            "転生したらスライムだった件 1／小冊子付き特装版".withoutPublisherTags(),
        )
        assertEquals(
            "転生したらスライムだった件 1",
            "BOOK☆WALKER限定特典 - 転生したらスライムだった件 1".withoutPublisherTags(),
        )
    }

    @Test
    fun keepsVolumeMarkersAndBracketedTitleText() {
        listOf(
            "本好きの下剋上（上）",
            "Re:ゼロから始める異世界生活 (1)",
            "【推しの子】 1",
            "〈物語〉シリーズ セカンドシーズン",
            "銀河英雄伝説 (新装版)",
            "冒険記 (ダークフォレスト)",
            "ダンジョン飯",
        ).forEach { title ->
            assertNull(title, title.withoutPublisherTags())
        }
    }

    @Test
    fun keepsTitlesThatOnlyContainTags() {
        assertNull("【電子特別版】".withoutPublisherTags())
        assertNull(" (電撃文庫) ".withoutPublisherTags())
    }

    @Test
    fun resolveImportedRenamedTitlePreservesSyncedOrCustomTitlesAndStripsOtherwise() {
        val tagged = "ソードアート・オンライン1 【電子特別版】 (電撃文庫)"
        val clean = "ソードアート・オンライン1"

        // Fresh local import strips publisher tags.
        assertEquals(clean, resolveImportedRenamedTitle(tagged, previous = null))
        assertNull(resolveImportedRenamedTitle(clean, previous = null))

        // Cloud placeholder synced from another device already holds the clean title in `title`.
        val syncedPlaceholder = BookMetadata(
            id = "id-1",
            title = clean,
            folder = tagged,
            lastAccess = 0.0,
            renamedTitle = null,
        )
        assertEquals(clean, resolveImportedRenamedTitle(tagged, previous = syncedPlaceholder))

        // Explicit rename on an existing book is preserved.
        val customRenamed = syncedPlaceholder.copy(title = tagged, renamedTitle = "SAO 1")
        assertEquals("SAO 1", resolveImportedRenamedTitle(tagged, previous = customRenamed))

        // Legacy placeholder with identical tagged title and no rename still gets stripped.
        val legacyPlaceholder = syncedPlaceholder.copy(title = tagged, renamedTitle = null)
        assertEquals(clean, resolveImportedRenamedTitle(tagged, previous = legacyPlaceholder))
    }

    @Test
    fun cleanedRenamedTitleOrNullHandlesUnrenamedCustomAndRedundantTitles() {
        val tagged = "ソードアート・オンライン1 【電子特別版】 (電撃文庫)"
        val clean = "ソードアート・オンライン1"

        // Unrenamed tagged book sets renamedTitle to cleaned display title.
        val unrenamedTagged = BookMetadata(id = "1", title = tagged, lastAccess = 0.0)
        assertEquals(clean to clean, unrenamedTagged.cleanedRenamedTitleOrNull())

        // Clean book and clean custom rename are untouched.
        assertNull(BookMetadata(id = "2", title = clean, lastAccess = 0.0).cleanedRenamedTitleOrNull())
        assertNull(
            BookMetadata(id = "3", title = tagged, renamedTitle = "SAO 1", lastAccess = 0.0)
                .cleanedRenamedTitleOrNull(),
        )
        // Whitespace-only difference without tags is untouched.
        assertNull(
            BookMetadata(id = "4", title = clean, renamedTitle = "$clean ", lastAccess = 0.0)
                .cleanedRenamedTitleOrNull(),
        )
        // Tags-only displayTitle is untouched.
        assertNull(
            BookMetadata(id = "5", title = "【電子特別版】", lastAccess = 0.0)
                .cleanedRenamedTitleOrNull(),
        )

        // Tagged custom rename clears renamedTitle to null if cleaning brings it back to `title`.
        val taggedRenameMatchingOriginal = BookMetadata(
            id = "6",
            title = clean,
            renamedTitle = "$clean (電撃文庫)",
            lastAccess = 0.0,
        )
        assertEquals(clean to null, taggedRenameMatchingOriginal.cleanedRenamedTitleOrNull())

        // Tagged custom rename keeps non-null renamedTitle when `title` still has tags.
        val taggedRenameDifferentTitle = BookMetadata(
            id = "7",
            title = tagged,
            renamedTitle = "SAO 1 【電子特典付き】",
            lastAccess = 0.0,
        )
        assertEquals("SAO 1" to "SAO 1", taggedRenameDifferentTitle.cleanedRenamedTitleOrNull())

        // Candidate projection carries bookId, root, beforeTitle, and afterTitle.
        val root = File("/tmp/books/sao")
        assertEquals(
            BookTitleTagCleanupCandidate(
                bookId = "1",
                root = root,
                beforeTitle = tagged,
                afterTitle = clean,
            ),
            BookEntry(root = root, metadata = unrenamedTagged).publisherTagCleanupCandidate(),
        )
        assertNull(
            BookEntry(root = root, metadata = BookMetadata(id = "2", title = clean, lastAccess = 0.0))
                .publisherTagCleanupCandidate(),
        )
    }
}
