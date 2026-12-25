# Independent Benchmarks — `io.joshuasalcedo:value-object`

Raw, unfiltered accuracy and JVM performance measurements for unmodified `io.joshuasalcedo:value-object` (`2.0.1-SNAPSHOT`, core matching `2.0.0` on Maven Central).

> No cherry-picking, no synthetic-only claims. The point of running these against public receipt datasets and JMH `-prof gc` is to see exactly where the library shines and exactly what breaks in the wild.

## Environment

- **Date:** 2026-12-25
- **OS:** Windows 11 (`Microsoft Windows NT 10.0.26300.0`)
- **CPU:** AMD Ryzen 5 5600 (6 cores / 12 logical processors)
- **RAM:** 63.9 GB
- **JDK:** GraalVM Community Edition `25.0.2+10-jvmci-b01`
- **OCR:** In-JVM Tesseract (`org.bytedeco:tesseract-platform:5.5.0-1.5.11`) with `tessdata_fast` `eng.traineddata`
- **JMH:** `1.37` (1 fork, 3×1s warmup, 5×1s measurement, `-prof gc`, single-threaded)

---

## 1. Real-World Receipt Accuracy

Evaluated on **200 real receipts** from two public benchmark datasets downloaded via Hugging Face (`benchmark/fetch_datasets.py`):
- **CORD-v2 test split** (`naver-clova-ix/cord-v2`, 100 Indonesian thermal receipt photos; 95 have a ground-truth `total_price`)
- **ICDAR 2019 SROIE test split** (`jsdnrs/ICDAR2019-SROIE`, 100 scanned Malaysian English receipts; 100 have ground-truth `total`, 87 parseable `date`, 100 `company`)

### CORD-v2 (100 Indonesian receipt photos)

| Mode | OCR OK | Docs Classified | Exact `total` Match | Value Present in OCR/Scan | Avg Time |
|---|---:|---:|---:|---:|---:|
| **Mode A** (GT text → parser) | — | 0 / 100 (0.0%) | 0 / 95 (0.0%) | **94 / 95 (98.9%)** | 1.15 ms/doc |
| **Mode B** (Image → OCR → parser) | 98 / 100 (98.0%) | 0 / 100 (0.0%) | 0 / 95 (0.0%) | 42 / 95 (44.2%) | 240.8 ms/img |

**Mode B `total` miss breakdown (95 misses):**
- `OCR_MISS` (ground-truth total digits absent from raw Tesseract text): **53**
- `PARSER_MISS_NO_DOC` (total digits *were* in OCR text, but `BillingDocument.detect` returned empty): **42**
- `PARSER_MISS_DETECTED_WRONG`: **0**

**Takeaway:** Indonesian thermal receipt photos are tough for raw English Tesseract without preprocessing (`OCR_MISS = 53`), *and* `BillingDocument.detect` currently requires English document markers / recognized currency formats so it classified `0/100` CORD receipts even on ground-truth text. The lower-level value/number scanner still located `94/95 (98.9%)` of totals on clean text.

Sample Mode A misses: `cord-000` (`gt=60000`, `doc=no`), `cord-001` (`gt=91000`, `doc=no`), `cord-002` (`gt=28000`, `doc=no`), `cord-003` (`gt=11000`, `doc=no`), `cord-004` (`gt=174600`, `doc=no`).

### ICDAR 2019 SROIE (100 English scanned receipts, Mode B: Image → OCR → parser)

| Metric | Score | Breakdown |
|---|---:|---|
| OCR non-empty | **100 / 100 (100.0%)** | Avg **393.6 ms/img** |
| Docs classified (`BillingDocument.detect`) | **78 / 100 (78.0%)** | — |
| Exact `total` match | **14 / 100 (14.0%)** | `OCR_MISS = 12`, `PARSER_WRONG = 57`, `PARSER_NO_DOC = 17` |
| Exact `date` match | **12 / 87 (13.8%)** | `RawDateNotInOcr = 14` |
| Company match (normalized substring) | **40 / 100 (40.0%)** | — |

Sample SROIE `total` misses:
- `sroie-001` (`PARSER_MISS_NO_DOC`, `gtTotal=170.00`, `got=none`)
- `sroie-003` (`PARSER_MISS_DETECTED_WRONG`, `gtTotal=4.90`, `got=5`)
- `sroie-004` (`PARSER_MISS_DETECTED_WRONG`, `gtTotal=38.90`, `got=168.90`)
- `sroie-005` (`PARSER_MISS_DETECTED_WRONG`, `gtTotal=7.30`, `got=none`)
- `sroie-006` (`PARSER_MISS_NO_DOC`, `gtTotal=6.35`, `got=none`)

**Biggest honest takeaway:** On clean English scans (SROIE), **in-JVM Tesseract read 88% of totals and 84% of dates correctly.** **74 of the 86 total misses are parser misses** (`PARSER_WRONG = 57`, `PARSER_NO_DOC = 17`)—things like rounding/cash-tendered lines outranking `TOTAL`, integer-only matches (`5` vs `4.90`), and strict header rules. That means huge accuracy gains are achievable purely in Java with zero LLM and zero change to Tesseract.

---

## 2. JVM Speed & Allocations (JMH 1.37 + `-prof gc`)

Payloads: `invoiceText` = **692 bytes**, `statementText` = **1,034 bytes**.

| Benchmark | Avg Latency (`µs/op`) | Throughput (approx.) | Heap Allocated (`B/op`) | GC Counts (5 iters) |
|---|---:|---:|---:|---:|
| `parseEmail` | **0.730 ± 0.094** | ~1,369,000 ops/s | **816 B/op** | 9 |
| `parseMoney` | **1.691 ± 0.298** | ~591,000 ops/s | **4,032 B/op** | 19 |
| `scanInvoiceText` (692 B) | **502.676 ± 176.917** | ~1,989 docs/s (~1.38 MB/s) | **37,340 B/op** | 1 |
| `detectTables` (1,034 B) | **6,116.749 ± 7,065.152** | ~163 docs/s | **11.93 MB/op** | 17 |
| `detectBillingDocument` (692 B) | **11,561.854 ± 2,532.654** | ~86 docs/s | **25.82 MB/op** | 18 |

**Biggest JMH takeaway:** Single-value parsing (`parseEmail`, `parseMoney`) and `ValueObject.scan` are already fast and light. By contrast, **`detectTables` allocates 11.9 MB/op and `detectBillingDocument` allocates 25.8 MB/op** on tiny ~1 KB inputs—pointing straight to a hot allocation/recompilation bottleneck worth profiling next (likely a massive speedup waiting in `TableDetector` / `BillingDocument`).

---

## How to Reproduce

The benchmark suite lives in `benchmark/` so the root `pom.xml` remains zero-dependency.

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

# 6. Optional: Run hybrid deterministic + remote/local Ollama benchmark
.\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -ListModels
.\benchmark\run-ollama-hybrid.ps1 -OllamaUrl http://<server-ip>:11434 -Model <vision-model> -Dataset sroie -Limit 20
# Add -TextOnly for non-vision models (sends OCR text only), or -Mode always to compare every receipt.
```
