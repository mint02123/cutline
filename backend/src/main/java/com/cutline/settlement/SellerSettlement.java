package com.cutline.settlement;

/**
 * 판매자 한 명의 하루 정산 결과 (ADR-020).
 *
 * <p>지급 가능 금액 = 그날 원장 지급액 합(net) + 앞에서 넘어온 금액(carriedIn, 0 이하).
 * 양수면 전부 지급하고, 음수면 지급하지 않고 다음 정산으로 넘긴다. 그래서 항상 {@code payout + carriedOut = net + carriedIn}이다.
 */
record SellerSettlement(SellerDayTotals totals, long carriedIn, long payout, long carriedOut) {

    static SellerSettlement settle(SellerDayTotals totals, long carriedIn) {
        if (carriedIn > 0) {
            throw new IllegalArgumentException("carried-in amount must be 0 or negative: " + carriedIn);
        }
        long payable = totals.net() + carriedIn;
        return new SellerSettlement(totals, carriedIn, Math.max(0, payable), Math.min(0, payable));
    }
}
