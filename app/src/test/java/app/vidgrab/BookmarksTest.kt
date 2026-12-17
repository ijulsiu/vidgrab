package app.vidgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookmarkListTest {
    private fun list(vararg marks: Pair<String, String>) = BookmarkList().apply {
        marks.forEach { (u, f) -> items += Visit("https://$u", u, 0, f) }
    }

    private fun BookmarkList.order() = grouped().map { if (it is Visit) it.url.removePrefix("https://") else "[$it]" }

    @Test
    fun showsLooseBookmarksFirstThenFoldersAtoZ() {
        val l = list("a" to "Recipes", "b" to "", "c" to "cooking", "d" to "Recipes", "e" to "")
        assertEquals(listOf("b", "e", "[cooking]", "c", "[Recipes]", "a", "d"), l.order())
        assertEquals(listOf("cooking", "Recipes"), l.folders())
    }

    @Test
    fun movesWithinItsFolderOnly() {
        val l = list("a" to "R", "b" to "", "d" to "R")
        assertTrue(l.move("https://d", up = true)) // skips b, which is in no folder
        assertEquals(listOf("b", "[R]", "d", "a"), l.order())
        assertFalse(l.move("https://d", up = true)) // already first in R
        assertFalse(l.move("https://b", up = false)) // the only loose one
        l.toTop("https://a")
        assertEquals(listOf("b", "[R]", "a", "d"), l.order())
    }

    @Test
    fun foldersCanBeRenamedAndRemoved() {
        val l = list("a" to "R", "b" to "R", "c" to "")
        l.renameFolder("R", "Recipes")
        assertEquals(listOf("c", "[Recipes]", "a", "b"), l.order())
        l.deleteFolder("Recipes")
        assertEquals(listOf("a", "b", "c"), l.order())
        l.setFolder("https://c", "  Later ")
        assertEquals(listOf("Later"), l.folders())
    }
}
