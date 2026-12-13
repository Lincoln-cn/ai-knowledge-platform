"""#388 判据 ① 实测：应用配置抽屉有分区锚点，点击能跳。"""
import sys
from playwright.sync_api import sync_playwright

BASE = "http://localhost:5280"
ok = True


def check(cond, msg):
    global ok
    print(("  [OK] " if cond else "  [NG] ") + msg)
    if not cond:
        ok = False


with sync_playwright() as p:
    b = p.chromium.launch(channel="chrome", headless=True)
    page = b.new_page(viewport={"width": 1500, "height": 950})
    errs = []
    page.on("console", lambda m: errs.append(m.text) if m.type == "error" else None)
    page.goto(BASE + "/#/login", wait_until="networkidle")
    page.wait_for_timeout(700)
    page.fill("input[autocomplete='username']", "admin")
    page.fill("input[autocomplete='current-password']", "admin")
    page.click("button:has-text('登录')")
    page.wait_for_timeout(2500)
    page.goto(BASE + "/#/assistants", wait_until="networkidle")
    page.wait_for_timeout(1200)

    cfg = page.locator("button:has-text('配置')")
    if cfg.count() == 0:
        print("  [NG] 页面上没有「配置」按钮，无法打开抽屉")
        b.close()
        sys.exit(1)
    cfg.first.click()
    page.wait_for_timeout(1500)

    check(page.locator(".el-drawer").count() > 0, "配置抽屉已打开")
    nav = page.locator(".section-nav")
    check(nav.count() == 1, "抽屉顶部有分区导航 .section-nav")
    labels = [t.strip() for t in page.locator(".section-link").all_inner_texts()]
    check(len(labels) >= 4, f"分区锚点数量 = {len(labels)}（{', '.join(labels)}）")

    # 点最后一个（输出），断言目标标题落进视口
    target_key = None
    for i, lab in enumerate(labels):
        if lab == "输出":
            target_key = "cfg-sec-output"
            page.locator(".section-link").nth(i).click()
            break
    page.wait_for_timeout(1200)
    box = page.locator(f"#{target_key}").bounding_box() if target_key else None
    check(target_key is not None, "存在「输出」锚点")
    check(box is not None and 0 <= box["y"] <= 950,
          f"点「输出」后 #{target_key} 进视口（y={round(box['y']) if box else 'None'}）")
    page.screenshot(path="screenshots/issue-388-anchor.png", full_page=False)
    check(len(errs) == 0, f"控制台无错误（{len(errs)} 条）")
    for e in errs[:3]:
        print("    !", e[:120])
    b.close()

print("== 结论 ==", "全过" if ok else "有 NG")
sys.exit(0 if ok else 1)
