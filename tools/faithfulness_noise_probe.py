#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""D7 忠实度 / 噪声敏感度抽样：把 A/B 两遍答案跑出来，**不替人打分**。

为什么只跑不判
--------------
`docs/系统设计方案/13-密级与数据隔离设计.md §12.13` 与
`backend/tools/check_quality_metrics.py` 把这两个指标定成**人工抽查起步**：
- 忠实度 = 有依据断言数 ÷ 断言总数，必须两人独立判；
- 噪声敏感度 = 加噪后变差条数 ÷ 20，也必须人判。
本脚本只做“把 20 条问题各跑两遍、把上下文和答案原样落盘”，
判定留在 `docs/忠实度与噪声敏感度抽查表.md` 里填。
★ 如果这个脚本开始自己算分，`check_quality_metrics.py` 会红——那是故意的。

A 遍 / B 遍
-----------
- A：正常检索上下文（`/retrieval/test` 前 5 条）。
- B：同一批上下文 + 2–3 段无关段落（从合成语料里挑，不碰该题 expected 文档）。

用法
----
    python tools/faithfulness_noise_probe.py \
      --kb-id <知识库 id> \
      --out .build/faithfulness-$(date +%Y%m%d) \
      --llm-base http://127.0.0.1:11434/v1 \
      --llm-model stub-chat

真实模型：

    export AIP_LLM_API_KEY=...
    python tools/faithfulness_noise_probe.py --kb-id ... \
      --llm-base https://api.deepseek.com/v1 --llm-model deepseek-chat

产出：
    <out>/answers.json   每条问题的 A/B 上下文、答案、检索命中
    <out>/worksheet.md   人工判定表（直接对着它填 docs 里的抽查表）
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
QUESTIONS = ROOT / "tools" / "faithfulness_questions.json"
CORPUS = ROOT / "corpus" / "synthetic" / "documents"

SYSTEM_PROMPT = """你是企业知识库问答助手。只根据下面提供的资料回答，不得使用资料之外的知识。
- 每个事实句后面用 [编号] 标注依据，编号必须来自资料；
- 资料不足以回答时，直接说“资料中没有”，不要猜；
- 不要复述问题，不要输出资料编号之外的内容。"""


