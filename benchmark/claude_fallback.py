# /// script
# requires-python = ">=3.10"
# dependencies = ["anthropic", "pillow"]
# ///
"""Asks Claude about the receipts value-object could not verify itself, and only those.

Reads the "route" flags HybridBenchmark wrote, sends those images, and saves the answers for its gate to check.

    uv run benchmark/claude_fallback.py --dry-run
    uv run benchmark/claude_fallback.py                          # Message Batches API: ANTHROPIC_API_KEY, half price
    uv run benchmark/claude_fallback.py --provider claude-code   # Claude Code, headless (claude -p): your own login

Answers and batch ids are kept in benchmark/target/: running it again asks only about receipts it has no answer for.
Pass --new to forget them.
"""
from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor

from claude_batch import DATA, MAX_TOKENS, MODEL, PRICE_IN, PRICE_OUT, TARGET, encode, nullable

SYSTEM = """You read a photo or scan of a receipt.
- total: the final amount payable, after tax, discount and rounding; not the cash tendered, not the change.
  A plain number without separators for thousands.
- Every *_printed field is the amount exactly as the receipt prints it, separators included. Do not convert it,
  do not work it out, and do not make it agree with another field.
- line_amounts_printed: the amount of each item line, in order.
- cash_printed and change_printed: only when both are printed.
- date: YYYY-MM-DD. Read the day and the month as the receipt's country writes them.
- company: the business name as printed.
- currency: ISO 4217 code, from what is printed or the country the receipt is from.
- null for what is absent or unreadable. Never guess."""

PRINTED = ["total", "subtotal", "tax", "service", "discount", "rounding", "cash", "change"]
FIELDS = {"company": nullable("string"), "date": nullable("string"), "currency": nullable("string"),
          "total": nullable("number"), **{f"{p}_printed": nullable("string") for p in PRINTED},
          "line_amounts_printed": {"type": "array", "items": {"type": "string"}}}
SCHEMA = {"type": "object", "properties": FIELDS, "required": list(FIELDS), "additionalProperties": False}


def content(row: dict) -> list[dict]:
    return [{"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": encode(DATA / row["image"])}},
            {"type": "text", "text": "Read this receipt."}]


def batch(rows: list[dict], stem: str) -> dict:
    import anthropic

    client = anthropic.Anthropic()
    saved = TARGET / f"{stem}.id"
    if saved.exists():
        batch_id = saved.read_text().strip()
        print(f"Resuming batch {batch_id}")
    else:
        # a retried create could submit, and bill, the batch twice
        batch_id = client.with_options(max_retries=0).messages.batches.create(requests=[
            {"custom_id": r["id"], "params": {
                "model": MODEL, "max_tokens": MAX_TOKENS, "system": SYSTEM,
                "output_config": {"effort": "low", "format": {"type": "json_schema", "schema": SCHEMA}},
                "messages": [{"role": "user", "content": content(r)}]}} for r in rows]).id
        saved.write_text(batch_id)
        print(f"Submitted batch {batch_id} with {len(rows)} receipts", flush=True)
    while (state := client.messages.batches.retrieve(batch_id)).processing_status != "ended":
        time.sleep(10)
    answers, failed, tokens_in, tokens_out = {}, {}, 0, 0
    for item in client.messages.batches.results(batch_id):
        if item.result.type != "succeeded":
            failed[item.custom_id] = item.result.type
            continue
        msg = item.result.message
        tokens_in += msg.usage.input_tokens
        tokens_out += msg.usage.output_tokens
        try:
            if msg.stop_reason != "end_turn":
                raise ValueError(msg.stop_reason)
            answers[item.custom_id] = json.loads(next(b.text for b in msg.content if b.type == "text"))
        except (ValueError, StopIteration) as e:
            failed[item.custom_id] = str(e)
    return {"provider": "anthropic-batch", "model": MODEL, "batch_id": batch_id, "answers": answers, "failed": failed,
            "tokens_in": tokens_in, "tokens_out": tokens_out,
            "cost_usd": round((tokens_in * PRICE_IN + tokens_out * PRICE_OUT) / 1e6, 6),
            "seconds": round((state.ended_at - state.created_at).total_seconds())}


