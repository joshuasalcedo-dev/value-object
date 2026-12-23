package io.joshuasalcedo.valueobject.table;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CardsTest {

    private static final String PAGE_1 = """
            4/21/24,                                              Example Shop

              SALES                                     Shown in local time (UTC +08:00)

              APR 21, 2024                  AMOUNT          FEE          NET
                                            $30.00        $6.00       $24.00
              11:09 pm

              Payment for message from Alice                              2:

              APR 21, 2024                  AMOUNT          FEE           NE
                                            $15.00        $3.00       $12.00
              10:51 pm

              Tip from Bob                                                oa

              APR 20, 2024                  AMOUNT          FEE          NET
              Subscription from Carol                                     2:

              APR 20, 2024                  AMOUNT          FEE          NET
                                             $4.50        $0.90        $3.60

            https://shop.example/statements                                 1/2
            """;

    private static final String PAGE_2 = """
                   11:26 PM                                       Statements
            4/21/24,                                              Example Shop
              9:24 pm

              Tip from Dan                                                2:

              APR 19, 2024                  AMOUNT          FEE          NET
                                             $8.00        $1.60        $6.40
              9:34am

              Tip from Erin                                               2:

              APR 19, 2024                  AMOUNT          FEE          NET
                                            $20.00        $4.00       $16.00
              7:12 am
              Tip from Frank                                              2:

              APR 18, 2024                  AMOUNT          FEE          NET
                                            $10.00        $2.00        $8.00
              6:00 am
              Tip from Grace                                              2:
            """;

    @Test
    void repeatedCardsAreOneTable() {
        List<Table> tables = TableDetector.detect(PAGE_1);
        assertEquals(1, tables.size());
        Table t = tables.getFirst();
        assertEquals(List.of("Date", "AMOUNT", "FEE", "NET", "Time", "Description"), t.columns().stream().map(Table.Column::name).toList());
        assertEquals(List.of(
                List.of("APR 21, 2024", "$30.00", "$6.00", "$24.00", "11:09 pm", "Payment for message from Alice"),
                List.of("APR 21, 2024", "$15.00", "$3.00", "$12.00", "10:51 pm", "Tip from Bob"),
                List.of("APR 20, 2024", "", "", "", "", "Subscription from Carol"),
                List.of("APR 20, 2024", "$4.50", "$0.90", "$3.60", "", "")), t.rows());
    }

    @Test
    void aCardCutByThePageBreakIsPutBackTogether() {
        Table first = TableDetector.detect(PAGE_1).getFirst();
        Table second = TableDetector.detect(PAGE_2).getFirst();
        assertEquals(List.of("", "", "", "", "9:24 pm", "Tip from Dan"), second.rows().getFirst());

        Table whole = first.continuedBy(second).orElseThrow();
        assertEquals(7, whole.height());
        assertEquals(List.of("APR 20, 2024", "$4.50", "$0.90", "$3.60", "9:24 pm", "Tip from Dan"), whole.rows().get(3));
        assertEquals(List.of("APR 19, 2024", "$8.00", "$1.60", "$6.40", "9:34am", "Tip from Erin"), whole.rows().get(4));
    }

    @Test
    void anotherTableDoesNotContinueIt() {
        Table cards = TableDetector.detect(PAGE_1).getFirst();
        Table other = Table.parse("""
                Item       Price
                Pen        $1.00
                Paper      $2.00
                """);
        assertTrue(cards.continuedBy(other).isEmpty());
    }

    @Test
    void tablesWithTheSameHeaderAndMoreRowsAreNotCards() {
        String table = """
                Item       Qty      Price
                Pen          1      $1.00
                Paper        2      $2.00
                Ink          3      $3.00

                """;
        List<Table> tables = TableDetector.detect(table + "\n" + table + "\n" + table);
        assertEquals(3, tables.size());
        assertTrue(tables.stream().allMatch(t -> t.height() == 3));
    }
}
