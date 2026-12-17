#!/usr/bin/env python3
"""收尾前检查任务清单是否全部完成。

用途：AI 汇报「做完了」之前必须先跑这个脚本。清单存在 `.aharou/task-list.md`，
未勾选项（`- [ ]`）就是没做完的事——脚本默认非零退出，此时不许说完成。
仅 --checkpoint 允许验证提交，仍列出未完成项，不代表完成或发布。

清单格式（Markdown 复选框，一项一行）：

    - [x] 已完成的事
    - [ ] 还没做的事

清单文件不存在时视为通过（没有待办可查）。
"""
import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
TASK_FILE = ROOT / ".aharou" / "task-list.md"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--checkpoint', action='store_true', help='仅允许验证提交，不代表完成或发布')
    args = parser.parse_args()
    if args.checkpoint:
        print("[CHECKPOINT] 仅验证提交，非完成/非发布")
    if not TASK_FILE.is_file():
        if not args.checkpoint:
            print("[OK] 没有任务清单文件（.aharou/task-list.md），视为无待办")
        return 0
    text = TASK_FILE.read_text(encoding="utf-8")
    pending = [
        line.strip()[5:].strip()
        for line in text.splitlines()
        if line.lstrip().startswith("- [ ]")
    ]
    if not pending:
        if not args.checkpoint:
            print("[OK] 任务清单已全部勾完")
        return 0
    status = 'PENDING' if args.checkpoint else 'FAIL'
    print(f"[{status}] 还有 {len(pending)} 项没做完：")
    for item in pending:
        print(f"  - {item}")
    print("\n未完成之前不许汇报「全部完成」。")
    return 0 if args.checkpoint else 1


if __name__ == "__main__":
    sys.exit(main())
