package io.github.tunlezah.roadguard.settings

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * What a setting that did not exist when a phone was set up is taken to be on that phone.
 *
 * The rule these tests pin down is the product owner's: an update must never change how a phone
 * that was already set up behaves. Every write stores every key, so a stored value cannot be
 * told from a deliberate choice -- which is why a new setting's value on an existing install is
 * decided here, from what that install *did* store, rather than by the new-install default.
 */
class SettingsMigrationTest {

    @Test
    fun `a fresh install gets the balanced bitrate`() {
        assertThat(SettingsRepository.migratedBitrate(storedQuality = null))
            .isEqualTo(BitrateSetting.Balanced)
        assertThat(Settings().bitrate).isEqualTo(BitrateSetting.Balanced)
    }

    @Test
    fun `an install that left quality on Auto gets the balanced bitrate`() {
        assertThat(SettingsRepository.migratedBitrate(storedQuality = QualitySetting.Auto.name))
            .isEqualTo(BitrateSetting.Balanced)
    }

    @Test
    fun `an install with a resolution chosen by hand keeps the phone's own bitrate`() {
        for (quality in QualitySetting.entries - QualitySetting.Auto) {
            assertThat(SettingsRepository.migratedBitrate(storedQuality = quality.name))
                .isEqualTo(BitrateSetting.DeviceDefault)
        }
    }

    @Test
    fun `a quality name this build does not know is treated as a choice, not as Auto`() {
        // Whatever it was, the driver had moved it off Auto, so nothing is changed under them.
        assertThat(SettingsRepository.migratedBitrate(storedQuality = "Hd1440p"))
            .isEqualTo(BitrateSetting.DeviceDefault)
    }

    @Test
    fun `a fresh install dims the screen`() {
        assertThat(SettingsRepository.migratedScreenSaver(storedSetupComplete = null))
            .isEqualTo(ScreenSaverSetting.Dim)
        assertThat(SettingsRepository.migratedScreenSaver(storedSetupComplete = false))
            .isEqualTo(ScreenSaverSetting.Dim)
        assertThat(Settings().screenSaver).isEqualTo(ScreenSaverSetting.Dim)
    }

    @Test
    fun `an install that has been through setup keeps its screen bright`() {
        assertThat(SettingsRepository.migratedScreenSaver(storedSetupComplete = true))
            .isEqualTo(ScreenSaverSetting.Off)
    }
}
