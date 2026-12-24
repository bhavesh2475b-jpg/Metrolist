package com.metrolist.android.playback

import com.metrolist.shared.equalizer.EqualizerConfiguration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioOffloadEligibilityAutomixTest {
    @Test
    fun automixDisablesHardwareOffloadWhileDefaultPreservesBehavior() {
        val base =
            AudioOffloadEligibility(
                equalizer = EqualizerConfiguration(profile = null, preampDb = 0.0),
                normalizationGain = 1f,
                skipSilence = false,
                speed = 1f,
                pitch = 1f,
                crossfade = false,
                meterActive = false,
                audioResourceAvailable = true,
                outputFailed = false,
            )

        assertTrue(base.canOffload)
        assertFalse(base.copy(automixEnabled = true).canOffload)
    }
}
