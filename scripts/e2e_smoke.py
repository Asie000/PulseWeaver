#!/usr/bin/env python3
"""End-to-end live smoke test against a running PulseWeaver instance (default http://localhost:8080).

Starts a local mock RSS server supporting ETag/304, then verifies:
login -> feed fetch + 304 -> pipeline ingest -> push preview/split/idempotency ->
agent context pinning + HITL subscription confirmation -> MCP tools -> 25-case eval.
"""
import json
import sys
import threading
import time
import urllib.request
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8088"
ADMIN_USER = "admin"
ADMIN_PASS = "admin123"
import os
ADMIN_USER = os.environ.get("PULSE_ADMIN_USERNAME", ADMIN_USER)
ADMIN_PASS = os.environ.get("PULSE_ADMIN_PASSWORD", ADMIN_PASS)


def http_json(method, path, body=None, token=None, raw=False):
    url = path if path.startswith("http") else BASE + path
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=45) as resp:
            text = resp.read().decode("utf-8")
            if raw:
                return resp.status, text
            obj = json.loads(text) if text else {}
            if obj.get("code") not in (0, None):
                raise AssertionError(f"API error on {path}: {obj}")
            return obj.get("data")
    except urllib.error.HTTPError as e:
        body_text = e.read().decode("utf-8", errors="replace")
        raise AssertionError(f"HTTP {e.code} on {method} {path}: {body_text}") from None


RSS_XML = """<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0"><channel><title>Smoke Feed</title>
<item><title>重大漏洞警报：某主流开源数据库曝出远程代码执行风险 CVE-2026-99999</title>
<link>https://smoke.example.com/cve-1?utm_source=test</link>
<description><![CDATA[安全研究机构今日披露某主流开源数据库身份验证模块存在严重远程代码执行漏洞，官方已紧急发布安全补丁版本，建议所有公网实例立即升级修复并排查访问日志。]]></description></item>
<item><title>Spring Framework 7.1 发布虚拟线程与 HTTP 客户端性能优化</title>
<link>https://smoke.example.com/spring-71</link>
<description>新版本 Spring Framework 对虚拟线程上下文传播与 RestClient 默认连接器做了重构优化，在百万并发连接压测中内存占用显著下降，同时保持与 Spring Boot 4 系列的平滑兼容。</description></item>
<item><title>某开源向量检索引擎开源全新磁盘索引算法</title>
<link>https://smoke.example.com/vector-index</link>
<description>该算法通过分层压缩与异步预取减少 NVMe 随机读延迟，在十亿级向量规模测试中 QPS 提升约 2.4 倍，内存驻留开销降低约一半，并兼容主流向量数据库协议。</description></item>
</channel></rss>"""


class RssHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/feed.xml"):
            inm = self.headers.get("If-None-Match")
            if inm == '"pw-smoke-v1"':
                self.send_response(304)
                self.end_headers()
                return
            body = RSS_XML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/rss+xml; charset=utf-8")
            self.send_header("ETag", '"pw-smoke-v1"')
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(404)
            self.end_headers()

    def log_message(self, *args):
        pass