def claude_code(rows: list[dict], max_usd: float) -> dict:
    """One headless Claude Code run per receipt: no tools, no settings, no MCP servers, nothing saved."""
    exe = shutil.which("claude")
    if not exe:
        raise SystemExit("Claude Code is not installed: https://code.claude.com")
    command = [exe, "-p", "--model", MODEL, "--effort", "low", "--tools", "", "--strict-mcp-config", "--setting-sources", "",
               "--no-session-persistence", "--system-prompt", SYSTEM, "--json-schema", json.dumps(SCHEMA),
               "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
               "--max-budget-usd", str(max_usd)]

    def ask(row: dict) -> tuple[str, dict]:
        message = json.dumps({"type": "user", "message": {"role": "user", "content": content(row)}}) + "\n"
        with tempfile.TemporaryDirectory() as empty:         # not in the project: it has nothing to read here
            done = subprocess.run(command, input=message, capture_output=True, text=True, encoding="utf-8", cwd=empty, timeout=300)
        for line in reversed(done.stdout.splitlines()):
            if line.startswith("{") and (event := json.loads(line)).get("type") == "result":
                return row["id"], event
        return row["id"], {"is_error": True, "result": (done.stderr or done.stdout)[-300:]}

    started, answers, failed, tokens_in, tokens_out, cost = time.time(), {}, {}, 0, 0, 0.0
    with ThreadPoolExecutor(3) as pool:
        for rid, event in pool.map(ask, rows):
            usage = event.get("usage") or {}
            tokens_in += sum(usage.get(k) or 0 for k in ("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens"))
            tokens_out += usage.get("output_tokens") or 0
            cost += event.get("total_cost_usd") or 0
            if event.get("is_error") or not event.get("structured_output"):
                failed[rid] = str(event.get("result"))[:300]
            else:
                answers[rid] = event["structured_output"]
    return {"provider": "claude-code", "model": MODEL, "answers": answers, "failed": failed, "tokens_in": tokens_in,
            "tokens_out": tokens_out, "cost_usd": round(cost, 6), "seconds": round(time.time() - started)}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--provider", choices=["batch", "claude-code"], default="batch")
    ap.add_argument("--limit", type=int, default=0, help="ask about the first N only, 0 for all")
    ap.add_argument("--max-usd", type=float, default=0.05, help="claude-code: the most one receipt may cost")
    ap.add_argument("--dry-run", action="store_true", help="say what would be sent, send nothing")
    ap.add_argument("--new", action="store_true", help="forget the answers saved earlier and ask again")
    args = ap.parse_args()

    receipts = json.loads((TARGET / "hybrid-current.json").read_text(encoding="utf-8"))
    rows = [r for r in receipts if r["route"]]
    rows = rows[:args.limit] if args.limit > 0 else rows
    stem = f"hybrid-{args.provider}-{args.limit or 'all'}"
    out = TARGET / f"{stem}.json"
    before = json.loads(out.read_text(encoding="utf-8")) if out.exists() and not args.new else None
    wanted, known = [r["id"] for r in rows], before["answers"] if before else {}
    rows = [r for r in rows if r["id"] not in known]
    print(f"{len(wanted)} of {len(receipts)} receipts to ask {MODEL} about, {len(wanted) - len(rows)} already answered")
    if args.dry_run:
        print(f"Nothing sent. Output would cost at most ${len(rows) * MAX_TOKENS * PRICE_OUT / 1e6:.2f} as a batch")
        return
    if not rows:
        print(f"Nothing to ask: {out}")
        return
    run = batch(rows, stem) if args.provider == "batch" else claude_code(rows, args.max_usd)
    if before:
        run["answers"] = {**known, **run["answers"]}
        for total in ("tokens_in", "tokens_out", "cost_usd", "seconds"):
            run[total] = round(run[total] + before[total], 6)
    run["asked"] = len(wanted)
    out.write_text(json.dumps(run, indent=2, ensure_ascii=False), encoding="utf-8")
    (TARGET / f"{stem}.id").unlink(missing_ok=True)          # only once its answers are saved
    print(f"{len(run['answers'])} answered, {len(run['failed'])} failed {run['failed'] or ''}, "
          f"${run['cost_usd']:.4f}, {run['seconds']} s: {out}")


if __name__ == "__main__":
    main()
