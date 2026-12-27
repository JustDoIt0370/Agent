"""检查演示脚本中不需要启动进程的部分。"""
import os
from pathlib import Path
import re
import socket
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import demo


class DemoTest(unittest.TestCase):
    def test_faults_match_the_example_service(self):
        source = (ROOT / "examples/order-service/src/main/java/demo/OrderService.java").read_text(encoding="utf-8")
        fields = set(re.findall(r"(?:int|boolean) (\w+)", re.search(r"record Fault\(([^)]*)\)", source)[1]))
        injected = [set(fault) for _, fault in demo.FAULTS.values()]
        # 进程退出由菜单 4 直接停掉进程，不用注入。
        self.assertEqual(set().union(*injected), fields - {"crash"})
        for choice in [*demo.FAULTS, demo.STOP]:
            self.assertRegex(demo.MENU, rf"(?m)(^|\s){choice} \S")

    def test_alertmanager_gets_a_private_token(self):
        template = (ROOT / "examples/monitoring/alertmanager.yml").read_text(encoding="utf-8")
        config = demo.alertmanager_config(template, "random-token")
        self.assertIn("credentials: random-token", config)
        self.assertNotIn("change-me", config)
        with self.assertRaises(demo.DemoError):
            demo.alertmanager_config("receivers: []", "random-token")

    def test_simulated_faults_never_reach_the_real_chat(self):
        own = {"AGENT_MODEL": "m", "NOTIFY_CHANNEL": "WECOM", "NOTIFY_WEBHOOK_URL": "https://example.com", "NOTIFY_SECRET": "s",
               "PROMETHEUS_BASE_URL": "https://prod.example.com", "ALERT_WEBHOOK_TOKEN": "own"}
        env = demo.ops_environment(own, "random-token")
        self.assertEqual(env, {"AGENT_MODEL": "m", "PROMETHEUS_BASE_URL": "http://127.0.0.1:9090", "ALERT_WEBHOOK_TOKEN": "random-token"})
        self.assertIn("/data/demo/", demo.DATABASE)

    def test_rebuilds_only_when_sources_changed(self):
        with tempfile.TemporaryDirectory() as directory:
            project = Path(directory)
            source = project / "src/main/App.java"
            source.parent.mkdir(parents=True)
            for path in (project / "pom.xml", source):
                path.write_text("x")
                os.utime(path, (100, 100))
            jar = project / "app.jar"
            self.assertTrue(demo.needs_build(project, jar))
            jar.write_text("x")
            os.utime(jar, (200, 200))
            self.assertFalse(demo.needs_build(project, jar))
            os.utime(source, (300, 300))
            self.assertTrue(demo.needs_build(project, jar))

    def test_errors_of_the_last_demo_are_cleared(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            for name in ("order-service.log", "order-service.log.2026-12-24.0.gz", "notes.txt"):
                (folder / name).write_text("x")
            demo.clear_logs(folder)
            self.assertEqual([p.name for p in folder.iterdir()], ["notes.txt"])
            # 第一次演示时还没有这个目录。
            demo.clear_logs(folder / "missing")

    def test_reports_ports_in_use(self):
        with socket.socket() as server:
            server.bind(("127.0.0.1", 0))
            server.listen()
            port = server.getsockname()[1]
            self.assertEqual(demo.busy_ports([port]), [port])
        self.assertEqual(demo.busy_ports([port]), [])

    def test_finds_tools_unpacked_next_to_the_project(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tool = root / "tools/made-up-1.0.linux-amd64/made-up-tool"
            self.assertIsNone(demo.find_tool("made-up-tool", root))
            tool.parent.mkdir(parents=True)
            tool.with_suffix(".yml").write_text("x")
            self.assertIsNone(demo.find_tool("made-up-tool", root))
            tool.write_text("x")
            self.assertEqual(demo.find_tool("made-up-tool", root), str(tool))


if __name__ == "__main__":
    unittest.main()
