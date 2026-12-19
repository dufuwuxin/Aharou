"""Regression checks for import-safe standalone JVM probes."""
import argparse
import builtins
import importlib.util
import os
import pathlib
import socket
import subprocess
import sys
import tempfile
import unittest
import urllib.request
from contextlib import ExitStack
from unittest.mock import patch

SCRIPTS = pathlib.Path(__file__).resolve().parent
PROBES = (
    "test_context_library_jvm.py",
    "test_history_memory_jvm.py",
    "test_terminal_keepalive_balance.py",
)
DISCOVERY_ARGV = ["python3", "-m", "unittest", "discover", "-s", ".github/scripts", "-p", "test_*.py"]


def _blocked(operation):
    def fail(*args, **kwargs):
        raise AssertionError(f"probe import attempted {operation}")

    return fail


class ProbeImportSafetyTest(unittest.TestCase):
    def test_imports_do_not_parse_cli_or_run_probes(self):
        for filename in PROBES:
            with self.subTest(filename=filename):
                module_name = "_import_safety_" + pathlib.Path(filename).stem
                spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / filename)
                self.assertIsNotNone(spec)
                self.assertIsNotNone(spec.loader)
                module = importlib.util.module_from_spec(spec)
                original_import = builtins.__import__

                def guarded_import(name, *args, **kwargs):
                    if name.split(".", 1)[0] in {"pip", "ensurepip"}:
                        raise AssertionError("probe import attempted package installation")
                    return original_import(name, *args, **kwargs)

                with ExitStack() as stack:
                    stack.enter_context(patch.object(sys, "argv", DISCOVERY_ARGV))
                    parse_args = stack.enter_context(patch.object(
                        argparse.ArgumentParser, "parse_args", side_effect=_blocked("argparse.parse_args")))
                    for function in ("run", "call", "Popen", "check_call", "check_output"):
                        stack.enter_context(patch.object(
                            subprocess, function, side_effect=_blocked("subprocess." + function)))
                    for function in ("glob", "rglob"):
                        stack.enter_context(patch.object(
                            pathlib.Path, function, side_effect=_blocked("Path." + function)))
                    for function in ("read_text", "write_text"):
                        stack.enter_context(patch.object(
                            pathlib.Path, function, side_effect=_blocked("Path." + function)))
                    stack.enter_context(patch.object(
                        tempfile, "TemporaryDirectory", side_effect=_blocked("TemporaryDirectory")))
                    stack.enter_context(patch.object(
                        urllib.request, "urlopen", side_effect=_blocked("urllib.request.urlopen")))
                    stack.enter_context(patch.object(
                        socket, "create_connection", side_effect=_blocked("socket.create_connection")))
                    stack.enter_context(patch.object(
                        socket, "getaddrinfo", side_effect=_blocked("socket.getaddrinfo")))
                    stack.enter_context(patch.object(
                        socket.socket, "connect", side_effect=_blocked("socket.socket.connect")))
                    stack.enter_context(patch.object(
                        socket.socket, "connect_ex", side_effect=_blocked("socket.socket.connect_ex")))
                    stack.enter_context(patch.object(os, "system", side_effect=_blocked("os.system")))
                    stack.enter_context(patch.object(builtins, "__import__", guarded_import))
                    stack.enter_context(patch.dict(sys.modules, {module_name: module}))
                    spec.loader.exec_module(module)
                parse_args.assert_not_called()


if __name__ == "__main__":
    unittest.main()
