#!/usr/bin/env python3
"""逐节点跑 workflow debug，记录每个节点能不能真实执行。

用法：python backend/tools/workflow_node_probe.py [case ...]
前置：后端 8080 已启动，账号 admin/admin；KB/文档/模型 id 见 CASES。
输出：终端表格 + logs/workflow-node-probe.json（完整响应）。
"""
from __future__ import annotations

import json
import sys
import urllib.error
import urllib.request
from pathlib import Path

BASE = "http://127.0.0.1:8080/api/v1"
APP_ID = "10a481fb-15ad-4ba9-8613-4c4224a1e133"
KB_ID = "49dd348e-cfa3-4ec4-bca7-349898a9bccf"
DOC_ID = "632f8ce3-ce63-41c0-96e9-40c082afdd7d"
CHAT_MODEL = "10ba5063-c0aa-4423-8d50-391f8b7ac4c5"
IMAGE_MODEL = "a17de149-b84b-4088-8cd0-94d1e3860a6e"
STT_MODEL = "9a4a27ff-08c5-4ff8-a3af-36b7ff62d75e"
TTS_MODEL = "040b7e72-63d5-43fa-8fd4-3a15a55c5535"
# 应用节点只认已发布的编排应用；这里是本地测试用的叶子应用（start→reply）
APPLICATION_ID = "4f607d80-631f-4970-a4a1-1c335fec42b5"


def n(id_, type_, config=None, title=None, x=100):
    return {"id": id_, "type": type_, "title": title or id_, "position": {"x": x, "y": 100}, "config": config or {}}


def e(source, target, handle=None):
    edge = {"source": source, "target": target}
    if handle:
        edge["sourceHandle"] = handle
    return edge


def base_graph(mid, mid_type, mid_config, reply, *, prefix_nodes=None):
    nodes = [n("start", "START_NODE")]
    edges = []
    prev = "start"
    for node in prefix_nodes or []:
        nodes.append(node)
        edges.append(e(prev, node["id"]))
        prev = node["id"]
    nodes.append(n(mid, mid_type, mid_config, title=nodes_title(mid_type), x=700))
    edges.append(e(prev, mid))
    nodes.append(n("reply", "REPLY_NODE", {"content": reply}, x=900))
    edges.append(e(mid, "reply"))
    return {"nodes": nodes, "edges": edges}


def nodes_title(type_):
    return {
        "BASE_NODE": "基础信息", "FUNCTION_NODE": "函数", "NUMBER_CONDITION_NODE": "数值判断",
        "SEARCH_DATASET_NODE": "知识检索", "RERANKER_NODE": "重排", "DOCUMENT_EXTRACT_NODE": "文档提取",
        "IMAGE_GENERATE_NODE": "图像生成", "IMAGE_UNDERSTAND_NODE": "图像理解",
        "TEXT_TO_SPEECH_NODE": "语音合成", "SPEECH_TO_TEXT_NODE": "语音识别",
        "CONDITION_NODE": "条件判断",
    }.get(type_, type_)


