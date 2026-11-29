package com.reverie.alarm

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 自動備份的檔名、保留份數、內容 */
class AutoBackupTest {
    private val gson = Gson()
    private val d = LocalDate.of(2026, 11, 30) // 星期一

    private fun snapshot(note: String = "") = PersistSnapshot(
        events = listOf(ShiftEvent(id = "e1", date = d, title = "夜班", type = ShiftType.NIGHT, startTime = LocalTime.of(19, 0), endTime = LocalTime.of(7, 0), note = note)),
        alarms = listOf(ShiftAlarm(id = "a1", requestCode = 7, eventId = "e1", date = d, triggerTime = LocalTime.of(17, 40), stage = AlarmStage.WAKE, label = "夜班・起床")),
        templates = listOf(ShiftTemplate("t1", "夜班", ShiftType.NIGHT, LocalTime.of(19, 0), LocalTime.of(7, 0), 80, 60)),
        themeName = "SLATE_NIGHT",
        prefs = AppPreferences(wakeCheckMinutes = 5, wakeChallenge = 1, autoBackup = "weekly"),
        ringtones = emptyList(),
        partner = PartnerSyncState(googleAccountEmail = "me@example.com", myShareCode = "REV-123456")
    )

    @Test fun oneFilePerDayOrWeek() {
        assertEquals("ReverieAlarm_Auto_2026-11-30.json", autoBackupName("daily", d))
        assertEquals("ReverieAlarm_Auto_2026-11-30.json", autoBackupName("weekly", d.plusDays(6)))
        assertEquals("ReverieAlarm_Auto_2026-12-07.json", autoBackupName("weekly", d.plusDays(7)))
        assertNull(autoBackupName("off", d))
    }

    @Test fun onlyAutoBackupsAreRecognised() {
        assertEquals(d, autoBackupDate("ReverieAlarm_Auto_2026-11-30.json"))
        assertEquals("同名時系統會加 (1)", d, autoBackupDate("ReverieAlarm_Auto_2026-11-30 (1).json"))
        assertNull(autoBackupDate("ReverieAlarm_Backup_2026-11-30.json"))
        assertNull(autoBackupDate("ReverieAlarm_Auto_.json"))
    }

    @Test fun keepsNewestAndNeverDeletesOtherFiles() {
        val names = (0..9).map { autoBackupName("daily", d.minusDays(it.toLong()))!! } + "ReverieAlarm_Backup_2020-01-01.json"
        val del = autoBackupsToDelete(names.shuffled(), 7)
        assertEquals((7..9).map { autoBackupName("daily", d.minusDays(it.toLong())) }.toSet(), del.toSet())
    }

    @Test fun fingerprintIgnoresExportTime() {
        val t = LocalDateTime.of(2026, 11, 30, 3, 0)
        assertEquals(backupFingerprint(gson, snapshot().toBackup(t)), backupFingerprint(gson, snapshot().toBackup(t.plusHours(5))))
        assertNotEquals(backupFingerprint(gson, snapshot().toBackup(t)), backupFingerprint(gson, snapshot("改了").toBackup(t)))
    }

    @Test fun emailIsNotInTheBackup() {
        assertFalse(gson.toJson(snapshot().toBackup(LocalDateTime.now())).contains("me@example.com"))
    }

    @Test fun backupCanBeRestoredUnchanged() {
        val s = snapshot("交接本")
        val clean = ImportGuard.parseBackup("com.reverie.alarm", gson, gson.toJson(s.toBackup(LocalDateTime.now())), d)
        assertEquals(0, clean.skipped)
        assertEquals(s.events, clean.events)
        assertEquals(s.alarms, clean.alarms)
        assertEquals(s.templates, clean.templates)
        assertEquals(5, clean.prefs.wakeCheckMinutes)
        assertEquals(1, clean.prefs.wakeChallenge)
        assertEquals("weekly", clean.prefs.autoBackup)
    }

    @Test fun strangeSettingsInABackupFallBackToSafeValues() {
        val s = snapshot()
        val bad = PersistSnapshot(s.events, s.alarms, s.templates, s.themeName, AppPreferences(wakeCheckMinutes = 999, wakeChallenge = 9, autoBackup = "hourly"), emptyList(), s.partner)
        val p = ImportGuard.parseBackup("com.reverie.alarm", gson, gson.toJson(bad.toBackup(LocalDateTime.now())), d).prefs
        assertEquals(0, p.wakeCheckMinutes)
        assertEquals(2, p.wakeChallenge)
        assertEquals("daily", p.autoBackup)
    }
}
