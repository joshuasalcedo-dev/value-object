package io.joshuasalcedo.valueobject.benchmark;

import io.joshuasalcedo.valueobject.core.Found;
import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.table.Table;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * JMH microbenchmarks for core io.joshuasalcedo:value-object operations.
 * Run with -prof gc to capture heap allocations (B/op) alongside latency (µs/op).
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class ValueObjectJmh {

    private String invoiceText;
    private String statementText;

    @Setup
    public void setup() {
        invoiceText = """
                Brightpath Studio LLC
                123 Ayala Avenue, Makati City, Metro Manila 1226
                billing@brightpath.example  |  +63 917 555 0142
                https://brightpath.example

                INVOICE
                Invoice Number: INV-2026-0412
                Invoice Date:   2026-03-01
                Due Date:       2026-03-31
                Payment Terms:  Net 30

                Bill To:
                Kalayaan Digital Corp.
                accounts@kalayaan.example

                Description                         Qty   Unit      Unit Price      Amount
                Backend Architecture Audit           10   HUR           125.00    1,250.00
                Database Schema Migration             4   HUR           150.00      600.00
                API Documentation Setup               1   EA            250.00      250.00

                Subtotal: USD 2,100.00
                Tax (12%): USD 252.00
                Total Due: USD 2,352.00
                """;

        statementText = """
                Date         Description                     Reference        Debit       Credit      Balance
                2026-03-01   Opening Balance                                                        12,500.00
                2026-03-02   Skyline Telecom Inc.            INV-8812        1,799.00               10,701.00
                2026-03-03   Client Payment - Acme Corp      TXN-4401                   8,500.00    19,201.00
                2026-03-05   Northwind Cloud Hosting         NW-2026-03      2,450.00               16,751.00
                2026-03-08   Office Supplies - Hardware      OR-10293          875.50               15,875.50
                2026-03-10   Mindanao Water District         MWD-991         1,210.00               14,665.50
                2026-03-12   Client Retainer - Studio B      TXN-4419                  15,000.00    29,665.50
                2026-03-15   Payroll Batch A                 PAY-0315       18,000.00               11,665.50
                2026-03-18   Bank Fee                        FEE-03             50.00               11,615.50
                2026-03-20   Closing Balance                                                        11,615.50
                """;

        System.out.printf("PAYLOAD_BYTES invoice=%d statement=%d%n",
                invoiceText.getBytes(StandardCharsets.UTF_8).length,
                statementText.getBytes(StandardCharsets.UTF_8).length);
    }

    @Benchmark
    public Optional<ValueObject> parseMoney() {
        return ValueObject.parse("1,499.99 USD");
    }

    @Benchmark
    public Optional<ValueObject> parseEmail() {
        return ValueObject.parse("billing@brightpath.example");
    }

    @Benchmark
    public List<Found> scanInvoiceText() {
        return ValueObject.scan(invoiceText);
    }

    @Benchmark
    public Optional<BillingDocument> detectBillingDocument() {
        return BillingDocument.detect(invoiceText);
    }

    @Benchmark
    public List<Table> detectTables() {
        return ValueObject.tables(statementText);
    }
}
