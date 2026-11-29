package com.example.perfume_budget.platform.billing.documents;

/**
 * The money arithmetic of the billing documents (billing.md 6.6, 6.7): integer pesewas only, HALF_UP, no floating point.
 * Pure functions: the unit tests pin them at the rounding bounds.
 */
public final class DocumentMath {

    private DocumentMath() {
    }

    /** A net / tax pair of one document (credit notes carry the negated pair). */
    public record Split(long net, long tax) {
        public long total() {
            return net + tax;
        }
    }

    /**
     * The charged {@code total} split by a tax rate (basis points). The charge is the amount the card paid, so the tax is
     * EXTRACTED from it in both modes: {@code net = round_half_up(total * 10000 / (10000 + bps))}, {@code tax = total - net}
     * (for an exclusive price the total already is net + tax; the rows of the 6.6 table agree both ways). A null or zero rate
     * is no tax at all.
     */
    public static Split split(long total, Integer taxRateBps) {
        if (total < 0) {
            throw new IllegalArgumentException("a charge is positive");
        }
        if (taxRateBps == null || taxRateBps <= 0) {
            return new Split(total, 0);
        }
        long net = roundHalfUp(total, 10_000L, 10_000L + taxRateBps);
        return new Split(net, total - net);
    }

    /**
     * The net / tax of a credit note for a refund of {@code refund} against an invoice (6.7): the NET is allocated in proportion,
     * {@code creditNet = round_half_up(refund * invoiceNet / invoiceTotal)}, {@code creditTax = refund - creditNet}; the refund that
     * brings the cumulative refunded amount to the invoice total takes the remainder of the net so the credit notes of an invoice
     * add up exactly to the invoice. Both returned amounts are positive (the document negates them).
     */
    public static Split credit(long refund, long invoiceNet, long invoiceTotal, long previousCreditNet, long previousCreditTotal) {
        if (refund <= 0 || invoiceTotal <= 0) {
            throw new IllegalArgumentException("a refund and an invoice total are positive");
        }
        long net;
        if (previousCreditTotal + refund >= invoiceTotal) {
            net = invoiceNet - previousCreditNet;
        } else {
            net = roundHalfUp(refund, invoiceNet, invoiceTotal);
        }
        return new Split(net, refund - net);
    }

    /** {@code round_half_up(a * b / c)} for non-negative operands, exact (no overflow below 9.2e18 / 2). */
    static long roundHalfUp(long a, long b, long c) {
        return Math.floorDiv(Math.addExact(Math.multiplyExact(2L, Math.multiplyExact(a, b)), c), Math.multiplyExact(2L, c));
    }
}
