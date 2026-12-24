package app.pocketpilot.capability.api.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdbQueryTest {
    private fun ok(command: String) = AdbQuery.check(AdbQuery.split(command))

    private fun refused(command: String) {
        assertFailsWith<IllegalArgumentException>(command) { AdbQuery.check(AdbQuery.split(command)) }
    }

    @Test
    fun `read-only commands pass`() {
        listOf(
            "dumpsys battery",
            "dumpsys -l",
            "dumpsys meminfo com.example.app",
            "dumpsys batterystats --charged",
            "getprop ro.build.version.security_patch",
            "settings get global airplane_mode_on",
            "settings list secure",
            "pm list packages -3",
            "pm path com.example.app",
            "cmd package list packages",
            "cmd deviceidle whitelist",
            "am get-standby-bucket com.example.app",
            "appops get com.example.app",
            "wm size",
            "date",
            "date -u",
            "date +%H:%M",
            "top -b -n 1 -m 10",
            "ps -A",
            "df -h",
            "ip addr",
            "ip a",
            "ip route get 1.1.1.1",
            "ip -br a",
            "ip -n ns link show",
            "ip route show table all",
            "ip addr show dev wlan0 scope global",
            "ip maddr show",
            "ip -br addr",
            "ping -c 3 -W 2 1.1.1.1",
            "cat /sys/class/power_supply/battery/temp",
            "cat /proc/meminfo",
            "ls /sys/class/thermal/",
        ).forEach(::ok)
    }

    @Test
    fun `commands that change the phone or read personal data are refused`() {
        listOf(
            "dumpsys",
            "dumpsys notification",
            "dumpsys clipboard",
            "dumpsys account",
            "dumpsys location",
            "dumpsys --skip",
            "dumpsys --skip a.b",
            "dumpsys --proto",
            "ls",
            "ls -R",
            "pm dump com.example.app",
            "cmd package dump com.example.app",
            "dumpsys telephony.registry",
            "dumpsys appops",
            "settings put global adb_enabled 0",
            "settings delete secure x",
            "pm uninstall com.example.app",
            "pm clear com.example.app",
            "cmd wifi set-wifi-enabled disabled",
            "cmd activity dumpheap 123 /sdcard/heap",
            "cmd notification list",
            "cmd deviceidle whitelist +com.example.app",
            "am start -n com.example/.Main",
            "am force-stop com.example.app",
            "appops set com.example.app CAMERA allow",
            "wm size 1080x1920",
            "date -s 2026-10-17T10:00:00",
            "date 101710002026",
            "date -d tomorrow",
            "ip link set wlan0 down",
            "ip link s wlan0 down",
            "ip addr add 10.0.0.2/24 dev wlan0",
            "ip route flush table main",
            "ip -n ns link set wlan0 down",
            "ip xfrm state flush",
            "ip -batch /sdcard/cmds",
            "ip -b /sdcard/cmds",
            "ip -ba x",
            "ip -bat x",
            "ip --batch x",
            "ip monitor",
            "ip mon all",
            "ip -4 monitor",
            "ip xfrm mon",
            "ip -n ns monitor link",
            "ip -force -batch /sdcard/cmds",
            "ping 1.1.1.1",
            "ping -c 1000 1.1.1.1",
            "ping -f -c 3 1.1.1.1",
            "cat /data/data/com.example.app/shared_prefs/x.xml",
            "cat /proc/../data/x",
            "ls /sdcard",
            "logcat -d",
            "sh -c id",
            "reboot",
            "rm -rf /sdcard",
            "dumpsys battery;reboot",
            "input tap 1 1",
        ).forEach(::refused)
    }

    @Test
    fun `only ip's object word is read as monitor`() {
        listOf("ip link show dev mo", "ip -4 addr show mon0", "ip -n mon link show", "ip -r route get 1.1.1.1").forEach {
            assertTrue(AdbQuery.allowed(AdbQuery.split(it)), it)
        }
    }

    @Test
    fun `logs are a separate allowlist`() {
        AdbQuery.checkLogs(listOf("logcat", "-d", "-v", "time", "-T", "1760212345.000", "*:W", "--pid=4242"))
        AdbQuery.checkLogs(listOf("pidof", "com.example.app"))
        AdbQuery.checkLogs(listOf("dumpsys", "dropbox", "--print", "data_app_anr"))
        assertFailsWith<IllegalArgumentException> { AdbQuery.checkLogs(listOf("logcat", "-c")) }
        assertFailsWith<IllegalArgumentException> { AdbQuery.checkLogs(listOf("logcat", "-d", "-f", "/sdcard/x")) }
        assertFailsWith<IllegalArgumentException> { AdbQuery.checkLogs(listOf("logcat")) }
        assertTrue(AdbQuery.allowed(listOf("pidof", "com.example.app")))
        assertFalse(AdbQuery.allowed(listOf("pm", "uninstall", "com.example.app")))
    }

    @Test
    fun `adb shell prefixes are dropped`() {
        assertEquals(listOf("dumpsys", "battery"), AdbQuery.split("adb shell  dumpsys battery "))
        assertEquals(listOf("getprop"), AdbQuery.split("shell getprop"))
    }

    @Test
    fun `dump services refuse words that change state`() {
        refused("dumpsys deviceidle force-idle")
        refused("dumpsys deviceidle whitelist +com.example.app")
        refused("dumpsys battery reboot")
        refused("dumpsys battery plug")
        refused("dumpsys jobscheduler run 1")
        refused("dumpsys deviceidle tempwhitelist com.example.app")
        refused("dumpsys statusbar collapse")
        refused("dumpsys vibrator vibrate")
        refused("cmd wifi status")
        refused("dumpsys activity")
        ok("dumpsys deviceidle whitelist")
        ok("dumpsys batterystats --charged")
    }
}
