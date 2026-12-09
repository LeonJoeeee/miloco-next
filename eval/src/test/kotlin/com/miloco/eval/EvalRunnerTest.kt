package com.miloco.eval

import com.miloco.core.harness.ScriptedButlerBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class EvalRunnerTest {
    @Test
    fun offlineEvalSuiteComputesAllSixHardMetricsWithZeroFalseAlarms() = runTest {
        val report = runMilocoEvalSuite(ScriptedButlerBackend(), "SCRIPTED_OFFLINE")
        assertEquals(1.0, report.critical_recall)
        assertEquals(0.0, report.false_alarm_rate)
        assertEquals(1.0, report.override_detection_recall)
        assertTrue(report.tier2_call_reduction >= 0.85)
        assertTrue(report.scenarios.all { it.passed }, "All scenarios must pass: ${report.scenarios}")
    }
}
