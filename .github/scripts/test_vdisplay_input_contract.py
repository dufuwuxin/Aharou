"""Source contracts supplement, but do not replace, device interaction tests."""
import os
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONTROLLER = ROOT / "app/android/src/main/java/com/aharou/feature/agent/domain/vdisplay/VdController.kt"
RUNNER = ROOT / ".github/tools/aharou-vd/VdMain.java"


class VdisplayInputContractTest(unittest.TestCase):
    def test_startup_error_does_not_disclose_exception_paths(self):
        source = RUNNER.read_text()
        self.assertNotIn("printStackTrace()", source)
        self.assertNotIn("getMessage()", source)
        self.assertNotIn('reply = "ERR\\n" + t;', source)
        self.assertNotIn('VD_CTL_WRITE_FAILED " + t);', source)
        self.assertNotIn('VD_UIA_DISCONNECT_FAILED " + t);', source)
        main = source[source.index("    public static void main(String[] args) {"):source.index("    // -----")]
        probe = (
            'class StartupFailureProbe {\npublic static void main(String[] args) {\n'
            'try { throw new java.io.IOException(args[0], new IllegalStateException(args[0]));\n'
            + main[main.index("        } catch (Throwable t) {"):]
            + '\n}\n'
        )
        sentinel = "/private/vdisplay-regression/secret-path.txt"
        # The source launcher needs seekable input without writing a temporary script.
        fd = os.memfd_create("vdisplay-startup-probe")
        try:
            os.write(fd, probe.encode("utf-8"))
            result = subprocess.run(
                ["java", "--source", "11", f"/proc/self/fd/{fd}", sentinel],
                cwd=RUNNER.parent, pass_fds=(fd,), capture_output=True, text=True, timeout=30,
            )
        finally:
            os.close(fd)
        self.assertEqual(result.returncode, 0, result.stderr)
        controller = CONTROLLER.read_text()
        self.assertIn(
            'if (log.contains("VD_ERROR") || log.contains("VD_FAILED")) {', controller,
        )
        template = '影子屏启动失败：${log.take(n = 400)}'
        self.assertIn(f'error("{template}")', controller)
        self.assertIn('> $logFile 2>&1', controller)
        log = result.stdout + result.stderr
        self.assertIn("VD_ERROR", log)
        app_error = template.replace("${log.take(n = 400)}", log[:400])
        for stream, output in (("stdout", result.stdout), ("stderr", result.stderr), ("app_error", app_error)):
            with self.subTest(stream=stream):
                self.assertNotIn(sentinel, output)
        self.assertEqual(result.stdout, "VD_ERROR java.io.IOException\n")
        self.assertEqual(result.stderr, "")

    def test_uiautomation_fallback_does_not_disclose_exception_messages(self):
        source = RUNNER.read_text()
        start = source.index("    private static void connectUiAutomation() {")
        end = source.index("\n    private static void disconnectUiAutomation()", start)
        fallback = source[start:end]
        self.assertIn("uiAutomationError = cause.getClass().getName();", fallback)
        self.assertNotIn("uiAutomationError = cause.getClass().getSimpleName() +", fallback)
        self.assertNotIn("cause.getMessage()", fallback)

        source = CONTROLLER.read_text()
        start = source.index("private suspend fun execInput(")
        end = source.index("\n    }", start)
        self.assertIn("exitCode == 0", source[start:end])
        inputs = source[source.index("suspend fun tap(x:"):source.index("private fun parseNodes(")]
        self.assertNotIn('exec("input ', inputs)
        self.assertIn("execInput(", inputs)

    def test_runner_error_is_not_retried_as_another_action(self):
        source = CONTROLLER.read_text()
        for action in ("tap", "swipe", "key", "settext"):
            with self.subTest(action=action):
                self.assertIn(f'inputCommand("{action}"', source)
        helper = source[source.index("private suspend fun inputCommand("):]
        helper = helper[:helper.index("\n    }")]
        self.assertIn("is CtlResult.Err -> error(", helper)

    def test_ambiguous_timeout_cannot_fall_back_and_duplicate_action(self):
        source = CONTROLLER.read_text()
        start = source.index('File(dir, "cmd-$seq.txt").delete()')
        end = source.index("\n    }", start)
        self.assertIn('return CtlResult.Err(', source[start:end])

    def test_wake_is_display_scoped_and_does_not_unlock_host(self):
        source = RUNNER.read_text()
        self.assertTrue('"wakeUpWithDisplayId"' in source)
        self.assertTrue('if (displayId <= 0) return' in source)
        self.assertFalse('"wakeUp"' in source)
        self.assertFalse('"goToSleep"' in source)

    def test_final_frame_is_not_discarded_by_copy_throttle(self):
        source = RUNNER.read_text()
        self.assertFalse('FRAME_COPY_MIN_INTERVAL_MS' in source)
        self.assertTrue('frameSequence++' in source)
        self.assertTrue(' ageMs=' in source and ' display=' in source)
        self.assertTrue('SystemClock.uptimeMillis() - lastCopyAt' in source)

    def test_node_reads_refresh_the_accessibility_cache(self):
        source = RUNNER.read_text()
        self.assertTrue('getMethod("clearCache")' in source)
        self.assertTrue('root != null && root.refresh()' in source)

    def test_start_does_not_reuse_pre_fix_runner(self):
        source = CONTROLLER.read_text()
        self.assertTrue('"protocol=2" in ping.body' in source)
        self.assertTrue('uiautomation protocol=2' in RUNNER.read_text())
        tool = (ROOT / "app/android/src/main/java/com/aharou/feature/agent/domain/tool/vdisplay/VdTool.kt").read_text()
        prepare = tool[tool.index("override suspend fun prepare("):]
        prepare = prepare[:prepare.index("\n    }")]
        self.assertTrue("vdController.start()" in prepare)
        self.assertFalse("vdController.refresh()" in prepare)

    def test_modern_input_manager_is_selected_when_available(self):
        source = RUNNER.read_text()
        start = source.index('private static Object inputManager()')
        end = source.index('    // -----', start)
        body = source[start:end]
        self.assertLess(body.index('Class.forName("android.hardware.input.InputManagerGlobal")'),
                        body.index('Class.forName("android.hardware.input.InputManager")'))
        self.assertTrue('catch (ClassNotFoundException e)' in body)


if __name__ == "__main__":
    unittest.main()
