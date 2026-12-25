"""Downloads public receipt datasets (CORD-v2 test split + best-effort SROIE test split)
into benchmark/data/ for independent accuracy evaluation.

Run with:
    uv run --with datasets --with pillow python benchmark/fetch_datasets.py
"""
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from datasets import load_dataset

BASE = Path(__file__).resolve().parent / "data"


def reconstruct_cord_text(ground_truth: dict[str, Any]) -> str:
    """Rebuilds reading-order lines from CORD valid_line word quads."""
    lines: list[tuple[float, float, str]] = []
    for line in ground_truth.get("valid_line", []) or []:
        words = line.get("words", []) or []
        if not words:
            continue
        texts = [str(w.get("text", "")).strip() for w in words if str(w.get("text", "")).strip()]
        if not texts:
            continue
        quads = [w.get("quad", {}) for w in words if isinstance(w.get("quad"), dict)]
        if quads:
            y = min(float(q.get("y1", 0)) for q in quads)
            x = min(float(q.get("x1", 0)) for q in quads)
        else:
            y, x = 0.0, 0.0
        lines.append((y, x, " ".join(texts)))

    # Cluster words that share roughly the same vertical band into single rows.
    lines.sort(key=lambda t: (t[0], t[1]))
    grouped: list[list[tuple[float, float, str]]] = []
    for item in lines:
        if not grouped or abs(item[0] - grouped[-1][0][0]) > 14:
            grouped.append([item])
        else:
            grouped[-1].append(item)

    out_lines: list[str] = []
    for row in grouped:
        row.sort(key=lambda t: t[1])
        out_lines.append("    ".join(t[2] for t in row))
    return "\n".join(out_lines)


def str_val(val: Any) -> str:
    if val is None:
        return ""
    if isinstance(val, list):
        return str(val[-1]) if val else ""
    return str(val)


def fetch_cord() -> int:
    out_dir = BASE / "cord"
    out_dir.mkdir(parents=True, exist_ok=True)
    print("Downloading naver-clova-ix/cord-v2 (test split)...")
    ds = load_dataset("naver-clova-ix/cord-v2", split="test")
    manifest: list[dict[str, Any]] = []
    for idx, row in enumerate(ds):
        rec_id = f"cord-{idx:03d}"
        img_path = out_dir / f"{idx:03d}.png"
        row["image"].convert("RGB").save(img_path)
        gt = json.loads(row["ground_truth"])
        gt_parse = gt.get("gt_parse", {}) or {}
        total_block = gt_parse.get("total", {}) or {}
        sub_block = gt_parse.get("sub_total", {}) or {}
        menu = gt_parse.get("menu", []) or []
        if isinstance(menu, dict):
            menu = [menu]
        manifest.append({
            "id": rec_id,
            "image": str(img_path.relative_to(BASE)).replace("\\", "/"),
            "gt_text": reconstruct_cord_text(gt),
            "gt_total": str_val(total_block.get("total_price")) if isinstance(total_block, dict) else "",
            "gt_subtotal": str_val(sub_block.get("subtotal_price")) if isinstance(sub_block, dict) else "",
            "gt_tax": str_val(sub_block.get("tax_price")) if isinstance(sub_block, dict) else "",
            "gt_menu_count": len(menu),
        })
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"CORD-v2 saved: {len(manifest)} receipts -> {out_dir / 'manifest.json'}")
    return len(manifest)


def fetch_sroie(limit: int = 100) -> int:
    out_dir = BASE / "sroie"
    candidates = [
        ("jsdnrs/ICDAR2019-SROIE", "test"),
        ("darentang/sroie", "test"),
        ("zzxslp/SROIE_2019", "test"),
    ]
    ds = None
    used = None
    for name, split in candidates:
        try:
            print(f"Trying SROIE dataset {name} ({split})...")
            ds = load_dataset(name, split=split)
            used = name
            break
        except Exception as exc:
            print(f"  Unavailable ({name}): {type(exc).__name__}: {exc}")
    if ds is None:
        print("SROIE not downloaded (no unauthenticated mirror worked); continuing with CORD-v2.")
        return 0

    out_dir.mkdir(parents=True, exist_ok=True)
    manifest: list[dict[str, Any]] = []
    cols = set(ds.column_names)
    print(f"  Loaded {used} with {len(ds)} rows, columns={sorted(cols)}")
    for idx, row in enumerate(ds):
        if idx >= limit:
            break
        img = row.get("image")
        if img is None:
            continue
        img_path = out_dir / f"{idx:03d}.png"
        img.convert("RGB").save(img_path)

        gt_company = ""
        gt_date = ""
        gt_total = ""
        if "entities" in row and isinstance(row["entities"], dict):
            ent = row["entities"]
            gt_company = str_val(ent.get("company"))
            gt_date = str_val(ent.get("date"))
            gt_total = str_val(ent.get("total"))
        elif "ground_truth" in row and isinstance(row["ground_truth"], str):
            try:
                ent = json.loads(row["ground_truth"])
                if isinstance(ent, dict):
                    gt_company = str_val(ent.get("company"))
                    gt_date = str_val(ent.get("date"))
                    gt_total = str_val(ent.get("total"))
            except Exception:
                pass
        elif "company" in cols or "total" in cols:
            gt_company = str_val(row.get("company"))
            gt_date = str_val(row.get("date"))
            gt_total = str_val(row.get("total"))

        if not (gt_company or gt_date or gt_total):
            continue

        manifest.append({
            "id": f"sroie-{idx:03d}",
            "source": used,
            "image": str(img_path.relative_to(BASE)).replace("\\", "/"),
            "gt_company": gt_company,
            "gt_date": gt_date,
            "gt_total": gt_total,
        })

    if not manifest:
        print("SROIE loaded but no structured entity labels matched; skipping.")
        return 0
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"SROIE saved: {len(manifest)} receipts -> {out_dir / 'manifest.json'}")
    return len(manifest)


if __name__ == "__main__":
    os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
    cord_n = fetch_cord()
    sroie_n = fetch_sroie(100)
    print(f"DONE cord={cord_n} sroie={sroie_n}")
