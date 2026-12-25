# Independent Benchmarks — `io.joshuasalcedo:value-object`

Accuracy and speed of `2.0.1` against `2.0.0`, on public receipt datasets and with JMH `-prof gc`. Both versions were
measured on the same machine with the same images, the same OCR and the same scoring code.

## Environment

- **Date:** 2026-12-25
- **OS:** Windows 11 (`Microsoft Windows NT 10.0.26300.0`)
- **CPU:** AMD Ryzen 5 5600 (6 cores / 12 logical processors)
- **RAM:** 63.9 GB
- **JDK:** GraalVM Community Edition `25.0.2+10-jvmci-b01`
- **OCR:** In-JVM Tesseract (`org.bytedeco:tesseract-platform:5.5.0-1.5.11`) with `tessdata_fast` `eng.traineddata`
- **JMH:** `1.37` (1 fork, 3×1s warmup, 5×1s measurement, `-prof gc`, single-threaded)

---

## 1. Side by side: 2.0.0, 2.0.1, an LLM alone, and 2.0.1 with an LLM

The same 200 receipt images, scored by the same code (`HybridBenchmark`):

1. **2.0.0 Java**: the published jar, with Tesseract.
2. **2.0.1 Java**: this version, with Tesseract. No LLM.
3. **Haiku only**: every image to `claude-haiku-5-5` (`claude_batch.py`), its answer taken as it is. No Java, no checks.
4. **Hybrid**: 2.0.1 first. `claude-haiku-5-5` gets the image only if the result is not `VERIFIED`, or has no date or no
   issuer. value-object then checks the answer.

| | 2.0.0 Java | 2.0.1 Java | Haiku only | Hybrid |
|---|---:|---:|---:|---:|
| **SROIE** exact `total` | 14 / 100 | 73 / 100 | **100 / 100** | **100 / 100** |
| SROIE exact `date` | 12 / 87 | 65 / 87 | **84 / 87** | 80 / 87 |
| SROIE `company` | 40 / 100 | 57 / 100 | **94 / 100** | 88 / 100 |
| **CORD** (photos) exact `total` | 0 / 95 | 19 / 95 | **94 / 95** | 92 / 95 |
| Totals proved by arithmetic (both sets) | n/a | 36 / 195 | none | **162 / 195** |
| Proved, but wrong | n/a | 0 | n/a | 0 |
| Images sent to Haiku | 0% | 0% | 100% | 86% (SROIE 72%, CORD 100%) |
| API cost of all 200 | $0 | $0 | **$0.0271** | $0.0342 |
| Tokens in / out | n/a | n/a | 419,338 / 24,453 | 441,233 / 48,674 |

**What the gate does.** Haiku returns each amount as a number and also exactly as printed. value-object reads the printed
form itself, wants a real currency, and checks that the parts, or the cash less the change, come to the total.
- It **corrected 16 totals**: Haiku's number was wrong, but the text it copied was right and added up. Three were
  thousands lost, `16.000` read as `16`; 13 were cents dropped, `436.20` read as `436`. Without this the hybrid has 87 and 89, not 100 and 92.
- It **flagged 33 of the 195 labelled totals** for review, among them all 3 that are still wrong. The other 30 were right,
  but the receipt had no currency, an amount was not read, or the parts did not come to the total.

**Read these numbers with care.**
- **On these receipts Haiku alone is as accurate or better on every field, and cheaper.** The hybrid asks for more fields, so
  each receipt costs more, and few are spared the call. What it adds is knowing which totals are proved: Haiku alone gives
  its one wrong total no differently from the 194 right ones. The hybrid saves money where Java proves most documents itself, as
  with PDFs that have a text layer.
- **`VERIFIED` is about the total, not the date or the name.** All 4 dates that the hybrid has wrong and Haiku alone has right
  are on receipts that were not sent, because Java had proved the total: the OCR had misread the date. Several issuers of those
  28 receipts are OCR noise too. Where dates and names matter, scans should go to the LLM even when the total is proved.
