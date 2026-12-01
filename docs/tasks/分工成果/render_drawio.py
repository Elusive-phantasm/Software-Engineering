#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Render a .drawio file to PNG/PDF without any external drawio tooling.

The .drawio file stays the single source of truth; this only rasterises it.
Supports the subset used by this project's SRS figures:
  - vertex: rounded/plain rectangles, ellipses, text cells, UML actor shape
  - edge: orthogonal-ish straight lines between source/target with labels
  - basic style keys: fillColor, strokeColor, strokeWidth, fontSize, fontColor,
    fontStyle, dashed, rounded, align, verticalAlign
"""
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib import font_manager
from matplotlib.patches import FancyBboxPatch, FancyArrowPatch, Ellipse, Rectangle, Circle

FONT = Path(r"C:\Windows\Fonts\msyh.ttc")
if FONT.exists():
    font_manager.fontManager.addfont(str(FONT))
    plt.rcParams["font.family"] = font_manager.FontProperties(fname=str(FONT)).get_name()
plt.rcParams["axes.unicode_minus"] = False


def parse_style(s):
    d = {}
    for part in (s or "").split(";"):
        if not part:
            continue
        if "=" in part:
            k, v = part.split("=", 1)
            d[k.strip()] = v.strip()
        else:
            d[part.strip()] = ""
    return d


def strip_html(v):
    """Turn drawio HTML label into plain text lines."""
    if not v:
        return []
    v = v.replace("<br>", "\n").replace("<br/>", "\n").replace("<br />", "\n")
    v = re.sub(r"<hr[^>]*>", "\n", v)
    v = re.sub(r"</(b|font|i|u|div|p)>", "", v)
    v = re.sub(r"<[^>]+>", "", v)
    v = v.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    v = v.replace("&nbsp;", " ").replace("&quot;", '"').replace("&#39;", "'")
    return [ln.rstrip() for ln in v.split("\n")]


def is_bold(style):
    try:
        return int(style.get("fontStyle", "0")) & 1 == 1
    except ValueError:
        return False


def render(path: Path, out_png: Path, dpi=170):
    tree = ET.parse(path)
    model = tree.getroot().find(".//mxGraphModel")
    page_w = float(model.get("pageWidth", "1600"))
    page_h = float(model.get("pageHeight", "1200"))

    cells = list(model.iter("mxCell"))
    geo = {}
    for c in cells:
        g = c.find("mxGeometry")
        if g is None or c.get("vertex") != "1":
            continue
        try:
            geo[c.get("id")] = tuple(float(g.get(k, 0)) for k in ("x", "y", "width", "height"))
        except (TypeError, ValueError):
            continue

    fig_w = page_w / 100.0
    fig_h = page_h / 100.0
    fig, ax = plt.subplots(figsize=(fig_w, fig_h), dpi=dpi)
    ax.set_xlim(0, page_w)
    ax.set_ylim(page_h, 0)
    ax.axis("off")
    fig.patch.set_facecolor("white")

    # ---------- edges first (under shapes)
    for c in cells:
        if c.get("edge") != "1":
            continue
        st = parse_style(c.get("style"))
        src, tgt = c.get("source"), c.get("target")
        if src not in geo or tgt not in geo:
            continue
        x1, y1, w1, h1 = geo[src]
        x2, y2, w2, h2 = geo[tgt]

        def anchor(style, x, y, w, h, is_source):
            pre = "exit" if is_source else "entry"
            fx, fy = style.get(f"{pre}X"), style.get(f"{pre}Y")
            if fx is not None and fy is not None:
                return x + w * float(fx), y + h * float(fy)
            # default: aim centre to centre
            return x + w / 2, y + h / 2

        ax_, ay_ = anchor(st, x1, y1, w1, h1, True)
        bx_, by_ = anchor(st, x2, y2, w2, h2, False)
        if st.get("exitX") is None:
            ax_, ay_ = x1 + w1 / 2, y1 + h1 / 2
        if st.get("entryX") is None:
            bx_, by_ = x2 + w2 / 2, y2 + h2 / 2

        color = st.get("strokeColor", "#2C3E50")
        ls = "--" if st.get("dashed") == "1" else "-"
        try:
            lw = float(st.get("strokeWidth", "1.5")) * 1.1
        except ValueError:
            lw = 1.65
        arrow = st.get("endArrow", "classic") != "none"
        ax.add_patch(
            FancyArrowPatch(
                (ax_, ay_), (bx_, by_),
                arrowstyle="-|>" if arrow else "-",
                mutation_scale=13, color=color, linewidth=lw,
                linestyle=ls, shrinkA=2, shrinkB=2, zorder=2,
            )
        )
        label = c.get("value")
        if label:
            lines = [ln for ln in strip_html(label) if ln]
            if lines:
                mx, my = (ax_ + bx_) / 2, (ay_ + by_) / 2
                axes_pos = model.get("dx")
                try:
                    fs = float(st.get("fontSize", "11")) * 76 / 100
                except ValueError:
                    fs = 8.4
                ax.text(mx, my, "\n".join(lines), ha="center", va="center",
                        fontsize=fs, color=st.get("fontColor", "#334155"),
                        bbox=dict(boxstyle="round,pad=0.22", fc="white", ec="none", alpha=0.95),
                        zorder=3, linespacing=1.35)

    # ---------- vertices
    for c in cells:
        if c.get("vertex") != "1":
            continue
        cid = c.get("id")
        if cid not in geo:
            continue
        x, y, w, h = geo[cid]
        st = parse_style(c.get("style"))
        shape = st.get("shape", "")
        lines = [ln for ln in strip_html(c.get("value")) if ln]
        try:
            fs = float(st.get("fontSize", "12")) * 76 / 100
        except ValueError:
            fs = 9

        if shape == "umlActor":
            ax.add_patch(Circle((x + w / 2, y + 12), 10, fill=False, ec="#111", lw=1.6, zorder=4))
            ax.plot([x + w / 2, x + w / 2], [y + 22, y + 45], color="#111", lw=1.6, zorder=4)
            ax.plot([x + w / 2 - 14, x + w / 2 + 14], [y + 30, y + 30], color="#111", lw=1.6, zorder=4)
            ax.plot([x + w / 2 - 11, x + w / 2], [y + 58, y + 45], color="#111", lw=1.6, zorder=4)
            ax.plot([x + w / 2 + 11, x + w / 2], [y + 58, y + 45], color="#111", lw=1.6, zorder=4)
            if lines:
                ax.text(x + w / 2, y + 68, lines[0], ha="center", va="top",
                        fontsize=fs, fontweight="bold", zorder=5)
            continue

        fill = st.get("fillColor", "none")
        if fill in ("none", ""):
            fill = "none"
        ec = st.get("strokeColor", "none")
        if ec in ("none", ""):
            ec = "none"
        try:
            lw = float(st.get("strokeWidth", "1.5")) * 1.15
        except ValueError:
            lw = 1.7
        ls = "--" if st.get("dashed") == "1" else "-"

        if shape == "ellipse":
            ax.add_patch(Ellipse((x + w / 2, y + h / 2), w, h, fc=fill, ec=ec,
                                 lw=lw, linestyle=ls, zorder=4))
        elif st.get("rounded") == "1" or "arcSize" in st:
            r = min(w, h) * 0.14
            ax.add_patch(FancyBboxPatch((x, y), w, h,
                                        boxstyle=f"round,pad=0,rounding_size={r}",
                                        fc=fill, ec=ec, lw=lw, linestyle=ls, zorder=4))
        elif ec != "none" or fill != "none":
            ax.add_patch(Rectangle((x, y), w, h, fc=fill, ec=ec, lw=lw,
                                   linestyle=ls, zorder=4))

        if not lines:
            continue
        align = st.get("align", "center")
        va = st.get("verticalAlign", "middle")
        tx = {"left": x + 6, "center": x + w / 2, "right": x + w - 6}.get(align, x + w / 2)
        ty = {"top": y + 6, "middle": y + h / 2, "bottom": y + h - 6}.get(va, y + h / 2)
        ha = {"left": "left", "center": "center", "right": "right"}.get(align, "center")
        # leading bold line (class name) vs body lines
        text = "\n".join(lines)
        bold = is_bold(st)
        ax.text(tx, ty, text, ha=ha, va={"top": "top", "middle": "center", "bottom": "bottom"}.get(va, "center"),
                fontsize=fs, color=st.get("fontColor", "#17202A"),
                fontweight="bold" if bold else "normal",
                zorder=5, linespacing=1.45)

    # crop to drawn content
    ax.set_xlim(0, page_w)
    ax.set_ylim(page_h, 0)
    out_png.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(out_png, dpi=dpi, facecolor="white", bbox_inches="tight", pad_inches=0.12)
    pdf = out_png.with_suffix(".pdf")
    fig.savefig(pdf, facecolor="white", bbox_inches="tight", pad_inches=0.12)
    plt.close(fig)
    return out_png, pdf


if __name__ == "__main__":
    for arg in sys.argv[1:]:
        p = Path(arg)
        png, pdf = render(p, p.with_suffix(".png"))
        print(f"rendered {p.name} -> {png.name}, {pdf.name}")
