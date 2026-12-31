#!/usr/bin/env python3
"""启动整套演示：示例订单服务、Prometheus、Alertmanager 和 OpsPilot，并按数字注入故障。"""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.request

from run import build, load_environment, prepare_runtime_jar

ROOT = Path(__file__).resolve().parent.parent
DATA = ROOT / "data/demo"
PAGE = "http://127.0.0.1:8080/#live"
SERVICE = "order-service"
STOP = "4"
# 没有写出来的项由示例服务恢复正常。
FAULTS = {
    "0": ("恢复正常", {}),
    "1": ("数据库慢", {"queryMs": 450}),
    "2": ("下游返回 503", {"stockStatus": 503}),
    "3": ("下游变慢", {"stockMs": 500}),
    "5": ("数据库停止服务", {"databaseDown": True}),
    "6": ("代码缺陷，部分订单空指针", {"bug": True}),
    "7": ("连接泄漏", {"leakedConnections": 4}),
    "8": ("内存泄漏", {"retainedMb": 200}),
    "9": ("CPU 打满", {"busyThreads": os.cpu_count() or 4}),
}
MENU = """输入数字切换故障：
  1 数据库慢        2 下游返回 503    3 下游变慢
  4 停掉示例服务    5 数据库停止      6 代码缺陷
  7 连接泄漏        8 内存泄漏        9 CPU 打满（会占满本机 CPU）
  0 恢复正常        q 退出"""
# 演示的故障是假的，不能发到真实的群里；数据也不和正式使用时的混在一起。
NOT_IN_DEMO = {"NOTIFY_CHANNEL", "NOTIFY_WEBHOOK_URL", "NOTIFY_SECRET"}
DATABASE = "jdbc:h2:file:./data/demo/opspilot;DB_CLOSE_ON_EXIT=FALSE"
# 本机地址不经过系统代理。
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class DemoError(RuntimeError):
    """可以直接显示给用户的失败原因。"""


def find_tool(name, root=ROOT):
    """先找 PATH，再找解压到 tools/ 目录的官方压缩包。"""
    found = shutil.which(name)
    if found:
        return found
    for path in sorted((root / "tools").glob(f"*/{name}*")):
        if path.is_file() and path.name in {name, name + ".exe"}:
            return str(path)
    return None


def clear_last_demo(logs, alertmanager):
    """清掉上一次演示留下的、会影响这一次的记录。"""
    leftovers = [
        # 报错可能还在 15 分钟之内，会和这一次的混在一起。
        *logs.glob("order-service.log*"),
        # 通知过的告警一小时内不再通知，再演示同一种故障时就不会自动诊断。
        *alertmanager.glob("nflog*"),
    ]
    for old in leftovers:
        # 正被别的程序打开时删不掉，不影响演示。
        with contextlib.suppress(OSError):
            old.unlink()


def busy_ports(ports):
    busy = []
    for port in ports:
        with socket.socket() as probe:
            probe.settimeout(0.5)
            if probe.connect_ex(("127.0.0.1", port)) == 0:
                busy.append(port)
    return busy


def alertmanager_config(template, token):
    """仓库里的示例配置只有占位符，每次演示换成随机凭证。"""
    if template.count("change-me") != 1:
        raise DemoError("examples/monitoring/alertmanager.yml 中没有找到 change-me 占位符。")
    return template.replace("change-me", token)


def ops_environment(settings, token):
    """模型等配置沿用自己的，监控地址和告警凭证换成演示用的。"""
    env = {name: value for name, value in settings.items() if name not in NOT_IN_DEMO}
    return env | {"PROMETHEUS_BASE_URL": "http://127.0.0.1:9090", "ALERT_WEBHOOK_TOKEN": token}


class Demo:
    def __init__(self):
        # 告警入口的凭证，每次演示都不同。
        self.token = secrets.token_hex(16)
        self.processes = {}
        self.stopped = set()
        # 示例服务的启动参数，停掉后按它重新启动。
        self.service = None

    def start(self, name, command, ready, cwd=ROOT, env=None):
        log = DATA / "logs" / (name + ".log")
        log.parent.mkdir(parents=True, exist_ok=True)
        # 子进程不直接响应 Ctrl+C，由本脚本按顺序停止。
        group = {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP} if os.name == "nt" else {"start_new_session": True}
        with log.open("wb") as output:
            process = subprocess.Popen(command, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=output, stderr=output, **group)
        self.processes[name] = process
        self.stopped.discard(name)
        print(f"  正在启动 {name}", flush=True)
        for _ in range(120):
            if process.poll() is not None:
                raise DemoError(f"{name} 启动后退出，原因见 {log}")
            try:
                with HTTP.open(ready, timeout=2) as response:
                    if response.status == 200:
                        return
            except OSError:
                time.sleep(0.5)
        raise DemoError(f"{name} 在 60 秒内没有就绪，日志见 {log}")

    def stop(self, name):
        process = self.processes.get(name)
        self.stopped.add(name)
        if process is None or process.poll() is not None:
            return
        process.terminate()
        try:
            process.wait(10)
        except subprocess.TimeoutExpired:
            process.kill()

    def stop_all(self):
        for name in reversed(list(self.processes)):
            self.stop(name)

    def watch(self):
        """后台检查：有组件意外退出时提示一次。"""
        while True:
            time.sleep(2)
            for name, process in list(self.processes.items()):
                if process.poll() is not None and name not in self.stopped:
                    self.stopped.add(name)
                    print(f"\n{name} 意外退出，原因见 {DATA / 'logs' / (name + '.log')}", flush=True)


