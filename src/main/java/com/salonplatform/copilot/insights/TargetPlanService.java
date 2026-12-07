package com.salonplatform.copilot.insights;

import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.Invoice;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.enums.BranchStatus;
import com.salonplatform.domain.repository.BranchRepository;
import com.salonplatform.domain.repository.InvoiceRepository;
import com.salonplatform.domain.repository.StaffRepository;
import com.salonplatform.security.SecurityUtils;
import com.salonplatform.service.InvoiceSalesAggregationService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The month's sales target for every person, branch and the whole brand: where each stands today, what each must earn
 * per working day from here, which are realistic, and a day-by-day tracker against the plan.
 *
 * <p>The plan is a pure function of the stored targets, the sales so far and recent attendance, so it needs no saved
 * state: asking again tomorrow gives tomorrow's plan, adjusted for what happened today. Sales use the same measures as
 * the Targets screens (staff: net service sales; branch: invoice totals) so the figures agree with them.
 */
@Service
@RequiredArgsConstructor
public class TargetPlanService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int HISTORY_DAYS = 56;
    private static final int NEXT_DAYS = 7;

    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;
    private final InvoiceRepository invoiceRepository;
    private final InvoiceSalesAggregationService staffSales;
    private final NamedParameterJdbcTemplate jdbc;

    public Map<String, Object> plan(LocalDate monthDate, LocalDate asOfArg, List<UUID> branchIds, String staffQuery) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenantId = SecurityUtils.requireTenantId();
        LocalDate today = LocalDate.now(IST);
        YearMonth ym = YearMonth.from(monthDate != null ? monthDate : today);
        LocalDate monthStart = ym.atDay(1);
        LocalDate monthEnd = ym.atEndOfMonth();
        LocalDate asOf = asOfArg != null ? asOfArg : today;
        if (asOf.isAfter(monthEnd)) asOf = monthEnd;
        if (asOf.isAfter(today)) asOf = today;
        int daysInMonth = ym.lengthOfMonth();
        int elapsed = asOf.isBefore(monthStart) ? 0 : asOf.getDayOfMonth();
        int daysLeft = daysInMonth - elapsed;
        LocalDate asOfDay = asOf;

        List<Branch> branches = branchRepository.findByTenantIdAndStatus(tenantId, BranchStatus.ACTIVE).stream()
                .filter(b -> branchIds == null || branchIds.isEmpty() || branchIds.contains(b.getId()))
                .sorted(Comparator.comparing(Branch::getName)).toList();
        Map<UUID, Branch> branchById = branches.stream().collect(Collectors.toMap(Branch::getId, b -> b));
        List<Staff> roster = staffRepository.findByTenantId(tenantId).stream()
                .filter(s -> s.onRosterOnOrAfter(monthStart, IST))
                .filter(s -> branchById.containsKey(s.getBranchId()))
                .filter(s -> staffQuery == null || staffQuery.isBlank() || (s.getName() != null
                        && s.getName().toLowerCase().contains(staffQuery.trim().toLowerCase())))
                .sorted(Comparator.comparing((Staff s) -> branchById.get(s.getBranchId()).getName()).thenComparing(Staff::getName))
                .toList();

        // sales so far this month: branch totals per day, and each person's net service sales per day
        Map<UUID, Map<LocalDate, BigDecimal>> branchDaily = new HashMap<>();
        Map<UUID, Map<LocalDate, BigDecimal>> staffDaily = new HashMap<>();
        if (elapsed > 0) {
            List<Invoice> invoices = invoiceRepository.findByTenantAndDateRange(tenantId,
                    monthStart.atStartOfDay(IST).toInstant(), asOfDay.plusDays(1).atStartOfDay(IST).toInstant()).stream()
                    .filter(i -> branchById.containsKey(i.getBranchId())).toList();
            Map<LocalDate, List<Invoice>> byDay = new TreeMap<>();
            for (Invoice inv : invoices) {
                LocalDate d = inv.getIssuedAt().atZone(IST).toLocalDate();
                byDay.computeIfAbsent(d, k -> new ArrayList<>()).add(inv);
                branchDaily.computeIfAbsent(inv.getBranchId(), k -> new HashMap<>()).merge(d, inv.getGrandTotal(), BigDecimal::add);
            }
            byDay.forEach((d, list) -> staffSales.aggregateByStaff(list).forEach((sid, agg) ->
                    staffDaily.computeIfAbsent(sid, k -> new HashMap<>()).merge(d, agg.finalRevenue(), BigDecimal::add)));
        }

        Map<UUID, double[]> weekdayAvg = weekdayAverages(tenantId, asOfDay);
        Map<UUID, Integer> presentThisMonth = presentDays(tenantId, monthStart, asOfDay);
        Map<UUID, Integer> presentHistory = presentDays(tenantId, asOfDay.minusDays(HISTORY_DAYS - 1L), asOfDay);
        Map<UUID, Double> leaveAhead = approvedLeaveAhead(tenantId, asOfDay.plusDays(1), monthEnd);

        // ---- people
        List<Map<String, Object>> staffRows = new ArrayList<>();
        Map<UUID, double[]> staffTargetSum = new HashMap<>();   // branch -> {sum of staff targets, people with a target}
        Map<UUID, int[]> staffStatus = new HashMap<>();         // branch -> {achieved/on track, stretch, unlikely}
        for (Staff s : roster) {
            double target = money(s.getMonthlySalesTarget());
            Map<LocalDate, BigDecimal> daily = staffDaily.getOrDefault(s.getId(), Map.of());
            double actual = daily.values().stream().mapToDouble(BigDecimal::doubleValue).sum();
            if (target <= 0 && actual <= 0) continue;
            int presentNow = presentThisMonth.getOrDefault(s.getId(), 0);
            double avgPerDay = presentNow == 0 ? 0 : actual / presentNow;
            LocalDate from = s.getJoiningDate() != null && s.getJoiningDate().isAfter(asOfDay.minusDays(HISTORY_DAYS - 1L))
                    ? s.getJoiningDate() : asOfDay.minusDays(HISTORY_DAYS - 1L);
            long observed = Math.max(14, ChronoUnit.DAYS.between(from, asOfDay) + 1);
            double rate = presentHistory.getOrDefault(s.getId(), 0) / (double) observed;
            if (presentHistory.getOrDefault(s.getId(), 0) == 0) rate = 26.0 / 30.0;   // no history: assume a normal working pattern
            double workingDaysLeft = PlanMath.expectedWorkingDays(daysLeft, rate, (int) Math.round(leaveAhead.getOrDefault(s.getId(), 0.0)));
            double remaining = Math.max(0, target - actual);
            String feasibility = PlanMath.feasibility(target > 0, target - actual, workingDaysLeft, avgPerDay);
            double ideal = PlanMath.straightLine(target, elapsed, daysInMonth);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", s.getName());
            row.put("branch", branchById.get(s.getBranchId()).getName());
            row.put("monthlyTarget", Math.round(target));
            row.put("salesSoFar", Math.round(actual));
            if (target > 0) {
                row.put("achievedPercent", pct(actual, target));
                row.put("shouldHaveByNow", Math.round(ideal));
                row.put("aheadOrBehind", Math.round(actual - ideal));
                row.put("stillNeeded", Math.round(remaining));
                row.put("workingDaysLeftExpected", Math.round(workingDaysLeft * 10) / 10.0);
                row.put("neededPerWorkingDay", workingDaysLeft < 0.5 ? null : Math.round(remaining / workingDaysLeft));
            }
            double incentivePct = money(s.getIncentivePercent());
            if (incentivePct > 0 && target > 0) {
                row.put("incentivePercent", incentivePct);
                row.put("incentiveIfTargetMet", Math.round(target * incentivePct / 100.0));
                row.put("incentiveEarnedSoFar", actual >= target ? Math.round(target * incentivePct / 100.0) : 0);
            }
            row.put("avgSalesPerDayWorked", Math.round(avgPerDay));
            row.put("daysWorkedThisMonth", presentNow);
            row.put("projectedMonthEnd", Math.round(actual + avgPerDay * workingDaysLeft));
            row.put("outlook", feasibility);
            LocalDate wkStart = asOfDay.minusDays(6).isBefore(monthStart) ? monthStart : asOfDay.minusDays(6);
            double last7 = daily.entrySet().stream().filter(e -> !e.getKey().isBefore(wkStart) && !e.getKey().isAfter(asOfDay))
                    .mapToDouble(e -> e.getValue().doubleValue()).sum();
            row.put("last7DaysSales", Math.round(last7));
            row.put("lastDaySales", Math.round(daily.getOrDefault(asOfDay, BigDecimal.ZERO).doubleValue()));
            staffRows.add(row);

            if (target > 0) {
                staffTargetSum.computeIfAbsent(s.getBranchId(), k -> new double[2]);
                staffTargetSum.get(s.getBranchId())[0] += target;
                staffTargetSum.get(s.getBranchId())[1] += 1;
                int[] st = staffStatus.computeIfAbsent(s.getBranchId(), k -> new int[3]);
                switch (feasibility) {
                    case "ACHIEVED", "ON_TRACK" -> st[0]++;
                    case "STRETCH" -> st[1]++;
                    default -> st[2]++;
                }
            }
        }

        // ---- branches and the brand
        List<Map<String, Object>> branchRows = new ArrayList<>();
        double brandTarget = 0, brandActual = 0, brandProjected = 0, brandIdeal = 0;
        Map<LocalDate, Double> brandQuota = new TreeMap<>();
        for (Branch b : branches) {
            double target = money(b.getMonthlySalesTarget());
            Map<LocalDate, BigDecimal> daily = branchDaily.getOrDefault(b.getId(), Map.of());
            double actual = daily.values().stream().mapToDouble(BigDecimal::doubleValue).sum();
            double ideal = PlanMath.straightLine(target, elapsed, daysInMonth);
            double remaining = Math.max(0, target - actual);
            double[] dow = weekdayAvg.getOrDefault(b.getId(), new double[8]);

            List<LocalDate> ahead = new ArrayList<>();
            for (LocalDate d = asOfDay.plusDays(1); !d.isAfter(monthEnd); d = d.plusDays(1)) ahead.add(d);
            List<Double> weights = ahead.stream().map(d -> dow[d.getDayOfWeek().getValue()]).toList();
            List<Double> quotas = PlanMath.spread(remaining, weights);
            double expectedRest = weights.stream().mapToDouble(Double::doubleValue).sum();
            double projected = actual + (expectedRest > 0 ? expectedRest : (elapsed == 0 ? 0 : actual / elapsed * ahead.size()));

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("branch", b.getName());
            row.put("monthlyTarget", Math.round(target));
            row.put("salesSoFar", Math.round(actual));
            if (target > 0) {
                row.put("achievedPercent", pct(actual, target));
                row.put("shouldHaveByNow", Math.round(ideal));
                row.put("aheadOrBehind", Math.round(actual - ideal));
                row.put("stillNeeded", Math.round(remaining));
                row.put("neededPerDay", daysLeft == 0 ? null : Math.round(remaining / daysLeft));
                row.put("onTrack", actual >= ideal);
            }
            row.put("projectedMonthEnd", Math.round(projected));
            if (target > 0) row.put("projectedVsTargetPercent", pct(projected, target));
            double[] cover = staffTargetSum.get(b.getId());
            if (cover != null && target > 0) {
                row.put("staffTargetsAddUpTo", Math.round(cover[0]));
                row.put("staffTargetsCoverBranchTargetPercent", pct(cover[0], target));
                int[] st = staffStatus.get(b.getId());
                row.put("staffOutlook", Map.of("achievedOrOnTrack", st[0], "stretch", st[1], "unlikely", st[2]));
            }
            Map<String, Object> next = new LinkedHashMap<>();
            for (int i = 0; i < ahead.size() && i < NEXT_DAYS; i++) {
                next.put(ahead.get(i) + " " + ahead.get(i).getDayOfWeek().name().substring(0, 3), Math.round(quotas.get(i)));
            }
            row.put("suggestedSalesNext7Days", next);
            for (int i = 0; i < ahead.size() && i < NEXT_DAYS; i++) brandQuota.merge(ahead.get(i), quotas.get(i), Double::sum);

            Map<String, Object> dailySales = new LinkedHashMap<>();
            Map<String, Object> gap = new LinkedHashMap<>();
            double cumulative = 0;
            for (int d = 1; d <= elapsed; d++) {
                LocalDate day = monthStart.plusDays(d - 1L);
                double v = daily.getOrDefault(day, BigDecimal.ZERO).doubleValue();
                cumulative += v;
                dailySales.put(day.toString(), Math.round(v));
                gap.put(day.toString(), Math.round(cumulative - PlanMath.straightLine(target, d, daysInMonth)));
            }
            if (target > 0) {
                row.put("dailySales", dailySales);
                row.put("cumulativeAheadOrBehindPlan", gap);
            }
            branchRows.add(row);

            brandTarget += target; brandActual += actual; brandProjected += projected; brandIdeal += ideal;
        }

        Map<String, Object> brand = new LinkedHashMap<>();
        brand.put("monthlyTarget", Math.round(brandTarget));
        brand.put("salesSoFar", Math.round(brandActual));
        if (brandTarget > 0) {
            brand.put("achievedPercent", pct(brandActual, brandTarget));
            brand.put("shouldHaveByNow", Math.round(brandIdeal));
            brand.put("aheadOrBehind", Math.round(brandActual - brandIdeal));
            brand.put("stillNeeded", Math.round(Math.max(0, brandTarget - brandActual)));
            brand.put("neededPerDay", daysLeft == 0 ? null : Math.round(Math.max(0, brandTarget - brandActual) / daysLeft));
            brand.put("projectedMonthEnd", Math.round(brandProjected));
            brand.put("projectedVsTargetPercent", pct(brandProjected, brandTarget));
        }
        int[] all = new int[3];
        staffStatus.values().forEach(a -> { for (int i = 0; i < 3; i++) all[i] += a[i]; });
        brand.put("peopleWithTargets", all[0] + all[1] + all[2]);
        brand.put("staffOutlook", Map.of("achievedOrOnTrack", all[0], "stretch", all[1], "unlikely", all[2]));
        Map<String, Object> brandNext = new LinkedHashMap<>();
        brandQuota.forEach((d, v) -> brandNext.put(d + " " + d.getDayOfWeek().name().substring(0, 3), Math.round(v)));
        brand.put("suggestedSalesNext7Days", brandNext);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", ym.toString());
        out.put("asOf", asOfDay.toString());
        out.put("daysInMonth", daysInMonth);
        out.put("daysElapsed", elapsed);
        out.put("daysLeft", daysLeft);
        if (elapsed == 0) {
            out.put("note", "The month has not started, so nothing has been sold against it yet.");
        } else if (daysLeft == 0 && ym.isBefore(YearMonth.from(today))) {
            out.put("note", "This month is over; the figures are the final result against its target.");
        }
        out.put("brand", brand);
        out.put("branches", branchRows);
        out.put("staff", staffRows);
        out.put("howToRead", "Targets are the monthly sales targets set for each person and branch; the brand target is the sum of the "
                + "branch targets. salesSoFar for people is net service sales and for branches is invoice totals, as on the Targets screens. "
                + "shouldHaveByNow is the target earned evenly over the month. neededPerDay / neededPerWorkingDay is what is still needed "
                + "divided by the days (or the days that person is expected to work, from their last eight weeks' attendance and approved leave) "
                + "left. suggestedSalesNext7Days spreads what a branch still needs over the next days in line with its usual busy and quiet "
                + "weekdays. outlook compares what a person still needs per working day with what they have averaged per day worked this "
                + "month: ON_TRACK (at or below their average), STRETCH (up to 25% above), UNLIKELY (more than 25% above), ACHIEVED, "
                + "NO_TARGET, UNKNOWN. projectedMonthEnd for people assumes their average continues; for branches it uses the usual "
                + "weekday pattern of the last eight weeks. staffTargetsCoverBranchTargetPercent below 100 means that even if every person "
                + "hits their target the branch target is not reached. incentiveIfTargetMet = target x incentive percent, paid only once the target is met, as on the "
                + "Targets screens. There is no saved plan: the same question tomorrow gives an updated "
                + "plan and the tracker figures (dailySales, cumulativeAheadOrBehindPlan, lastDaySales, last7DaysSales).");
        return out;
    }

    // ---------------------------------------------------------------- data access

    /** Average sales per day of week (index 1 = Monday ... 7 = Sunday) for each branch over the last eight weeks. */
    private Map<UUID, double[]> weekdayAverages(UUID tenantId, LocalDate asOf) {
        LocalDate from = asOf.minusDays(HISTORY_DAYS - 1L);
        Map<UUID, double[]> out = new HashMap<>();
        jdbc.query("SELECT branch_id, EXTRACT(ISODOW FROM (issued_at AT TIME ZONE 'Asia/Kolkata'))::int AS dow, "
                        + "SUM(grand_total) AS total FROM invoices WHERE tenant_id = :tenant AND deleted_at IS NULL "
                        + "AND issued_at >= :from AND issued_at < :to GROUP BY branch_id, dow",
                new MapSqlParameterSource().addValue("tenant", tenantId)
                        .addValue("from", Timestamp.from(from.atStartOfDay(IST).toInstant()))
                        .addValue("to", Timestamp.from(asOf.plusDays(1).atStartOfDay(IST).toInstant())),
                rs -> {
                    double[] a = out.computeIfAbsent(rs.getObject("branch_id", UUID.class), k -> new double[8]);
                    int dow = rs.getInt("dow");
                    long occurrences = occurrences(from, asOf, DayOfWeek.of(dow));
                    a[dow] = occurrences == 0 ? 0 : rs.getDouble("total") / occurrences;
                });
        return out;
    }

    private static long occurrences(LocalDate from, LocalDate to, DayOfWeek dow) {
        long n = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) if (d.getDayOfWeek() == dow) n++;
        return n;
    }

    private Map<UUID, Integer> presentDays(UUID tenantId, LocalDate from, LocalDate to) {
        Map<UUID, Integer> out = new HashMap<>();
        if (to.isBefore(from)) return out;
        jdbc.query("SELECT staff_id, COUNT(DISTINCT work_date) AS n FROM attendance_records WHERE tenant_id = :tenant "
                        + "AND work_date BETWEEN :from AND :to AND entry_time IS NOT NULL GROUP BY staff_id",
                new MapSqlParameterSource().addValue("tenant", tenantId).addValue("from", java.sql.Date.valueOf(from))
                        .addValue("to", java.sql.Date.valueOf(to)),
                rs -> { out.put(rs.getObject("staff_id", UUID.class), rs.getInt("n")); });
        return out;
    }

    /** Approved leave days (half days count half) that fall after today and before the month ends. */
    private Map<UUID, Double> approvedLeaveAhead(UUID tenantId, LocalDate from, LocalDate to) {
        Map<UUID, Double> out = new HashMap<>();
        if (to.isBefore(from)) return out;
        jdbc.query("SELECT staff_id, start_date, end_date, leave_type FROM leave_records WHERE tenant_id = :tenant "
                        + "AND status = 'APPROVED' AND start_date <= :to AND end_date >= :from",
                new MapSqlParameterSource().addValue("tenant", tenantId).addValue("from", java.sql.Date.valueOf(from))
                        .addValue("to", java.sql.Date.valueOf(to)),
                rs -> {
                    LocalDate s = rs.getDate("start_date").toLocalDate();
                    LocalDate e = rs.getDate("end_date").toLocalDate();
                    LocalDate a = s.isBefore(from) ? from : s;
                    LocalDate z = e.isAfter(to) ? to : e;
                    double days = (ChronoUnit.DAYS.between(a, z) + 1) * ("HALF_DAY".equals(rs.getString("leave_type")) ? 0.5 : 1.0);
                    out.merge(rs.getObject("staff_id", UUID.class), days, Double::sum);
                });
        return out;
    }

    private static double money(BigDecimal v) {
        return v == null ? 0 : v.doubleValue();
    }

    private static double pct(double part, double whole) {
        return whole <= 0 ? 0 : Math.round(part * 1000.0 / whole) / 10.0;
    }
}
