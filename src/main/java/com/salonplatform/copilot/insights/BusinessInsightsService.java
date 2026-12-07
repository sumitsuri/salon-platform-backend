package com.salonplatform.copilot.insights;

import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.enums.BranchStatus;
import com.salonplatform.domain.repository.BranchRepository;
import com.salonplatform.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read-only answers about customers, bookings, memberships and packages, payments and discounts, offers, Google ratings,
 * leave and salary advances: the parts of the business the owner asks about that no other assistant tool covered.
 *
 * <p>All figures are counted and added up here, in SQL and code, never by the model. Customers are never identified by
 * full name or phone number: a list entry carries the first name and the last four digits of the phone, which is enough
 * for the owner to find the person in the Customers screen and not enough to identify them anywhere else.
 */
@Service
@RequiredArgsConstructor
public class BusinessInsightsService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int LIST = 10;

    private final NamedParameterJdbcTemplate jdbc;
    private final BranchRepository branchRepository;

    // ---------------------------------------------------------------- customers

    public Map<String, Object> customers(LocalDate start, LocalDate end, List<UUID> branchIds, int lapsedDays) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, String> names = branchNames(tenant);
        MapSqlParameterSource p = range(tenant, start, end);
        String bf = branchFilter(p, branchIds, "i.branch_id");
        p.addValue("lapsedBefore", ts(end.plusDays(1).minusDays(lapsedDays)));
        p.addValue("lostBefore", ts(end.plusDays(1).minusDays(365)));
        p.addValue("midBefore", ts(end.plusDays(1).minusDays(Math.max(lapsedDays * 2L, lapsedDays + 30L))));

        String firstVisit = "first_visit AS (SELECT customer_id, MIN(issued_at) first_at FROM invoices WHERE tenant_id = :tenant "
                + "AND deleted_at IS NULL GROUP BY customer_id)";
        String period = "SELECT i.branch_id, i.customer_id, COUNT(*) visits, SUM(i.grand_total) spend FROM invoices i WHERE i.tenant_id = :tenant "
                + "AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + bf + " GROUP BY i.branch_id, i.customer_id";

        List<Map<String, Object>> perBranch = new ArrayList<>();
        jdbc.query("WITH " + firstVisit + ", period AS (" + period + ") SELECT p.branch_id, COUNT(*) customers, "
                + "COUNT(*) FILTER (WHERE f.first_at >= :from) new_customers, COUNT(*) FILTER (WHERE p.visits >= 2) repeaters, "
                + "SUM(p.visits) visits, SUM(p.spend) spend, COALESCE(SUM(p.spend) FILTER (WHERE f.first_at >= :from), 0) new_spend "
                + "FROM period p JOIN first_visit f USING (customer_id) GROUP BY p.branch_id", p,
                rs -> { perBranch.add(customerRow(names.getOrDefault(rs.getObject("branch_id", UUID.class), "?"), rs)); });
        perBranch.sort((a, b) -> String.valueOf(a.get("branch")).compareTo(String.valueOf(b.get("branch"))));
        List<Map<String, Object>> brand = new ArrayList<>();
        jdbc.query("WITH " + firstVisit + ", period AS (" + period + "), per_customer AS (SELECT customer_id, SUM(visits) visits, SUM(spend) spend "
                + "FROM period GROUP BY customer_id) SELECT COUNT(*) customers, COUNT(*) FILTER (WHERE f.first_at >= :from) new_customers, "
                + "COUNT(*) FILTER (WHERE c.visits >= 2) repeaters, COALESCE(SUM(c.visits), 0) visits, COALESCE(SUM(c.spend), 0) spend, "
                + "COALESCE(SUM(c.spend) FILTER (WHERE f.first_at >= :from), 0) new_spend FROM per_customer c JOIN first_visit f USING (customer_id)", p,
                rs -> { brand.add(customerRow("All branches", rs)); });

        // lapsed: customers who came at least twice and have not been back for a while
        Map<String, double[]> buckets = new LinkedHashMap<>();
        buckets.put("recentlyLapsed (" + lapsedDays + "-" + Math.max(lapsedDays * 2, lapsedDays + 30) + " days)", new double[2]);
        buckets.put("lapsed (until a year)", new double[2]);
        buckets.put("lost (over a year)", new double[2]);
        List<Map<String, Object>> top = new ArrayList<>();
        jdbc.query("SELECT i.customer_id, MAX(i.issued_at) last_at, COUNT(*) visits, SUM(i.grand_total) spend FROM invoices i WHERE i.tenant_id = :tenant "
                + "AND i.deleted_at IS NULL AND i.issued_at < :to" + bf + " GROUP BY i.customer_id HAVING MAX(i.issued_at) < :lapsedBefore "
                + "AND COUNT(*) >= 2 ORDER BY SUM(i.grand_total) DESC", p, rs -> {
            Timestamp last = rs.getTimestamp("last_at");
            double spend = rs.getDouble("spend");
            String key = last.before(ts2(p, "lostBefore")) ? "lost (over a year)"
                    : last.before(ts2(p, "midBefore")) ? "lapsed (until a year)" : buckets.keySet().iterator().next();
            double[] b = buckets.get(key);
            b[0]++; b[1] += spend;
            if (top.size() < LIST && !"lost (over a year)".equals(key)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("customer", customerRef(tenant, rs.getObject("customer_id", UUID.class)));
                row.put("lastVisit", last.toInstant().atZone(IST).toLocalDate().toString());
                row.put("visits", rs.getInt("visits"));
                row.put("lifetimeSpend", Math.round(spend));
                top.add(row);
            }
        });
        List<Map<String, Object>> lapsed = new ArrayList<>();
        buckets.forEach((k, v) -> lapsed.add(Map.of("group", k, "customers", (long) v[0], "lifetimeSpend", Math.round(v[1]))));

        List<Map<String, Object>> spenders = new ArrayList<>();
        jdbc.query("SELECT i.customer_id, COUNT(*) visits, SUM(i.grand_total) spend FROM invoices i WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL "
                + "AND i.issued_at >= :from AND i.issued_at < :to" + bf + " GROUP BY i.customer_id ORDER BY SUM(i.grand_total) DESC LIMIT " + LIST, p, rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("customer", customerRef(tenant, rs.getObject("customer_id", UUID.class)));
            row.put("visits", rs.getInt("visits"));
            row.put("spendInPeriod", Math.round(rs.getDouble("spend")));
            spenders.add(row);
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("brand", brand.isEmpty() ? Map.of() : brand.get(0));
        out.put("byBranch", perBranch);
        out.put("lapsedCustomers", Map.of("definition", "came at least twice and not in the last " + lapsedDays + " days up to " + end,
                "groups", lapsed, "biggestRecentlyLapsed", top));
        out.put("topSpendersInPeriod", spenders);
        out.put("howToRead", "A customer is a customer record that was invoiced; the same person at two branches is two records. New = first ever "
                + "invoice falls in the period; returning = invoiced before the period. repeatRatePercent = share of the period's customers who "
                + "visited at least twice within the period. Customers are shown as first name and the last four digits of the phone only. "
                + "Birthdays are not stored, so they cannot be reported.");
        return out;
    }

    private static Map<String, Object> customerRow(String branch, ResultSet rs) throws SQLException {
        long customers = rs.getLong("customers");
        long fresh = rs.getLong("new_customers");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("branch", branch);
        m.put("customers", customers);
        m.put("newCustomers", fresh);
        m.put("returningCustomers", customers - fresh);
        m.put("returningSharePercent", pct(customers - fresh, customers));
        m.put("repeatRatePercent", pct(rs.getLong("repeaters"), customers));
        m.put("visits", rs.getLong("visits"));
        m.put("sales", Math.round(rs.getDouble("spend")));
        m.put("salesFromNewCustomers", Math.round(rs.getDouble("new_spend")));
        return m;
    }

    // ---------------------------------------------------------------- bookings

    public Map<String, Object> bookings(LocalDate start, LocalDate end, List<UUID> branchIds) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, String> names = branchNames(tenant);
        MapSqlParameterSource p = range(tenant, start, end);
        String bf = branchFilter(p, branchIds, "branch_id");
        List<Map<String, Object>> rows = new ArrayList<>();
        long[] t = new long[6];
        jdbc.query("SELECT branch_id, COUNT(*) total, COUNT(*) FILTER (WHERE status = 'COMPLETED') completed, COUNT(*) FILTER (WHERE status = 'CANCELLED') cancelled, "
                + "COUNT(*) FILTER (WHERE source = 'ONLINE') online, COUNT(*) FILTER (WHERE source = 'WALK_IN') walk_in, "
                + "COUNT(*) FILTER (WHERE source = 'ONLINE' AND status = 'CANCELLED') online_cancelled FROM bookings WHERE tenant_id = :tenant "
                + "AND deleted_at IS NULL AND COALESCE(scheduled_start_at, created_at) >= :from AND COALESCE(scheduled_start_at, created_at) < :to" + bf
                + " GROUP BY branch_id", p, rs -> {
            long total = rs.getLong("total"), cancelled = rs.getLong("cancelled"), online = rs.getLong("online"), walk = rs.getLong("walk_in");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("branch", names.getOrDefault(rs.getObject("branch_id", UUID.class), "?"));
            m.put("bookings", total);
            m.put("completed", rs.getLong("completed"));
            m.put("cancelled", cancelled);
            m.put("cancelledPercent", pct(cancelled, total));
            m.put("online", online);
            m.put("walkIn", walk);
            m.put("onlineSharePercent", pct(online, total));
            m.put("onlineCancelledPercent", pct(rs.getLong("online_cancelled"), online));
            rows.add(m);
            t[0] += total; t[1] += rs.getLong("completed"); t[2] += cancelled; t[3] += online; t[4] += walk; t[5] += rs.getLong("online_cancelled");
        });
        rows.sort((a, b) -> String.valueOf(a.get("branch")).compareTo(String.valueOf(b.get("branch"))));
        Map<String, Object> brand = new LinkedHashMap<>();
        brand.put("bookings", t[0]); brand.put("completed", t[1]); brand.put("cancelled", t[2]); brand.put("cancelledPercent", pct(t[2], t[0]));
        brand.put("online", t[3]); brand.put("walkIn", t[4]); brand.put("onlineSharePercent", pct(t[3], t[0]));
        brand.put("onlineCancelledPercent", pct(t[5], t[3]));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("brand", brand);
        out.put("byBranch", rows);
        out.put("howToRead", "Bookings are counted by their scheduled start (or creation) date. cancelled = bookings that were cancelled. There is no "
                + "separate no-show status in AntraHQ, so no-shows cannot be reported apart from cancellations; say so when asked. online = booked "
                + "through the online booking page, walkIn = created at the branch.");
        return out;
    }

    // ---------------------------------------------------------------- memberships and packages

    public Map<String, Object> memberships(LocalDate start, LocalDate end, List<UUID> branchIds, int expiringDays) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenant).addValue("from", java.sql.Date.valueOf(start))
                .addValue("to", java.sql.Date.valueOf(end)).addValue("until", java.sql.Date.valueOf(end.plusDays(expiringDays)));
        String bf = branchFilter(p, branchIds, "m.branch_id");
        String bfp = bf.replace("m.branch_id", "s.branch_id");

        Map<String, Object> mem = new LinkedHashMap<>();
        List<Map<String, Object>> byPlan = new ArrayList<>();
        long[] sold = {0};
        double[] revenue = {0};
        jdbc.query("SELECT COALESCE(pl.name, 'Unknown plan') plan, COUNT(*) n, COALESCE(SUM(m.amount_paid), 0) amount FROM membership_subscriptions m "
                + "LEFT JOIN membership_plans pl ON pl.id = m.plan_id WHERE m.tenant_id = :tenant AND m.starts_on BETWEEN :from AND :to" + bf
                + " GROUP BY 1 ORDER BY 3 DESC", p, rs -> {
            sold[0] += rs.getLong("n"); revenue[0] += rs.getDouble("amount");
            if (byPlan.size() < 5) byPlan.add(Map.of("plan", rs.getString("plan"), "sold", rs.getLong("n"), "revenue", Math.round(rs.getDouble("amount"))));
        });
        mem.put("soldInPeriod", sold[0]);
        mem.put("revenueInPeriod", Math.round(revenue[0]));
        mem.put("byPlan", byPlan);
        long[] active = {0};
        long[] expiring = {0};
        jdbc.query("SELECT COUNT(*) FILTER (WHERE m.status = 'ACTIVE' AND m.ends_on >= :to) active, COUNT(*) FILTER (WHERE m.status = 'ACTIVE' AND m.ends_on >= :to "
                + "AND m.ends_on <= :until) expiring FROM membership_subscriptions m WHERE m.tenant_id = :tenant" + bf, p, rs -> {
            active[0] = rs.getLong("active"); expiring[0] = rs.getLong("expiring");
        });
        mem.put("activeAtEndOfPeriod", active[0]);
        mem.put("expiringWithin" + expiringDays + "DaysOfEnd", expiring[0]);
        List<Map<String, Object>> expList = new ArrayList<>();
        jdbc.query("SELECT m.customer_id, COALESCE(pl.name, 'Unknown plan') plan, m.ends_on FROM membership_subscriptions m LEFT JOIN membership_plans pl ON pl.id = m.plan_id "
                + "WHERE m.tenant_id = :tenant AND m.status = 'ACTIVE' AND m.ends_on BETWEEN :to AND :until" + bf + " ORDER BY m.ends_on LIMIT " + LIST, p, rs -> {
            expList.add(Map.of("customer", customerRef(tenant, rs.getObject("customer_id", UUID.class)), "plan", rs.getString("plan"),
                    "expiresOn", rs.getDate("ends_on").toString()));
        });
        mem.put("nextToExpire", expList);

        Map<String, Object> pkg = new LinkedHashMap<>();
        List<Map<String, Object>> pkgByPlan = new ArrayList<>();
        long[] pSold = {0};
        double[] pRev = {0};
        jdbc.query("SELECT COALESCE(s.plan_name, 'Unknown plan') plan, COUNT(*) n, COALESCE(SUM(s.amount_paid), 0) amount FROM customer_package_subscriptions s "
                + "WHERE s.tenant_id = :tenant AND s.purchased_on BETWEEN :from AND :to" + bfp + " GROUP BY 1 ORDER BY 3 DESC", p, rs -> {
            pSold[0] += rs.getLong("n"); pRev[0] += rs.getDouble("amount");
            if (pkgByPlan.size() < 5) pkgByPlan.add(Map.of("plan", rs.getString("plan"), "sold", rs.getLong("n"), "revenue", Math.round(rs.getDouble("amount"))));
        });
        pkg.put("soldInPeriod", pSold[0]);
        pkg.put("revenueInPeriod", Math.round(pRev[0]));
        pkg.put("byPlan", pkgByPlan);
        jdbc.query("SELECT COUNT(*) FILTER (WHERE s.status = 'ACTIVE') active, COALESCE(SUM(s.credit_remaining) FILTER (WHERE s.status = 'ACTIVE'), 0) credit, "
                + "COUNT(*) FILTER (WHERE s.status = 'ACTIVE' AND s.expires_on BETWEEN :to AND :until) expiring, "
                + "COALESCE(SUM(s.credit_remaining) FILTER (WHERE s.status = 'ACTIVE' AND s.expires_on BETWEEN :to AND :until), 0) expiring_credit "
                + "FROM customer_package_subscriptions s WHERE s.tenant_id = :tenant" + bfp, p, rs -> {
            pkg.put("activeNow", rs.getLong("active"));
            pkg.put("unusedCreditOnActivePackages", Math.round(rs.getDouble("credit")));
            pkg.put("expiringWithin" + expiringDays + "DaysOfEnd", rs.getLong("expiring"));
            pkg.put("unusedCreditExpiringSoon", Math.round(rs.getDouble("expiring_credit")));
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("memberships", mem);
        out.put("packages", pkg);
        out.put("howToRead", "Memberships sold are counted by start date, packages by purchase date; revenue is the amount paid. Active and expiring "
                + "counts are as at the end of the period. unusedCredit is the value customers have paid for and not yet used, which is the "
                + "business's service obligation. Customers are shown as first name and the last four digits of the phone only.");
        return out;
    }

    // ---------------------------------------------------------------- payments and discounts

    public Map<String, Object> paymentsAndDiscounts(LocalDate start, LocalDate end, List<UUID> branchIds) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, String> names = branchNames(tenant);
        MapSqlParameterSource p = range(tenant, start, end);
        String bfPay = branchFilter(p, branchIds, "p.branch_id");
        Map<String, Map<String, Double>> modes = new HashMap<>();
        jdbc.query("SELECT p.branch_id, COALESCE(s.mode, p.mode) mode, SUM(COALESCE(s.amount, p.amount)) amount FROM payments p "
                + "LEFT JOIN payment_splits s ON s.payment_id = p.id AND p.mode = 'SPLIT' WHERE p.tenant_id = :tenant AND p.paid_at >= :from "
                + "AND p.paid_at < :to" + bfPay + " GROUP BY 1, 2", p, rs -> {
            String branch = names.getOrDefault(rs.getObject("branch_id", UUID.class), "?");
            modes.computeIfAbsent(branch, k -> new HashMap<>()).merge(rs.getString("mode"), rs.getDouble("amount"), Double::sum);
        });
        List<Map<String, Object>> pay = new ArrayList<>();
        Map<String, Double> brandModes = new HashMap<>();
        modes.keySet().stream().sorted().forEach(b -> {
            Map<String, Double> m = modes.get(b);
            double total = m.values().stream().mapToDouble(Double::doubleValue).sum();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("branch", b);
            row.put("total", Math.round(total));
            for (String k : List.of("CASH", "UPI", "CARD", "SPLIT")) {
                if (m.containsKey(k)) {
                    row.put(k.toLowerCase(), Math.round(m.get(k)));
                    row.put(k.toLowerCase() + "Percent", pct(m.get(k), total));
                }
                brandModes.merge(k, m.getOrDefault(k, 0.0), Double::sum);
            }
            pay.add(row);
        });
        double brandTotal = brandModes.values().stream().mapToDouble(Double::doubleValue).sum();
        Map<String, Object> brandPay = new LinkedHashMap<>();
        brandPay.put("total", Math.round(brandTotal));
        brandModes.forEach((k, v) -> { if (v > 0) { brandPay.put(k.toLowerCase(), Math.round(v)); brandPay.put(k.toLowerCase() + "Percent", pct(v, brandTotal)); } });

        MapSqlParameterSource q = range(tenant, start, end);
        String bfInv = branchFilter(q, branchIds, "i.branch_id");
        List<Map<String, Object>> disc = new ArrayList<>();
        double[] all = new double[5];
        jdbc.query("SELECT i.branch_id, COUNT(*) invoices, SUM(i.subtotal) subtotal, SUM(i.discount_amount) discount, "
                + "SUM(COALESCE(i.promo_discount_amount, 0)) promo, SUM(COALESCE(i.membership_discount_amount, 0)) membership FROM invoices i "
                + "WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + bfInv + " GROUP BY i.branch_id", q, rs -> {
            double sub = rs.getDouble("subtotal"), d = rs.getDouble("discount"), pr = rs.getDouble("promo"), me = rs.getDouble("membership");
            disc.add(discountRow(names.getOrDefault(rs.getObject("branch_id", UUID.class), "?"), rs.getLong("invoices"), sub, d, pr, me));
            all[0] += rs.getLong("invoices"); all[1] += sub; all[2] += d; all[3] += pr; all[4] += me;
        });
        disc.sort((a, b) -> String.valueOf(a.get("branch")).compareTo(String.valueOf(b.get("branch"))));
        pay.sort((a, b) -> String.valueOf(a.get("branch")).compareTo(String.valueOf(b.get("branch"))));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("payments", Map.of("brand", brandPay, "byBranch", pay));
        out.put("discounts", Map.of("brand", discountRow("All branches", (long) all[0], all[1], all[2], all[3], all[4]), "byBranch", disc));
        out.put("howToRead", "Payments are money received in the period by mode; a split payment is shown under the modes it was split into. Discounts are on "
                + "invoices issued in the period: promoDiscount = offers and coupons, membershipDiscount = membership benefit, otherDiscount = "
                + "discounts given by hand at billing. discountPercentOfListValue = discount / value of services before discount.");
        return out;
    }

    private static Map<String, Object> discountRow(String branch, long invoices, double subtotal, double discount, double promo, double membership) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("branch", branch);
        m.put("invoices", invoices);
        m.put("valueBeforeDiscount", Math.round(subtotal));
        m.put("totalDiscount", Math.round(discount));
        m.put("discountPercentOfListValue", pct(discount, subtotal));
        m.put("promoDiscount", Math.round(promo));
        m.put("membershipDiscount", Math.round(membership));
        m.put("otherDiscount", Math.round(Math.max(0, discount - promo - membership)));
        return m;
    }

    // ---------------------------------------------------------------- offers and coupons

    public Map<String, Object> offers(LocalDate start, LocalDate end, List<UUID> branchIds) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        MapSqlParameterSource p = range(tenant, start, end);
        String bf = branchFilter(p, branchIds, "i.branch_id");
        List<Map<String, Object>> rows = new ArrayList<>();
        jdbc.query("SELECT 'Offer' kind, o.name label, COUNT(*) invoices, SUM(i.grand_total) revenue, SUM(COALESCE(i.promo_discount_amount, 0)) discount FROM invoices i "
                + "JOIN offers o ON o.id = i.offer_id WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + bf
                + " GROUP BY o.name UNION ALL SELECT 'Coupon', COALESCE(c.name, c.code), COUNT(*), SUM(i.grand_total), SUM(COALESCE(i.promo_discount_amount, 0)) FROM invoices i "
                + "JOIN coupons c ON c.id = i.coupon_id WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + bf
                + " GROUP BY COALESCE(c.name, c.code) ORDER BY 4 DESC", p, rs -> {
            if (rows.size() >= 15) return;
            double revenue = rs.getDouble("revenue"), discount = rs.getDouble("discount");
            long n = rs.getLong("invoices");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", rs.getString("kind"));
            m.put("name", rs.getString("label"));
            m.put("invoices", n);
            m.put("revenue", Math.round(revenue));
            m.put("discountGiven", Math.round(discount));
            m.put("averageBill", n == 0 ? 0 : Math.round(revenue / n));
            m.put("discountPercentOfRevenue", pct(discount, revenue));
            rows.add(m);
        });
        Map<String, Object> summary = new LinkedHashMap<>();
        jdbc.query("SELECT COUNT(*) invoices, COUNT(*) FILTER (WHERE i.offer_id IS NOT NULL OR i.coupon_id IS NOT NULL) promo_invoices, "
                + "AVG(i.grand_total) FILTER (WHERE i.offer_id IS NOT NULL OR i.coupon_id IS NOT NULL) promo_avg, "
                + "AVG(i.grand_total) FILTER (WHERE i.offer_id IS NULL AND i.coupon_id IS NULL) plain_avg FROM invoices i WHERE i.tenant_id = :tenant "
                + "AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + bf, p, rs -> {
            summary.put("invoices", rs.getLong("invoices"));
            summary.put("invoicesUsingAnOfferOrCoupon", rs.getLong("promo_invoices"));
            summary.put("shareUsingAnOfferOrCouponPercent", pct(rs.getLong("promo_invoices"), rs.getLong("invoices")));
            summary.put("averageBillWithOfferOrCoupon", Math.round(rs.getDouble("promo_avg")));
            summary.put("averageBillWithout", Math.round(rs.getDouble("plain_avg")));
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("summary", summary);
        out.put("byOfferOrCoupon", rows);
        out.put("howToRead", "Revenue is the invoice total of bills that used the offer or coupon; discountGiven is the offer discount on those bills. A "
                + "higher average bill with an offer than without is a sign it lifts spend, but customers who choose offers may differ, so call it an "
                + "association. Marketing messages are not linked to bills, so campaign revenue cannot be measured.");
        return out;
    }

    // ---------------------------------------------------------------- Google ratings

    public Map<String, Object> reputation() {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Branch b : branchRepository.findByTenantIdAndStatus(tenant, BranchStatus.ACTIVE)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("branch", b.getName());
            m.put("googleRating", b.getGoogleRating());
            m.put("googleReviews", b.getGoogleReviewCount());
            m.put("lowRatingReviews", b.getGoogleLowRatingReviewCount());
            m.put("reviewsChecked", b.getGoogleReviewsSampleSize());
            m.put("estimatedSearchRank", b.getEstimatedSearchRank());
            m.put("photos", b.getGbpPhotoCount());
            m.put("profileHasPhone", b.getGbpHasPhone());
            m.put("profileHasWebsite", b.getGbpHasWebsite());
            m.put("profileHasHours", b.getGbpHasHours());
            m.put("profileHasBookButton", b.getGbpHasBookButton());
            m.put("lastUpdated", b.getDigitalPresenceUpdatedAt() == null ? null : b.getDigitalPresenceUpdatedAt().atZone(IST).toLocalDate().toString());
            rows.add(m);
        }
        rows.sort((a, b) -> String.valueOf(a.get("branch")).compareTo(String.valueOf(b.get("branch"))));
        return Map.of("branches", rows, "howToRead", "From the branch's Google Business Profile as last synced (lastUpdated). A branch with no rating "
                + "has not been linked or synced. lowRatingReviews is out of reviewsChecked, the sample that was read.");
    }

    // ---------------------------------------------------------------- leave and salary advances

    public Map<String, Object> leaveAndAdvances(LocalDate start, LocalDate end, List<UUID> branchIds) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, String> names = branchNames(tenant);
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenant).addValue("from", java.sql.Date.valueOf(start))
                .addValue("to", java.sql.Date.valueOf(end));
        String bf = branchFilter(p, branchIds, "l.branch_id");

        List<Map<String, Object>> pending = new ArrayList<>();
        jdbc.query("SELECT s.name, l.branch_id, l.start_date, l.end_date, l.leave_type, l.created_at FROM leave_records l JOIN staff s ON s.id = l.staff_id "
                + "WHERE l.tenant_id = :tenant AND l.status = 'PENDING'" + bf + " ORDER BY l.start_date LIMIT 15", p, rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString("name"));
            m.put("branch", names.getOrDefault(rs.getObject("branch_id", UUID.class), "?"));
            m.put("from", rs.getDate("start_date").toString());
            m.put("to", rs.getDate("end_date").toString());
            m.put("type", rs.getString("leave_type"));
            pending.add(m);
        });
        Map<String, double[]> taken = new HashMap<>();
        jdbc.query("SELECT s.name, l.start_date, l.end_date, l.leave_type FROM leave_records l JOIN staff s ON s.id = l.staff_id WHERE l.tenant_id = :tenant "
                + "AND l.status = 'APPROVED' AND l.start_date <= :to AND l.end_date >= :from" + bf, p, rs -> {
            LocalDate a = rs.getDate("start_date").toLocalDate(), z = rs.getDate("end_date").toLocalDate();
            if (a.isBefore(start)) a = start;
            if (z.isAfter(end)) z = end;
            double days = (ChronoUnit.DAYS.between(a, z) + 1) * ("HALF_DAY".equals(rs.getString("leave_type")) ? 0.5 : 1.0);
            taken.computeIfAbsent(rs.getString("name"), k -> new double[1])[0] += days;
        });
        List<Map<String, Object>> takenRows = new ArrayList<>();
        taken.entrySet().stream().sorted((x, y) -> Double.compare(y.getValue()[0], x.getValue()[0])).limit(LIST)
                .forEach(e -> takenRows.add(Map.of("name", e.getKey(), "approvedLeaveDays", e.getValue()[0])));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        Map<String, Object> leave = new LinkedHashMap<>();
        leave.put("pendingRequests", pending);
        leave.put("mostApprovedLeaveInPeriod", takenRows);
        out.put("leave", leave);

        if (!SecurityUtils.isBrandAdmin()) {
            out.put("salaryAdvances", "Not shown: salary advances are visible to the brand owner only.");
        } else {
            MapSqlParameterSource a = new MapSqlParameterSource().addValue("tenant", tenant);
            String bfa = branchFilter(a, branchIds, "a.branch_id");
            Map<String, Object> adv = new LinkedHashMap<>();
            jdbc.query("SELECT COUNT(*) FILTER (WHERE a.status = 'PENDING') pending_n, COALESCE(SUM(a.requested_amount) FILTER (WHERE a.status = 'PENDING'), 0) pending_amount "
                    + "FROM salary_advances a WHERE a.tenant_id = :tenant" + bfa, a, rs -> {
                adv.put("pendingRequests", rs.getLong("pending_n"));
                adv.put("pendingRequestedAmount", Math.round(rs.getDouble("pending_amount")));
            });
            List<Map<String, Object>> owed = new ArrayList<>();
            double[] total = {0};
            jdbc.query("SELECT s.name, SUM(i.amount) owed FROM salary_advance_installments i JOIN salary_advances a ON a.id = i.advance_id JOIN staff s ON s.id = i.staff_id "
                    + "WHERE i.tenant_id = :tenant AND i.status = 'SCHEDULED' AND a.status IN ('APPROVED')" + bfa + " GROUP BY s.name ORDER BY 2 DESC", a, rs -> {
                total[0] += rs.getDouble("owed");
                if (owed.size() < LIST) owed.add(Map.of("name", rs.getString("name"), "stillToRecover", Math.round(rs.getDouble("owed"))));
            });
            adv.put("totalStillToRecoverFromSalaries", Math.round(total[0]));
            adv.put("largestBalances", owed);
            out.put("salaryAdvances", adv);
        }
        out.put("howToRead", "Pending leave and advance requests are waiting for a decision. Approved leave counts half days as half. stillToRecover is "
                + "the scheduled salary deductions not yet made on approved advances.");
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private Map<UUID, String> branchNames(UUID tenant) {
        Map<UUID, String> out = new HashMap<>();
        branchRepository.findByTenantId(tenant).forEach(b -> out.put(b.getId(), b.getName()));
        return out;
    }

    private String customerRef(UUID tenant, UUID customerId) {
        List<String> r = jdbc.query("SELECT name, phone FROM customers WHERE id = :id AND tenant_id = :tenant",
                new MapSqlParameterSource().addValue("id", customerId).addValue("tenant", tenant),
                (rs, i) -> ref(rs.getString("name"), rs.getString("phone")));
        return r.isEmpty() ? "Unknown customer" : r.get(0);
    }

    static String ref(String name, String phone) {
        String first = name == null || name.isBlank() ? "Customer" : name.trim().split("\\s+")[0];
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        return digits.length() >= 4 ? first + " (…" + digits.substring(digits.length() - 4) + ")" : first;
    }

    private static MapSqlParameterSource range(UUID tenant, LocalDate start, LocalDate end) {
        return new MapSqlParameterSource().addValue("tenant", tenant).addValue("from", ts(start.atStartOfDay(IST).toInstant()))
                .addValue("to", ts(end.plusDays(1).atStartOfDay(IST).toInstant()));
    }

    private static String branchFilter(MapSqlParameterSource p, List<UUID> branchIds, String column) {
        if (branchIds == null || branchIds.isEmpty()) return "";
        p.addValue("branches", branchIds);
        return " AND " + column + " IN (:branches)";
    }

    private static Timestamp ts(java.time.Instant i) {
        return Timestamp.from(i);
    }

    private static Timestamp ts(LocalDate d) {
        return Timestamp.from(d.atStartOfDay(IST).toInstant());
    }

    private static Timestamp ts2(MapSqlParameterSource p, String name) {
        return (Timestamp) p.getValue(name);
    }

    private static double pct(double part, double whole) {
        return whole <= 0 ? 0 : Math.round(part * 1000.0 / whole) / 10.0;
    }
}