def cases():
    # 1 基础信息：输入全量写回
    yield "BASE_NODE", {"query": "hello base"}, base_graph(
        "base", "BASE_NODE", {"fields": ["a", "b"]}, "字段=${basic_info_fields}；输入=${basic_info_input}")

    # 2 函数：upper
    yield "FUNCTION_NODE", {"query": "hello function"}, base_graph(
        "fn", "FUNCTION_NODE", {"functionName": "upper", "args": [{"from": "variable", "value": "query"}]},
        "结果=${function_result}")

    # 3 数值条件：命中 big
    graph = {"nodes": [
        n("start", "START_NODE"),
        n("num", "NUMBER_CONDITION_NODE", {"fallbackBranchId": "small", "branches": [
            {"id": "big", "logic": "AND", "conditions": [
                {"variable": ["start", "query"], "operator": "GT", "value": "60"}]}]}),
        n("big", "REPLY_NODE", {"content": "big:${query}"}),
        n("small", "REPLY_NODE", {"content": "small:${query}"}),
    ], "edges": [e("start", "num"), e("num", "big", "big"), e("num", "small", "small")]}
    yield "NUMBER_CONDITION_NODE(GT 80)", {"query": "80"}, graph
    yield "NUMBER_CONDITION_NODE(fallback 10)", {"query": "10"}, graph

    # 4 知识检索
    yield "SEARCH_DATASET_NODE", {"query": "差旅住宿标准是多少"}, base_graph(
        "search", "SEARCH_DATASET_NODE", {"kbIds": [KB_ID], "retrieval": {"mode": "HYBRID", "topK": 5}},
        "检索=${retrieval_result}")

    # 5 重排：接在检索后
    yield "RERANKER_NODE", {"query": "差旅住宿标准"}, base_graph(
        "rerank", "RERANKER_NODE", {"topK": 3, "question": "差旅住宿标准"},
        "重排=${rerank_result}", prefix_nodes=[
            n("search", "SEARCH_DATASET_NODE", {"kbIds": [KB_ID], "retrieval": {"mode": "HYBRID", "topK": 5}}, x=400)])

    # 6 文档提取
    yield "DOCUMENT_EXTRACT_NODE", {"query": "费用报销"}, base_graph(
        "doc", "DOCUMENT_EXTRACT_NODE", {"docId": DOC_ID}, "长度=${document_markdown}")

    # 7 图像生成（桩）
    yield "IMAGE_GENERATE_NODE", {"query": "一只在窗台晒太阳的橘猫"}, base_graph(
        "img", "IMAGE_GENERATE_NODE", {"modelId": IMAGE_MODEL, "size": "1024x1024"}, "图=${image_key}")

    # 8 图像理解：先生成再理解（桩没有视觉，预期失败，用于记录边界）
    yield "IMAGE_UNDERSTAND_NODE", {"query": "一只橘猫"}, base_graph(
        "vision", "IMAGE_UNDERSTAND_NODE", {"modelId": CHAT_MODEL, "question": "图里是什么"},
        "描述=${image_description}", prefix_nodes=[
            n("img", "IMAGE_GENERATE_NODE", {"modelId": IMAGE_MODEL, "size": "512x512"}, x=400)])

    # 9 TTS
    yield "TEXT_TO_SPEECH_NODE", {"query": "欢迎使用知识助理平台"}, base_graph(
        "tts", "TEXT_TO_SPEECH_NODE", {"modelId": TTS_MODEL, "voice": "alloy", "sourceKey": "query"}, "音频=${audio_key}")

    # 10 STT：接在 TTS 后
    yield "SPEECH_TO_TEXT_NODE", {"query": "欢迎使用知识助理平台"}, base_graph(
        "stt", "SPEECH_TO_TEXT_NODE", {"modelId": STT_MODEL, "filename": "speech.mp3"}, "转写=${speech_transcript}",
        prefix_nodes=[n("tts", "TEXT_TO_SPEECH_NODE", {"modelId": TTS_MODEL, "voice": "alloy", "sourceKey": "query"}, x=400)])

    # 11 应用节点：调用已发布简单应用
    yield "APPLICATION_NODE", {"query": "年假怎么计算"}, base_graph(
        "app", "APPLICATION_NODE", {"applicationId": APPLICATION_ID, "version": "latest"},
        "应用=${app_output}")

    # 12 条件判断（走模型）
    graph = {"nodes": [
        n("start", "START_NODE"),
        n("cond", "CONDITION_NODE", {"fallbackBranchId": "other", "branches": [
            {"id": "tech", "expression": "用户在问技术实现细节"},
            {"id": "other", "expression": "其它情况", "type": "else"}]}),
        n("tech", "REPLY_NODE", {"content": "tech"}),
        n("other", "REPLY_NODE", {"content": "other"}),
    ], "edges": [e("start", "cond"), e("cond", "tech", "tech"), e("cond", "other", "other")]}
    yield "CONDITION_NODE", {"query": "这个接口怎么实现分页？"}, graph


def login():
    req = urllib.request.Request(BASE + "/auth/login", data=json.dumps({"username": "admin", "password": "admin"}).encode(),
                                 headers={"Content-Type": "application/json"}, method="POST")
    return json.load(urllib.request.urlopen(req, timeout=30))["data"]["accessToken"]


def run(token, name, inputs, graph):
    body = {"graph": graph, "inputs": inputs}
    req = urllib.request.Request(f"{BASE}/assistants/{APP_ID}/workflow/debug", data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", "Authorization": "Bearer " + token},
                                 method="POST")
    try:
        data = json.load(urllib.request.urlopen(req, timeout=180))["data"]
        return {"case": name, "ok": data.get("ok"), "paused": data.get("paused"), "errors": data.get("errors"),
                "finalOutput": data.get("finalOutput"), "nodeTrail": [x.get("type") for x in data.get("nodeTrail") or []],
                "elapsedMs": data.get("elapsedMs")}
    except urllib.error.HTTPError as exc:
        return {"case": name, "ok": False, "http": exc.code, "body": exc.read().decode(errors="replace")[:800]}
    except Exception as exc:  # noqa: BLE001
        return {"case": name, "ok": False, "error": str(exc)}


def main():
    token = login()
    wanted = set(sys.argv[1:])
    results = []
    for name, inputs, graph in cases():
        if wanted and not any(w in name for w in wanted):
            continue
        result = run(token, name, inputs, graph)
        results.append(result)
        out = result.get("finalOutput")
        if isinstance(out, str) and len(out) > 200:
            out = out[:200] + f"...（{len(out)} 字）"
        print(f"{name:38} ok={result.get('ok')} paused={result.get('paused')} "
              f"trail={result.get('nodeTrail')} output={out!r} errors={result.get('errors')}")
    Path("logs").mkdir(exist_ok=True)
    Path("logs/workflow-node-probe.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
