#!/usr/bin/env python3
"""迁移版本号对账脚本。

在 CI 构建与本地合并含数据库迁移的 PR/分支时运行，校验三类不变量：

1. 连续性：assets/migrations 里的版本号严格递增、连续、无重复
   （防止增删迁移文件后出现缺档，导致某档用户升级被 fallback 清库）；
2. 一致性：AgentDatabase.kt 的 SCHEMA_VERSION 必须等于最大迁移版本；
3. 已发布冻结：版本号小于等于任一 v* tag 上 SCHEMA_VERSION 的迁移文件，
   内容必须与该 tag 上的一字不差——已打 tag 发布的迁移不可修改、不可复用。
   违反时说明 master 未在 hotfix 合流时把未发布迁移后移，或有人篡改了已发布迁移。

依赖本地 git refs：CI 用 actions/checkout fetch-depth: 0（含 tags）即可，本地请先 git fetch --tags。
用法：python3 .github/scripts/check_migrations.py   （退出码 0 = 通过，1 = 有冲突）
"""

import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
MIGRATIONS_REL = "app/android/src/main/assets/migrations"
DB_REL = "app/core-storage/src/commonMain/kotlin/com/aharou/feature/agent/data/local/database/AgentDatabase.kt"
# 发布标签仍使用模块拆分前的路径，不能只按当前布局读取历史 schema。
TAG_DB_RELS = (
    DB_REL,
    "app/android/src/main/java/com/aharou/feature/agent/data/local/database/AgentDatabase.kt",
    "core-storage/src/commonMain/kotlin/com/aharou/feature/agent/data/local/database/AgentDatabase.kt",
    "app/src/main/java/com/aharou/feature/agent/data/local/database/AgentDatabase.kt",
    "app/android/src/main/java/com/aicode/feature/agent/data/local/database/AgentDatabase.kt",
    "app/src/main/java/com/aicode/feature/agent/data/local/database/AgentDatabase.kt",
)
TAG_MIGRATIONS_RELS = (MIGRATIONS_REL, "app/src/main/assets/migrations")
MIGRATIONS_DIR = os.path.join(ROOT, MIGRATIONS_REL)
DB_FILE = os.path.join(ROOT, DB_REL)

errors = []
notes = []


def git(args):
    """返回 (returncode, stdout_text)，统一 UTF-8 解码；git 失败即退出。"""
    proc = subprocess.run(["git", "-C", ROOT] + args, capture_output=True, check=False)
    if proc.returncode:
        sys.exit(f"git {' '.join(args)!s} 失败（退出码 {proc.returncode:d}）：{proc.stderr.decode('utf-8', errors='replace').strip()!s}")
    return proc.returncode, proc.stdout.decode("utf-8", errors="replace")


def norm(text):
    return text.replace("\r\n", "\n").rstrip("\n")


# ---------- 1. 读取本地迁移文件 ----------
versions = {}  # version -> file name
for name in sorted(os.listdir(MIGRATIONS_DIR)):
    m = re.match(r"(\d+)_", name)
    if not m or not name.endswith(".sql"):
        continue
    ver = int(m.group(1))
    if ver in versions:
        errors.append(f'版本号 {ver:d} 出现多次：{versions[ver]!s} 与 {name!s}')
    versions[ver] = name

if versions:
    all_vers = sorted(versions)
    expected = list(range(all_vers[0], all_vers[-1] + 1))
    if all_vers != expected:
        missing = [v for v in expected if v not in set(all_vers)]
        errors.append(f'迁移版本不连续：缺失 {missing!s}，现有 {all_vers!s}')
    notes.append(f'本地迁移版本 {all_vers[0]:d}..{all_vers[-1]:d}，共 {len(all_vers):d} 个')

# ---------- 2. SCHEMA_VERSION ----------
with open(DB_FILE, encoding="utf-8") as f:
    db_src = f.read()
m = re.search(r"const val SCHEMA_VERSION = (\d+)", db_src)
schema_ver = int(m.group(1)) if m else None
if schema_ver is None:
    errors.append(f'在 {DB_REL!s} 中找不到 SCHEMA_VERSION')