def start_everything(demo):
    java, prometheus, alertmanager = find_tool("java"), find_tool("prometheus"), find_tool("alertmanager")
    if not java:
        raise DemoError("没有找到 java，请安装 JDK 21。")
    if not prometheus:
        raise DemoError(
            "没有找到 prometheus。请从 https://prometheus.io/download/ 下载，解压到本项目的 tools/ 目录后重试；"
            "macOS 也可以执行 brew install prometheus alertmanager。"
        )
    busy = busy_ports([8080, 8090, 8190, 9090] + ([9093] if alertmanager else []))
    if busy:
        raise DemoError(f"端口 {'、'.join(map(str, busy))} 已被占用，请先关闭占用它们的程序。")

    example = ROOT / "examples/order-service"
    example_jar = example / "target/order-service-1.0.0.jar"
    ops_jar = ROOT / "target/ops-pilot-1.0.0.jar"
    build(example, example_jar, find_tool("mvn"))
    build(ROOT, ops_jar, find_tool("mvn"))

    monitoring = ROOT / "examples/monitoring"
    clear_last_demo(example / "logs", DATA / "alertmanager")
    demo.service = [SERVICE, [java, "-Xmx256m", "-jar", str(example_jar)], "http://127.0.0.1:8090/actuator/health", example]
    demo.start(*demo.service)
    demo.start("prometheus", [
        prometheus, f"--config.file={monitoring / 'prometheus.yml'}", "--web.listen-address=127.0.0.1:9090",
        f"--storage.tsdb.path={DATA / 'prometheus'}",
    ], "http://127.0.0.1:9090/-/ready")
    if alertmanager:
        config = DATA / "alertmanager.yml"
        config.write_text(alertmanager_config((monitoring / "alertmanager.yml").read_text(encoding="utf-8"), demo.token), encoding="utf-8")
        demo.start("alertmanager", [
            alertmanager, f"--config.file={config}", "--web.listen-address=127.0.0.1:9093",
            f"--storage.path={DATA / 'alertmanager'}", "--cluster.listen-address=",
        ], "http://127.0.0.1:9093/-/ready")
    else:
        print("  没有找到 alertmanager，跳过告警；仍可在页面上手动诊断。")
    env = ops_environment(load_environment(ROOT / ".env.local", os.environ), demo.token)
    # 演示固定使用示例配置，不受自己的 live-services.yml 影响。
    demo.start("opspilot", [
        java, "-jar", str(prepare_runtime_jar(ROOT)), "--server.port=8080", f"--spring.datasource.url={DATABASE}",
        "--spring.config.additional-location=file:./live-services.example.yml",
    ], "http://127.0.0.1:8080/api/live/status", env=env)


def post(url, body, **headers):
    request = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"} | headers)
    with HTTP.open(request, timeout=5):
        pass


def end_alerts(token):
    """组件停掉后不会再有恢复通知；退出前补一次，下次演示时旧告警才不会还显示告警中。"""
    with HTTP.open("http://127.0.0.1:9093/api/v2/alerts", timeout=5) as response:
        alerts = json.load(response)
    ended = {"status": "resolved", "endsAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    post("http://127.0.0.1:8080/api/alerts/alertmanager", {"alerts": [alert | ended for alert in alerts]},
         Authorization=f"Bearer {token}")


def choose(demo, choice):
    if choice == STOP:
        demo.stop(SERVICE)
        print("已停掉示例服务。")
    elif choice in FAULTS:
        if demo.processes[SERVICE].poll() is not None:
            demo.start(*demo.service)
        title, fault = FAULTS[choice]
        post("http://127.0.0.1:8090/fault", fault)
        print(f"已切换：{title}。")
    else:
        print("请输入 0–9 或 q。")
        return
    if choice == "0":
        print("约 2 分钟后数据和告警恢复正常。")
    else:
        print("约 1 分钟后触发告警，再过 1 分钟自动诊断；手动诊断请等 2 分钟，否则会混有切换之前的数据。")


def main():
    argparse.ArgumentParser(description=__doc__).parse_args()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    demo = Demo()
    try:
        start_everything(demo)
        threading.Thread(target=demo.watch, daemon=True).start()
        print(f"\n已就绪，打开 {PAGE}\n")
        print(MENU)
        while True:
            try:
                choice = input("> ").strip().lower()
            except EOFError:
                # 没有终端可以输入，例如在后台运行；一直等到被停止。
                while True:
                    time.sleep(60)
            if choice == "q":
                return 0
            if choice:
                try:
                    choose(demo, choice)
                except OSError:
                    print("示例服务没有响应，请稍后重试。")
    except KeyboardInterrupt:
        return 0
    except RuntimeError as error:
        print(f"\n启动失败：{error}", file=sys.stderr)
        return 1
    except ValueError:
        print("\n启动失败：.env.local 格式无效，请运行 python3 scripts/run.py --check 检查；内容不显示。", file=sys.stderr)
        return 1
    finally:
        if demo.processes:
            print("正在停止全部组件", flush=True)
            # 有组件没启动或已经停掉时不用补。
            with contextlib.suppress(OSError):
                end_alerts(demo.token)
            demo.stop_all()


if __name__ == "__main__":
    sys.exit(main())
