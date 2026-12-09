package com.miloco.core.storage

import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.TurnDecision
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatEpisodePageTest {
    @Test
    fun retentionKeepsTheLastBoundaryUntilEarlierAuditsCanAlsoExpire() = runTest {
        MilocoStore.openInMemory().use { store ->
            val now = 32L * 86_400_000L
            val oldWatch = EpisodeRecord(
                episodeId = "watch", state = EpisodeState.WATCHING, decision = TurnDecision.WATCHING,
                auditSummary = "等待复查", userPrompt = "稍后提醒我", createdAtMs = 1L, updatedAtMs = 1L,
            )
            val marker = oldWatch.copy(episodeId = "clear", state = EpisodeState.CLOSED, decision = TurnDecision.ACTED,
                triggerEventId = "session:clear", userPrompt = "/clear", createdAtMs = 2L, updatedAtMs = 2L)
            val current = oldWatch.copy(episodeId = "new", state = EpisodeState.CLOSED, decision = TurnDecision.NO_OP,
                userPrompt = "今天几号", createdAtMs = now, updatedAtMs = now)
            listOf(oldWatch, marker, current).forEach { store.saveEpisode(it) }
            store.runStorageMaintenance(nowMs = now)
            assertEquals(ChatEpisodePage(listOf(current), marker.episodeId, 1), store.readChatEpisodePage())
            store.saveEpisode(oldWatch.copy(state = EpisodeState.CLOSED))
            store.runStorageMaintenance(nowMs = now)
            assertEquals(ChatEpisodePage(listOf(current)), store.readChatEpisodePage())
        }
    }

    @Test
    fun earlierReleaseReceiptsMatchAuthorizedCommandsAndClockRollbackCannotReopenThePriorSession() = runTest {
        MilocoStore.openInMemory().use { store ->
            val first = EpisodeRecord(
                episodeId = "first", state = EpisodeState.CLOSED, decision = TurnDecision.NO_OP,
                auditSummary = "旧会话", userPrompt = "出差的日期是什么？", createdAtMs = 1000L, updatedAtMs = 1000L,
            )
            store.saveEpisode(first)
            store.saveEpisode(first.copy(episodeId = "earlier-clear", triggerEventId = "session:clear"))
            val oldReceipt = first.copy(episodeId = "legacy-clear", decision = TurnDecision.ACTED,
                modelUsed = "system:slash-command", actionsTaken = listOf("session:clear(12)"),
                userPrompt = "/RESET", createdAtMs = 100L, updatedAtMs = 100L)
            store.saveEpisode(oldReceipt)
            for (request in listOf("/clear", "/清空", "/新对话", "/reset\t上下文")) {
                val boundary = oldReceipt.copy(episodeId = request, userPrompt = request)
                store.saveEpisode(boundary)
                assertEquals(boundary.episodeId, store.readChatEpisodePage().boundaryId)
            }
            val impostors = listOf(
                oldReceipt.copy(episodeId = "ordinary", modelUsed = "local:model", userPrompt = "提到了 session:clear(2)"),
                oldReceipt.copy(episodeId = "denied", decision = TurnDecision.NO_OP),
                oldReceipt.copy(episodeId = "unrelated-command", userPrompt = "/compact"),
                oldReceipt.copy(episodeId = "bad-receipt", actionsTaken = listOf("session:clear(12x)")),
                oldReceipt.copy(episodeId = "audit-only", actionsTaken = emptyList(), auditSummary = "session:clear(3)"),
            )
            impostors.forEach { store.saveEpisode(it) }
            assertEquals(impostors.asReversed(), store.readChatEpisodePage().episodes)
            val canonical = first.copy(episodeId = "new-clear", triggerEventId = "session:clear", createdAtMs = 1L, updatedAtMs = 1L)
            store.saveEpisode(canonical)
            val fresh = first.copy(episodeId = "new", createdAtMs = 0L, updatedAtMs = 0L)
            store.saveEpisode(fresh)
            assertEquals(listOf(fresh), store.readChatEpisodePage().episodes)
            assertEquals(canonical.episodeId, store.readChatEpisodePage().boundaryId)
            assertEquals(first, store.readChatEpisodePage(historyOffset = 0).episodes.last())
        }
    }

    @Test
    fun latestClearSeparatesAllRetainedChatsEvenBeyondTheDisplayLimitAndOnTimestampTies() = runTest {
        MilocoStore.openInMemory().use { store ->
            fun chat(id: String, created: Long) = EpisodeRecord(
                episodeId = id, state = EpisodeState.CLOSED, decision = TurnDecision.NO_OP, auditSummary = id,
                createdAtMs = created, updatedAtMs = created, userPrompt = "请求 $id",
            )
            val first = chat("first", 1L)
            store.saveEpisode(first)
            assertEquals(listOf(first), store.readChatEpisodePage().episodes)
            assertTrue(store.readChatEpisodePage(historyOffset = 0).episodes.isEmpty())

            // A tag in quoted text is not a session boundary. A genuine marker can also have no user prompt.
            store.saveEpisode(chat("system", 2L).copy(userPrompt = null, auditSummary = "session:clear"))
            val earlierClear = chat("clear-A", 3L).copy(userPrompt = null, triggerEventId = "session:clear")
            store.saveEpisode(earlierClear)
            val watched = chat("watch", 4L).copy(state = EpisodeState.WATCHING)
            store.saveEpisode(watched)
            val latestClear = chat("clear-B", 4L).copy(userPrompt = null, actionsTaken = listOf("session:clear"))
            store.saveEpisode(latestClear)
            val updatedWatch = watched.copy(updatedAtMs = 1000L, state = EpisodeState.CLOSED)
            store.saveEpisode(updatedWatch)
            assertEquals(ChatEpisodePage(emptyList(), latestClear.episodeId, 3), store.readChatEpisodePage())
            repeat(60) { i -> store.saveEpisode(chat("new-$i", 4L + i)) }

            val current = store.readChatEpisodePage(limit = 2)
            assertEquals(latestClear.episodeId, current.boundaryId)
            assertEquals(3, current.historyCount)
            assertEquals(listOf("new-59", "new-58"), current.episodes.map { it.episodeId })
            val recent = store.readChatEpisodePage(limit = 2, historyOffset = 0)
            assertEquals(listOf(updatedWatch, earlierClear), recent.episodes)
            assertEquals(listOf(first), store.readChatEpisodePage(limit = 2, historyOffset = 2).episodes)
            assertTrue(store.readChatEpisodePage(limit = 2, historyOffset = 4).episodes.isEmpty())
        }
    }
}
