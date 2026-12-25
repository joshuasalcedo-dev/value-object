# /// script
# requires-python = ">=3.10"
# dependencies = ["anthropic", "pillow"]
# ///
"""Receipt extraction with Claude through the Message Batches API (50% of standard price).

Sends each receipt image (no OCR text) and scores the answers against the dataset labels.

    uv run benchmark/claude_batch.py --dry-run
    uv run benchmark/claude_batch.py

The batch id is saved in benchmark/target/, so running it again picks up the same batch
instead of paying for a new one. Pass --new to submit a fresh batch.
Needs ANTHROPIC_API_KEY.
"""
from __future__ import annotations

import argparse
import base64
import io
import json
import re
import time
from datetime import date, datetime
from pathlib import Path

import anthropic
from anthropic.types.message_create_params import MessageCreateParamsNonStreaming
from anthropic.types.messages.batch_create_params import Request
from PIL import Image

BASE = Path(__file__).resolve().parent
DATA = BASE / "data"
TARGET = BASE / "target"
MODEL = "claude-haiku-5-5"
# Batch price in USD per million tokens: half of $0.10 in / $0.50 out
PRICE_IN, PRICE_OUT = 0.05, 0.25
MAX_TOKENS = 4096
MAX_EDGE = 1568

SYSTEM = """You extract fields from a photo or scan of a receipt.
- total: the final amount payable (grand total / nett total), not cash tendered or change.
- Amounts are plain numbers without currency symbols or thousands separators (38.90 or 60000).
  Indonesian receipts use "." or "," as a thousands separator: 60.000 means 60000.
- date: YYYY-MM-DD. Malaysian and Indonesian receipts write the day first.
- company: the business name as printed.
- currency: ISO-4217 code.
- Use null for a field that is absent or unreadable. Never guess."""


def nullable(kind: str) -> dict:
    return {"anyOf": [{"type": kind}, {"type": "null"}]}


FIELDS = {"company": "string", "date": "string", "currency": "string",
          "subtotal": "number", "tax": "number", "total": "number"}
SCHEMA = {
    "type": "object",
    "properties": {name: nullable(kind) for name, kind in FIELDS.items()},
    "required": list(FIELDS),
    "additionalProperties": False,
}


def load_rows(datasets: list[str], limit: int) -> dict[str, dict]:
    rows = {}
    for name in datasets:
        manifest = json.loads((DATA / name / "manifest.json").read_text(encoding="utf-8"))
        for row in manifest[:limit] if limit > 0 else manifest:
            rows[row["id"]] = {**row, "dataset": name}
    return rows


def encode(path: Path) -> str:
    with Image.open(path) as img:
        img = img.convert("RGB")
        img.thumbnail((MAX_EDGE, MAX_EDGE))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=90)
    return base64.b64encode(buf.getvalue()).decode()


def build_request(row: dict) -> Request:
    return Request(
        custom_id=row["id"],
        params=MessageCreateParamsNonStreaming(
            model=MODEL,
            max_tokens=MAX_TOKENS,
            system=SYSTEM,
            output_config={"effort": "low", "format": {"type": "json_schema", "schema": SCHEMA}},
            messages=[{"role": "user", "content": [
                {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg",
                                             "data": encode(DATA / row["image"])}},
                {"type": "text", "text": "Extract the receipt fields."},
            ]}],
        ),
    )


def parse_amount(raw: str) -> float | None:
    """Label amounts, same rules as ReceiptAccuracyBenchmark.parseAmount, but ignoring
    the dot left over from a "Rp." prefix."""
    s = re.sub(r"[^0-9.,]", "", raw or "").strip(".,")
    if not s:
        return None
    dot, comma = s.rfind("."), s.rfind(",")
    if dot >= 0 and comma >= 0:
        s = s.replace(",", "") if dot > comma else s.replace(".", "").replace(",", ".")
    elif comma >= 0:
        thousands = s.count(",") > 1 or len(s) - comma - 1 == 3
        s = s.replace(",", "" if thousands else ".")
    elif dot >= 0 and (s.count(".") > 1 or (len(s) - dot - 1 == 3 and len(s) >= 5)):
        s = s.replace(".", "")
    return float(s)


def parse_label_date(raw: str) -> date | None:
    s = re.sub(r"[-.]", "/", (raw or "").strip())
    for fmt in ("%d/%m/%Y", "%d/%m/%y", "%d %b %Y", "%d %b %y"):
        try:
            return datetime.strptime(s, fmt).date()
        except ValueError:
            pass
    return None


def norm(s: str | None) -> str:
    return re.sub(r"[^a-z0-9]+", " ", (s or "").lower()).strip()


