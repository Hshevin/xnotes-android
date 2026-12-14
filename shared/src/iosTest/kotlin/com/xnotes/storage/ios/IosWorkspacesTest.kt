package com.xnotes.storage.ios

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import okio.Path
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import kotlin.test.*

class IosWorkspacesTest {
    private val fs = KFiles.system
    private val base = fs.canonicalize(KFiles.tempDirectory()) / Uuids.random()
    private val docs = base / "App" / "Documents"
    private val privateDir = base / "App" / "Library"
    private val first = base / "Cloud" / "one"
    private val second = base / "two"
    private val suite = Uuids.random()
    private val defaults = NSUserDefaults(suiteName = suite)
    private fun url(path: Path) = NSURL.fileURLWithPath(path.toString(), isDirectory = true)

    // Use Foundation to encode and resolve real bookmark bytes. A simulator test executable has no picker grant.
    private class Grants : WorkspaceBookmarks() {
        var starts = 0
        var stops = 0
        var created = 0
        var revoked = false
        var stale = false
        var invalid = false
        override fun start(url: NSURL): Boolean {
            if (revoked) return false
            starts++
            return true
        }
        override fun stop(url: NSURL) { stops++ }
        override fun create(url: NSURL): NSData? {
            created++
            return super.create(url)
        }
        override fun resolve(data: NSData): Pair<NSURL, Boolean>? {
            if (invalid) return null
            val (url, old) = super.resolve(data) ?: return null
            return url to (old || stale)
        }
    }

    private val grants = Grants()
    private fun folders() = IosWorkspaces(defaults, docs, privateDir, grants)

    @BeforeTest fun setup() { listOf(docs, privateDir, first, second).forEach(fs::createDirectories) }
    @AfterTest fun cleanup() {
        defaults.removePersistentDomainForName(suite)
        fs.deleteRecursively(base)
        assertEquals(grants.starts, grants.stops)
    }

    @Test fun roundTripRefreshesStaleBookmarkAndReleasesOnSwitchAndForget() {
        val id = folders().use {
            assertTrue(it.current.builtIn)
            assertEquals(AddResult.ADDED, it.add(url(first)))
            assertTrue(it.current.builtIn)
            val id = it.all().last().id
            assertTrue(it.switch(id))
            assertEquals(1, grants.starts - grants.stops)
            id
        }
        grants.stale = true
        val before = grants.created
        folders().use {
            assertFalse(it.restoreFailed)
            assertEquals(id, it.current.id)
            assertEquals(first, it.current.root)
            assertTrue(grants.created > before)
            grants.stale = false
            assertEquals(AddResult.ADDED, it.add(url(second)))
            it.prepareSwitch(it.all().last().id)!!.use { assertEquals(2, grants.starts - grants.stops) }
            assertEquals(id, it.current.id)
            assertTrue(it.switch(it.all().last().id))
            assertEquals(1, grants.starts - grants.stops)
            it.forget(it.current.id)
            assertTrue(it.current.builtIn)
            assertEquals(grants.starts, grants.stops)
            assertTrue(fs.exists(second))
            assertEquals(listOf(docs, first), it.all().map { folder -> folder.root })
        }
    }

    @Test fun failedSwitchPreservesGrantAndUnresolvableLastSelectionFallsBack() {
        var denied: Path? = null
        IosWorkspaces(defaults, docs, privateDir, grants) { it != denied }.use {
            denied = first
            assertEquals(AddResult.NOT_WRITABLE, it.add(url(first)))
            denied = null
            assertEquals(AddResult.ADDED, it.add(url(first)))
            assertEquals(AddResult.ADDED, it.add(url(second)))
            assertTrue(it.switch(it.all()[1].id))
            val old = it.current
            val target = it.all()[2].id
            denied = second
            assertFalse(it.switch(target))
            denied = null
            grants.revoked = true
            assertFalse(it.switch(target))
            grants.revoked = false
            grants.invalid = true
            assertFalse(it.switch(target))
            assertSame(old, it.current)
            assertEquals(1, grants.starts - grants.stops)
        }
        folders().use {
            assertTrue(it.restoreFailed)
            assertTrue(it.current.builtIn)
            assertEquals(3, it.all().size)
            grants.invalid = false
            assertTrue(it.switch(it.all()[1].id))
        }
    }

    @Test fun sameIdentityAndNestedTreesCannotBeRegisteredTwice() {
        val alias = base / "alias"
        fs.createSymlink(alias, first)
        folders().use {
            assertEquals(AddResult.ADDED, it.add(url(first)))
            assertEquals(AddResult.ALREADY, it.add(url(alias)))
            assertEquals(AddResult.ALREADY, it.add(url(docs)))
            for (path in listOf(first / "inside", first.parent!!, docs / "child", docs.parent!!, privateDir, privateDir / "nested")) {
                fs.createDirectories(path)
                assertEquals(AddResult.OVERLAPS, it.add(url(path)))
            }
            assertEquals(AddResult.UNAVAILABLE, it.add(url(base / "missing")))
            assertEquals(2, it.all().size)
        }
    }

    @Test fun listingDoesNotOpenOrDuplicateCloudPlaceholders() {
        val placeholder = first / ".book.xnote.icloud"
        fs.write(placeholder) { writeUtf8("provider metadata") }
        assertTrue(listIosDocuments(first).single().placeholder)
        assertEquals(first / "book.xnote", listIosDocuments(first).single().path)
        fs.write(first / "book.xnote") { writeUtf8("available") }
        assertFalse(listIosDocuments(first).single().placeholder)
        assertTrue(listIosDocuments(first / "gone").isEmpty())
    }
}
