#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""把一个插件目录推到 NAS 上的 AstrBot 插件目录，可选重启容器。

和 deploy_plugin.py 的区别：那个只管音箱插件、还会改 cmd_config.json 的 platform 段；
这个纯粹「拷目录」，用来部署不需要挂 platform 的普通插件。

    NAS_HOST=192.168.31.107 NAS_USER=gaozhen NAS_PASS=*** \
    ASTRBOT_DATA=/vol1/docker/volumes/qqbot-astrbot-data/_data \
    python deploy_plugin_dir.py ../astrbot_plugin_tool_gate --restart

参数：
    <local_dir>        本地插件目录（目录名就是插件名）
    --restart          拷完 `docker restart astrbot`
    --dry-run          只打印将要做什么
"""
from __future__ import annotations

import argparse
import os
import posixpath
import sys
from pathlib import Path

import paramiko

SKIP = {"__pycache__", ".git", ".idea", ".vscode"}
SKIP_SUFFIX = (".pyc", ".log", ".zip")


def sftp_mkdirs(sftp: paramiko.SFTPClient, remote: str) -> None:
    parts, cur = remote.strip("/").split("/"), ""
    for part in parts:
        cur += "/" + part
        try:
            sftp.stat(cur)
        except IOError:
            sftp.mkdir(cur)


def upload_dir(sftp, local: Path, remote: str) -> int:
    sftp_mkdirs(sftp, remote)
    count = 0
    for path in sorted(local.rglob("*")):
        rel = path.relative_to(local)
        if any(part in SKIP for part in rel.parts):
            continue
        if path.is_file() and path.suffix.lower() in SKIP_SUFFIX:
            continue
        target = posixpath.join(remote, rel.as_posix())
        if path.is_dir():
            sftp_mkdirs(sftp, target)
        else:
            sftp.put(str(path), target)
            count += 1
    return count


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("local_dir")
    ap.add_argument("--restart", action="store_true")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    local = Path(args.local_dir).resolve()
    if not local.is_dir():
        sys.exit("不是目录：%s" % local)
    name = local.name

    host = os.environ.get("NAS_HOST", "")
    user = os.environ.get("NAS_USER", "")
    password = os.environ.get("NAS_PASS", "")
    key = os.environ.get("NAS_KEY", "")
    data = os.environ.get("ASTRBOT_DATA", "/AstrBot/data")
    if not host or not user or not (password or key):
        sys.exit("缺 NAS_HOST / NAS_USER / (NAS_PASS 或 NAS_KEY)")

    remote_dir = posixpath.join(data, "plugins", name)
    print("本地：%s" % local)
    print("远端：%s@%s:%s" % (user, host, remote_dir))
    if args.dry_run:
        for p in sorted(local.rglob("*")):
            if p.is_file():
                print("  +", p.relative_to(local).as_posix())
        return 0

    cli = paramiko.SSHClient()
    cli.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    common = dict(port=22, timeout=20, banner_timeout=30, auth_timeout=30)
    if key:
        cli.connect(host, username=user, key_filename=os.path.expanduser(key), **common)
    else:
        cli.connect(host, username=user, password=password,
                    look_for_keys=False, allow_agent=False, **common)

    sftp = cli.open_sftp()
    count = upload_dir(sftp, local, remote_dir)
    sftp.close()
    print("已上传 %d 个文件" % count)

    # AstrBot 的插件目录里若残留旧的 __pycache__，重启后会加载旧字节码
    cli.exec_command("rm -rf %s/__pycache__" % remote_dir, timeout=30)[1].read()
    print("已清理 __pycache__")

    if args.restart:
        out = cli.exec_command("docker restart astrbot", timeout=180)[1].read().decode("utf-8", "replace")
        print("重启容器：%s" % (out.strip() or "ok"))
    cli.close()
    print("\n下一步：AstrBot 面板 →「插件」里确认 %s 已加载，看日志里的「工具挂载」行。" % name)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
