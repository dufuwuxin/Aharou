#!/usr/bin/env python3
"""经 GitHub API 只推指定文件：以远端分支 tree 为 base，替换给定路径后建 commit 推进分支。

不需要本地拥有远端对象，也不碰任何 tag（远端有正在跑的 release tag 时不会把它挪走）。
文件内容取工作区当前内容；工作区里已不存在的路径视为删除。
推完同样需要对齐本地：git fetch origin && git reset --hard origin/<分支>（会丢弃本地未推的改动，先确认）。
"""

import argparse
import os
import stat
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from push import _gh  # noqa: E402


def parse_args():
    p = argparse.ArgumentParser(
        description="经 GitHub API 只把指定文件推到远端分支，不碰 tag。",
        epilog="示例：python3 .github/scripts/push/push_paths.py rules.d/40-git-release.md docs/agent-user-parity.md\n"
               "      python3 .github/scripts/push/push_paths.py app/x.kt --branch main -m 'fix(core): ...' --dry-run",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    p.add_argument("paths", nargs="+", help="要推的文件（相对仓库根或当前目录；工作区里已删除的视为删除）")
    p.add_argument("--branch", default="main", help="远端分支（默认 main）")
    p.add_argument("-m", "--message", help="commit message（默认取本地 HEAD 的 message）")
    p.add_argument("--repo-dir", default=".", help="本地仓库目录（默认当前目录）")
    p.add_argument("--repo", help="GitHub 仓库 owner/name（默认从 origin 解析）")
    p.add_argument("--dry-run", action="store_true", help="只发 GET，打印将上传的文件与写请求")
    return p.parse_args()


def to_repo_path(root, path):
    abs_path = os.path.abspath(os.path.expanduser(path))
    rel = os.path.relpath(abs_path, root)
    if rel == os.pardir or rel.startswith(os.pardir + os.sep) or os.path.isabs(rel):
        _gh.die("%s 不在仓库 %s 内" % (path, root))
    # 只解析父目录；Git 120000 需保留末级符号链接文本。
    real_root = os.path.realpath(root)
    real_parent = os.path.realpath(os.path.dirname(abs_path))
    if os.path.commonpath((real_root, real_parent)) != real_root:
        _gh.die("%s 不在仓库 %s 内" % (path, root))
    return rel.replace(os.sep, "/"), abs_path


def read_local(root, rel):
    if os.path.isabs(rel) or any(part in (".", "..") for part in Path(rel).parts):
        _gh.die("%s 不是仓库内相对路径" % rel)
    real_root = os.path.realpath(root)
    real_parent = os.path.realpath(os.path.join(real_root, os.path.dirname(rel)))
    if os.path.commonpath((real_root, real_parent)) != real_root:
        _gh.die("%s 不在仓库 %s 内" % (rel, root))
    parent_rel = os.path.relpath(real_parent, real_root)
    if os.open not in os.supports_dir_fd or not hasattr(os, "O_DIRECTORY") or not hasattr(os, "O_NOFOLLOW"):
        _gh.die("当前平台不支持安全的目录相对打开")

    directory_flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    parent_fd = os.open(os.sep, directory_flags)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
    try:
        components = Path(real_root).parts[1:]
        if parent_rel != ".":
            components += Path(parent_rel).parts
        for component in components:
            child_fd = os.open(component, directory_flags, dir_fd=parent_fd)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
            os.close(parent_fd)
            parent_fd = child_fd

        name = os.path.basename(rel)
        path_stat = os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
        if stat.S_ISLNK(path_stat.st_mode):
            target = os.readlink(name, dir_fd=parent_fd)
            return "120000", target.encode("utf-8", "surrogateescape")
        if not stat.S_ISREG(path_stat.st_mode):
            _gh.die("%s 不是普通文件或符号链接" % rel)

        file_fd = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=parent_fd)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
        try:
            opened_stat = os.fstat(file_fd)
            if not stat.S_ISREG(opened_stat.st_mode):
                _gh.die("%s 在读取前变为非普通文件" % rel)
            if (path_stat.st_dev, path_stat.st_ino) != (opened_stat.st_dev, opened_stat.st_ino):
                _gh.die("%s 在读取前发生变化" % rel)
            mode = "100755" if opened_stat.st_mode & stat.S_IXUSR else "100644"
            with os.fdopen(file_fd, "rb") as source:
                file_fd = None
                return mode, source.read()
        finally:
            if file_fd is not None:
                os.close(file_fd)
    finally:
        os.close(parent_fd)


def main():
    args = parse_args()
    root = _gh.repo_root(os.path.expanduser(args.repo_dir))
    owner, name = _gh.resolve_repo(root, args.repo)
    token, source = _gh.get_token(root, required=not args.dry_run)
    _gh.log("仓库 %s/%s，分支 %s，token 来源：%s%s" % (owner, name, args.branch, source,
                                                 "（dry-run）" if args.dry_run else ""))
    gh = _gh.GitHub(owner, name, token)

    uploads, deletions, seen = [], [], set()
    for p in args.paths:
        rel, abs_path = to_repo_path(root, p)
        if rel in seen:
            continue
        seen.add(rel)
        if os.path.lexists(abs_path):
            mode, content = read_local(root, rel)
            uploads.append((rel, mode, content))
            print("  上传 %s（mode %s，%d 字节）" % (rel, mode, len(content)))
        else:
            deletions.append(rel)
            print("  删除 %s" % rel)

    remote_sha = gh.get_ref("heads/" + args.branch)
    if not remote_sha:
        _gh.die("远端没有分支 %s" % args.branch)
    base_tree = gh.get_commit(remote_sha)["tree"]["sha"]
    _gh.log("远端 %s = %s" % (args.branch, remote_sha[:8]))

    message = args.message or _gh.git(root, "log", "-1", "--pretty=%B")
    entries = _gh.upload_blobs(gh, uploads, args.dry_run)
    # 删除要求远端确有该路径，否则 GitHub 建 tree 会报 422；事先查一遍给出明确报错。
    for rel in deletions:
        try:
            gh.get(gh.repo_path("/contents/%s?ref=%s" % (_gh.quote_ref(rel), remote_sha)))
        except _gh.GhError as e:
            if e.status == 404:
                _gh.die("%s 本地与远端都不存在，无法删除" % rel)
            raise
        entries.append({"path": rel, "mode": "100644", "type": "blob", "sha": None})

    new_sha = _gh.create_commit(gh, remote_sha, base_tree, entries, message, None, args.dry_run)
    _gh.update_branch(gh, args.branch, new_sha, args.dry_run)

    if args.dry_run:
        print("[dry-run] 未发任何写请求；实际执行将把远端 %s 从 %s 推进到新 commit" % (args.branch, remote_sha[:8]))
        return
    print("%s → %s（远端 %s）" % (remote_sha[:8], new_sha[:8], args.branch))
    print("对齐本地（会丢弃未推改动，先确认）：git fetch origin && git reset --hard origin/%s" % args.branch)


if __name__ == "__main__":
    try:
        main()
    except _gh.GhError as e:
        _gh.die(str(e))
    except KeyboardInterrupt:
        _gh.die("已中断", 130)
