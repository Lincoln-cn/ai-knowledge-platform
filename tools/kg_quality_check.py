#!/usr/bin/env python
"""知识图谱抽取质量对比：拿固定的黄金集去量"现在这一版还剩多少对"。

用法（真栈后端要起着）：
  python tools/kg_quality_check.py --kb-id <kbId>
  python tools/kg_quality_check.py --kb-id <kbId> --golden corpus/kg/golden-entities.jsonl

★ 为什么要有它。改抽取规则的每一轮，能看到的都只是"总量变了"或"抓几个名字看一眼"。
   这两种信号都解释得通任意方向 —— 总量降了可能是清掉了噪声，也可能是砍掉了真机构。
   黄金集把判断固定下来，于是每一轮比的是同一个刻度。

★ 三个数的含义
   ok 存活率   = 黄金集里标 ok 的 70 条，现在库里还剩多少（**越高越好**，降了说明改坏了）
   bad 残留率  = 标 bad 的 65 条，现在还在库里多少（**越低越好**）
   净化率      = 1 - bad 残留率

   unsure 的 15 条不参与计算 —— 它们是我判不准的（"赔偿责任"算不算职责），
   算进去只会让数字看起来精确。

★ 退出码：ok 存活 < 阈值 或 bad 残留 > 阈值 ⇒ 1（CI 可以直接用）。
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.request

OK_FLOOR = 0.90
BAD_CEILING = 0.20
PAGE = 500


def login(base, username, password):
    body = json.dumps({"username": username, "password": password}).encode()
    req = urllib.request.Request(
        base + "/auth/login",
        data=body,
        method="POST",
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read())["data"]["accessToken"]


def call(base, path, token, method="GET", body=None):
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + token}
    req = urllib.request.Request(base + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            return json.loads(resp.read())
    except urllib.error.HTTPError as failure:
        return {"__err": failure.code, "__body": failure.read()[:300].decode("utf-8", "ignore")}


def names_in_library(base, kb_id, token):
    """库里当前的 (type, name) 集合；翻页取全 —— 单页上限 500。"""
    out = set()
    page = 1
    while True:
        result = call(base, "/knowledge-bases/%s/entities?page=%d&size=%d" % (kb_id, page, PAGE), token)
        if "__err" in result:
            raise SystemExit("拉实体失败：%s %s" % (result["__err"], result["__body"]))
        data = result["data"]
        rows = data["list"]
        for row in rows:
            out.add((row["type"], row["name"]))
        if len(rows) < PAGE or page * PAGE >= data["total"]:
            return out
        page += 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default=os.environ.get("AIP_BASE", "http://localhost:18088/api/v1"))
    parser.add_argument("--kb-id", required=True)
    parser.add_argument("--golden", default="corpus/kg/golden-entities.jsonl")
    parser.add_argument("--user", default=os.environ.get("AIP_USER", "admin"))
    parser.add_argument("--password", default=os.environ.get("AIP_PASSWORD", "admin"))
    args = parser.parse_args()

    golden = []
    with open(args.golden, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                golden.append(json.loads(line))

    token = login(args.base, args.user, args.password)
    present = names_in_library(args.base, args.kb_id, token)

    ok_rows = [row for row in golden if row["verdict"] == "ok"]
    bad_rows = [row for row in golden if row["verdict"] == "bad"]
    ok_alive = [row for row in ok_rows if (row["type"], row["name"]) in present]
    bad_alive = [row for row in bad_rows if (row["type"], row["name"]) in present]

    ok_rate = len(ok_alive) / len(ok_rows) if ok_rows else 1.0
    bad_rate = len(bad_alive) / len(bad_rows) if bad_rows else 0.0

    print("黄金集 %d 条（ok %d / bad %d / unsure 不计）" % (len(golden), len(ok_rows), len(bad_rows)))
    print("库里当前 %d 个实体" % len(present))
    print()
    print("  ok 存活率   %6.1f%%  (%d/%d)   %s" % (ok_rate * 100, len(ok_alive), len(ok_rows),
                                               "✓" if ok_rate >= OK_FLOOR else "✗ 低于 %.0f%%" % (OK_FLOOR * 100)))
    print("  bad 残留率  %6.1f%%  (%d/%d)   %s" % (bad_rate * 100, len(bad_alive), len(bad_rows),
                                               "✓" if bad_rate <= BAD_CEILING else "✗ 高于 %.0f%%" % (BAD_CEILING * 100)))
    print("  净化率      %6.1f%%" % ((1 - bad_rate) * 100))

    if bad_alive:
        print()
        print("  仍然残留的 bad（前 10 条）：")
        for row in bad_alive[:10]:
            print("    %-6s %s" % (row["type"], row["name"]))
    if len(ok_alive) < len(ok_rows):
        print()
        print("  被改坏的 ok（前 10 条）：")
        for row in ok_rows:
            if (row["type"], row["name"]) not in present:
                print("    %-6s %s" % (row["type"], row["name"]))

    return 0 if (ok_rate >= OK_FLOOR and bad_rate <= BAD_CEILING) else 1


if __name__ == "__main__":
    sys.exit(main())
