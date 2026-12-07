package com.salonplatform.copilot.insights;

import com.salonplatform.copilot.insights.PriceMath.Change;
import com.salonplatform.copilot.insights.PriceMath.Line;
import com.salonplatform.copilot.insights.PriceMath.Plan;
import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.enums.BranchStatus;
import com.salonplatform.domain.repository.BranchRepository;
import com.salonplatform.domain.repository.StaffRepository;
import com.salonplatform.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The service menu and what sells from it: prices and categories per branch, package contents, how many of each service
 * every staff member performs, the number of each service a person must perform to reach their monthly target, and a
 * price review that works out which services at which branch could rise by how much to close the gap to the sales target.
 *
 * <p>Everything is counted and added up here, never by the model. "Value" is the services' price at billing time
 * (unit price x quantity); sales that were redeemed from a prepaid package are counted as services done but are left out of
 * the price review, because a price change does not touch them until the package is sold again.
 */
@Service
@RequiredArgsConstructor
public class ServiceInsightsService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MENU_ROWS = 40;
    private static final int TOP_SERVICES_PER_PERSON = 5;
    private static final int PRICE_ROWS = 12;

    private final NamedParameterJdbcTemplate jdbc;
    private final BranchRepository branchRepository;
    private final StaffRepository staffRepository;

    // ---------------------------------------------------------------- catalogue

    public Map<String, Object> catalogue(LocalDate start, LocalDate end, List<UUID> branchIds, String category, String serviceQuery) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, String> names = branchNames(tenant);

        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenant);
        String filter = serviceFilters(p, category, serviceQuery);
        String bf = branchFilter(p, branchIds, "bs.branch_id");

        Map<UUID, Map<String, Object>> services = new LinkedHashMap<>();
        jdbc.query("SELECT s.id, s.name, s.active, s.duration_minutes, s.gst_rate, s.list_price, s.variable_pricing, c.name AS cat, "
                + "pc.name AS parent, bs.branch_id, bs.price, bs.active AS bs_active, bs.updated_at FROM services s "
                + "JOIN service_categories c ON c.id = s.category_id LEFT JOIN service_categories pc ON pc.id = c.parent_category_id "
                + "LEFT JOIN branch_services bs ON bs.service_id = s.id AND bs.tenant_id = s.tenant_id WHERE s.tenant_id = :tenant" + filter + bf
                + " ORDER BY c.sort_order NULLS LAST, c.name, s.name", p, rs -> {
            UUID id = rs.getObject("id", UUID.class);
            Map<String, Object> row = services.computeIfAbsent(id, k -> {
                try {
                    Map<String, Object> r = new LinkedHashMap<>();
                    String parent = rs.getString("parent");
                    r.put("service", rs.getString("name"));
                    r.put("category", parent == null ? rs.getString("cat") : parent + " > " + rs.getString("cat"));
                    r.put("durationMinutes", rs.getObject("duration_minutes"));
                    r.put("gstPercent", rs.getDouble("gst_rate"));
                    r.put("active", rs.getBoolean("active"));
                    if (rs.getBoolean("variable_pricing")) r.put("variablePricing", true);
                    r.put("defaultListPrice", rs.getObject("list_price") == null ? null : Math.round(rs.getDouble("list_price")));
                    r.put("priceByBranch", new LinkedHashMap<String, Object>());
                    r.put("_prices", new ArrayList<Double>());
                    r.put("_revised", new ArrayList<LocalDate>());
                    return r;
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            UUID b = rs.getObject("branch_id", UUID.class);
            if (b != null && rs.getBoolean("bs_active")) {
                double price = rs.getDouble("price");
                @SuppressWarnings("unchecked") Map<String, Object> by = (Map<String, Object>) row.get("priceByBranch");
                by.put(names.getOrDefault(b, "?"), Math.round(price));
                @SuppressWarnings("unchecked") List<Double> prices = (List<Double>) row.get("_prices");
                prices.add(price);
                Timestamp u = rs.getTimestamp("updated_at");
                if (u != null) {
                    @SuppressWarnings("unchecked") List<LocalDate> rev = (List<LocalDate>) row.get("_revised");
                    rev.add(u.toInstant().atZone(IST).toLocalDate());
                }
            }
        });

        // what sold in the window (same branches)
        Map<UUID, double[]> sold = new HashMap<>();   // service -> {units, value}
        MapSqlParameterSource sp = range(tenant, start, end);
        String ibf = branchFilter(sp, branchIds, "i.branch_id");
        jdbc.query("SELECT li.service_id, SUM(COALESCE(li.quantity, 1)) units, SUM(li.unit_price * COALESCE(li.quantity, 1)) value "
                + "FROM invoices i JOIN booking_line_items li ON li.booking_id = i.booking_id WHERE i.tenant_id = :tenant "
                + "AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to" + ibf + " GROUP BY li.service_id", sp,
                rs -> { sold.put(rs.getObject("service_id", UUID.class), new double[]{rs.getDouble("units"), rs.getDouble("value")}); });

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, double[]> categories = new LinkedHashMap<>();   // category -> {services, units, value}
        double totalValue = 0;
        for (Map.Entry<UUID, Map<String, Object>> e : services.entrySet()) {
            Map<String, Object> r = e.getValue();
            @SuppressWarnings("unchecked") List<Double> prices = (List<Double>) r.remove("_prices");
            @SuppressWarnings("unchecked") List<LocalDate> revised = (List<LocalDate>) r.remove("_revised");
            if (!prices.isEmpty()) {
                r.put("priceRange", Math.round(prices.stream().mapToDouble(d -> d).min().orElse(0)) + " to "
                        + Math.round(prices.stream().mapToDouble(d -> d).max().orElse(0)));
            }
            if (!revised.isEmpty()) {
                r.put("priceLastRevised", revised.stream().max(LocalDate::compareTo).orElse(null).toString());
            }
            double[] s = sold.getOrDefault(e.getKey(), new double[2]);
            r.put("unitsSold", Math.round(s[0]));
            r.put("salesValue", Math.round(s[1]));
            if (s[0] > 0) r.put("averagePricePerUnit", Math.round(s[1] / s[0]));
            double[] c = categories.computeIfAbsent(String.valueOf(r.get("category")), k -> new double[3]);
            c[0] += 1;
            c[1] += s[0];
            c[2] += s[1];
            totalValue += s[1];
            rows.add(r);
        }
        boolean narrowed = (serviceQuery != null && !serviceQuery.isBlank()) || (category != null && !category.isBlank());
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> (Long) r.get("salesValue")).reversed());
        int total = rows.size();
        List<Map<String, Object>> shown = narrowed ? rows : rows.subList(0, Math.min(MENU_ROWS, rows.size()));

        final double allValue = totalValue;
        List<Map<String, Object>> cats = new ArrayList<>();
        categories.forEach((name, v) -> {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("category", name);
            c.put("services", (long) v[0]);
            c.put("unitsSold", Math.round(v[1]));
            c.put("salesValue", Math.round(v[2]));
            c.put("shareOfServiceSalesPercent", pct(v[2], allValue));
            cats.add(c);
        });
        cats.sort(Comparator.comparingLong((Map<String, Object> c) -> (Long) c.get("salesValue")).reversed());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("salesWindow", start + " to " + end);
        out.put("servicesOnMenu", total);
        out.put("servicesShown", shown.size());
        out.put("categories", cats);
        out.put("services", shown);
        out.put("packages", packages(tenant, branchIds, serviceQuery));
        out.put("howToRead", "priceByBranch is the price today at each branch where the service is active; priceLastRevised is the most recent "
                + "date a branch price was saved. unitsSold and salesValue (price x quantity at billing) are for the sales window and the chosen "
                + "branches; services are ranked by salesValue" + (narrowed ? "." : " and only the top " + MENU_ROWS + " are shown; name a "
                + "category or service to see others.") + " Packages list what each contains; saving is the package price against buying the "
                + "services separately.");
        return out;
    }

    private List<Map<String, Object>> packages(UUID tenant, List<UUID> branchIds, String serviceQuery) {
        Map<UUID, Map<String, Object>> plans = new LinkedHashMap<>();
        Map<UUID, List<String>> contents = new HashMap<>();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenant);
        jdbc.query("SELECT pl.id, pl.name, pl.plan_type, pl.status, pl.package_price, pl.list_price_total, pl.validity_days, pl.redemption_mode, "
                + "pl.credit_value, pl.branch_ids FROM service_package_plans pl WHERE pl.tenant_id = :tenant AND pl.status IN ('ACTIVE', 'PAUSED') "
                + "ORDER BY pl.predefined_rank NULLS LAST, pl.name", p, rs -> {
            String branchCsv = rs.getString("branch_ids");
            if (branchIds != null && !branchIds.isEmpty() && branchCsv != null && !branchCsv.isBlank()
                    && branchIds.stream().noneMatch(b -> branchCsv.contains(b.toString()))) {
                return;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            double price = rs.getDouble("package_price");
            double list = rs.getDouble("list_price_total");
            r.put("package", rs.getString("name"));
            r.put("type", rs.getString("plan_type"));
            r.put("status", rs.getString("status"));
            r.put("price", Math.round(price));
            if ("VALUE_CREDIT".equals(rs.getString("plan_type"))) {
                r.put("creditValue", rs.getObject("credit_value") == null ? null : Math.round(rs.getDouble("credit_value")));
            } else {
                r.put("pricedSeparately", Math.round(list));
                r.put("savingPercent", list > 0 ? pct(list - price, list) : 0);
            }
            r.put("validityDays", rs.getInt("validity_days"));
            r.put("visits", "MULTI_VISIT".equals(rs.getString("redemption_mode")) ? "over several visits" : "one visit");
            plans.put(rs.getObject("id", UUID.class), r);
        });
        if (plans.isEmpty()) return List.of();
        MapSqlParameterSource ip = new MapSqlParameterSource().addValue("plans", plans.keySet());
        jdbc.query("SELECT it.plan_id, it.quantity, s.name FROM service_package_plan_items it JOIN services s ON s.id = it.service_id "
                + "WHERE it.plan_id IN (:plans) ORDER BY it.sort_order", ip, rs -> {
            contents.computeIfAbsent(rs.getObject("plan_id", UUID.class), k -> new ArrayList<>())
                    .add(rs.getString("name") + " x" + rs.getInt("quantity"));
        });
        List<Map<String, Object>> out = new ArrayList<>();
        boolean filtered = serviceQuery != null && !serviceQuery.isBlank();
        plans.forEach((id, r) -> {
            List<String> c = contents.getOrDefault(id, List.of());
            if (filtered && c.stream().noneMatch(s -> s.toLowerCase().contains(serviceQuery.trim().toLowerCase()))
                    && !String.valueOf(r.get("package")).toLowerCase().contains(serviceQuery.trim().toLowerCase())) {
                return;
            }
            r.put("contains", c);
            out.add(r);
        });
        return out;
    }

    // ---------------------------------------------------------------- who does how many of which service

    public Map<String, Object> staffServiceCounts(LocalDate start, LocalDate end, List<UUID> branchIds, String staffQuery, String serviceQuery,
                                                  String category) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        Map<UUID, Branch> branches = new HashMap<>();
        branchRepository.findByTenantId(tenant).forEach(b -> branches.put(b.getId(), b));
        Map<UUID, Staff> staff = new HashMap<>();
        staffRepository.findByTenantId(tenant).forEach(s -> staff.put(s.getId(), s));

        MapSqlParameterSource p = range(tenant, start, end);
        String bf = branchFilter(p, branchIds, "i.branch_id");
        String filter = serviceFilters(p, category, serviceQuery);
        // per person per service: units, value
        Map<UUID, List<Object[]>> perPerson = new HashMap<>();
        jdbc.query("SELECT li.staff_id, s.name AS service, SUM(COALESCE(li.quantity, 1)) units, SUM(li.unit_price * COALESCE(li.quantity, 1)) value "
                + "FROM invoices i JOIN booking_line_items li ON li.booking_id = i.booking_id JOIN services s ON s.id = li.service_id "
                + "JOIN service_categories c ON c.id = s.category_id LEFT JOIN service_categories pc ON pc.id = c.parent_category_id "
                + "WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to AND li.staff_id IS NOT NULL"
                + filter + bf + " GROUP BY li.staff_id, s.name", p, rs -> {
            perPerson.computeIfAbsent(rs.getObject("staff_id", UUID.class), k -> new ArrayList<>())
                    .add(new Object[]{rs.getString("service"), rs.getDouble("units"), rs.getDouble("value")});
        });

        // the person's whole service value in the window, whatever the service filter, to scale their target
        Map<UUID, Double> wholeValue = new HashMap<>();
        MapSqlParameterSource wp = range(tenant, start, end);
        String wbf = branchFilter(wp, branchIds, "i.branch_id");
        jdbc.query("SELECT li.staff_id, SUM(li.unit_price * COALESCE(li.quantity, 1)) value FROM invoices i JOIN booking_line_items li "
                + "ON li.booking_id = i.booking_id WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to "
                + "AND li.staff_id IS NOT NULL" + wbf + " GROUP BY li.staff_id", wp,
                rs -> { wholeValue.put(rs.getObject("staff_id", UUID.class), rs.getDouble("value")); });

        double months = calendarMonths(start, end);
        boolean filtered = (serviceQuery != null && !serviceQuery.isBlank()) || (category != null && !category.isBlank());
        List<Map<String, Object>> people = new ArrayList<>();
        for (Map.Entry<UUID, List<Object[]>> e : perPerson.entrySet()) {
            Staff s = staff.get(e.getKey());
            if (s == null) continue;
            if (branchIds != null && !branchIds.isEmpty() && !branchIds.contains(s.getBranchId())) continue;
            if (staffQuery != null && !staffQuery.isBlank() && (s.getName() == null
                    || !s.getName().toLowerCase().contains(staffQuery.trim().toLowerCase()))) continue;
            List<Object[]> lines = e.getValue();
            lines.sort((a, b) -> Double.compare((double) b[2], (double) a[2]));
            double units = 0, value = 0;
            for (Object[] l : lines) { units += (double) l[1]; value += (double) l[2]; }
            double whole = wholeValue.getOrDefault(e.getKey(), value);
            double wholeMonthly = whole / months;
            double target = s.getMonthlySalesTarget() == null ? 0 : s.getMonthlySalesTarget().doubleValue();

            Map<String, Object> row = new LinkedHashMap<>();
            Branch b = branches.get(s.getBranchId());
            row.put("staff", s.getName());
            row.put("branch", b == null ? "?" : b.getName());
            row.put("serviceUnits", Math.round(units));
            row.put("serviceValue", Math.round(value));
            if (target > 0) row.put("monthlyTarget", Math.round(target));
            row.put("averageMonthlyServiceValue", Math.round(wholeMonthly));
            double scale = target > 0 && wholeMonthly > 0 ? target / wholeMonthly : 0;
            if (scale > 0) {
                row.put("targetAsPercentOfRecentLevel", Math.round(scale * 100.0));
            }
            List<Map<String, Object>> top = new ArrayList<>();
            int n = filtered ? lines.size() : Math.min(TOP_SERVICES_PER_PERSON, lines.size());
            for (int i = 0; i < n; i++) {
                Object[] l = lines.get(i);
                double u = (double) l[1];
                double v = (double) l[2];
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("service", l[0]);
                m.put("units", Math.round(u));
                m.put("averagePrice", u > 0 ? Math.round(v / u) : 0);
                m.put("value", Math.round(v));
                m.put("unitsPerMonth", Math.round(u / months * 10.0) / 10.0);
                if (scale > 0) {
                    m.put("unitsPerMonthNeededForTarget", (long) Math.ceil(u / months * scale));
                }
                top.add(m);
            }
            row.put("services", top);
            if (n < lines.size()) {
                double ou = 0, ov = 0;
                for (int i = n; i < lines.size(); i++) { ou += (double) lines.get(i)[1]; ov += (double) lines.get(i)[2]; }
                Map<String, Object> other = new LinkedHashMap<>();
                other.put("otherServices", lines.size() - n);
                other.put("units", Math.round(ou));
                other.put("value", Math.round(ov));
                other.put("unitsPerMonth", Math.round(ou / months * 10.0) / 10.0);
                if (scale > 0) other.put("unitsPerMonthNeededForTarget", (long) Math.ceil(ou / months * scale));
                row.put("allOtherServices", other);
            }
            people.add(row);
        }
        people.sort(Comparator.comparingLong((Map<String, Object> r) -> (Long) r.get("serviceValue")).reversed());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window", start + " to " + end);
        out.put("monthsInWindow", Math.round(months * 10.0) / 10.0);
        out.put("peopleWithServices", people.size());
        out.put("staff", people);
        out.put("howToRead", "Per person, their top services (count and price at billing) in the window, biggest first, and allOtherServices for the rest so the counts add up to serviceUnits. "
                + "unitsPerMonth is the count spread over the window. unitsPerMonthNeededForTarget is what the person would have to do of that "
                + "service each month to reach their monthly target if their mix of services and prices stayed as it was (it scales every "
                + "service by target / their average monthly service value, so it is the minimum count at today's prices; "
                + "people with no target set show no needed counts). Services sold from prepaid packages are included as services done.");
        return out;
    }

    // ---------------------------------------------------------------- price review

    public Map<String, Object> priceReview(LocalDate targetMonth, LocalDate historyEnd, int lookbackMonths, double elasticity, double capPercent,
                                           List<UUID> branchIds, String category, String serviceQuery) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenant = SecurityUtils.requireTenantId();
        LocalDate today = LocalDate.now(IST);
        LocalDate month = targetMonth != null ? targetMonth.withDayOfMonth(1) : today.withDayOfMonth(1).plusMonths(1);
        LocalDate end = historyEnd != null ? historyEnd : today.withDayOfMonth(1).minusDays(1);
        LocalDate start = end.withDayOfMonth(1).minusMonths(Math.max(1, lookbackMonths) - 1L);
        double months = calendarMonths(start, end);
        LocalDate lastMonthStart = end.withDayOfMonth(1);

        List<Branch> branches = branchRepository.findByTenantIdAndStatus(tenant, BranchStatus.ACTIVE).stream()
                .filter(b -> branchIds == null || branchIds.isEmpty() || branchIds.contains(b.getId()))
                .sorted(Comparator.comparing(Branch::getName)).toList();

        // price of each service at every active branch, to see where a branch sits against the others
        Map<UUID, List<Double>> peer = new HashMap<>();
        Map<String, LocalDate> revised = new HashMap<>();
        jdbc.query("SELECT bs.service_id, bs.branch_id, bs.price, bs.updated_at FROM branch_services bs WHERE bs.tenant_id = :tenant AND bs.active = true",
                new MapSqlParameterSource("tenant", tenant), rs -> {
                    peer.computeIfAbsent(rs.getObject("service_id", UUID.class), k -> new ArrayList<>()).add(rs.getDouble("price"));
                    Timestamp u = rs.getTimestamp("updated_at");
                    if (u != null) {
                        revised.merge(rs.getObject("branch_id", UUID.class).toString(), u.toInstant().atZone(IST).toLocalDate(),
                                (a, b) -> a.isAfter(b) ? a : b);
                    }
                });

        List<Map<String, Object>> branchRows = new ArrayList<>();
        double brandTarget = 0, brandBaseline = 0, brandExtra = 0, brandLow = 0, brandHigh = 0;
        for (Branch b : branches) {
            MapSqlParameterSource p = range(tenant, start, end);
            p.addValue("branch", b.getId());
            p.addValue("lastFrom", Timestamp.from(lastMonthStart.atStartOfDay(IST).toInstant()));
            String filter = serviceFilters(p, category, serviceQuery);

            double[] sales = new double[2];   // invoice grand total, value of service lines
            jdbc.query("SELECT COALESCE(SUM(i.grand_total), 0) total FROM invoices i WHERE i.tenant_id = :tenant AND i.branch_id = :branch "
                    + "AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to", p, rs -> { sales[0] = rs.getDouble("total"); });
            jdbc.query("SELECT COALESCE(SUM(li.unit_price * COALESCE(li.quantity, 1)), 0) v FROM invoices i JOIN booking_line_items li "
                    + "ON li.booking_id = i.booking_id WHERE i.tenant_id = :tenant AND i.branch_id = :branch AND i.deleted_at IS NULL "
                    + "AND i.issued_at >= :from AND i.issued_at < :to", p, rs -> { sales[1] = rs.getDouble("v"); });
            double baseline = sales[0] / months;
            double netPerListRupee = sales[1] > 0 ? sales[0] / sales[1] : 1.0;
            double target = b.getMonthlySalesTarget() == null ? 0 : b.getMonthlySalesTarget().doubleValue();
            double gap = target > 0 ? Math.max(0, target - baseline) : 0;

            List<Line> lines = new ArrayList<>();
            List<String> categoriesOf = new ArrayList<>();
            List<Double> discountOf = new ArrayList<>();
            List<Double> minPeer = new ArrayList<>();
            List<Double> maxPeer = new ArrayList<>();
            int[] held = new int[1];
            jdbc.query("SELECT s.id, s.name, c.name AS cat, bs.price, s.variable_pricing, "
                    + "SUM(COALESCE(li.quantity, 1)) FILTER (WHERE li.package_subscription_id IS NULL) AS exposed, "
                    + "SUM(COALESCE(li.quantity, 1)) AS units, "
                    + "SUM(COALESCE(li.quantity, 1)) FILTER (WHERE li.package_subscription_id IS NULL AND i.issued_at >= :lastFrom) AS exposed_last "
                    + "FROM invoices i JOIN booking_line_items li ON li.booking_id = i.booking_id JOIN services s ON s.id = li.service_id "
                    + "JOIN service_categories c ON c.id = s.category_id LEFT JOIN service_categories pc ON pc.id = c.parent_category_id "
                    + "JOIN branch_services bs ON bs.service_id = s.id AND bs.branch_id = i.branch_id AND bs.active = true "
                    + "WHERE i.tenant_id = :tenant AND i.branch_id = :branch AND i.deleted_at IS NULL AND i.issued_at >= :from AND i.issued_at < :to"
                    + filter + " GROUP BY s.id, s.name, c.name, bs.price, s.variable_pricing", p, rs -> {
                double exposed = rs.getDouble("exposed");
                double price = rs.getDouble("price");
                if (rs.getBoolean("variable_pricing") || exposed / months < 1.0 || price <= 0) {
                    held[0]++;
                    return;
                }
                double last = rs.getDouble("exposed_last");
                double earlier = (exposed - last);
                double earlierMonths = Math.max(0, months - 1.0);
                double trend = earlierMonths >= 1 && earlier / earlierMonths >= 3 ? (last / (earlier / earlierMonths) - 1.0) * 100.0 : 0;
                List<Double> prices = peer.getOrDefault(rs.getObject("id", UUID.class), List.of(price));
                double median = median(prices);
                lines.add(new Line(rs.getString("name"), price, exposed / months, trend, median));
                categoriesOf.add(rs.getString("cat"));
                minPeer.add(prices.stream().mapToDouble(d -> d).min().orElse(price));
                maxPeer.add(prices.stream().mapToDouble(d -> d).max().orElse(price));
            });

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("branch", b.getName());
            LocalDate rev = revised.get(b.getId().toString());
            if (rev != null) row.put("pricesLastSaved", rev.toString());
            row.put("monthlyTarget", Math.round(target));
            row.put("recentAverageMonthlySales", Math.round(baseline));
            if (target > 0) {
                row.put("gapToTargetPerMonth", Math.round(gap));
                row.put("currentSalesAsPercentOfTarget", pct(baseline, target));
            } else {
                row.put("targetNote", "No monthly sales target is set for this branch.");
            }
            row.put("servicesReviewed", lines.size());
            row.put("servicesKeptAtCurrentPrice", held[0]);

            if (!lines.isEmpty()) {
                double needList = gap / netPerListRupee;
                double cap = capPercent / 100.0;
                Plan plan = PriceMath.solve(lines, needList, cap, elasticity);
                double extraNet = plan.extraMonthlyRevenue() * netPerListRupee;
                row.put("recommendedBaseRisePercent", Math.round(plan.basePercent() * 10.0) / 10.0);
                row.put("reachesTarget", target > 0 && plan.reachesTarget());
                row.put("expectedExtraSalesPerMonth", Math.round(extraNet));
                row.put("mostPriceAloneCouldAddPerMonth", Math.round(plan.maxPossibleExtra() * netPerListRupee));
                Map<String, Object> sens = new LinkedHashMap<>();
                double low = PriceMath.extraAt(plan, 0.3) * netPerListRupee;
                double high = PriceMath.extraAt(plan, 1.2) * netPerListRupee;
                sens.put("ifCustomersBarelyReact(0.3)", Math.round(low));
                sens.put("assumed(" + elasticity + ")", Math.round(extraNet));
                sens.put("ifCustomersReactStrongly(1.2)", Math.round(high));
                row.put("expectedExtraSalesUnderDifferentReactions", sens);
                if (target > 0) {
                    row.put("projectedSalesWithNewPrices", Math.round(baseline + extraNet));
                    row.put("projectedAsPercentOfTarget", pct(baseline + extraNet, target));
                }
                row.put("uniformRiseAlternatives", uniform(lines, elasticity, netPerListRupee));
                brandTarget += target;
                brandBaseline += baseline;
                brandExtra += extraNet;
                brandLow += low;
                brandHigh += high;

                List<Integer> order = new ArrayList<>();
                for (int i = 0; i < plan.changes().size(); i++) order.add(i);
                order.sort((x, y) -> Double.compare(plan.changes().get(y).extraMonthlyRevenue(), plan.changes().get(x).extraMonthlyRevenue()));
                List<Map<String, Object>> changes = new ArrayList<>();
                for (int k = 0; k < Math.min(PRICE_ROWS, order.size()); k++) {
                    int i = order.get(k);
                    Change c = plan.changes().get(i);
                    if (c.newPrice() <= c.line().price()) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("service", c.line().service());
                    m.put("category", categoriesOf.get(i));
                    m.put("currentPrice", Math.round(c.line().price()));
                    m.put("newPrice", Math.round(c.newPrice()));
                    m.put("risePercent", Math.round(c.increasePercent() * 10.0) / 10.0);
                    m.put("unitsPerMonthNow", Math.round(c.line().unitsPerMonth() * 10.0) / 10.0);
                    m.put("expectedUnitsChangePercent", Math.round(c.unitsChangePercent() * 10.0) / 10.0);
                    m.put("extraSalesPerMonth", Math.round(c.extraMonthlyRevenue() * netPerListRupee));
                    m.put("otherBranchesCharge", Math.round(minPeer.get(i)) + " to " + Math.round(maxPeer.get(i)));
                    if (c.line().trendPercent() != 0) m.put("demandTrendLastMonthPercent", Math.round(c.line().trendPercent()));
                    if (!c.reasons().isEmpty()) m.put("why", c.reasons());
                    changes.add(m);
                }
                row.put("biggestChanges", changes);
                long raised = plan.changes().stream().filter(c -> c.newPrice() > c.line().price()).count();
                row.put("servicesWithARise", raised);
            }
            branchRows.add(row);
        }

        Map<String, Object> brand = new LinkedHashMap<>();
        brand.put("monthlyTarget", Math.round(brandTarget));
        brand.put("recentAverageMonthlySales", Math.round(brandBaseline));
        brand.put("gapToTargetPerMonth", Math.round(Math.max(0, brandTarget - brandBaseline)));
        brand.put("expectedExtraSalesPerMonth", Math.round(brandExtra));
        Map<String, Object> bs = new LinkedHashMap<>();
        bs.put("ifCustomersBarelyReact(0.3)", Math.round(brandLow));
        bs.put("assumed(" + elasticity + ")", Math.round(brandExtra));
        bs.put("ifCustomersReactStrongly(1.2)", Math.round(brandHigh));
        brand.put("expectedExtraSalesUnderDifferentReactions", bs);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("newPricesFrom", month.toString());
        out.put("basedOnSalesFrom", start + " to " + end);
        out.put("brand", brand);
        out.put("branches", branchRows);
        out.put("howToRead", "A starting recommendation to pilot, not a forecast. For each branch the gap is its monthly sales target minus its "
                + "average monthly invoice total over the months shown. The review finds the smallest rise, applied to the services that sell "
                + "(rounded to 10 or 50 rupees, capped at " + Math.round(capPercent) + "% on any service), that would close the gap. It rises "
                + "a little more on services priced below the brand's median or growing, and less on services whose demand fell last month. "
                + "Prices have not been changed before in the data, so how customers will react is an assumption (" + elasticity
                + " means each 10% rise loses " + Math.round(elasticity * 100) / 10.0 + "% of that service's customers); the figures are also shown "
                + "for 0.3 and 1.2. Services sold from prepaid packages, services with variable prices and services selling under one a month "
                + "are left at their price. Extra sales are in invoice terms (what the branch bills), so they compare directly with the target. "
                + "The target is the one set today and is assumed to be the same next month. This tool does not change any price.");
        return out;
    }

    private static List<Map<String, Object>> uniform(List<Line> lines, double elasticity, double netPerListRupee) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (double pctRise : new double[]{5, 8, 10, 12}) {
            double extra = PriceMath.uniformExtra(lines, pctRise / 100.0, elasticity) * netPerListRupee;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("riseOnEveryReviewedServicePercent", pctRise);
            m.put("expectedExtraSalesPerMonth", Math.round(extra));
            out.add(m);
        }
        return out;
    }

    // ---------------------------------------------------------------- helpers

    /** The window in calendar months: a whole month counts as 1, a part month as the share of its days. At least 0.1. */
    static double calendarMonths(LocalDate start, LocalDate end) {
        double m = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) m += 1.0 / d.lengthOfMonth();
        return Math.max(0.1, m);
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) return 0;
        List<Double> s = new ArrayList<>(values);
        s.sort(Double::compare);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2.0;
    }

    private Map<UUID, String> branchNames(UUID tenant) {
        Map<UUID, String> out = new HashMap<>();
        branchRepository.findByTenantId(tenant).forEach(b -> out.put(b.getId(), b.getName()));
        return out;
    }

    private static String serviceFilters(MapSqlParameterSource p, String category, String serviceQuery) {
        StringBuilder f = new StringBuilder();
        if (serviceQuery != null && !serviceQuery.isBlank()) {
            p.addValue("svc", "%" + serviceQuery.trim().toLowerCase().replace("%", "") + "%");
            f.append(" AND LOWER(s.name) LIKE :svc");
        }
        if (category != null && !category.isBlank()) {
            p.addValue("cat", "%" + category.trim().toLowerCase().replace("%", "") + "%");
            f.append(" AND (LOWER(c.name) LIKE :cat OR LOWER(pc.name) LIKE :cat)");
        }
        return f.toString();
    }

    private static MapSqlParameterSource range(UUID tenant, LocalDate start, LocalDate end) {
        return new MapSqlParameterSource().addValue("tenant", tenant)
                .addValue("from", Timestamp.from(start.atStartOfDay(IST).toInstant()))
                .addValue("to", Timestamp.from(end.plusDays(1).atStartOfDay(IST).toInstant()));
    }

    private static String branchFilter(MapSqlParameterSource p, List<UUID> branchIds, String column) {
        if (branchIds == null || branchIds.isEmpty()) return "";
        p.addValue("branches", branchIds);
        return " AND " + column + " IN (:branches)";
    }

    private static double pct(double part, double whole) {
        return whole <= 0 ? 0 : Math.round(part * 1000.0 / whole) / 10.0;
    }
}
