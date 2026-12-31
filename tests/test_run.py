"""Check that local configuration stays data and invalid input never gets echoed."""
import os
import re
import sys
import tempfile
from pathlib import Path
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import run
from run import ALLOWED, load_environment, needs_build, prepare_runtime_jar


class LocalEnvironmentTest(unittest.TestCase):
    def test_rebuilding_target_does_not_modify_running_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'target').mkdir()
            build = root / 'target/ops-pilot-1.0.0.jar'
            build.write_bytes(b'first build')
            first = prepare_runtime_jar(root)
            self.assertEqual(first, prepare_runtime_jar(root))
            build.write_bytes(b'next build')
            second = prepare_runtime_jar(root)
            self.assertNotEqual(first, second)
            self.assertEqual(first.read_bytes(), b'first build')
            self.assertEqual(second.read_bytes(), b'next build')
            self.assertEqual(list((root / 'artifacts/runtime').glob('*.tmp')), [])

    def test_rebuilds_only_when_sources_changed(self):
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            source = project / "src/main/App.java"
            source.parent.mkdir(parents=True)
            paths = [project / "pom.xml", source]
            for path in paths:
                path.write_text("x")
            for path in [*paths, source.parent]:
                os.utime(path, (100, 100))
            jar = project / "app.jar"
            self.assertTrue(needs_build(project, jar))
            jar.write_text("x")
            os.utime(jar, (200, 200))
            self.assertFalse(needs_build(project, jar))
            os.utime(source, (300, 300))
            self.assertTrue(needs_build(project, jar))
            source.unlink()
            self.assertTrue(needs_build(project, jar))

    def test_search_evaluation_never_uses_an_outdated_build(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "target").mkdir()
            (root / "target/ops-pilot-1.0.0.jar").write_bytes(b"old")
            started = []
            with (
                mock.patch.object(run, "ROOT", root), mock.patch.object(run.os, "chdir"),
                mock.patch.object(run, "build", lambda root, jar, maven: jar.write_bytes(b"new")),
                mock.patch.object(run.os, "execvpe", lambda name, command, env: started.append((Path(command[2]).read_bytes(), command[3]))),
            ):
                for arguments in (["--port", "18080"], ["--eval-search"]):
                    with mock.patch.object(sys, "argv", ["run.py", *arguments]):
                        run.main()
            self.assertEqual(started, [(b"old", "--server.port=18080"), (b"new", "--eval-search")])

    def load(self, text, inherited=None):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / ".env.local"
            path.write_text(text, encoding="utf-8")
            return load_environment(path, inherited or {})

    def test_overrides_quotes_and_empty_values(self):
        env = self.load(
            'AGENT_MODEL="qwen3.8-flash"\nAGENT_API_KEY=\n'
            'AGENT_EXTRA_BODY_JSON={"enable_thinking":false}',
            {"AGENT_API_KEY": "existing"},
        )
        self.assertEqual(env["AGENT_MODEL"], "qwen3.8-flash")
        self.assertEqual(env["AGENT_API_KEY"], "existing")

    def test_commands_are_never_evaluated(self):
        self.assertEqual(self.load('AGENT_MODEL=$(exit 99)')["AGENT_MODEL"], '$(exit 99)')

    def test_prometheus_configuration_is_project_local_data(self):
        env = self.load(
            'PROMETHEUS_BASE_URL=http://127.0.0.1:9090\n'
            'PROMETHEUS_BEARER_TOKEN=local-test-token\n'
            'PROMETHEUS_QUERIES_FILE=config/prometheus.json'
        )
        self.assertEqual(env['PROMETHEUS_BASE_URL'], 'http://127.0.0.1:9090')
        self.assertEqual(env['PROMETHEUS_BEARER_TOKEN'], 'local-test-token')

    def test_every_documented_variable_is_accepted_by_both_launchers(self):
        root = Path(__file__).resolve().parents[1]
        example = (root / ".env.local.example").read_text(encoding="utf-8")
        names = {line.split("=")[0] for line in example.splitlines() if line and not line.startswith("#")}
        self.assertEqual(names, ALLOWED)
        self.assertEqual(names, set(re.findall(r"'([A-Z_]+)'", (root / "scripts/load-env.ps1").read_text(encoding="utf-8"))))

    def test_rejects_duplicates_and_unknown_variables_without_echoing(self):
        for text in ['AGENT_MODEL=x\nAGENT_MODEL=secret-value', 'PASSWORD=secret-value', 'secret-value']:
            with self.assertRaises(ValueError) as ctx:
                self.load(text)
            self.assertNotIn('secret-value', str(ctx.exception))


if __name__ == '__main__':
    unittest.main()
