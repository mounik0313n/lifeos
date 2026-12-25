package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskCommand
import com.vaultflow.shared.engines.DeskCommandParser
import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftConfig
import com.vaultflow.shared.engines.FocusSession
import com.vaultflow.shared.engines.FocusState
import com.vaultflow.shared.engines.FocusTarget
import com.vaultflow.shared.engines.GitHead
import com.vaultflow.shared.engines.HotkeyParser
import com.vaultflow.shared.engines.RepoHead
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Settings codec, hotkey parsing, git HEAD parsing, command-bar parsing, focus timer. */
class DeskSettingsTest {
    @Test fun defaultsRoundTripAndMatchSpec() {
        val d = DeskSettings()
        assertEquals("Ctrl+Alt+Space", d.hotkey)
        assertTrue(d.privateApps.isEmpty())
        assertEquals(listOf("youtube", "reddit", "x.com"), d.distractionApps)
        assertEquals("22:30" to "06:30", d.quietHoursStart to d.quietHoursEnd)
        assertEquals(3, d.maxNudgesPerDay)
        val load = DeskSettingsCodec.decode(DeskSettingsCodec.encode(d))
        assertEquals(d, load.settings)
        assertTrue(load.errors.isEmpty())
    }

    @Test fun partialFileKeepsDefaultsAndUnknownKeysAreIgnored() {
        val load = DeskSettingsCodec.decode("""{"repoRoots":["C:/src/demo"],"futureKey":1}""")
        assertEquals(listOf("C:/src/demo"), load.settings.repoRoots)
        assertEquals("Ctrl+Alt+Space", load.settings.hotkey)
        assertTrue(load.errors.isEmpty())
    }

    @Test fun brokenOrInvalidValuesFallBackWithErrors() {
        val broken = DeskSettingsCodec.decode("{not json")
        assertEquals(DeskSettings(), broken.settings)
        assertEquals(1, broken.errors.size)

        val bad = DeskSettingsCodec.decode(
            """{"hotkey":"Space","quietHoursStart":"25:00","quietHoursEnd":"x","maxNudgesPerDay":9,"driftThresholdMin":0,"sampleIntervalSec":1}""",
        )
        assertEquals("Ctrl+Alt+Space", bad.settings.hotkey)
        assertEquals("22:30", bad.settings.quietHoursStart)
        assertEquals("06:30", bad.settings.quietHoursEnd)
        assertEquals(3, bad.settings.maxNudgesPerDay, "budget is hard-capped at 3/day")
        assertEquals(10, bad.settings.driftThresholdMin)
        assertEquals(30, bad.settings.sampleIntervalSec)
        assertEquals(6, bad.errors.size)
    }

    @Test fun driftAndSensorConfigsNormalise() {
        val s = DeskSettings(privateApps = listOf("KeePass.exe"), distractionApps = listOf(" YouTube ", ""), browserApps = listOf("Chrome.exe"), quietHoursStart = "23:00", quietHoursEnd = "07:15")
        assertEquals(setOf("keepass"), DeskSettingsCodec.sensorConfig(s).privateApps)
        val d = DeskSettingsCodec.driftConfig(s)
        assertEquals(setOf("youtube"), d.distractionKeys)
        assertEquals(setOf("chrome"), d.browserApps)
        assertEquals(23 * 60, d.quietStartMin)
        assertEquals(7 * 60 + 15, d.quietEndMin)
        assertEquals(DriftConfig().windowMin, d.windowMin)
    }

    @Test fun hotkeyParsing() {
        val h = HotkeyParser.parse("Ctrl+Alt+Space")!!
        assertEquals(0x20, h.virtualKey)
        assertEquals(0x1 or 0x2 or 0x4000, h.win32Modifiers)
        assertEquals("Ctrl+Alt+Space", h.toString())
        assertEquals(0x4B, HotkeyParser.parse("ctrl + shift + k")!!.virtualKey)
        assertEquals(0x7B, HotkeyParser.parse("Win+F12")!!.virtualKey)
        assertEquals(0x37, HotkeyParser.parse("Alt+7")!!.virtualKey)
        assertNull(HotkeyParser.parse("Space"), "needs a modifier")
        assertNull(HotkeyParser.parse("Ctrl+A+B"), "one key only")
        assertNull(HotkeyParser.parse("Ctrl+Alt"), "needs a key")
        assertNull(HotkeyParser.parse("Ctrl+F13"))
        assertNull(HotkeyParser.parse(""))
    }

    @Test fun gitHeadParsing() {
        assertEquals("main", GitHead.parseHead("ref: refs/heads/main\n"))
        assertEquals("feature/x-1", GitHead.parseHead("ref: refs/heads/feature/x-1"))
        assertEquals("detached@0123abc", GitHead.parseHead("0123abcdef0123abcdef0123abcdef01234567\n"))
        assertNull(GitHead.parseHead("garbage"))
        assertEquals("C:/src/demo/.git/worktrees/wt", GitHead.parseGitDirPointer("gitdir: C:/src/demo/.git/worktrees/wt\n"))
        assertNull(GitHead.parseGitDirPointer("ref: x"))
    }

    @Test fun repoMatchingUsesWholeTokensAndLongestName() {
        val repos = listOf(RepoHead("demo", "main"), RepoHead("demo-desk", "dev"), RepoHead("x", null))
        assertEquals("demo-desk", GitHead.matchRepo("Main.kt - demo-desk - Visual Studio Code", repos)?.name)
        assertEquals("demo", GitHead.matchRepo("demo – Main.kt [demo.app]", repos)?.name)
        assertNull(GitHead.matchRepo("demonstration video", repos))
        assertNull(GitHead.matchRepo("anything", emptyList()))
    }

    @Test fun commandParsing() {
        assertEquals(DeskCommand.Empty, DeskCommandParser.parse("   "))
        assertEquals(DeskCommand.Capture("buy milk kal"), DeskCommandParser.parse(" buy milk kal "))
        assertEquals(DeskCommand.Replan, DeskCommandParser.parse("/plan"))
        assertEquals(DeskCommand.Focus, DeskCommandParser.parse("/FOCUS"))
        assertEquals(DeskCommand.Done, DeskCommandParser.parse("/done"))
        assertEquals(DeskCommand.Ask("what next?"), DeskCommandParser.parse("/ask what next?"))
        assertEquals(DeskCommand.Ask(""), DeskCommandParser.parse("/ask"))
        assertEquals(DeskCommand.Unknown("nope"), DeskCommandParser.parse("/nope x"))
    }

    @Test fun focusTimerStartPauseResumeStop() {
        var now = 1_000_000L
        val f = FocusSession { now }
        assertFalse(f.start(FocusTarget("b1", "Write", endAtMs = now)), "cannot focus on an ended block")
        assertTrue(f.start(FocusTarget("b1", "Write", endAtMs = now + 600_000)))
        assertEquals("b1", f.activeBlockId)
        now += 60_000
        assertEquals(540_000, f.remainingMs())
        f.pause()
        now += 120_000
        assertEquals(540_000, f.remainingMs(), "paused time does not count")
        assertIs<FocusState.Paused>(f.state.value)
        f.resume()
        now += 40_000
        assertEquals(500_000, f.remainingMs())
        assertEquals("08:20", FocusSession.formatRemaining(f.remainingMs()))
        assertEquals("1:00:00", FocusSession.formatRemaining(3_600_000))
        f.stop()
        assertNull(f.activeBlockId)
        assertEquals(0, f.remainingMs())
    }
}
