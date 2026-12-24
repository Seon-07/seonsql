package com.seon.seonsql.support;

import java.util.List;

/** The two native queries of the zest RevenueQueryService, character for character, for each RevenuePeriod. */
public final class ZestRevenueSql {
    public record Period(String unit, String format) {
    }

    public static final List<Period> PERIODS = List.of(new Period("day", "YYYY-MM-DD"), new Period("month", "YYYY-MM"),
            new Period("quarter", "YYYY-\"Q\"Q"), new Period("year", "YYYY"));

    private ZestRevenueSql() {
    }

    public static String myEarnings(Period period) {
        return """
                SELECT TO_CHAR(DATE_TRUNC('%s', created_at), '%s') AS label, \
                COALESCE(SUM(amount), 0) AS total_amount, \
                COUNT(*) AS total_count \
                FROM point_histories \
                WHERE user_id = :userId \
                AND type IN ('AUCTION_SETTLE', 'DEPOSIT_FORFEIT_SETTLE') \
                AND created_at >= :fromDt \
                AND created_at < :toDt \
                GROUP BY label \
                ORDER BY label ASC""".formatted(period.unit(), period.format());
    }

    public static String adminRevenue(Period period) {
        return """
                SELECT TO_CHAR(DATE_TRUNC('%s', occurred_at), '%s') AS label, \
                COALESCE(SUM(CASE WHEN revenue_type = 'TRADE_COMMISSION' THEN amount ELSE 0 END), 0) AS commission_amount, \
                COALESCE(SUM(CASE WHEN revenue_type = 'CANCEL_PENALTY' THEN amount ELSE 0 END), 0) AS penalty_amount, \
                COUNT(*) AS total_count \
                FROM platform_revenues \
                WHERE occurred_at >= :fromDt \
                AND occurred_at < :toDt \
                GROUP BY label \
                ORDER BY label ASC""".formatted(period.unit(), period.format());
    }
}
