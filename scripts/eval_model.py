#!/usr/bin/env python3
"""Run the model evaluation with .env.local loaded. Extra arguments are passed to the eval CLI.

Usage (from any directory):
  python3 scripts/eval_model.py --k=1
  python3 scripts/eval_model.py --k=3 --input-price-per-million=0.3 --output-price-per-million=0.6 --currency=CNY
"""
import os
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run  # noqa: E402

jar = run.ROOT / "target" / "ops-pilot-1.0.0.jar"
if not jar.exists():
    sys.exit("找不到 target/ops-pilot-1.0.0.jar，请先在项目根目录运行 mvn -B -ntp verify")
env = run.load_environment(run.ROOT / ".env.local", os.environ)
if not env.get("AGENT_API_KEY"):
    sys.exit(".env.local 中没有 AGENT_API_KEY")
args = ["java", "-jar", str(jar), "--eval", "--gateway=model"] + sys.argv[1:]
sys.exit(subprocess.call(args, env=env, cwd=run.ROOT))
