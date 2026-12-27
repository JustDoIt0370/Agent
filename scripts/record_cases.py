#!/usr/bin/env python3
"""把示例服务的故障录成回放评测的考题，写入 src/main/resources/live-cases/。

先用 scripts/demo.py 启动演示环境，再运行本脚本。每道题都是真实运行的数据：注入故障，等指标反映出来，
再通过 OpsPilot 读取信号、日志和最近 60 分钟的趋势。演示环境最好已经正常运行 1 小时以上，这样才有 1 小时前的数据可以对比。
"""
import argparse
import json
import os
from pathlib import Path
import queue
import sys
import threading
import time
from typing import NamedTuple
import urllib.request

OUTPUT = Path(__file__).resolve().parent.parent / "src/main/resources/live-cases"
# 本机地址不经过系统代理。
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))
CORES = os.cpu_count() or 4


class Case(NamedTuple):
    id: str
    title: str
    # 依次注入的故障，以及各自持续的秒数；最后一段结束时录制。指标取最近 2 分钟，持续 130 秒才能完全反映出来。
    phases: list
    expected: str
    # 结论里应该提到的内容，竖线分隔的写法任选其一。
    mentions: list = []
    # 录制时另一个实例上的故障。
    neighbour: dict = None
    # 会影响整台机器，或者录完后服务不能再用：等其他题都录完，再逐个录制。
    alone: bool = False


CASES = [
    Case("healthy", "没有故障", [({}, 5)], "HEALTHY"),
    Case("slow-query", "慢查询，每次占用连接 450 毫秒", [({"queryMs": 450}, 130)], "SLOW_DATABASE"),
    Case("slow-query-mild", "慢查询，刚超过阈值，连接池还没有排队", [({"queryMs": 260}, 130)], "SLOW_DATABASE"),
    Case("slow-query-early", "慢查询刚开始 40 秒", [({"queryMs": 450}, 40)], "SLOW_DATABASE"),
    Case("downstream-503", "下游返回 503", [({"stockStatus": 503}, 130)], "DOWNSTREAM_FAILURE", ["/stock/{id}"]),
    Case("downstream-slow", "下游变慢，但没有报错", [({"stockMs": 500}, 130)], "DOWNSTREAM_FAILURE", ["/stock/{id}"]),
    Case("downstream-timeout", "下游超时", [({"stockMs": 1500}, 130)], "DOWNSTREAM_FAILURE", ["/stock/{id}"]),
    Case("downstream-flaky", "下游偶尔返回 503，失败比例没有越过阈值", [({"stockStatus": 503}, 1), ({}, 24)] * 5 + [({}, 5)],
         "DOWNSTREAM_FAILURE", ["/stock/{id}"]),
    Case("database-down", "数据库停止服务", [({"databaseDown": True}, 130)], "DATABASE_UNREACHABLE"),
    Case("code-bug", "代码缺陷，四分之一的订单空指针", [({"bug": True}, 130)], "APPLICATION_ERROR", ["OrderService.discount"]),
    Case("connection-leak", "4 个连接借出后没有归还", [({"leakedConnections": 4}, 130)], "POOL_EXHAUSTION", ["归还|泄漏|泄露"]),
    Case("memory-leak", "堆内存没有释放", [({"retainedMb": 200}, 130)], "JVM_MEMORY_PRESSURE"),
    Case("recovered", "下游故障刚恢复，日志里还有之前的报错", [({"stockStatus": 503}, 180), ({}, 150)], "HEALTHY"),
    Case("slow-query-and-503", "慢查询和下游 503 同时发生", [({"queryMs": 450, "stockStatus": 503}, 130)], "UNKNOWN", ["数据库", "下游"]),
    Case("bug-and-slow-downstream", "代码缺陷和下游变慢同时发生", [({"bug": True, "stockMs": 500}, 130)], "UNKNOWN", ["OrderService.discount", "下游"]),
    Case("cpu-busy", "本服务占满 CPU", [({"busyThreads": CORES}, 130)], "CPU_SATURATION", alone=True),
    Case("noisy-neighbour", "同一台机器上的其他进程占满 CPU", [({}, 130)], "CPU_SATURATION", ["其他进程|其它进程"],
         neighbour={"busyThreads": CORES}, alone=True),
    Case("instance-down", "实例退出", [({"crash": True}, 60)], "INSTANCE_DOWN", alone=True),
]


class Target(NamedTuple):
    service: str
    address: str


def call(url, body=None):
    data = None if body is None else json.dumps(body).encode()
    with HTTP.open(urllib.request.Request(url, data, {"Content-Type": "application/json"}), timeout=30) as response:
        return json.load(response)