def score(rows: dict[str, dict], results: dict[str, dict]) -> dict:
    summary = {}
    for name in sorted({r["dataset"] for r in rows.values()}):
        tally = {k: [0, 0] for k in ("total", "date", "company")}
        misses = []
        for rid, row in rows.items():
            if row["dataset"] != name:
                continue
            got = results.get(rid, {}).get("fields") or {}
            want = parse_amount(row.get("gt_total", ""))
            if want is not None:
                ok = got.get("total") is not None and abs(got["total"] - want) <= 0.01
                tally["total"][0] += ok
                tally["total"][1] += 1
                if not ok:
                    misses.append({"id": rid, "label": row["gt_total"], "got": got.get("total"),
                                   "status": results.get(rid, {}).get("status", "missing")})
            label_date = parse_label_date(row.get("gt_date", ""))
            if label_date:
                tally["date"][0] += got.get("date") == label_date.isoformat()
                tally["date"][1] += 1
            a, b = norm(row.get("gt_company")), norm(got.get("company"))
            if a:
                tally["company"][0] += bool(b) and (a in b or b in a)
                tally["company"][1] += 1
        summary[name] = {**{k: v for k, v in tally.items() if v[1]}, "total_misses": misses}
    return summary


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dataset", choices=["sroie", "cord", "all"], default="all")
    ap.add_argument("--limit", type=int, default=0, help="receipts per dataset, 0 for all")
    ap.add_argument("--dry-run", action="store_true", help="build the requests, send nothing")
    ap.add_argument("--new", action="store_true", help="submit a new batch even if one is saved")
    ap.add_argument("--poll", type=int, default=15, help="seconds between status checks")
    args = ap.parse_args()

    rows = load_rows(["sroie", "cord"] if args.dataset == "all" else [args.dataset], args.limit)
    TARGET.mkdir(exist_ok=True)
    stem = f"claude-batch-{args.dataset}-{args.limit or 'all'}"
    id_file = TARGET / f"{stem}.id"

    if args.dry_run:
        size = sum(len(json.dumps(build_request(r))) for r in rows.values())
        cap = len(rows) * MAX_TOKENS * PRICE_OUT / 1e6
        print(f"{len(rows)} requests, {size / 1e6:.1f} MB (limit 256), output cost at most ${cap:.2f}")
        return

    client = anthropic.Anthropic()
    if id_file.exists() and not args.new:
        batch_id = id_file.read_text().strip()
        print(f"Resuming batch {batch_id}")
    else:
        # A retried create could submit, and bill, the batch twice
        batch_id = client.with_options(max_retries=0).messages.batches.create(
            requests=[build_request(r) for r in rows.values()]).id
        id_file.write_text(batch_id)
        print(f"Submitted batch {batch_id} with {len(rows)} receipts", flush=True)

    started = time.time()
    while (batch := client.messages.batches.retrieve(batch_id)).processing_status != "ended":
        print(f"  {time.time() - started:.0f}s {batch.processing_status}, "
              f"{batch.request_counts.processing} left", flush=True)
        time.sleep(args.poll)

    results, tokens_in, tokens_out = {}, 0, 0
    for item in client.messages.batches.results(batch_id):
        if item.result.type != "succeeded":
            detail = item.result.error.error.message if item.result.type == "errored" else ""
            results[item.custom_id] = {"status": f"{item.result.type} {detail}".strip()}
            continue
        msg = item.result.message
        tokens_in += msg.usage.input_tokens
        tokens_out += msg.usage.output_tokens
        entry = {"status": msg.stop_reason}
        if msg.stop_reason == "end_turn":
            try:
                entry["fields"] = json.loads(next((b.text for b in msg.content if b.type == "text"), ""))
            except json.JSONDecodeError:
                entry["status"] = "bad_json"
        results[item.custom_id] = entry

    summary = score(rows, results)
    cost = (tokens_in * PRICE_IN + tokens_out * PRICE_OUT) / 1e6
    usable = sum("fields" in r for r in results.values())
    print(f"\n{MODEL}, batch took {(batch.ended_at - batch.created_at).total_seconds():.0f}s")
    print(f"Usable answers: {usable}/{len(rows)}")
    for name, s in summary.items():
        for field in ("total", "date", "company"):
            if field in s:
                ok, n = s[field]
                print(f"  {name:6} {field:8} {ok}/{n} ({100 * ok / n:.1f}%)")
        for m in s["total_misses"]:
            print(f"    miss {m['id']}: label {m['label']!r}, got {m['got']} [{m['status']}]")
    print(f"Tokens: {tokens_in} in, {tokens_out} out. Cost: ${cost:.4f} (${cost / len(rows):.6f} per receipt)")

    out = TARGET / f"{stem}.json"
    out.write_text(json.dumps({"model": MODEL, "batch_id": batch_id, "cost_usd": cost,
                               "tokens_in": tokens_in, "tokens_out": tokens_out,
                               "summary": summary, "results": results}, indent=2), encoding="utf-8")
    print(f"Wrote {out}")


if __name__ == "__main__":
    main()
