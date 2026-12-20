package com.jhaiian.clint.downloads.torrent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorrentCompletionPolicyTest {

    @Test
    fun zeroTotalWanted_neverTriggersCompletionEvenWhenAllFlagsTrue() {
        assertFalse(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = true,
                isFinished = true,
                isSeed = true,
                totalWantedBytes = 0L,
                totalWantedDoneBytes = 0L
            )
        )
        assertFalse(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = true,
                isFinished = true,
                isSeed = true,
                totalWantedBytes = 0L,
                totalWantedDoneBytes = 1024L
            )
        )
    }

    @Test
    fun incompleteWantedBytes_neverTriggersCompletion() {
        assertFalse(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = true,
                isFinished = true,
                isSeed = true,
                totalWantedBytes = 10_000L,
                totalWantedDoneBytes = 9_999L
            )
        )
    }

    @Test
    fun completeWithoutSignal_doesNotTriggerCompletion() {
        assertFalse(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = false,
                isFinished = false,
                isSeed = false,
                totalWantedBytes = 10_000L,
                totalWantedDoneBytes = 10_000L
            )
        )
    }

    @Test
    fun positiveWantedCompleteWithAnySignal_triggersFinalizeAndRemove() {
        assertTrue(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = true,
                isFinished = false,
                isSeed = false,
                totalWantedBytes = 5_000L,
                totalWantedDoneBytes = 5_000L
            )
        )
        assertTrue(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = false,
                isFinished = true,
                isSeed = false,
                totalWantedBytes = 5_000L,
                totalWantedDoneBytes = 5_000L
            )
        )
        assertTrue(
            TorrentCompletionPolicy.shouldFinalizeAndRemove(
                isFinishedAlert = false,
                isFinished = false,
                isSeed = true,
                totalWantedBytes = 5_000L,
                totalWantedDoneBytes = 5_000L
            )
        )
    }
}
