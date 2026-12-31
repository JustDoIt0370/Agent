#!/usr/bin/env python3
"""Cross-platform local launcher. Configuration is data, never executable code."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent.parent
ALLOWED = {"AGENT_API_KEY", "AGENT_BASE_URL", "AGENT_MODEL", "AGENT_EXTRA_BODY_JSON",
           "AGENT_TIMEOUT_SECONDS", "AGENT_ROUND_TIMEOUT_SECONDS",
           "EMBEDDING_BASE_URL", "EMBEDDING_API_KEY", "EMBEDDING_MODEL", "EMBEDDING_MIN_SIMILARITY",
           "PROMETHEUS_BASE_URL", "PROMETHEUS_BEARER_TOKEN", "PROMETHEUS_QUERIES_FILE",
           "LOKI_BASE_URL", "LOKI_BEARER_TOKEN", "LOKI_TENANT",
           "ALERT_WEBHOOK_TOKEN", "LIVE_ALERT_MODE", "LIVE_RUNBOOK_DIR", "LIVE_PUBLIC_URL",
           "NOTIFY_CHANNEL", "NOTIFY_WEBHOOK_URL", "NOTIFY_SECRET"}


def needs_build(project, jar):
    """没有构建过，或源码比构建产物新。"""
    if not jar.is_file():
        return True
    built = jar.stat().st_mtime
    # 目录也要看：删除文件时，只有所在目录的修改时间会变。
    sources = [project / "pom.xml", project / "src/main", *(project / "src/main").rglob("*")]
    return any(p.stat().st_mtime > built for p in sources)


def build(project, jar, maven):
    """源码改过才重新构建；失败时抛出的说明可以直接显示给用户。"""
    if not needs_build(project, jar):
        return
    if not maven:
        raise RuntimeError("需要先构建，但没有找到 Maven（mvn），请安装后重试。")
    print(f"  正在构建 {jar.name}，第一次会下载依赖", flush=True)
    # 先清理，否则已经删除的文件还会留在构建产物里。
    if subprocess.run([maven, "-q", "-B", "-ntp", "-f", str(project / "pom.xml"), "-DskipTests", "clean", "package"]).returncode:
        raise RuntimeError("构建失败，请查看上面的 Maven 输出。")


def prepare_runtime_jar(root):
    """Keep the running archive independent of subsequent Maven rebuilds."""
    source = root / "target/ops-pilot-1.0.0.jar"
    runtime = root / "artifacts/runtime"
    runtime.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=runtime, prefix="build-", suffix=".tmp", delete=False) as output:
            temporary = Path(output.name)
            with source.open("rb") as input_file:
                shutil.copyfileobj(input_file, output)
        digest = hashlib.sha256(temporary.read_bytes()).hexdigest()
        snapshot = runtime / ("ops-pilot-" + digest + ".jar")
        if snapshot.exists():
            if hashlib.sha256(snapshot.read_bytes()).hexdigest() != digest:
                raise ValueError("Runtime archive integrity check failed")
        else:
            os.replace(temporary, snapshot)
        return snapshot
    finally:
        if temporary is not None and temporary.exists():
            temporary.unlink()


def load_environment(path, inherited):
    env = inherited.copy()
    if not path.exists():
        return env
    values = {}
    for number, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        match = re.fullmatch(r"([A-Z_]+)\s*=(.*)", line)
        if not match or match[1] not in ALLOWED or match[1] in values:
            raise ValueError(f"配置第 {number} 行格式无效、变量不支持或重复；内容不显示。")
        key, value = match[1], match[2].strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        values[key] = value
    env.update({key: value for key, value in values.items() if value})
    return env


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="只检查本地配置，不调用模型")
    parser.add_argument("--eval-search", action="store_true", help="只运行检索评测，不启动服务")
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    try:
        env = load_environment(ROOT / ".env.local", os.environ)
        if not 1 <= args.port <= 65535:
            raise ValueError("端口应在 1 到 65535 之间。")
        endpoint = urlsplit(env.get("AGENT_BASE_URL", "https://api.openai.com"))
        if (
            endpoint.scheme not in {"http", "https"}
            or not endpoint.hostname
            or endpoint.username
            or endpoint.password
            or endpoint.query
            or endpoint.fragment
        ):
            raise ValueError("接口地址无效；应为不含凭据、查询参数和片段的 HTTP(S) 地址。")
        if endpoint.path.rstrip("/").endswith("/v1"):
            raise ValueError("AGENT_BASE_URL 请去掉结尾 /v1，由 Spring AI 补齐。")
        extra = json.loads(env.get("AGENT_EXTRA_BODY_JSON", "{}"))
        if not isinstance(extra, dict) or set(extra) & {"model", "messages", "tools", "stream", "api_key"}:
            raise ValueError("额外模型参数必须为 JSON 对象，且不能覆盖模型、消息、工具或密钥。")
        if args.check:
            print("本地配置检查通过（尚未验证服务端认证、余额或模型权限）。")
            print("模型：" + env.get("AGENT_MODEL", "gpt-4.1-mini"))
            print("服务主机：" + endpoint.hostname)
            print("密钥：" + ("已配置，内容不显示" if env.get("AGENT_API_KEY") else "未配置，可运行规则模式"))
            print("向量模型：" + (env.get("EMBEDDING_MODEL") or "未配置，手册只按关键词查找"))
            print("Prometheus：" + ("已填写地址，连接需在页面验证" if env.get("PROMETHEUS_BASE_URL") else "未配置，可继续使用本地实验室"))
            return 0
        jar = ROOT / "target/ops-pilot-1.0.0.jar"
        if args.eval_search:
            # 改了手册却评测旧的构建产物，得出的结论是错的。
            build(ROOT, jar, shutil.which("mvn"))
        if not jar.is_file():
            raise ValueError("请先运行 mvn -B -ntp verify 构建项目。")
        jar = prepare_runtime_jar(ROOT)
        os.chdir(ROOT)
        os.execvpe("java", ["java", "-jar", str(jar), "--eval-search" if args.eval_search else f"--server.port={args.port}"], env)
    except (OSError, ValueError):
        # Never echo malformed configuration, URLs, or credential-bearing OS errors.
        print("启动失败：请检查 .env.local 的 AGENT_* / PROMETHEUS_* 变量、JSON 参数、接口地址、端口，以及 Java 和构建产物；配置内容不显示。", file=sys.stderr)
        return 1
    except RuntimeError as error:
        print(f"启动失败：{error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
