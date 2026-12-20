package com.cutline.settlement;

/** 판매자 한 명의 하루 원장 합계. 정산 배치 리더가 원장을 판매자별로 묶어 낸 한 줄. */
record SellerDayTotals(long sellerId, int saleCount, int refundCount, long gross, long fee, long net) {
}