- **The two Haiku columns do not use the same prompt.** The Haiku-only prompt says that the receipts are Malaysian or
  Indonesian, that the day comes first, and that `60.000` means 60000. The hybrid's prompt names no country. Part of the difference
  between the columns may come from that.
- **The gate was changed after a first run.** That run only flagged the 16 totals above instead of correcting them, and
  counted a missing date against the total. It also showed one receipt that 2.0.1 called `VERIFIED` with a wrong total, one
  it had worked out from the cash and the change and then checked against them. That is fixed in the library. The rules are
  general, but have not been tried on receipts they were not adjusted on, so "0 wrong" is not a promise.
- 2.0.1 was tuned on half of SROIE (section 2), and both datasets are public: they may be in the model's training data.

---

## 2. Receipt accuracy in detail

**200 real receipts** from two public datasets (`benchmark/fetch_datasets.py`):
- **CORD-v2 test split** (`naver-clova-ix/cord-v2`): 100 photos of Indonesian thermal receipts; 95 have a labelled total
- **ICDAR 2019 SROIE test split** (`jsdnrs/ICDAR2019-SROIE`): 100 scanned Malaysian receipts, most in English; 100 have a
  labelled `total`, 87 a `date` the benchmark can parse, 100 a `company`

| | 2.0.0 | 2.0.1 |
|---|---:|---:|
| **SROIE** (image → OCR → parser): exact `total` | 14 / 100 | **73 / 100** |
| SROIE: exact `date` | 12 / 87 | **65 / 87** |
| SROIE: `company` (normalized substring) | 40 / 100 | **57 / 100** |
| SROIE: found to be a document | 78 / 100 | **94 / 100** |
| **CORD** (labelled text → parser): exact `total` | 0 / 95 | **75 / 95** |
| CORD (labelled text): found to be a document | 0 / 100 | **79 / 100** |
| **CORD** (photo → OCR → parser): exact `total` | 0 / 95 | **19 / 95** |
| CORD (photo): found to be a document | 0 / 100 | **28 / 100** |

**These numbers are partly tuned.** The 2.0.1 rules were written while looking at the misses of the first 50 receipts of
SROIE; the misses of the other 50 were counted but not looked at. Of those other 50, the total is right on 35 (first 50: 38). Expect
about 70%, not 73%, on receipts like these, and less on others.

What is still wrong on the 27 SROIE totals missed:

| Why | 2.0.0 | 2.0.1 |
|---|---:|---:|
| The total is not in the OCR text | 12 | 8 |
| Another amount, or none, was read from a document that was found | 57 | 16 |
| No document was found | 17 | 3 |

(A total can be right even if its exact digits are not in the text: `263, 02` is read as `263.02`.)

On the CORD photos the limit is the OCR: 52 of the 95 totals are not in the text that Tesseract reads. No parser can find those.

### Compared with an LLM alone

The same 200 receipts, sent as images only to `claude-haiku-5-5` in one Message Batch (`benchmark/claude_batch.py`):

| | value-object 2.0.1 + Tesseract | Claude Haiku 5.5 |
|---|---:|---:|
| SROIE `total` | 73 / 100 | **100 / 100** |
| SROIE `date` | 65 / 87 | **84 / 87** |
| SROIE `company` | 57 / 100 | **94 / 100** |
| CORD `total` (photo) | 19 / 95 | **94 / 95** |
| Cost of all 200 | none | $0.027 (419,338 input and 24,453 output tokens, at the batch price) |
| Time | about 0.3 s a receipt, on this machine | 121 s for the batch; a batch may take up to 24 hours |
| The images | stay on the machine | are sent to the API |

On photographed and scanned receipts the LLM is far better, and cheap. Read the table with this in mind:
- Both datasets are public and may be in the model's training data. Its score on receipts nobody has published may be lower.
- Its one wrong total is a kind that looks right: the receipt says `16.000` (sixteen thousand rupiah), the model gave `16`
  and no currency. That is why an answer from a model needs the same arithmetic checks as one from the parser.

