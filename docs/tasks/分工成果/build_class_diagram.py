#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Build 图 6-1 UML 概念类图（13 entities）as a native draw.io file.

Multiplicities follow SRS V2.2 §6.2 data dictionary and §6.4 constraints:
 - one admin may review many applications / handle many reports
 - message notifications and private messages may be received/sent by
   student OR admin (XOR), not student only
 - verification codes match by email, so a student is 0..1
 - cancel requester is the same student entity (buyer or seller), no third party
"""
from pathlib import Path
import xml.etree.ElementTree as ET

OUT = Path(__file__).resolve().parent / "数据与权限" / "01_UML类图"
W, H = 1900, 1500

xml = ET.Element("mxfile", host="app.diagrams.net", agent="SRS figure builder")
diagram = ET.SubElement(xml, "diagram", id="uml01", name="UML 概念类图（SRS V2.2）")
model = ET.SubElement(
    diagram, "mxGraphModel", dx="1900", dy="1500", grid="1", gridSize="10",
    guides="1", tooltips="1", connect="1", arrows="1", fold="1",
    page="1", pageScale="1", pageWidth=str(W), pageHeight=str(H), math="0", shadow="0",
)
root = ET.SubElement(model, "root")
ET.SubElement(root, "mxCell", id="0")
ET.SubElement(root, "mxCell", id="1", parent="0")

_n = [0]


def text(value, x, y, w, h, size=14, color="#1F2937", bold=False, align="left"):
    c = ET.SubElement(root, "mxCell", id=f"t{_n[0]}", value=value, vertex="1", parent="1",
                      style=f"text;html=1;whiteSpace=wrap;align={align};verticalAlign=top;"
                            f"fontSize={size};fontColor={color};fontStyle={int(bold)};")
    _n[0] += 1
    ET.SubElement(c, "mxGeometry", x=str(x), y=str(y), width=str(w), height=str(h), **{"as": "geometry"})


def cls(cid, name, attrs, x, y, color="#2563A6", fill="#F8FAFD", w=210):
    """UML class box: name compartment + attribute compartment."""
    body = (f"<b>{name}</b><hr size='1' style='margin:4px 0;border-top:1px solid {color};'>"
            + "<br>".join(f"<font style='font-size:11px'>{a}</font>" for a in attrs))
    h = 34 + 19 * len(attrs)
    c = ET.SubElement(root, "mxCell", id=cid, value=body, vertex="1", parent="1",
                      style=f"rounded=0;whiteSpace=wrap;html=1;align=center;verticalAlign=top;"
                            f"spacingTop=4;fillColor={fill};strokeColor={color};strokeWidth=2;"
                            f"fontSize=15;fontColor=#17202A;")
    ET.SubElement(c, "mxGeometry", x=str(x), y=str(y), width=str(w), height=str(h), **{"as": "geometry"})
    return cid


def assoc(label, src, tgt, extra=""):
    st = ("endArrow=open;endFill=0;html=1;rounded=1;strokeColor=#475569;strokeWidth=1.7;"
          "fontSize=10;fontColor=#334155;labelBackgroundColor=#FFFFFF;")
    c = ET.SubElement(root, "mxCell", id=f"a{_n[0]}", value=label, edge="1", parent="1",
                      source=src, target=tgt, style=st + extra)
    _n[0] += 1
    ET.SubElement(c, "mxGeometry", relative="1", **{"as": "geometry"})


# ================================================================ header
text("图 6-1　UML 概念类图（13 个实体）", 40, 16, 1200, 40, size=26, color="#0B3D6B", bold=True)
text("SRS V2.2 §6.2 数据字典 / §6.4 关联约束　｜　箭头表示关联引用方向，端点标注多重性",
     42, 60, 1300, 26, size=14, color="#4B5563")
text("实线 = 业务关联　｜　虚线 = 跨概念区的角色引用（同一实体，非新增类）",
     42, 88, 1300, 26, size=13, color="#4B5563")

# ================================================================ entities
cls("c_stu", "学生", ["邮箱 PK · 学号", "昵称 · 真实姓名", "认证状态 · 账号状态",
                     "信用分 · 评价数", "核验重提次数"], 470, 190)
cls("c_auth", "认证申请", ["申请编号 PK", "申报学号", "学生证图片（敏感）",
                        "审核状态 · 驳回原因"], 130, 150, "#C79A2E", "#FFF7E6", 190)
cls("c_admin", "管理员", ["管理员编号 PK", "显示名称", "登录密码（哈希）",
                        "连续失败次数"], 130, 470, "#CC5250", "#FDECEC", 190)
cls("c_code", "邮箱验证码", ["验证码编号 PK", "邮箱 · 用途",
                          "验证码哈希", "过期时间 · 失败次数"], 130, 760, "#7C3AED", "#F5F3FF", 190)
cls("c_goods", "商品", ["商品编号 PK", "标题 · 描述 · 价格", "成色 · 图片 1~9 张",
                       "商品状态 · 下架原因", "发布人学号 FK · 分类 FK"], 1290, 150, "#2F8F55", "#E8F5EC")
cls("c_cat", "分类", ["分类编号 PK", "分类名称", "单层不分层"], 1620, 150, "#0891B2", "#ECFEFF", 170)
cls("c_fav", "收藏", ["收藏编号 PK", "学生学号 FK", "商品编号 FK", "收藏时间"], 1620, 470, "#65A30D", "#F7FEE7", 170)

cls("c_ord", "订单（成交记录）", ["订单编号 PK", "商品编号 FK", "买家学号 FK · 卖家学号 FK",
                             "成交金额 · 成交时间", "成交状态：有效/已撤销",
                             "撤销发起人学号 · 撤销原因", "撤销审批：待对方同意/已同意",
                             "申请时间 · 撤销时间"], 1290, 470, "#3F73D8", "#EAF2FB")

cls("c_rev", "评价", ["评价编号 PK", "订单编号 FK", "评价人学号 FK",
                    "被评价人学号 FK", "评价内容 · 评价时间"], 900, 400, "#DB2777", "#FDF2F8", 200)
cls("c_rep", "举报记录", ["举报编号 PK", "举报学生学号 FK", "被举报对象类型",
                       "被举报商品/学生 FK", "举报类型 · 处理状态", "处置手段 · 处理管理员"], 470, 470, "#DC2626", "#FEF2F2")
cls("c_cred", "信用记录", ["信用记录编号 PK", "学生学号 FK", "变动值 · 变动事件类型",
                        "关联订单编号 FK"], 470, 760, "#B45309","#FFFBEB")
cls("c_noti", "消息通知", ["通知编号 PK", "接收人标识 + 接收人类型", "消息类型 · 标题 · 内容",
                        "已读状态"], 900, 760, "#7C3AED", "#F5F3FF")
cls("c_msg", "私信", ["私信编号 PK", "商品编号 FK", "发送人标识 · 接收人标识",
                   "内容 · 已读状态"], 1290, 820, "#7C3AED", "#F5F3FF")

# ================================================================ associations
# 身份 / 商品区
assoc("提交 1 : 0..*", "c_stu", "c_auth", "exitX=0;exitY=0.25;entryX=1;entryY=0.5;")
assoc("审核人 0..1 : 0..*", "c_admin", "c_auth", "exitX=0.5;exitY=0;entryX=0.5;entryY=1;")
assoc("邮箱匹配 0..1 : 0..*", "c_stu", "c_code", "exitX=0.1;exitY=1;entryX=1;entryY=0.5;")
assoc("发布 1 : 0..*", "c_stu", "c_goods", "exitX=1;exitY=0.2;entryX=0;entryY=0.3;")
assoc("所属 1 : 0..*", "c_cat", "c_goods", "exitX=0.5;exitY=1;entryX=0.85;entryY=0;")
assoc("收藏 1 : 0..*", "c_stu", "c_fav", "exitX=1;exitY=0.7;entryX=0;entryY=0.5;")
assoc("被收藏 1 : 0..*", "c_goods", "c_fav", "exitX=0.9;exitY=1;entryX=0;entryY=0.25;")

# 成交区
assoc("买家 1 : 0..*", "c_stu", "c_ord", "exitX=0.8;exitY=1;entryX=0.1;entryY=1;")
assoc("卖家 1 : 0..*<br>（同一学生实体）", "c_stu", "c_ord", "exitX=0.95;exitY=0.9;entryX=0.05;entryY=0.85;dashed=1;")
assoc("被成交 1 : 0..*<br>有效 ≤ 1", "c_goods", "c_ord", "exitX=0.5;exitY=1;entryX=0.85;entryY=0;")
assoc("评价 1 : 0..2", "c_ord", "c_rev", "exitX=0;exitY=0.3;entryX=1;entryY=0.5;")
assoc("评价人/被评价人 1 : 0..*", "c_stu", "c_rev", "exitX=0.85;exitY=0.6;entryX=0.1;entryY=0;dashed=1;")

# 治理区
assoc("提交 1 : 0..*", "c_stu", "c_rep", "exitX=0.2;exitY=1;entryX=0.8;entryY=0;")
assoc("被举报商品 0..1 : 0..*", "c_goods", "c_rep", "exitX=0;exitY=0.75;entryX=1;entryY=0.3;")
assoc("被举报学生 0..1 : 0..*", "c_stu", "c_rep", "exitX=0.3;exitY=1;entryX=0.55;entryY=0;dashed=1;")
assoc("处理人 0..1 : 0..*", "c_admin", "c_rep", "exitX=1;exitY=0.6;entryX=0;entryY=0.7;")
assoc("信用 1 : 0..*", "c_stu", "c_cred", "exitX=0.4;exitY=1;entryX=0.9;entryY=0;")
assoc("关联 0..1 : 0..*", "c_ord", "c_cred", "exitX=0;exitY=0.9;entryX=1;entryY=0.5;")

# 消息区
assoc("接收 0..1 : 0..*", "c_stu", "c_noti", "exitX=0.55;exitY=1;entryX=0.1;entryY=0;")
assoc("接收 0..1 : 0..*<br>（管理员）", "c_admin", "c_noti", "exitX=0.9;exitY=1;entryX=0;entryY=0.3;dashed=1;")
assoc("发送/接收 0..1 : 0..*", "c_stu", "c_msg", "exitX=1;exitY=0.5;entryX=0.1;entryY=1;dashed=1;")
assoc("发送/接收 0..1 : 0..*<br>（仅处置异议）", "c_admin", "c_msg", "exitX=1;exitY=0.35;entryX=0;entryY=0.75;dashed=1;")
assoc("会话绑定 1 : 0..*", "c_goods", "c_msg", "exitX=0.55;exitY=1;entryX=0.5;entryY=0;")

# ================================================================ legend
text("<b>关键约束</b>", 40, 1130, 400, 26, size=15, color="#0B3D6B", bold=True)
text("· 同一商品<b>同时最多 1 条「有效」成交记录</b>；撤销后回到在售可再次成交，形成多条历史记录<br>"
     "· 一笔订单<b>最多 2 条评价</b>（买卖双方各一）<br>"
     "· <b>会话不是实体</b>：私信按（商品, 双方）聚合，不建会话表<br>"
     "· 举报对象为<b>商品或学生二选一</b>，两个被举报字段恰好一个非空<br>"
     "· 验证码按<b>邮箱</b>匹配学生，注册前可无学生账号，故学生端为 0..1",
     42, 1162, 900, 150, size=13, color="#374151")

text("<b>撤销两个标记（BR-21）</b>", 40, 1330, 500, 26, size=15, color="#0B3D6B", bold=True)
text("· <b>成交状态</b>：有效 / 已撤销　　· <b>撤销审批</b>：待对方同意 / 已同意<br>"
     "· 申请期间：成交仍「有效」、商品仍「已售出」<br>"
     "· 对方<b>拒绝</b>：申请字段整体清空，状态不变，申请人可再次申请<br>"
     "· <b>没有</b>管理员审批、没有免责/违约判定、<b>不设超时自动生效</b>",
     42, 1362, 900, 130, size=13, color="#B45309")

text("注：虚线表示同一实体在不同角色下的第二次引用（如学生既是买家又是卖家、管理员也接收通知与私信），"
     "不作为新增实体计数。", 1000, 1400, 860, 60, size=12, color="#6B7280")

OUT.mkdir(parents=True, exist_ok=True)
ET.indent(xml, space="  ")
path = OUT / "校园二手交易平台_UML概念类图-V2.2.drawio"
ET.ElementTree(xml).write(path, encoding="utf-8", xml_declaration=True)

cells = list(root.iter("mxCell"))
print("wrote", path.name)
print("  classes:", sum(1 for c in cells if (c.get("id") or "").startswith("c_")),
      " associations:", sum(1 for c in cells if c.get("edge") == "1"))
