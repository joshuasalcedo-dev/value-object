# Test value-object with one command. Needs just, JDK 25 and Maven; the AI and dataset recipes also need uv.
#   just try path/to/folder      read your own PDFs, scans and receipts: which add up, and CSV files

set windows-shell := ["powershell.exe", "-NoLogo", "-NoProfile", "-Command"]

curl := if os() == "windows" { "curl.exe" } else { "curl" }
java := "mvn -q -f benchmark/pom.xml org.codehaus.mojo:exec-maven-plugin:3.5.0:exec '-Dexec.executable=java' '-Dexec.workingdir=" + justfile_directory() + "'"
opts := "--enable-native-access=ALL-UNNAMED -cp %classpath"
main := "io.joshuasalcedo.valueobject.benchmark"

# List the recipes
default:
    @just --list

# Run every unit test
test:
    mvn -B test

# Run everything a release must pass: the generated code is current, tests, strict docs
verify:
    java codegen/GenerateValueObject.java --check
    mvn -B verify

# Install the library locally and compile the tools the recipes below use
build:
    mvn -q install -DskipTests
    mvn -q -f benchmark/pom.xml compile

# Read a PDF, image, text file or folder on this machine, and write summary.csv, rows.csv and needs_review.csv
try $VALUE_OBJECT_INPUT $VALUE_OBJECT_OUTPUT="value-object-out": build
    {{java}} '-Dexec.args={{opts}} {{main}}.Try'

# Download the English OCR data that scans and images need (4 MB, to ~/.tessdata)
ocr-data:
    {{curl}} -fL --create-dirs -o "{{home_directory()}}/.tessdata/eng.traineddata" https://github.com/tesseract-ocr/tessdata_fast/raw/main/eng.traineddata

# Download the 200 public receipts
bench-data:
    uv run --with datasets --with pillow python benchmark/fetch_datasets.py

# Accuracy on the public receipts, Java only
bench-accuracy: build
    {{java}} '-Dexec.args={{opts}} {{main}}.ReceiptAccuracyBenchmark benchmark/data'

# Speed and memory
bench-speed: build
    {{java}} '-Dexec.args={{opts}} org.openjdk.jmh.Main ValueObjectJmh -prof gc'

# Read the public receipts with 2.0.0 and with this version, and mark the ones to ask an LLM about
bench-read: build
    {{java}} '-Dvalue-object.version=2.0.0' '-Dexec.args={{opts}} {{main}}.HybridBenchmark read benchmark/data benchmark/target/hybrid-baseline.json'
    {{java}} '-Dexec.args={{opts}} {{main}}.HybridBenchmark read benchmark/data benchmark/target/hybrid-current.json'

# Show how many receipts an LLM would be asked about; sends nothing
ai-dry-run: bench-read
    uv run benchmark/claude_fallback.py --dry-run

# Ask about ONE public receipt, to test a provider: claude-code (your Claude Code login) or batch (ANTHROPIC_API_KEY)
ai-test provider="claude-code": bench-read
    uv run benchmark/claude_fallback.py --limit 1 --new --provider {{provider}}

# 2.0.0, this version, the LLM alone (if bench-llm ran), and this version with the LLM for what it cannot verify. BILLED: about $0.04 with batch
[confirm("This sends about 170 public receipt images to Claude and is billed (about $0.04 as a batch). Go on? [y/N]")]
bench-hybrid provider="batch": bench-read
    uv run benchmark/claude_fallback.py --provider {{provider}}
    just bench-compare {{provider}}

# The LLM alone on all 200 receipts, without Java. BILLED: about $0.03
[confirm("This sends 200 public receipt images to the Claude API and is billed (about $0.03). Go on? [y/N]")]
bench-llm:
    uv run benchmark/claude_batch.py

# Print the columns again from the saved answers; sends nothing
bench-compare provider="batch":
    {{java}} '-Dexec.args={{opts}} {{main}}.HybridBenchmark compare benchmark/data benchmark/target/hybrid-baseline.json benchmark/target/hybrid-current.json benchmark/target/hybrid-{{provider}}-all.json benchmark/target/claude-batch-all-all.json'
