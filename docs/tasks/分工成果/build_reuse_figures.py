#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Build 图 3-1 与 图 7-2 by reusing existing team drawio sources.

Writes NEW files; the originals are never modified.
"""
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
OUT = ROOT


def load(path):
    tree = ET.parse(path)
    return tree, tree.getroot()


def set_value(root, cell_id, value):
    for c in root.iter("mxCell"):
        if c.get("id") == cell_id:
            old = c.get("value")
            c.set("value", value)
            return old
    raise KeyError(cell_id)


def save(tree, root, path):
    ET.indent(tree, space="  ")
    tree.write(path, encoding="utf-8", xml_declaration=True)
    print("wrote", path.relative_to(ROOT))


# ---------------------------------------------------------------- 图 3-1
src = OUT / "功能" / "用例图" / "用例图-新.drawio"
tree, root = load(src)
root.find("diagram").set("name", "用例图（SRS V2.2）")

id_title, id_bound, id_legend = "title", "boundary", "legend"
c = next(x for x in root.iter("mxCell") if x.get("id") == id_title)
c.set("value", c.get("value").replace("SRS V2.1", "SRS V2.2"))
c = next(x for x in root.iter("mxCell") if x.get("id") == id_bound)
c.set("value", c.get("value").replace("SRS V2.1", "SRS V2.2"))
c = next(x for x in root.iter("mxCell") if x.get("id") == id_legend)
legend = c.get("value")
assert "SRS V2.1" in legend
legend = legend.replace("对齐 SRS V2.1 §3.1", "对齐 SRS V2.2 §3.1")
# UC-31 semantics changed in V2.2: cancellation now needs peer consent.
legend = legend.replace(
    "· BR-15「系统主动通知」",
    "· <b>UC-31 撤销成交</b>按 V2.2 口径：任一方申请、<b>对方同意后</b>才生效；申请期间成交与商品状态不变，无管理员审批、无超时自动生效<br>"
    "· BR-15「系统主动通知」",
)
c.set("value", legend)

dest = OUT / "功能" / "用例图" / "用例图-V2.2.drawio"
save(tree, root, dest)

# ---------------------------------------------------------------- 图 7-2
src = OUT / "规则与状态" / "SM-04-学生认证状态图.drawio"
tree, root = load(src)
root.find("diagram").set("name", "SM-02 学生认证状态机")

fixes = {
    "title": ("SM-04　学生认证状态机", "SM-02　学生认证状态机（图 7-2）"),
    "sub1": ("建模对象：学生的认证状态（非订单、非商品）　｜　转换编号 AT-01～AT-08",
             "建模对象：学生的认证状态（非订单、非商品）　｜　转换编号 AT-01～AT-08"),
    "sub2": ("认证状态与订单／商品／物品流转三套状态机完全独立：任一认证转换都不改变商品状态、订单状态与信用分（BR-27）",
             "认证状态与商品状态互相独立：任一认证转换都不改变商品状态与信用分（BR-19）；订单无状态机"),
    "legend": ("实线箭头 = 状态发生变化的转换　｜　虚线自环 = 状态保持（AT-06、AT-07），不绘制为成功转换<br>"
               "「受限 / 封禁」属账号状态，不在本状态机内：认证通过不等于解封，封禁也不撤销认证",
               "实线箭头 = 状态发生变化的转换　｜　虚线自环 = 状态保持（AT-06、AT-07），不绘制为成功转换<br>"
               "「受限 / 封禁」属账号状态，不在本状态机内：认证通过不等于解封，封禁也不撤销认证<br>"
               "AT-08 事后核实伪造时，同时依 BR-18 封禁账号并对其在售／待审核商品执行 ST-13"),
}
for cid, (old, new) in fixes.items():
    before = set_value(root, cid, new)
    assert before == old, f"{cid} unexpected: {before[:60]}"

dest = OUT / "规则与状态" / "SM-02-学生认证状态图-V2.2.drawio"
save(tree, root, dest)
print("done")
