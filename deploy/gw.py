# -*- coding: utf-8 -*-
"""网关（192.168.1.204）SSH 连接助手。

凭据一律从环境变量读取，不写进代码：
    export GW_HOST=192.168.1.204
    export GW_USER=root
    export GW_PASS=***
    可选 GW_PORT=22
"""
import os
import paramiko

HOST = os.environ.get("GW_HOST", "192.168.1.204")
PORT = int(os.environ.get("GW_PORT", "22"))
USER = os.environ.get("GW_USER", "root")
PASS = os.environ.get("GW_PASS", "")


def conn(timeout=20):
    if not PASS:
        raise SystemExit("缺少 GW_PASS 环境变量（网关 SSH 密码）")
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(HOST, port=PORT, username=USER, password=PASS, timeout=timeout)
    return c


def run(c, cmd, timeout=300):
    _, o, e = c.exec_command(cmd, timeout=timeout)
    return (o.read().decode("utf-8", "replace"),
            e.read().decode("utf-8", "replace"))


def put(c, local, remote):
    s = c.open_sftp()
    try:
        s.put(local, remote)
    finally:
        s.close()
