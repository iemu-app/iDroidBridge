# SPDX-License-Identifier: Apache-2.0
"""Tests of tools/idroid-config.py: python3 -m unittest discover -s tools -p 'test_*.py'"""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("idroid_config", HERE / "idroid-config.py")
tool = importlib.util.module_from_spec(SPEC)
sys.modules["idroid_config"] = tool
SPEC.loader.exec_module(tool)

REPO = HERE.parent
MENU = tool.read_kconfig(REPO / "Kconfig")
OPTIONS = tool.read_options(REPO / "config/options.toml", MENU)


def config(*on: str, off: tuple[str, ...] = ()) -> dict[str, bool]:
    """A configuration with `on` set and every other shown option off, as menuconfig writes it."""
    values = {name: False for name in off}
    for name in on:
        values[name] = True
    for name in MENU.symbols:
        if name not in values and tool.active(MENU, values, name):
            values[name] = False
    return values


class MenuTests(unittest.TestCase):
    def test_the_menu_has_the_three_parts(self) -> None:
        prompts = [choice.prompt for choice in MENU.choices]
        self.assertEqual(prompts, ["Root", "KernelSU parts", "Play services"])
        self.assertIn("PRELOAD_DEVICECHECKER", MENU.symbols)
        self.assertIn("PRELOAD_DUCKDUCKGO", MENU.symbols)
        parts = MENU.choices[1]
        self.assertEqual(MENU.symbols[parts.members[0]].depends, ["ROOT_KERNELSU"])

    def test_the_committed_configuration_reads(self) -> None:
        on = tool.chosen(MENU, tool.read_config(REPO / "config/idroid.config"))
        self.assertIn("PLAY_SERVICES_MICROG", on)

    def test_a_choice_takes_exactly_one(self) -> None:
        values = config("ROOT_NONE", "ROOT_KERNELSU", "KERNELSU_KERNEL_ONLY", "PLAY_SERVICES_MICROG")
        with self.assertRaisesRegex(tool.ConfigError, "exactly one"):
            tool.chosen(MENU, values)
        values = config("PLAY_SERVICES_MICROG", off=("ROOT_NONE", "ROOT_KERNELSU"))
        with self.assertRaisesRegex(tool.ConfigError, "exactly one"):
            tool.chosen(MENU, values)

    def test_the_kernelsu_parts_follow_kernelsu(self) -> None:
        values = config("ROOT_NONE", "PLAY_SERVICES_NONE", "KERNELSU_KERNEL_ONLY")
        with self.assertRaisesRegex(tool.ConfigError, "depends on are not"):
            tool.chosen(MENU, values)
        values = config("ROOT_KERNELSU", "KERNELSU_KERNEL_AND_MANAGER", "PLAY_SERVICES_NONE")
        self.assertEqual(tool.chosen(MENU, values), ["ROOT_KERNELSU", "KERNELSU_KERNEL_AND_MANAGER", "PLAY_SERVICES_NONE"])

    def test_a_configuration_older_than_the_menu_is_refused(self) -> None:
        values = config("ROOT_NONE", "PLAY_SERVICES_MICROG")
        del values["PRELOAD_DUCKDUCKGO"]
        with self.assertRaisesRegex(tool.ConfigError, "olddefconfig"):
            tool.chosen(MENU, values)
        values = config("ROOT_NONE", "PLAY_SERVICES_MICROG")
        values["PRELOAD_GONE"] = True
        with self.assertRaisesRegex(tool.ConfigError, "no longer has"):
            tool.chosen(MENU, values)

    def test_a_config_file_holds_only_bool_lines(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "idroid.config"
            path.write_text("#\n# Root\n#\nCONFIG_ROOT_NONE=y\n# CONFIG_ROOT_KERNELSU is not set\n")
            self.assertEqual(tool.read_config(path), {"ROOT_NONE": True, "ROOT_KERNELSU": False})
            path.write_text('CONFIG_ROOT_NAME="x"\n')
            with self.assertRaisesRegex(tool.ConfigError, "not a bool option"):
                tool.read_config(path)


class EffectTests(unittest.TestCase):
    def overlay(self, directory: str, files: dict[str, str]) -> Path:
        root = Path(directory) / "overlay"
        for name, text in files.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(textwrap.dedent(text))
        return root

    def test_applications_are_privileged_where_the_options_say(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = self.overlay(directory, {
                "packages/microG/Android.bp": """\
                    android_app_import {
                        name: "GmsCore",
                        privileged: true,
                    }

                    android_app_import {
                        name: "MicrogCompanion",
                        privileged: true,
                    }
                    """,
            })
            tool.check_effects(["PLAY_SERVICES_MICROG"], OPTIONS, root)
            with self.assertRaisesRegex(tool.ConfigError, "overlay/packages/DuckDuckGo, which does not exist"):
                tool.check_effects(["PRELOAD_DUCKDUCKGO"], OPTIONS, root)

    def test_unchosen_options_keep_their_directories_out(self) -> None:
        excluded = tool.overlay_excludes(["ROOT_NONE", "PLAY_SERVICES_MICROG", "PRELOAD_DEVICECHECKER"], OPTIONS)
        self.assertEqual(excluded, ["packages/DuckDuckGo", "packages/KernelSU"])
        self.assertNotIn("packages/DeviceChecker", tool.overlay_excludes(["ROOT_NONE"], OPTIONS))
        excluded = tool.overlay_excludes(["ROOT_NONE", "PLAY_SERVICES_NONE"], OPTIONS)
        self.assertIn("packages/microG", excluded)

    def test_preloads_are_packages_and_compiled_ahead_of_time(self) -> None:
        text = tool.options_makefile(["PLAY_SERVICES_MICROG", "PRELOAD_DEVICECHECKER"], OPTIONS, "config")
        packages, speed = text.split("PRODUCT_DEXPREOPT_SPEED_APPS")
        for module in ("GmsCore", "MicrogCompanion", "DeviceChecker"):
            self.assertIn(module, packages)
            self.assertIn(module, speed)
        self.assertIn("build-config.txt", text)
        self.assertNotIn("PRODUCT_PACKAGES", tool.options_makefile(["ROOT_NONE"], OPTIONS, "config"))


class RepositoryTests(unittest.TestCase):
    def test_an_option_takes_a_repository_at_its_pinned_commit(self) -> None:
        import subprocess
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repository = root / "devicechecker"
            repository.mkdir()
            run = lambda *a: subprocess.run(["git", "-C", str(repository), *a], check=True, capture_output=True)
            run("init", "-q", "-b", "main")
            (repository / "Android.bp").write_text('android_app {\n    name: "DeviceChecker",\n}\n')
            run("add", "Android.bp")
            run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-q", "-m", "one")
            overlay = root / "overlay"
            overlay.mkdir()
            pins_path = root / "repositories.toml"
            with self.assertRaisesRegex(tool.ConfigError, "does not pin"):
                tool.check_effects(["PRELOAD_DEVICECHECKER"], OPTIONS, overlay, {}, root)
            commit = tool.pin(pins_path, "devicechecker", repository)
            pins = tool.read_pins(pins_path)
            self.assertEqual(pins, {"devicechecker": commit})
            tool.check_effects(["PRELOAD_DEVICECHECKER"], OPTIONS, overlay, pins, root)
            self.assertEqual(tool.chosen_repositories(["PRELOAD_DEVICECHECKER"], OPTIONS, pins),
                             [("devicechecker", commit)])
            # A module that turned privileged at the pinned commit is refused.
            (repository / "Android.bp").write_text('android_app {\n    name: "DeviceChecker",\n    privileged: true,\n}\n')
            run("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-q", "-am", "two")
            pins = {"devicechecker": tool.pin(pins_path, "devicechecker", repository)}
            with self.assertRaisesRegex(tool.ConfigError, "as ordinary"):
                tool.check_effects(["PRELOAD_DEVICECHECKER"], OPTIONS, overlay, pins, root)
            # A pin the repository does not have is refused.
            with self.assertRaisesRegex(tool.ConfigError, "cat-file"):
                tool.check_effects(["PRELOAD_DEVICECHECKER"], OPTIONS, overlay, {"devicechecker": "0" * 40}, root)


class KernelTests(unittest.TestCase):
    def kernel(self, text: str) -> Path:
        directory = tempfile.mkdtemp()
        path = Path(directory) / "config"
        path.write_text(text)
        return path

    def test_no_root_needs_a_kernel_without_kernelsu(self) -> None:
        tool.check_kernel(["ROOT_NONE"], OPTIONS, self.kernel("CONFIG_UML=y\n# CONFIG_KSU is not set\n"))
        with self.assertRaisesRegex(tool.ConfigError, "CONFIG_KSU, which belongs to ROOT_KERNELSU"):
            tool.check_kernel(["ROOT_NONE"], OPTIONS, self.kernel("CONFIG_KSU=y\n"))

    def test_kernelsu_needs_its_lines(self) -> None:
        good = "\n".join([
            "CONFIG_KSU=y", "CONFIG_KSU_MANUAL_HOOK=y",
            "# CONFIG_KSU_MANUAL_HOOK_AUTO_SETUID_HOOK is not set",
            "CONFIG_KSU_MANUAL_HOOK_AUTO_INPUT_HOOK=y",
        ]) + "\n"
        tool.check_kernel(["ROOT_KERNELSU", "KERNELSU_KERNEL_ONLY"], OPTIONS, self.kernel(good))
        with self.assertRaisesRegex(tool.ConfigError, "lacks CONFIG_KSU=y"):
            tool.check_kernel(["ROOT_KERNELSU"], OPTIONS, self.kernel("CONFIG_UML=y\n"))
        with self.assertRaisesRegex(tool.ConfigError, "needs it off"):
            tool.check_kernel(["ROOT_KERNELSU"], OPTIONS,
                              self.kernel(good + "CONFIG_KSU_MANUAL_HOOK_AUTO_INITRC_HOOK=y\n"))
        self.assertEqual(tool.kernel_lines(["ROOT_KERNELSU"], OPTIONS)[0], "CONFIG_KSU=y")


if __name__ == "__main__":
    unittest.main()