PDFs with a text layer are the other way round: there is no OCR to go wrong, `Reconciliation` proves the result from the
document's own totals, and nothing leaves the machine.

---

## 3. JVM Speed & Allocations (JMH 1.37 + `-prof gc`)

Payloads: `invoiceText` = **692 bytes**, `statementText` = **1,034 bytes**.

| Benchmark | 2.0.0 `µs/op` | 2.0.1 `µs/op` | 2.0.0 allocated | 2.0.1 allocated | Less |
|---|---:|---:|---:|---:|---:|
| `detectBillingDocument` | 11,561.854 ± 2,532.654 | **2,776.184 ± 1,364.087** | 25.82 MB | **1.51 MB** | **17x** |
| `detectTables` | 6,116.749 ± 7,065.152 | **924.347 ± 87.819** | 11.93 MB | **1.05 MB** | **11x** |
| `scanInvoiceText` | 502.676 ± 176.917 | 478.907 ± 62.729 | 37,340 B | 37,371 B | — |
| `parseMoney` | 1.691 ± 0.298 | 1.229 ± 0.135 | 4,032 B | 4,032 B | — |
| `parseEmail` | 0.730 ± 0.094 | 0.680 ± 0.043 | 816 B | 816 B | — |

The last three were not changed: their differences are noise. The allocations are exact to a fraction of a percent; the times
have wide error bars (5 iterations of 1 s, one fork).

Where it went: `detectBillingDocument` compiled a pattern for each of about 130 labels for every cell (90% of what was
left after the first fix), and every cell that might be a country was compared with every form of all 249.

---

## How to Reproduce

The benchmark suite lives in `benchmark/` so the root `pom.xml` remains zero-dependency. With [just](https://just.systems):

```sh
just ocr-data          # English OCR data, once
just bench-data        # the 200 receipts, once
just bench-accuracy    # Java only
just bench-speed       # JMH
just ai-dry-run        # how many receipts would go to the LLM; sends nothing
just ai-test           # one receipt through Claude Code (your own login), to see that it works
just bench-llm         # Haiku alone. Sends all 200 images; about $0.03
just bench-hybrid      # all the columns. Sends 172 images to the Batches API (ANTHROPIC_API_KEY); about $0.04
just bench-hybrid claude-code    # the same through Claude Code
```

The hybrid table above comes from the Batches API. Claude Code (`claude -p`, no tools, no settings) was only tried on single
receipts. The answers are saved, so a second run asks only about receipts that have none.

Or by hand:

```powershell
# 1. Install the library locally
mvn -q install -DskipTests

# 2. Compile benchmark suite & build classpath
mvn -q -f benchmark/pom.xml compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt

# 3. Download public CORD-v2 (100 test) + ICDAR2019-SROIE (100 test) datasets into benchmark/data/
uv run --with datasets --with pillow python benchmark/fetch_datasets.py

# 4. Run receipt accuracy benchmark (requires eng.traineddata in TESSDATA_PREFIX, standard path, or ~/.tessdata)
$cp = "benchmark\target\classes;" + (Get-Content "benchmark\target\classpath.txt" -Raw).Trim()
java --enable-native-access=ALL-UNNAMED -cp $cp io.joshuasalcedo.valueobject.benchmark.ReceiptAccuracyBenchmark benchmark\data

# 5. Run JMH microbenchmarks with GC allocation profiler
java -cp $cp org.openjdk.jmh.Main ValueObjectJmh -prof gc -rff benchmark\target\jmh-results.json -rf json

# 6. Optional: the same receipts through Claude's Batch API (needs ANTHROPIC_API_KEY; sends the images, and is billed)
uv run benchmark/claude_batch.py --dry-run     # sends nothing
uv run benchmark/claude_batch.py

# 7. Optional: Run hybrid deterministic + remote/local Ollama benchmark
.\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -ListModels
.\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -Model <vision-model> -Dataset sroie -Limit 20
# Add -TextOnly for non-vision models (sends OCR text only), or -Mode always to compare every receipt.
```
