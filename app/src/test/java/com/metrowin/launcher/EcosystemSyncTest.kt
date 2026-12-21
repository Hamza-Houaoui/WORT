package com.metrowin.launcher

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.metrowin.launcher.ecosystem.EcosystemBackup
import com.metrowin.launcher.ecosystem.SyncTombstones
import com.metrowin.launcher.notes.Note
import com.metrowin.launcher.wallet.Card
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EcosystemSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun card(id: String, updated: Long, lastUsed: Long = 0L, created: Long = 0L) =
        Card(id = id, name = id, code = "1234", updated = updated, lastUsed = lastUsed, created = created)

    private fun note(id: String, updated: Long, pinned: Boolean = false) =
        Note(id = id, title = id, updated = updated, pinned = pinned)

    @Test
    fun tombstonesRecordExpireOnlyBehindTheirTimeAndClear() {
        val ns = "test-wallet-${System.nanoTime()}"
        val t1 = System.currentTimeMillis() - 10_000L
        val t2 = t1 + 5_000L
        SyncTombstones.recordDeleted(context, ns, listOf("a", "b"), t1)
        SyncTombstones.recordDeleted(context, ns, listOf("a"), t2)
        SyncTombstones.recordDeleted(context, ns, listOf("c", " "), t1 - 1_000L)

        val snapshot = SyncTombstones.snapshot(context, ns)
        assertEquals(t2, snapshot["a"])
        assertEquals(t1, snapshot["b"])
        assertEquals(t1 - 1_000L, snapshot["c"])

        assertTrue(SyncTombstones.isDeleted(snapshot, "a", t2))
        assertTrue(SyncTombstones.isDeleted(snapshot, "a", t2 - 1L))
        assertFalse(SyncTombstones.isDeleted(snapshot, "a", t2 + 1L))
        assertFalse(SyncTombstones.isDeleted(snapshot, "missing", t2))

        SyncTombstones.clearDeleted(context, ns, listOf("a", "missing"))
        assertFalse(SyncTombstones.isDeleted(context, ns, "a", t2))
        assertEquals(t1, SyncTombstones.deletedAt(context, ns, "b"))

        val merged = JSONObject("""{"$ns":{"b":${t2 + 100L}}}""")
        SyncTombstones.mergeJson(context, merged)
        assertEquals(t2 + 100L, SyncTombstones.snapshot(context, ns)["b"])
        SyncTombstones.clearDeleted(context, ns, listOf("b", "c"))
    }

    @Test
    fun walletRestoreMergeDropsTombstonedCardsButKeepsNewerOnes() {
        val existing = listOf(card("old", 100L), card("kept", 100L), card("updated", 100L))
        val incoming = listOf(card("updated", 200L), card("added", 300L))
        val tombstones = mapOf("old" to 150L, "updated" to 150L, "added" to 350L)

        val merged = EcosystemBackup.mergeWalletCardsForRestore(existing, incoming, tombstones)
        assertEquals(listOf("kept", "updated"), merged.map { it.id })
        assertEquals(200L, merged.first { it.id == "updated" }.updated)

        // A tombstone not newer than the item (an item changed after deletion) does not hide it.
        val newer = EcosystemBackup.mergeWalletCardsForRestore(listOf(card("a", 500L)), emptyList(), mapOf("a" to 400L))
        assertEquals(listOf("a"), newer.map { it.id })
        // The item timestamp is the newest of updated, lastUsed and created.
        val used = EcosystemBackup.mergeWalletCardsForRestore(
            listOf(card("a", 100L, lastUsed = 600L)),
            emptyList(),
            mapOf("a" to 500L),
        )
        assertEquals(listOf("a"), used.map { it.id })
    }

    @Test
    fun notesRestoreMergeDropsTombstonedNotesButKeepsNewerOnes() {
        val existing = listOf(note("old", 100L), note("kept", 100L), note("updated", 100L))
        val incoming = listOf(note("updated", 200L, pinned = true), note("added", 300L))
        val tombstones = mapOf("old" to 150L, "updated" to 150L, "added" to 300L)

        val merged = EcosystemBackup.mergeNotesForRestore(existing, incoming, tombstones)
        assertEquals(listOf("kept", "updated"), merged.map { it.id })
        assertTrue(merged.first { it.id == "updated" }.pinned)

        val newer = EcosystemBackup.mergeNotesForRestore(listOf(note("a", 500L)), emptyList(), mapOf("a" to 400L))
        assertEquals(listOf("a"), newer.map { it.id })
        val tied = EcosystemBackup.mergeNotesForRestore(listOf(note("a", 400L)), emptyList(), mapOf("a" to 400L))
        assertTrue(tied.isEmpty())
    }
}