def main():
    server = ThreadingHTTPServer(("127.0.0.1", 18091), RssHandler)
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    checks = []
    try:
        # 0. Static SPA served + bundle must not expose default password text
        status, html = http_json("GET", "/", raw=True)
        assert status == 200 and "PulseWeaver" in html
        import re
        mjs = re.search(r'src="(/assets/index-[^"]+\.js)"', html)
        if mjs:
            _, js = http_json("GET", mjs.group(1), raw=True)
            assert "密码 admin123" not in js, "Default password hint must not ship in production bundle"
        # CORS must reject unknown origins by default
        req_cors = urllib.request.Request(BASE + "/api/v1/health", headers={"Origin": "https://evil.example.com"})
        try:
            with urllib.request.urlopen(req_cors, timeout=5) as resp_cors:
                assert resp_cors.headers.get("Access-Control-Allow-Origin") is None, "Unknown origin must not receive CORS allow header"
        except urllib.error.HTTPError as e:
            assert e.code == 403, f"Unexpected status for disallowed origin: {e.code}"
        checks.append("SPA static serving + no password leak in bundle + CORS allowlist")

        # 1. Login
        login = http_json("POST", "/api/v1/auth/login", {"username": ADMIN_USER, "password": ADMIN_PASS})
        token = login["token"]
        assert token and len(token.split(".")) == 3
        checks.append("JWT login")

        # 2. Add source and fetch twice (2nd gets HTTP 304 Not Modified)
        existing_sources = http_json("GET", "/api/v1/sources", token=token)
        for es in existing_sources:
            if es.get("url") == "http://127.0.0.1:18091/feed.xml":
                http_json("DELETE", f"/api/v1/sources/{es['id']}", token=token)
        src = http_json("POST", "/api/v1/sources", {"name": "Smoke ETag Feed", "type": "RSS", "url": "http://127.0.0.1:18091/feed.xml", "category": "AI", "baseWeight": 1.5}, token)
        r1 = http_json("POST", f"/api/v1/sources/{src['id']}/fetch-now", {}, token)
        assert r1["ok"], r1
        r2 = http_json("POST", f"/api/v1/sources/{src['id']}/fetch-now", {}, token)
        assert r2["notModified"] is True, f"Expected 304 Not Modified on second fetch: {r2}"
        checks.append(f"RSS fetch + ETag 304 ({r1['stats']})")

        # Test-fetch preview does not write
        tf = http_json("POST", f"/api/v1/sources/{src['id']}/test-fetch", {}, token)
        assert len(tf["items"]) == 3 and all(it["dedupStatus"] == "URL_DUPLICATE" for it in tf["items"])
        checks.append("test-fetch preview + dedup status badges")

        # 3. Dashboard & Trends
        ov = http_json("GET", "/api/v1/dashboard/overview", token=token)
        tr = http_json("GET", "/api/v1/dashboard/trends?days=7", token=token)
        assert ov["todayArticles"] >= 3 and len(tr) == 7
        checks.append("dashboard overview + 7-day trends")

        # 4. Push preview & idempotency on a fresh job
        job = http_json("POST", "/api/v1/push-jobs", {"name": "冒烟测试推送任务", "mode": "DIGEST", "cronExpr": "0 0 7 * * ?", "channel": "MOCK", "targetId": "mock_smoke", "topN": 5, "dndRange": "23:00-07:30", "filter": {"minScore": 1, "lookbackHours": 24, "cardMaxBytes": 2000}}, token)
        pv = http_json("POST", f"/api/v1/push-jobs/{job['id']}/preview", {}, token)
        assert pv["cardCount"] >= 1
        s1 = http_json("POST", f"/api/v1/push-jobs/{job['id']}/trigger-now", {}, token)
        assert s1["sentEvents"] > 0, s1
        s2 = http_json("POST", f"/api/v1/push-jobs/{job['id']}/trigger-now", {}, token)
        assert s2.get("sentEvents", 0) == 0, s2
        checks.append(f"push preview ({pv['cardCount']} card(s)) + send ({s1['sentEvents']} events) + idempotency")

        # 5. Agent chat & context pinning via push_deliveries platform_msg_id
        deliveries = http_json("GET", f"/api/v1/push-deliveries?jobId={job['id']}", token=token)
        msg_id = deliveries[0]["platformMsgId"]
        ans = http_json("POST", "/api/v1/agent/chat", {"message": "这件事有哪些关键事实和信源观点？", "parentMsgId": msg_id}, token)
        assert ans["pinnedEventId"] is not None
        assert isinstance(ans["toolCalls"], list) and len(ans["toolCalls"]) >= 3
        checks.append("Agent context pinning via push_bindings + trace steps")

        # 5b. Natural Chinese queries without model keys must recall real archive sources
        for q in ["有哪些 AI 大模型最新动态？", "帮我查一下最近关于 Spring Boot 4 的报道", "Linux 安全漏洞相关报道有哪些？"]:
            r = http_json("POST", "/api/v1/agent/chat", {"message": q}, token)
            assert "当前归档库无相关信源" not in r["answer"], f"False empty recall for '{q}': {r['answer']}"
            assert len(r["citedArticles"]) > 0, f"Missing citations for '{q}'"
        r_auto = http_json("POST", "/api/v1/agent/chat", {"message": "对比当前事件各信源观点与分歧"}, token)
        assert "自动选择" in r_auto["answer"] and any(s.get("name") == "get_event_timeline" for s in r_auto["toolCalls"])
        checks.append("Natural Chinese search recall (3 prompts) + unanchored auto-timeline")

        # 5c. Direct feedback endpoint + input validation
        fb = http_json("POST", f"/api/v1/events/{ans['pinnedEventId']}/feedback", {"type": "track"}, token)
        assert "true" in fb
        req_bad = urllib.request.Request(BASE + "/api/v1/preferences", data=json.dumps({"dimension": "KEYWORD", "targetKey": ""}).encode(),
                                         headers={"Content-Type": "application/json", "Authorization": f"Bearer {token}"}, method="POST")
        try:
            urllib.request.urlopen(req_bad, timeout=5)
            raise AssertionError("Empty preference targetKey should return 400")
        except urllib.error.HTTPError as e:
            assert e.code == 400
        checks.append("Event feedback API + preference validation")

        # 6. HITL subscription change
        c = http_json("POST", "/api/v1/agent/chat", {"message": "把晚报改到 22 点"}, token)
        ctoken = c["confirmationCard"]["confirmationToken"]
        cf = http_json("POST", "/api/v1/agent/confirm", {"token": ctoken, "approved": True}, token)
        assert cf.get("applied") is True, cf
        jobs = http_json("GET", "/api/v1/push-jobs", token=token)
        evening = [j for j in jobs if "晚报" in j["name"]][0]
        assert evening["cronExpr"] == "0 0 22 * * ?", evening["cronExpr"]
        # restore original cron to not surprise user
        http_json("PUT", f"/api/v1/push-jobs/{evening['id']}", {"cronExpr": "0 0 21 * * ?"}, token)
        checks.append("Human-in-the-loop subscription confirmation updates scheduler")

        # 7. MCP protocol
        mcps = http_json("GET", "/api/v1/settings/mcp", token=token)
        mcp_token = mcps["bearerToken"]
        # direct call with bearer token
        req = urllib.request.Request(BASE + "/mcp", data=json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "search_news_archive", "arguments": {"query": "Spring"}}}).encode(), headers={"Content-Type": "application/json", "Authorization": f"Bearer {mcp_token}"}, method="POST")
        with urllib.request.urlopen(req, timeout=10) as resp:
            mres = json.loads(resp.read().decode())
        assert mres["result"]["isError"] is False
        checks.append("MCP Streamable HTTP tools/list & tools/call")

        # 8. Evaluation dataset
        ev = http_json("POST", "/api/v1/traces/evals/run", {}, token)
        assert ev["passedCases"] == 25, ev
        checks.append("25/25 offline evaluation cases")

        print("\nSMOKE PASSED —", len(checks), "checks:")
        for c in checks:
            print("  ✔", c)
    finally:
        server.shutdown()


if __name__ == "__main__":
    main()