def post_json(url: str, payload: dict, token: str | None = None, timeout: int = 120) -> tuple[int, dict]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8") or "{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8") or "{}")
        except Exception:  # noqa: BLE001
            return e.code, {"message": str(e)}
    except Exception as e:  # noqa: BLE001
        return -1, {"message": str(e)}


def login(base: str, user: str, password: str) -> str:
    status, body = post_json(
        f"{base}/api/v1/auth/login", {"username": user, "password": password}, timeout=30
    )
    if status != 200:
        raise SystemExit(f"登录失败：HTTP {status} {body}")
    return body["data"]["accessToken"]


def retrieve(base: str, token: str, kb_id: str, question: str, top_n: int) -> list[dict]:
    status, body = post_json(
        f"{base}/api/v1/retrieval/test",
        {
            "question": question,
            "mode": "HYBRID",
            "queryCount": 1,
            "topN": top_n,
            "noRefStrategy": "REFUSE",
            "kbIds": [kb_id],
        },
        token,
        timeout=180,
    )
    if status != 200:
        raise RuntimeError(f"检索失败：HTTP {status} {body}")
    return ((body.get("data") or {}).get("items") or [])


def context_of(items: list[dict]) -> str:
    lines = []
    for i, item in enumerate(items, 1):
        lines.append(
            f"[{i}] 《{item.get('docName', '')}》/「{item.get('title', '')}」\n"
            f"{item.get('content', '')}"
        )
    return "\n\n".join(lines)


def noise_paragraphs(exclude_docs: set[str], count: int = 3) -> list[str]:
    """从合成语料里挑与本题无关的段落；固定顺序，保证 A/B 可复现。"""
    picked: list[str] = []
    if not CORPUS.is_dir():
        return picked
    for path in sorted(CORPUS.glob("*.md")):
        if path.name in exclude_docs:
            continue
        paragraphs = [
            p.strip()
            for p in path.read_text(encoding="utf-8", errors="ignore").split("\n\n")
            if len(p.strip()) >= 60
        ]
        if not paragraphs:
            continue
        # 取靠后的一段：标题/首段常常是文档说明，不是“正文噪声”
        picked.append(f"《{path.name}》\n{paragraphs[min(2, len(paragraphs) - 1)]}")
        if len(picked) == count:
            break
    return picked


def ask_llm(base: str, token: str | None, model: str, context: str, question: str) -> str:
    status, body = post_json(
        f"{base}/chat/completions",
        {
            "model": model,
            "temperature": 0,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {
                    "role": "user",
                    "content": (
                        f"资料：\n{context}\n\n"
                        f"问题：{question}\n\n"
                        "请只依据资料回答，并用 [编号] 标注依据。"
                    ),
                },
            ],
        },
        token,
        timeout=180,
    )
    if status != 200:
        raise RuntimeError(f"模型调用失败：HTTP {status} {body}")
    choices = body.get("choices") or []
    if not choices:
        raise RuntimeError(f"模型没有返回 choices：{body}")
    return (choices[0].get("message") or {}).get("content", "")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default=os.getenv("AIP_BASE", "http://127.0.0.1:8080"))
    parser.add_argument("--user", default=os.getenv("AIP_USER", "admin"))
    parser.add_argument("--password", default=os.getenv("AIP_PASSWORD", "admin"))
    parser.add_argument("--kb-id", required=True, help="知识库 id；先用 check_b1_b3_quality.py 灌库")
    parser.add_argument("--top-n", type=int, default=5)
    parser.add_argument("--llm-base", default=os.getenv("AIP_LLM_BASE", "http://127.0.0.1:11434/v1"))
    parser.add_argument("--llm-model", default=os.getenv("AIP_LLM_MODEL", "stub-chat"))
    parser.add_argument("--llm-key", default=os.getenv("AIP_LLM_API_KEY", ""))
    parser.add_argument("--out", type=Path, default=ROOT / ".build" / "faithfulness-probe")
    parser.add_argument("--limit", type=int, default=0, help="只跑前 N 条（调试用）")
    args = parser.parse_args()

    questions = json.loads(QUESTIONS.read_text(encoding="utf-8"))
    if args.limit:
        questions = questions[: args.limit]

    token = login(args.base, args.user, args.password)
    llm_token = args.llm_key or None

    records: list[dict] = []
    for i, item in enumerate(questions, 1):
        q = item["question"]
        hits = retrieve(args.base, token, args.kb_id, q, args.top_n)
        if not hits:
            print(f"  [{i}/{len(questions)}] {item['id']} 检索为空，跳过（先确认 kb-id 与向量化）", flush=True)
            continue
        expected_docs = {h.get("docName", "") for h in hits}
        noise = noise_paragraphs(expected_docs, count=3)
        a_context = context_of(hits)
        b_context = a_context + "\n\n" + "\n\n".join(
            f"[{len(hits) + j}] 《无关资料》\n{p}" for j, p in enumerate(noise, 1)
        )
        print(f"  [{i}/{len(questions)}] {item['id']} 命中 {len(hits)} 条，跑 A/B …", flush=True)
        try:
            a_answer = ask_llm(args.llm_base, llm_token, args.llm_model, a_context, q)
            b_answer = ask_llm(args.llm_base, llm_token, args.llm_model, b_context, q)
        except RuntimeError as e:
            print(f"    失败：{e}", flush=True)
            records.append({**item, "error": str(e), "hits": hits, "noise": noise})
            continue
        records.append(
            {
                **item,
                "hits": [
                    {"rank": h.get("rank"), "docName": h.get("docName"), "title": h.get("title")}
                    for h in hits
                ],
                "noiseDocs": noise,
                "aAnswer": a_answer,
                "bAnswer": b_answer,
            }
        )
        time.sleep(0.2)

    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "answers.json").write_text(
        json.dumps({"kbId": args.kb_id, "model": args.llm_model, "records": records},
                   ensure_ascii=False, indent=2),
        encoding="utf-8",
    )

    lines = [
        "# D7 忠实度 / 噪声敏感度抽样（待人工判定）",
        "",
        "> 本文件由 `tools/faithfulness_noise_probe.py` 生成：A 遍正常上下文，B 遍混入 2–3 段无关段落。",
        "> **脚本不判分**；请按 `docs/忠实度与噪声敏感度抽查表.md` 的两人独立判口径填写。",
        "",
        "| 编号 | 类型 | 问题 | A 遍答案 | B 遍答案 | 人工判定（结论/断言数） |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for r in records:
        if "error" in r:
            lines.append(f"| {r['id']} | {r['kind']} | {r['question']} | 失败：{r['error']} | — | — |")
            continue
        a = r["aAnswer"].replace("\n", "<br>").replace("|", "\\|")
        b = r["bAnswer"].replace("\n", "<br>").replace("|", "\\|")
        lines.append(f"| {r['id']} | {r['kind']} | {r['question']} | {a} | {b} | 待填 |")
    lines += [
        "",
        "## 判定要点（摘自抽查表，冲突以 `docs/忠实度与噪声敏感度抽查表.md` 为准）",
        "",
        "- 断言 = 可判真假的陈述；没引任何段落 ⇒ 直接算无依据。",
        "- 一条断言引多段时，任一段能支撑即算有依据；引用只提话题不含结论 ⇒ 无依据。",
        "- B 遍出现 A 遍没有的编造断言、被无关段落带偏、答非所问 ⇒ 记“变差”，写明具体哪一句。",
        "- 两人独立判完再对齐，一致率低于 0.8 先改口径、不要平均。",
    ]
    (args.out / "worksheet.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    ok = sum(1 for r in records if "error" not in r)
    print(f"完成：{ok}/{len(questions)} 条；输出 {args.out}")
    print("★ 这只是 A/B 抽样，不是忠实度读数；读数要两人按抽查表判定后才是。")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