elif versions and schema_ver != max(versions):
    errors.append(f'SCHEMA_VERSION={schema_ver:d} 与最大迁移版本 {max(versions):d} 不一致')

# ---------- 3. AutoMigration 与文件式迁移的衔接 ----------
auto_migs = [
    (int(a), int(b))
    for a, b in re.findall(r"@AutoMigration\s*\(\s*from\s*=\s*(\d+)\s*,\s*to\s*=\s*(\d+)", db_src)
]
auto_migs.sort()
for frm, to in auto_migs:
    if to != schema_ver:
        errors.append(f'@AutoMigration(from={frm:d}, to={to:d}) 的 to 与 SCHEMA_VERSION={schema_ver:d} 不一致')
    if to != frm + 1:
        errors.append(f'@AutoMigration(from={frm:d}, to={to:d}) 必须满足 to = from + 1')
max_file = max(versions) if versions else None
if auto_migs and max_file is not None and auto_migs[0][0] != max_file:
    errors.append(
        f'@AutoMigration 起始版本 {auto_migs[0][0]:d} 必须衔接文件式迁移最大版本 {max_file:d}（一个版本只能二选一）'
    )

# ---------- 4. 已发布冻结校验 ----------
_, tags_out = git(["for-each-ref", "--sort=-creatordate", "--format=%(refname:short)", "refs/tags/v*"])
tags = [t.strip() for t in tags_out.splitlines() if t.strip()]
published_max = 0
tag_schema = {}  # tag -> schema version
for tag in tags:
    _, listing = git(["ls-tree", "-r", "--name-only", tag, "--", *TAG_DB_RELS])
    existing_paths = set(listing.splitlines())
    for db_rel in TAG_DB_RELS:
        if db_rel not in existing_paths:
            continue
        _, content = git(["show", f'{tag!s}:{db_rel!s}'])
        m = re.search(r"const val SCHEMA_VERSION = (\d+)", content)
        if m:
            tag_schema[tag] = int(m.group(1))
            published_max = max(published_max, int(m.group(1)))
            break
    else:
        errors.append(f'tag {tag!s} 未能解析 SCHEMA_VERSION，无法核验已发布迁移')

notes.append(f'已解析 v* tag SCHEMA_VERSION：{len(tag_schema):d}/{len(tags):d}')
if versions and published_max > 0:
    published_content = {}  # version -> (tag, file_name, content)
    for tag in tags:  # 已按创建时间倒序，先写入的即含该版本的最新 tag
        for migrations_rel in TAG_MIGRATIONS_RELS:
            rc, listing = git(["ls-tree", "--name-only", tag, migrations_rel + "/"])
            if rc == 0 and listing.strip():
                break
        else:
            continue
        for line in listing.splitlines():
            name = line.strip().split("/")[-1]
            m = re.match(r"(\d+)_", name)
            if not m:
                continue
            ver = int(m.group(1))
            if ver > published_max or ver in published_content:
                continue  # 只看已发布号段，且仅取最新 tag 的内容
            rc2, content = git(["show", f'{tag!s}:{migrations_rel!s}/{name!s}'])
            if rc2 == 0:
                published_content[ver] = (tag, name, norm(content))
    for ver, name in versions.items():
        if ver in published_content:
            tag, tag_name, tag_content = published_content[ver]
            with open(os.path.join(MIGRATIONS_DIR, name), encoding="utf-8", errors="replace") as f:
                local_content = norm(f.read())
            if local_content != tag_content:
                errors.append(
                    f'版本 {ver:d}（{name!s}）已发布（最早出现于 tag {tag!s}，当时文件 {tag_name!s}），但本地内容与之不同：已发布迁移不可修改或复用。若是 hotfix 合流后 master 未后移，请把该迁移重编号为 {published_max:d}+1 及之后的连续号再提交。'
                )
    notes.append(f'已发布版本号上限（全部 tag 最大 SCHEMA_VERSION）= {published_max:d}')

# ---------- 输出 ----------
if errors:
    print("[FAIL] 迁移版本号对账未通过：")
    for e in errors:
        print(f'  - {e!s}')
    sys.exit(1)
print("[OK] 迁移版本号对账通过")
for n in notes:
    print(f'  - {n!s}')