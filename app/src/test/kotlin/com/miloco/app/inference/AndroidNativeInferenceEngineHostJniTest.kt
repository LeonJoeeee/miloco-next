package com.miloco.app.inference

import com.miloco.core.domain.ThermalStage
import com.miloco.core.inference.NativeAcceleratorPreference
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class AndroidNativeInferenceEngineHostJniTest {
    @Test
    fun nativeJniLibraryLoadsAndReportsCpuTopologyAndReloadSafely() {
        val hostJniDir = System.getProperty("miloco.host.jni.dir").orEmpty()
        assumeTrue("Host JNI artifacts not built yet", hostJniDir.isNotBlank() && File(hostJniDir, "libmiloco_native_inference.so").isFile)

        val engine = AndroidNativeInferenceEngine(nativeLibraryDir = hostJniDir)
        val profile = engine.hardwareProfile()
        assertTrue("Expected nativeLibraryLoaded=true, got $profile", profile.nativeLibraryLoaded)
        assertTrue("Expected totalCpuCores >= 1, got ${profile.totalCpuCores}", profile.totalCpuCores >= 1)
        assertTrue("Expected gatePinnedCores non-empty, got ${profile.gatePinnedCores}", profile.gatePinnedCores.isNotEmpty())
        assertTrue("Expected computePinnedCores non-empty, got ${profile.computePinnedCores}", profile.computePinnedCores.isNotEmpty())

        // Reloading with empty verified packs must safely clear model state and preserve valid profile JSON
        val reloaded = engine.reloadVerifiedModels(
            packs = emptyList(),
            thermalStage = ThermalStage.NORMAL,
            acceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
        )
        assertTrue(reloaded.nativeLibraryLoaded)
    }
}
