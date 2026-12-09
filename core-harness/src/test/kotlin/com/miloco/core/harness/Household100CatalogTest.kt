package com.miloco.core.harness

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Household100CatalogTest {
    @Test
    fun everyCategoryOwnsTenConsecutiveUniqueScenarios() {
        val all = Household100Catalog.scenarios
        assertEquals((1..100).map { "S" + it.toString().padStart(2, '0') }, all.map { it.id })
        assertEquals((1..10).map { "C" + it.toString().padStart(2, '0') }, all.map { it.category }.distinct())
        all.chunked(10).forEach { assertEquals(1, it.map { row -> row.category }.distinct().size) }
    }

    @Test
    fun workersPartitionTheCatalogExactlyOnceAndKeepLiveSessionsIntact() {
        val catalog = Household100Catalog
        for (n in listOf(1, 2, 4, 5)) {
            val workers = (1..n).map { k -> catalog.groupsFor(Shard(k, n), RunMode.OPTIMIZED) }
            val ids = workers.map { groups -> groups.flatMap { it.scenarios }.map { it.number } }
            assertEquals((1..100).toList(), ids.flatten().sorted(), "shards of $n")
            for (chain in listOf(11..13, 16..19, 41..44, 51..58, 65..66, 76..79, 81..82)) {
                assertTrue(workers.single { groups -> groups.any { g -> g.first == chain.first } }
                    .any { group -> group.scenarios.map { it.number } == chain.toList() }, "split chain $chain at N=$n")
            }
            for (groups in workers) {
                assertEquals(groups.sortedBy { it.resetsKv }, groups)
            }
        }
        val baseline = catalog.groupsFor(Shard(1, 1), RunMode.BASELINE).flatMap { it.scenarios }
        assertEquals((1..100).toList(), baseline.map { it.number })
    }
}