def inject(target, fault):
    try:
        call(target.address + "/fault", fault)
    except OSError:
        # 进程退出时来不及应答。
        if not fault.get("crash"):
            raise


def capture(ops, target, case):
    """用一次规则诊断取得信号和日志，再逐个读取趋势；结论不写进考题。"""
    run = call(ops + "/api/live/investigations", {"service": target.service, "mode": "BASELINE", "question": "录制考题 " + case.id})
    while run["status"] in ("PENDING", "RUNNING"):
        time.sleep(0.5)
        run = call(f"{ops}/api/investigations/{run['id']}")
    evidence = {item["tool"]: item for item in run["evidence"]}
    signals = evidence["get_service_signals"]
    trends = {}
    for signal in signals["data"]["signals"]:
        trend = call(f"{ops}/api/live/services/{target.service}/trend?signal={signal['id']}&minutes=60")
        trends[signal["id"]] = [point["value"] for point in trend["points"]]
    content = {
        "id": case.id, "title": case.title, "service": target.service, "expected": case.expected, "mentions": case.mentions,
        "recordedAt": signals["collectedAt"], "signals": signals["data"], "logs": evidence["query_service_logs"]["data"], "trends": trends,
    }
    return run["diagnosis"]["causeCode"], content


def layout(value, depth=3):
    """外层每项一行，里层不换行，方便查看改动。"""
    if depth == 0 or not isinstance(value, (dict, list)) or not value:
        return json.dumps(value, ensure_ascii=False)
    if isinstance(value, dict):
        items = [json.dumps(key) + ": " + layout(item, depth - 1) for key, item in value.items()]
        return "{\n" + ",\n".join(items) + "\n}"
    return "[\n" + ",\n".join(layout(item, depth - 1) for item in value) + "\n]"


def save(content, target):
    """统一成同一个服务名和地址，考题与录制时用了哪个实例无关。"""
    text = layout(content).replace(target.address.removeprefix("http://"), "127.0.0.1:8090").replace(target.service, "order-service")
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / (content["id"] + ".json")).write_text(text + "\n", encoding="utf-8")


def record(ops, target, other, case):
    print(f"{case.id}：开始，用 {target.service} 录制", flush=True)
    try:
        if case.neighbour:
            inject(other, case.neighbour)
        for fault, seconds in case.phases:
            inject(target, fault)
            time.sleep(seconds)
        cause, content = capture(ops, target, case)
        save(content, target)
        print(f"{case.id}：已保存，规则判断为 {cause}，正确答案是 {case.expected}", flush=True)
    finally:
        if case.neighbour:
            inject(other, {})
        if not case.phases[-1][0].get("crash"):
            inject(target, {})


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--ops", default="http://127.0.0.1:8080", help="OpsPilot 的地址")
    parser.add_argument("--targets", nargs="+", default=["order-service=http://127.0.0.1:8090"], metavar="服务名=地址",
                        help="示例服务；多个实例可以同时录制不同的题")
    parser.add_argument("--only", nargs="+", choices=[case.id for case in CASES], metavar="编号", help="只录制这些题")
    parser.add_argument("--rest", type=int, default=180, help="同一个实例录完一题后，恢复正常的秒数")
    options = parser.parse_args()
    targets = [Target(*item.split("=", 1)) for item in options.targets]
    selected = [case for case in CASES if not options.only or case.id in options.only]
    if len(targets) < 2 and any(case.neighbour for case in selected):
        print("只有一个实例，跳过需要两个实例的题。")
        selected = [case for case in selected if not case.neighbour]

    waiting = queue.SimpleQueue()
    for case in selected:
        if not case.alone:
            waiting.put(case)
    failed = []

    def attempt(target, other, case):
        try:
            record(options.ops, target, other, case)
        except (OSError, KeyError, TypeError) as error:
            failed.append(case.id)
            print(f"{case.id}：录制失败，{type(error).__name__}: {error}", file=sys.stderr, flush=True)

    def work(target):
        while True:
            try:
                case = waiting.get_nowait()
            except queue.Empty:
                return
            attempt(target, None, case)
            time.sleep(options.rest)

    workers = [threading.Thread(target=work, args=(target,)) for target in targets]
    for worker in workers:
        worker.start()
    for worker in workers:
        worker.join()
    for case in selected:
        if case.alone:
            attempt(targets[0], targets[-1], case)
            time.sleep(options.rest)
    if failed:
        print("没有录成：" + "、".join(failed), file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
