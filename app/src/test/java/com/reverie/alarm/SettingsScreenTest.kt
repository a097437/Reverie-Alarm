package com.reverie.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 設定子頁往右拖回首頁的判斷 */
class SettingsScreenTest {
    private val fling = 1f

    @Test fun slowDragNeedsToPassTheThreshold() {
        assertFalse(settingsShouldGoBack(0.9f, 0f, fling))
        assertFalse(settingsShouldGoBack(0.66f, 0f, fling))
        assertTrue(settingsShouldGoBack(0.64f, 0f, fling))
    }

    @Test fun flingDirectionWinsOverDistance() {
        assertTrue("輕輕一甩就回去", settingsShouldGoBack(0.95f, 1.2f, fling))
        assertFalse("拖很遠但往回甩", settingsShouldGoBack(0.2f, -1.2f, fling))
    }
}
