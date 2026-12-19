"""Source contracts for settings onboarding and origin-aware connector navigation.

No clicks, Kotlin execution or package installation are simulated by these checks.
"""
import os
import re
import unittest
from pathlib import Path

ROOT = Path(os.environ.get("AHAROU_TEST_ROOT", Path(__file__).resolve().parents[2]))
SRC = ROOT / "app/android/src/main/java/com/aharou"
SETTINGS = SRC / "feature/settings/presentation/component/SettingsScreen.kt"


def _tokens(text):
    position = 0
    while position < len(text):
        if text.startswith("//", position):
            end = text.find("\n", position + 2)
            end = len(text) if end < 0 else end
            yield position, end
            position = end
            continue
        if text.startswith("/*", position):
            end = text.find("*/", position + 2)
            end = len(text) if end < 0 else end + 2
            yield position, end
            position = end
            continue
        if text.startswith('"""', position):
            end = text.find('"""', position + 3)
            end = len(text) if end < 0 else end + 3
            yield position, end
            position = end
            continue
        if text[position] == '"':
            end = position + 1
            while end < len(text):
                if text[end] == "\\":
                    end = min(end + 2, len(text))
                elif text[end] == '"':
                    end += 1
                    break
                else:
                    end += 1
            yield position, end
            position = end
            continue
        position += 1


def _masked(text):
    result = list(text)
    for start, end in _tokens(text):
        for position in range(start, end):
            result[position] = " "
    return "".join(result)


def body(text, marker, opening_char="{", closing_char="}"):
    start = text.index(marker) + len(marker)
    masked = _masked(text)
    opening = masked.index(opening_char, start)
    depth = 1
    for pos in range(opening + 1, len(masked)):
        depth += (masked[pos] == opening_char) - (masked[pos] == closing_char)
        if depth == 0:
            return text[opening + 1:pos]
    raise AssertionError(f"Unclosed source block: {marker}")


class SettingsOnboardingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.screen = SETTINGS.read_text()
        cls.activity = (SRC / "AppNavigation.kt").read_text()
        cls.steps = (SRC / "feature/onboarding/domain/OnboardingStep.kt").read_text()

    def test_dense_unclosed_comments_do_not_cross_code(self):
        dense = "/*a\n" * 4000
        self.assertEqual("", _masked(dense).strip())
        self.assertIn("fun keep", _masked(dense + "*/\nfun keep() {}"))

    def test_provider_steps_route_to_config(self):
        for step in ("CONFIG_PROVIDER", "PROVIDER_ADD", "PROVIDER_CONFIG_INFO",
                     "PROVIDER_FETCH_MODELS", "SIMULATE_FETCH_DIALOG"):
            with self.subTest(step=step):
                match = re.search(rf"\n    {step}\(\s*route = \"([^\"]+)\"", self.steps)
                self.assertIsNotNone(match)
                self.assertEqual("settings", match.group(1))

    def test_config_home_shows_provider_onboarding_target(self):
        effect = body(self.screen, "OnboardingStep.CONFIG_PROVIDER ->")
        self.assertIn("section = SettingsSection.Providers", effect)
        self.assertIn("section = SettingsSection.Providers", self.screen)

    def test_config_receives_onboarding_and_completion_callbacks(self):
        settings = body(self.activity, "settings =")
        self.assertIn("onboardingStep = onboardingUiState.step.takeIf { active && onboardingUiState.active }", settings)
        added = body(settings, "onOnboardingModelAdded =")
        self.assertIn("OnboardingStep.SIMULATE_FETCH_DIALOG", added)
        self.assertIn("navController.popBackStack()", added)
        self.assertIn("onboardingCoordinator.nextStep()", added)
        dismissed = body(settings, "onOnboardingDismissFetchDialog =")
        self.assertIn("onboardingCoordinator.goToStep(OnboardingStep.PROVIDER_FETCH_MODELS)", dismissed)
        self.assertIn("onboardingStep =", settings)

    def test_both_overlay_entry_actions_open_config_and_finish_returns(self):
        overlay = body(self.activity, "\n        OnboardingOverlay", "(", ")")
        for callback in ("onNextStep =", "onTargetClick ="):
            with self.subTest(callback=callback):
                action = body(overlay, callback)
                entry = body(action, "OnboardingStep.ENTER_SETTINGS ->")
                self.assertIn('navController.navigate("settings")', entry)
                finished = body(action, "OnboardingStep.SIMULATE_FETCH_DIALOG ->")
                self.assertIn("navController.popBackStack()", finished)
                self.assertIn("onboardingCoordinator.nextStep()", finished)

    def test_connector_entry_records_current_section(self):
        opening = body(self.screen, "val openSection:")
        self.assertRegex(opening, r"if\s*\(target == SettingsSection.Connectors\)\s*connectorsReturnSection = section")
        self.assertIn("section = target", opening)
        self.assertIn("onBrowseDirectory = { openSection(SettingsSection.Connectors) }", self.screen)
        self.assertRegex(self.screen, r"var connectorsReturnSection by remember.*SettingsSection.Menu")

    def test_connector_back_and_dialog_use_recorded_origin(self):
        self.assertIn("SettingsSection.Connectors -> connectorsReturnSection", self.screen)
        dialog = body(self.screen, "McpServerDialogHost", "(", ")")
        self.assertRegex(dialog, r"if\s*\(section == SettingsSection.Connectors\)\s*section = connectorsReturnSection")
        self.assertRegex(dialog, r"logReturnSection = if\s*\(section == SettingsSection.Connectors\)\s*connectorsReturnSection else section")
        self.assertNotIn("SettingsSection.Mcp", self.screen)


if __name__ == "__main__":
    unittest.main()
