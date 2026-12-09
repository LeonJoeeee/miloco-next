package com.miloco.core.harness

internal const val REAL_LOCAL_FASTQA = "REAL_LOCAL_FASTQA"
internal const val REAL_LOCAL_LLM = "REAL_LOCAL_LLM"

internal enum class RunMode { BASELINE, OPTIMIZED }

internal data class Shard(val index: Int, val count: Int) {
    init {
        require(index in 1..count) { "Invalid shard $index/$count (expected 1-based k/N)" }
    }

    companion object {
        fun parse(value: String): Shard {
            val parts = value.split('/')
            require(parts.size == 2) { "Expected k/N for miloco.e2e100.shard, got '$value'" }
            return Shard(parts[0].toInt(), parts[1].toInt())
        }
    }
}

internal data class HouseholdScenario(
    val number: Int,
    val title: String,
    val mode: String,
    val weight: Int,
    val run: suspend HouseholdScenarioScope.() -> Unit,
) {
    val id = "S" + number.toString().padStart(2, '0')
    val category = "C" + ((number - 1) / 10 + 1).toString().padStart(2, '0')
}

internal class HouseholdCatalogBuilder {
    val scenarios = mutableListOf<HouseholdScenario>()

    fun scenario(
        number: Int,
        title: String,
        mode: String = REAL_LOCAL_LLM,
        weight: Int = 3,
        block: suspend HouseholdScenarioScope.() -> Unit,
    ) {
        require(mode == REAL_LOCAL_FASTQA || mode == REAL_LOCAL_LLM)
        require(weight > 0)
        scenarios += HouseholdScenario(number, title, mode, weight, block)
    }
}

/** A group owns one SQLite home, RAM audio cache and live harness until its last turn. */
internal data class ScenarioGroup(val scenarios: List<HouseholdScenario>) {
    val first = scenarios.first().number
    val weight = scenarios.sumOf { it.weight }
    val resetsKv = scenarios.any { it.number in setOf(42, 45, 46, 47, 48, 50, 51, 59, 61, 62, 63, 64, 65, 67, 68) }
}

internal object Household100Catalog {
    val scenarios = HouseholdCatalogBuilder().apply {
        controlsAndVision()
        ambientRouting()
        lifecycle()
        environmentAndSafety()
    }.scenarios.sortedBy { it.number }.also { all ->
        check(all.map { it.number } == (1..100).toList()) { "Expected S01..S100 exactly once" }
    }

    private val chains = listOf(11..13, 16..19, 41..44, 51..58, 65..66, 76..79, 81..82)
    private val groups = scenarios.groupBy { s ->
        chains.firstOrNull { s.number in it }?.first ?: s.number
    }.values.map(::ScenarioGroup)

    fun groupsFor(shard: Shard, mode: RunMode, shardWeights: List<Int>? = null): List<ScenarioGroup> {
        if (mode == RunMode.BASELINE) {
            require(shard == Shard(1, 1)) { "The cold baseline requires one sequential worker (shard 1/1)" }
            return groups
        }
        // Largest estimated inference costs first, weighted by GPU speed capacity when heterogeneous GPUs are used.
        val bins = List(minOf(shard.count, groups.size)) { mutableListOf<ScenarioGroup>() }
        if (shard.index > bins.size) return emptyList()
        val capacities = shardWeights?.takeIf { it.size == shard.count && it.all { w -> w > 0 } }
            ?: List(shard.count) { 1 }
        val load = IntArray(bins.size)
        for (group in groups.sortedWith(compareByDescending<ScenarioGroup> { it.weight }.thenBy { it.first })) {
            val worker = bins.indices.minWith(
                compareBy<Int> { load[it].toDouble() / capacities[it].toDouble() }.thenBy { load[it] }.thenBy { it },
            )
            bins[worker] += group
            load[worker] += group.weight
        }
        // Order adult shared-prefix scenarios first, non-adult (CHILD/GUEST) next, and KV-clearing scenarios last
        // so seq_id=1 stays pinned with maximum reuse across each worker!
        return bins[shard.index - 1].sortedWith(
            compareBy<ScenarioGroup> { grp ->
                when {
                    grp.resetsKv -> 2
                    grp.scenarios.any { it.number in setOf(83, 84, 85) } -> 1
                    else -> 0
                }
            }.thenBy { it.first },
        )
    }
}
