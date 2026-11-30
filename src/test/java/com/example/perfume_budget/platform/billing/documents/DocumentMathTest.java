package com.example.perfume_budget.platform.billing.documents;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** billing.md 6.6 and 6.7: the tax split and the credit-note allocation, at the rounding bounds. */
class DocumentMathTest {

    private static void split(long total, Integer bps, long net, long tax) {
        DocumentMath.Split s = DocumentMath.split(total, bps);
        assertThat(s.net()).as("net of %d at %s bps", total, bps).isEqualTo(net);
        assertThat(s.tax()).as("tax of %d at %s bps", total, bps).isEqualTo(tax);
        assertThat(s.total()).isEqualTo(total);
    }

    @Test
    void theRowsOfTheTaxTable_inclusive() {
        split(39900, 1500, 34696, 5204);
        split(14900, 1500, 12957, 1943);
        split(39900, 250, 38927, 973);
        split(1, 1500, 1, 0);
        split(39900, 0, 39900, 0);
    }

    @Test
    void theRowsOfTheTaxTable_exclusive_theChargedTotalIsSplitBackToTheSameNetAndTax() {
        split(45885, 1500, 39900, 5985);
        split(16764, 1250, 14901, 1863);
        split(2, 5000, 1, 1);
        split(15, 5000, 10, 5);
    }

    @Test
    void noRateOrAZeroRate_isNoTax_andTheRoundingBoundIsHalfUp() {
        split(39900, null, 39900, 0);
        split(100, 0, 100, 0);
        // 10 * 10000 / 10500 = 9.52 -> 10 ; 5 * 10000 / 10500 = 4.76 -> 5 ; 1 * 10000/ 20000 = 0.5 -> 1 (HALF_UP), the exact tie
        split(1, 10000, 1, 0);
        split(3, 10000, 2, 1); // 1.5 -> 2
        split(5, 10000, 3, 2); // 2.5 -> 3
        split(7, 3333, 5, 2);  // 7 * 10000 / 13333 = 5.25 -> 5
    }

    @Test
    void aNegativeChargeIsRefused_andHugeAmountsDoNotOverflow() {
        assertThatThrownBy(() -> DocumentMath.split(-1, 1500)).isInstanceOf(IllegalArgumentException.class);
        DocumentMath.Split s = DocumentMath.split(900_000_000_000L, 1500); // 9 billion cedis
        assertThat(s.net() + s.tax()).isEqualTo(900_000_000_000L);
    }

    @Test
    void creditNotes_caseA_ofTheContract() {
        DocumentMath.Split one = DocumentMath.credit(10000, 34696, 39900, 0, 0);
        assertThat(one.net()).isEqualTo(8696);
        assertThat(one.tax()).isEqualTo(1304);
        DocumentMath.Split two = DocumentMath.credit(29900, 34696, 39900, one.net(), 10000);
        assertThat(two.net()).isEqualTo(26000);
        assertThat(two.tax()).isEqualTo(3900);
    }

    @Test
    void creditNotes_caseB_ofTheContract_theLastRefundTakesTheRemainder() {
        long prevNet = 0;
        long prevTotal = 0;
        long[][] expected = {{33, 29, 4}, {33, 29, 4}, {34, 29, 5}};
        for (long[] e : expected) {
            DocumentMath.Split c = DocumentMath.credit(e[0], 87, 100, prevNet, prevTotal);
            assertThat(c.net()).isEqualTo(e[1]);
            assertThat(c.tax()).isEqualTo(e[2]);
            prevNet += c.net();
            prevTotal += e[0];
        }
        assertThat(prevNet).isEqualTo(87);
    }

    @Test
    void aFullRefundInOneGo_creditsTheWholeInvoiceExactly() {
        DocumentMath.Split c = DocumentMath.credit(39900, 34696, 39900, 0, 0);
        assertThat(c.net()).isEqualTo(34696);
        assertThat(c.tax()).isEqualTo(5204);
    }

    @Test
    void anyPartition_ofAnInvoice_addsUpExactly_andNoCreditNetOrTaxIsNegative() {
        Random rnd = new Random(42);
        for (int run = 0; run < 2000; run++) {
            long total = 1 + rnd.nextInt(2_000_000);
            Integer bps = rnd.nextInt(4) == 0 ? null : 1 + rnd.nextInt(10000);
            DocumentMath.Split inv = DocumentMath.split(total, bps);
            List<Long> parts = new ArrayList<>();
            long left = total;
            while (left > 0) {
                long part = rnd.nextBoolean() ? left : 1 + (long) rnd.nextInt((int) Math.min(left, Integer.MAX_VALUE));
                parts.add(part);
                left -= part;
            }
            long net = 0;
            long tax = 0;
            long cum = 0;
            for (long part : parts) {
                DocumentMath.Split c = DocumentMath.credit(part, inv.net(), inv.total(), net, cum);
                assertThat(c.net()).as("net >= 0 total %d bps %s part %d", total, bps, part).isGreaterThanOrEqualTo(0);
                assertThat(c.tax()).as("tax >= 0 total %d bps %s part %d", total, bps, part).isGreaterThanOrEqualTo(0);
                assertThat(c.total()).isEqualTo(part);
                net += c.net();
                tax += c.tax();
                cum += part;
            }
            assertThat(net).isEqualTo(inv.net());
            assertThat(tax).isEqualTo(inv.tax());
        }
    }

    @Test
    void creditArgumentsAreChecked() {
        assertThatThrownBy(() -> DocumentMath.credit(0, 10, 10, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DocumentMath.credit(5, 10, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
