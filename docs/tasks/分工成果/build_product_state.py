#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Build 图 7-1 商品状态机（SM-01）as a native draw.io file.

Four states, ST-01..ST-13 per SRS V2.2 §7.2 / §7.4.1.
`已售出` is NOT a terminal state: its only exits are ST-10 / ST-11.
"""
from pathlib import Path
import xml.etree.ElementTree as ET

OUT = Path(__file__).resolve().parent / "规则与状态"
W, H = 1400, 960

xml = ET.Element("mxfile", host="app.diagrams.net", agent="SRS figure builder")
diagram = ET.SubElement(xml, "diagram", id="sm01", name="SM-01 商品状态机（SRS V2.2）")
model = ET.SubElement(
    diagram, "mxGraphModel", dx="1400", dy="960", grid="1", gridSize="10",
    guides="1", tooltips="1", connect="1", arrows="1", fold="1",
    page="1", pageScale="1", pageWidth=str(W), pageHeight=str(H), math="0", shadow="0",
)
root = ET.SubElement(model, "root")
ET.SubElement(root, "mxCell", id="0")
ET.SubElement(root, "mxCell", id="1", parent="0")

_n = [0]


def nid(prefix="c"):
    _n[0] += 1
    return f"{prefix}{_n[0]}"


def text(value, x, y, w, h, size=15, color="#1F2937", bold=False, align="left"):
    c = ET.SubElement(root, "mxCell", id=nid(), value=value, vertex="1", parent="1",
                      style=f"text;html=1;whiteSpace=wrap;align={align};verticalAlign=top;"
                            f"fontSize={size};fontColor={color};fontStyle={int(bold)};")
    ET.SubElement(c, "mxGeometry", x=str(x), y=str(y), width=str(w), height=str(h), **{"as": "geometry"})


def state(sid, label, detail, x, y, color, fill):
    c = ET.SubElement(root, "mxCell", id=sid, vertex="1", parent="1",
                      value=f"<b>{label}</b><br><font style=\"font-size:11px\" color=\"#6B7280\">{detail}</font>",
                      style=f"rounded=1;arcSize=14;whiteSpace=wrap;html=1;fillColor={fill};"
                            f"strokeColor={color};strokeWidth=2.5;fontSize=17;fontColor=#17202A;")
    ET.SubElement(c, "mxGeometry", x=str(x), y=str(y), width="210", height="96", **{"as": "geometry"})


def edge(label, src, tgt, style_extra="", size=11):
    st = (f"endArrow=block;endFill=1;html=1;rounded=1;strokeColor=#2C3E50;strokeWidth=2;"
          f"fontSize={size};labelBackgroundColor=#FFFFFF;")
    c = ET.SubElement(root, "mxCell", id=nid("e"), value=label, edge="1", parent="1",
                      source=src, target=tgt, style=st + style_extra)
    ET.SubElement(c, "mxGeometry", relative="1", **{"as": "geometry"})


# ---- header
text("图 7-1　商品状态机（SM-01）", 40, 18, 900, 40, size=26, color="#0B3D6B", bold=True)
text("SRS V2.2 §7.2 / §7.4.1　｜　四种状态，ST-01～ST-13　｜　初始状态恒为「待审核」",
     42, 62, 1100, 28, size=14, color="#4B5563")
text("「已售出」<b>不是绝对终态</b>：唯一出口是 ST-10 / ST-11（须双方同意）。"
     "撤销申请与拒绝<b>都不构成商品状态</b>。",
     42, 92, 1150, 28, size=14, color="#B45309")

# ---- states  (two columns: left 待审核/已下架, right 在售/已售出)
state("s_pending", "待审核", "发布后等待审核", 300, 190, "#C79A2E", "#FFF7E6")
state("s_on",      "在售",   "审核通过，可下单", 860, 190, "#2F8F55", "#E8F5EC")
state("s_off",     "已下架", "须保存下架原因",   300, 600, "#CC5250", "#FDECEC")
state("s_sold",    "已售出", "存在有效成交记录", 860, 600, "#3F73D8", "#EAF2FB")

# ---- initial pseudostate
init = ET.SubElement(root, "mxCell", id="init", vertex="1", parent="1",
                     style="ellipse;html=1;fillColor=#17202A;strokeColor=#17202A;")
ET.SubElement(init, "mxGeometry", x="170", y="236", width="28", height="28", **{"as": "geometry"})
edge("ST-01 提交发布", "init", "s_pending")

# ---- forward transitions
edge("ST-02 审核通过", "s_pending", "s_on", "exitX=1;exitY=0.35;entryX=0;entryY=0.35;")
edge("ST-03 审核拒绝", "s_pending", "s_off",
     "exitX=0.35;exitY=1;entryX=0.35;entryY=0;", size=11)
edge("ST-04 卖家撤回", "s_pending", "s_off",
     "exitX=0.05;exitY=1;entryX=0.05;entryY=0;", size=11)
edge("ST-05 买家下单成交<br>（同事务创建订单）", "s_on", "s_sold",
     "exitX=0.65;exitY=1;entryX=0.65;entryY=0;")
edge("ST-06 卖家主动下架", "s_on", "s_off",
     "exitX=0;exitY=0.7;entryX=1;entryY=0.3;")
edge("ST-07 管理员违规下架", "s_on", "s_off",
     "exitX=0;exitY=0.85;entryX=1;entryY=0.45;", size=11)
edge("ST-13 账号封禁联动下架", "s_on", "s_off",
     "exitX=0;exitY=0.97;entryX=1;entryY=0.62;", size=11)
edge("ST-12 卖家编辑后重审", "s_on", "s_pending",
     "exitX=0.35;exitY=0;entryX=0.65;entryY=0;")

# ---- backward transitions
edge("ST-08 修改后重新提交", "s_off", "s_pending",
     "exitX=0.5;exitY=0;entryX=0.5;entryY=1;", )
edge("ST-09 管理员撤销违规处置", "s_off", "s_on",
     "exitX=1;exitY=0.8;entryX=0;entryY=0.8;")

# ---- cancellation exits (the point of V2.2)
edge("ST-10 双方同意撤销 → 回到在售", "s_sold", "s_on",
     "exitX=0.35;exitY=0;entryX=0.35;entryY=1;dashed=0;strokeColor=#2F8F55;strokeWidth=2.6;fontColor=#2F8F55;fontStyle=1;", size=12)
edge("ST-11 双方同意撤销<br>［撤销时卖家已封禁］<br>→ 已下架（撤销后不可交易）",
     "s_sold", "s_off",
     "exitX=0;exitY=0.5;entryX=1;entryY=0.5;dashed=0;strokeColor=#CC5250;strokeWidth=2.6;fontColor=#CC5250;fontStyle=1;", size=11)

# ---- side notes
text("<b>ST-08 限制</b>：下架原因须为「审核不通过」或「卖家撤回」；"
     "「管理员违规下架」「撤销后不可交易」<b>不得</b>重提。", 40, 730, 300, 60, size=12, color="#7F1D1D")
text("<b>状态保持（不是转换）</b><br>"
     "· 对方拒绝撤销申请 → 商品仍「已售出」、成交仍「有效」<br>"
     "· 任一方已评价后申请撤销 → 拒绝<br>"
     "· 对非「在售」商品下单 / 重复下单 → 拒绝<br>"
     "· 对已撤销成交再次申请 → 拒绝，不产生第二条撤销",
     40, 800, 640, 120, size=12, color="#4B5563")
text("<b>不存在的转换</b>：已售出→待审核；已下架→已售出；待审核→已售出。<br>"
     "<b>本版无</b>「已预订」状态，也无支付、交付、确认收货等站外环节状态。",
     720, 800, 640, 60, size=12, color="#4B5563")

OUT.mkdir(parents=True, exist_ok=True)
ET.indent(xml, space="  ")
path = OUT / "SM-01-商品状态图-V2.2.drawio"
ET.ElementTree(xml).write(path, encoding="utf-8", xml_declaration=True)

cells = list(root.iter("mxCell"))
print("wrote", path.name)
print("  vertex:", sum(1 for c in cells if c.get("vertex") == "1"),
      " edge:", sum(1 for c in cells if c.get("edge") == "1"))
