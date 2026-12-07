package com.salonplatform.copilot.insights;

import com.salonplatform.copilot.insights.ShiftMath.Day;
import com.salonplatform.copilot.insights.ShiftMath.Shift;
import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.repository.BranchRepository;
import com.salonplatform.domain.repository.StaffRepository;
import com.salonplatform.dto.analytics.AttendanceDashboardResponse;
import com.salonplatform.dto.analytics.StaffAttendanceSummary;
import com.salonplatform.security.SecurityUtils;
import com.salonplatform.service.AttendanceAnalyticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Answers the owner's workforce questions that the Attendance screen cannot: how many days each person was present,
 * how many hours over or under the shift, what that is worth, and who is late so often that it costs sales.
 *
 * <p>Everything is computed here from the stored check-in and check-out times and sales lines; the model only explains.
 * Salary for the period is the Attendance screen's own pro-rated figure, so the two always agree.
 */
@Service
@RequiredArgsConstructor
public class WorkforceInsightsService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_DAY_ROWS = 62;
    private static final int MAX_LATE_ROWS = 10;
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final AttendanceAnalyticsService attendance;
    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;
    private final NamedParameterJdbcTemplate jdbc;

    /** One check-in / check-out pair as stored. */
    record Punch(UUID staffId, UUID branchId, LocalDate date, Instant in, Instant out) {}

    // ---------------------------------------------------------------- days present, overtime, less time, pay

    public Map<String, Object> attendanceAndPay(LocalDate start, LocalDate end, List<UUID> branchIds, String staffQuery) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenantId = SecurityUtils.requireTenantId();
        Map<UUID, Branch> branches = branchesById(tenantId);
        AttendanceDashboardResponse dash = attendance.getDashboard(start, end, branchIds);
        List<Punch> punches = loadPunches(tenantId, start, end, branchIds);
        Map<UUID, Staff> staffById = new HashMap<>();
        staffRepository.findByTenantId(tenantId).forEach(s -> staffById.put(s.getId(), s));
        LocalDate today = LocalDate.now(IST);
        int daysInMonth = end.lengthOfMonth();

        Map<UUID, List<Punch>> byStaff = new HashMap<>();
        punches.forEach(p -> byStaff.computeIfAbsent(p.staffId(), k -> new ArrayList<>()).add(p));
        Map<UUID, double[]> penalties = loadPenalties(tenantId, start, end);

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, double[]> byBranch = new TreeMap<>();
        long totalMissed = 0;
        List<StaffAttendanceSummary> summaries = dash.getStaffSummaries().stream()
                .filter(s -> matches(s.getStaffName(), staffQuery))
                .sorted(Comparator.comparing(StaffAttendanceSummary::getBranchName, Comparator.nullsLast(String::compareTo))
                        .thenComparing(StaffAttendanceSummary::getStaffName, Comparator.nullsLast(String::compareTo)))
                .toList();

        for (StaffAttendanceSummary s : summaries) {
            UUID id = UUID.fromString(s.getStaffId());
            Staff staff = staffById.get(id);
            Shift homeShift = staff == null ? null : shiftOf(branches.get(staff.getBranchId()));
            long worked = 0, over = 0, less = 0, lateMin = 0;
            int lateDays = 0, complete = 0, missed = 0;
            Map<String, Integer> daysByBranch = new TreeMap<>();
            List<Map<String, Object>> dayRows = new ArrayList<>();
            List<Punch> mine = byStaff.getOrDefault(id, List.of()).stream()
                    .sorted(Comparator.comparing(Punch::date).reversed()).toList();
            for (Punch p : mine) {
                Branch b = branches.get(p.branchId());
                Day d = ShiftMath.day(p.in(), p.out(), shiftOf(b), IST);
                if (!d.present()) continue;
                daysByBranch.merge(b == null ? "?" : b.getName(), 1, Integer::sum);
                if (d.late()) { lateDays++; lateMin += d.minutesLate(); }
                if (d.complete()) {
                    complete++; worked += d.workedMin(); over += d.overtimeMin(); less += d.lessMin();
                } else if (p.date().isBefore(today)) {
                    missed++; // a day with a check-in and no check-out: hours unknown, never guessed
                }
                if (summaries.size() <= 2 && dayRows.size() < MAX_DAY_ROWS) {
                    Map<String, Object> dr = new LinkedHashMap<>();
                    dr.put("date", p.date().toString());
                    dr.put("in", p.in().atZone(IST).format(HHMM));
                    dr.put("out", p.out() == null ? null : p.out().atZone(IST).format(HHMM));
                    dr.put("hours", d.complete() ? ShiftMath.hours(d.workedMin()) : null);
                    dr.put("overtimeMinutes", d.complete() ? d.overtimeMin() : null);
                    dr.put("lessTimeMinutes", d.complete() ? d.lessMin() : null);
                    dr.put("minutesLate", d.late() ? d.minutesLate() : 0);
                    dayRows.add(dr);
                }
            }
            totalMissed += missed;
            double salary = money(s.getMonthlySalary());
            double shiftHours = homeShift == null ? 0 : homeShift.expectedMinutes() / 60.0;
            double rate = ShiftMath.hourlyRate(salary, daysInMonth, shiftHours);
            double overValue = ShiftMath.hours(over) * rate;
            double lessValue = ShiftMath.hours(less) * rate;
            double pen = penalties.getOrDefault(id, new double[] {0})[0];
            Double prorated = s.getProRatedSalary() == null ? null : s.getProRatedSalary().doubleValue();

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", s.getStaffName());
            row.put("branch", s.getBranchName());
            row.put("daysPresent", s.getDaysPresent());
            row.put("daysOnLeave", s.getDaysLeave());
            if (daysByBranch.size() > 1) row.put("daysPresentByBranch", daysByBranch);
            row.put("daysWithBothPunches", complete);
            row.put("daysMissingCheckOut", missed);
            row.put("hoursWorked", ShiftMath.hours(worked));
            row.put("avgHoursPerCompleteDay", complete == 0 ? null : ShiftMath.hours(Math.round(worked / (double) complete)));
            row.put("shiftHoursPerDay", ShiftMath.hours(Math.round(shiftHours * 60)));
            row.put("overtimeHours", ShiftMath.hours(over));
            row.put("lessTimeHours", ShiftMath.hours(less));
            row.put("lateArrivals", s.getLateArrivals());
            row.put("avgMinutesLate", lateDays == 0 ? 0 : Math.round(lateMin / (double) lateDays));
            row.put("earlyExits", s.getEarlyExits());
            row.put("monthlySalary", salary > 0 ? Math.round(salary) : null);
            row.put("salaryForPeriod", prorated == null ? null : Math.round(prorated));
            if (prorated != null && rate > 0) {
                row.put("hourlyRate", Math.round(rate));
                row.put("overtimeValue", Math.round(overValue));
                row.put("lessTimeValue", Math.round(lessValue));
                row.put("penalties", Math.round(pen));
                row.put("estimatedPayable", Math.round(prorated + overValue - lessValue - pen));
            }
            if (!dayRows.isEmpty()) row.put("days", dayRows);
            rows.add(row);

            double[] agg = byBranch.computeIfAbsent(s.getBranchName() == null ? "?" : s.getBranchName(), k -> new double[4]);
            agg[0] += 1; agg[1] += s.getDaysPresent(); agg[2] += ShiftMath.hours(over); agg[3] += ShiftMath.hours(less);
        }

        List<Map<String, Object>> branchRows = new ArrayList<>();
        byBranch.forEach((name, a) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("branch", name);
            m.put("staff", (long) a[0]);
            m.put("daysPresent", (long) a[1]);
            m.put("overtimeHours", Math.round(a[2] * 10) / 10.0);
            m.put("lessTimeHours", Math.round(a[3] * 10) / 10.0);
            branchRows.add(m);
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end + " (" + (ChronoUnit.DAYS.between(start, end) + 1) + " days)");
        out.put("staffCount", rows.size());
        out.put("byBranch", branchRows);
        out.put("staff", rows);
        if (totalMissed > 0) {
            out.put("dataWarning", totalMissed + " days have a check-in but no check-out. Hours, overtime and less time use only "
                    + "days with both punches, so people with missing check-outs are understated, not penalised.");
        }
        out.put("howToRead", "Shift = the branch's opening to closing time (shiftHoursPerDay). overtimeHours / lessTimeHours = hours "
                + "worked above / below the shift, summed over days with both punches. lateArrivals counts days checked in more than the "
                + "branch's grace period after opening; avgMinutesLate is measured from opening time. salaryForPeriod is the monthly "
                + "salary pro-rated by days present plus approved leave, as on the Attendance screen. hourlyRate = monthly salary / days "
                + "in month / shift hours. overtimeValue and lessTimeValue price those hours at that rate; estimatedPayable = "
                + "salaryForPeriod + overtimeValue - lessTimeValue - penalties. This is an estimate: AntraHQ has no overtime pay policy "
                + "configured, so say that the owner's payroll rules decide. Days neither present nor on leave include weekly offs.");
        return out;
    }

    // ---------------------------------------------------------------- who is late, and what it costs

    public Map<String, Object> punctualityImpact(LocalDate start, LocalDate end, List<UUID> branchIds, String staffQuery) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenantId = SecurityUtils.requireTenantId();
        Map<UUID, Branch> branches = branchesById(tenantId);
        Set<UUID> branchFilter = branchIds == null || branchIds.isEmpty() ? null : new HashSet<>(branchIds);
        List<Staff> roster = staffRepository.findByTenantId(tenantId).stream()
                .filter(s -> s.onRosterOnOrAfter(start, IST))
                .filter(s -> branchFilter == null || branchFilter.contains(s.getBranchId()))
                .toList();
        Map<UUID, Staff> staffById = new HashMap<>();
        roster.forEach(s -> staffById.put(s.getId(), s));
        List<Punch> punches = loadPunches(tenantId, start, end, branchIds);

        // sales by person, branch and day (service value at list price, quickly)
        record Key(UUID staff, UUID branch, LocalDate date) {}
        Map<Key, Double> rev = new HashMap<>();
        Map<String, Double> branchDay = new HashMap<>();
        Map<UUID, Double> branchTotal = new HashMap<>();
        double[] brandTotal = {0};
        loadRevenue(tenantId, start, end, branchIds, (staff, branch, date, amount) -> {
            rev.merge(new Key(staff, branch, date), amount, Double::sum);
            branchDay.merge(branch + "|" + date, amount, Double::sum);
            branchTotal.merge(branch, amount, Double::sum);
            brandTotal[0] += amount;
        });
        // Colleagues for comparison are the people who actually sell (a receptionist with no sales would drag the average down).
        Set<UUID> sellers = new HashSet<>();
        rev.keySet().forEach(k -> sellers.add(k.staff()));
        Map<String, Integer> presentByBranchDay = new HashMap<>();
        for (Punch p : punches) {
            if (sellers.contains(p.staffId())) presentByBranchDay.merge(p.branchId() + "|" + p.date(), 1, Integer::sum);
        }

        Map<UUID, List<Punch>> byStaff = new HashMap<>();
        punches.stream().filter(p -> staffById.containsKey(p.staffId()))
                .forEach(p -> byStaff.computeIfAbsent(p.staffId(), k -> new ArrayList<>()).add(p));

        double windowMonths = Math.max(1.0, (ChronoUnit.DAYS.between(start, end) + 1) / 30.4);
        List<Map<String, Object>> rows = new ArrayList<>();
        int reviewed = 0, habitual = 0;
        for (Staff staff : roster) {
            if (!matches(staff.getName(), staffQuery)) continue;
            List<Punch> mine = byStaff.getOrDefault(staff.getId(), List.of());
            if (mine.isEmpty()) continue;
            reviewed++;
            int present = 0, late = 0;
            long lateMin = 0;
            double ownRevenue = 0;
            List<ImpactMath.DayPoint> points = new ArrayList<>();
            Map<YearMonth, int[]> months = new TreeMap<>();   // present, late, minutesLate
            Map<YearMonth, double[]> monthRevenue = new HashMap<>();
            for (Punch p : mine) {
                Day d = ShiftMath.day(p.in(), p.out(), shiftOf(branches.get(p.branchId())), IST);
                if (!d.present()) continue;
                present++;
                if (d.late()) { late++; lateMin += d.minutesLate(); }
                double r = rev.getOrDefault(new Key(staff.getId(), p.branchId(), p.date()), 0.0);
                ownRevenue += r;
                String bd = p.branchId() + "|" + p.date();
                int here = presentByBranchDay.getOrDefault(bd, 0);
                Double colleagueAvg = sellers.contains(staff.getId()) && here >= 2 ? (branchDay.getOrDefault(bd, 0.0) - r) / (here - 1) : null;
                points.add(new ImpactMath.DayPoint(p.date(), d.late(), r, colleagueAvg));
                YearMonth ym = YearMonth.from(p.date());
                int[] m = months.computeIfAbsent(ym, k -> new int[3]);
                m[0]++;
                if (d.late()) { m[1]++; m[2] += (int) d.minutesLate(); }
                monthRevenue.computeIfAbsent(ym, k -> new double[1])[0] += r;
            }
            int monthsObserved = 0, monthsLate = 0;
            for (int[] m : months.values()) {
                if (m[0] >= 5) {
                    monthsObserved++;
                    if (m[1] >= 2 && m[1] / (double) m[0] >= ImpactMath.HABIT_RATE) monthsLate++;
                }
            }
            String pattern = ImpactMath.pattern(present, late, monthsObserved, monthsLate);
            boolean asked = staffQuery != null && !staffQuery.isBlank();
            if (late == 0 && !asked) continue;
            if ("CONSISTENT".equals(pattern)) habitual++;

            ImpactMath.Impact imp = ImpactMath.impact(points);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", staff.getName());
            row.put("branch", branches.containsKey(staff.getBranchId()) ? branches.get(staff.getBranchId()).getName() : "");
            row.put("pattern", pattern);
            row.put("daysPresent", present);
            row.put("lateDays", late);
            row.put("lateRatePercent", present == 0 ? 0 : Math.round(late * 1000.0 / present) / 10.0);
            row.put("avgMinutesLate", late == 0 ? 0 : Math.round(lateMin / (double) late));
            row.put("monthsLate", monthsLate + " of " + monthsObserved);

            Map<String, Object> impact = new LinkedHashMap<>();
            impact.put("lateDays", imp.lateDays());
            impact.put("onTimeDays", imp.onTimeDays());
            impact.put("avgSalesOnLateDay", Math.round(imp.lateDayAvg()));
            impact.put("avgSalesOnOnTimeDay", Math.round(imp.onTimeDayAvg()));
            if (imp.onTimeVsColleaguesPercent() != null) {
                impact.put("onTimeDaysAsPercentOfColleagueAverage", imp.onTimeVsColleaguesPercent());
                impact.put("lateDaysAsPercentOfColleagueAverage", imp.lateVsColleaguesPercent());
            }
            if (imp.confidence() != null) {
                double loss = imp.estimatedLoss();
                impact.put("estimatedSalesLost", Math.round(loss));
                impact.put("estimatedSalesLostPerMonth", Math.round(loss / windowMonths));
                impact.put("percentOfTheirOwnSales", pct(loss, ownRevenue));
                impact.put("percentOfBranchSales", pct(loss, branchTotal.getOrDefault(staff.getBranchId(), 0.0)));
                impact.put("percentOfBrandSales", pct(loss, brandTotal[0]));
                double target = money(staff.getMonthlySalesTarget());
                if (target > 0) impact.put("percentOfTheirMonthlyTarget", pct(loss / windowMonths, target));
                impact.put("confidence", imp.confidence());
            }
            impact.put("note", imp.note());
            row.put("impact", impact);
            row.put("ownSalesInPeriod", Math.round(ownRevenue));
            row.put("monthlySalesTarget", staff.getMonthlySalesTarget() == null ? null : Math.round(staff.getMonthlySalesTarget().doubleValue()));

            List<Map<String, Object>> series = new ArrayList<>();
            double monthlyTarget = money(staff.getMonthlySalesTarget());
            months.forEach((ym, m) -> {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("month", ym.toString());
                mm.put("daysPresent", m[0]);
                mm.put("lateDays", m[1]);
                mm.put("avgMinutesLate", m[1] == 0 ? 0 : Math.round(m[2] / (double) m[1]));
                double monthSales = monthRevenue.getOrDefault(ym, new double[1])[0];
                mm.put("sales", Math.round(monthSales));
                if (monthlyTarget > 0) mm.put("salesAsPercentOfTarget", pct(monthSales, monthlyTarget));
                series.add(mm);
            });
            row.put("byMonth", series);
            rows.add(row);
        }
        rows.sort(Comparator.comparingInt((Map<String, Object> r) -> ((Number) r.get("lateDays")).intValue()).reversed());
        List<Map<String, Object>> shown = rows.size() > MAX_LATE_ROWS && (staffQuery == null || staffQuery.isBlank())
                ? new ArrayList<>(rows.subList(0, MAX_LATE_ROWS)) : rows;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", start + " to " + end);
        out.put("staffChecked", reviewed);
        out.put("staffWithAnyLateDay", rows.size());
        out.put("staffConsistentlyLate", habitual);
        out.put("brandSalesInPeriod", Math.round(brandTotal[0]));
        Map<String, Object> bt = new LinkedHashMap<>();
        branchTotal.forEach((id, v) -> bt.put(branches.containsKey(id) ? branches.get(id).getName() : id.toString(), Math.round(v)));
        out.put("branchSalesInPeriod", bt);
        out.put("staff", shown);
        if (rows.size() > shown.size()) out.put("note", "Showing the " + shown.size() + " with the most late days of " + rows.size() + ".");
        out.put("howToRead", "Sales here are the value of services at list price before discounts, credited to the person who "
                + "performed them (a consistent measure for comparing days, not the net revenue on the Sales screens). A day is late when "
                + "checked in more than the branch's grace period after opening. pattern: CONSISTENT = late on at least 20% of days present "
                + "and in at least two thirds of the months; OCCASIONAL = a few late days; ON_TIME; NOT_ENOUGH_DATA. estimatedSalesLost "
                + "compares the person's late days with their on-time days and with colleagues at the same branch on the same dates, so busy "
                + "and quiet days do not distort it. It shows an association, not proof that lateness caused it. percentOfTheirMonthlyTarget "
                + "is an average month's estimated loss against the staff target. byMonth.salesAsPercentOfTarget is list-price sales against the "
                + "net-sales target, so it runs a little high; use these fields and never compare sales with targets yourself.");
        return out;
    }

    // ---------------------------------------------------------------- data access

    private List<Punch> loadPunches(UUID tenantId, LocalDate start, LocalDate end, List<UUID> branchIds) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenantId).addValue("from", java.sql.Date.valueOf(start))
                .addValue("to", java.sql.Date.valueOf(end));
        String branchFilter = "";
        if (branchIds != null && !branchIds.isEmpty()) {
            p.addValue("branches", branchIds);
            branchFilter = " AND branch_id IN (:branches)";
        }
        return jdbc.query("SELECT staff_id, branch_id, work_date, entry_time, exit_time FROM attendance_records WHERE tenant_id = :tenant "
                + "AND work_date BETWEEN :from AND :to AND entry_time IS NOT NULL" + branchFilter, p, (rs, i) -> new Punch(
                rs.getObject("staff_id", UUID.class), rs.getObject("branch_id", UUID.class), rs.getDate("work_date").toLocalDate(),
                rs.getTimestamp("entry_time").toInstant(), instant(rs.getTimestamp("exit_time"))));
    }

    private Map<UUID, double[]> loadPenalties(UUID tenantId, LocalDate start, LocalDate end) {
        Map<UUID, double[]> out = new HashMap<>();
        jdbc.query("SELECT staff_id, COALESCE(SUM(penalty_amount), 0) AS amount FROM attendance_incidents WHERE tenant_id = :tenant "
                        + "AND type = 'PENALTY' AND work_date BETWEEN :from AND :to GROUP BY staff_id",
                new MapSqlParameterSource().addValue("tenant", tenantId).addValue("from", java.sql.Date.valueOf(start))
                        .addValue("to", java.sql.Date.valueOf(end)),
                rs -> { out.put(rs.getObject("staff_id", UUID.class), new double[] {rs.getDouble("amount")}); });
        return out;
    }

    @FunctionalInterface
    interface RevenueSink {
        void accept(UUID staff, UUID branch, LocalDate date, double amount);
    }

    private void loadRevenue(UUID tenantId, LocalDate start, LocalDate end, List<UUID> branchIds, RevenueSink sink) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenantId)
                .addValue("from", Timestamp.from(start.atStartOfDay(IST).toInstant()))
                .addValue("to", Timestamp.from(end.plusDays(1).atStartOfDay(IST).toInstant()));
        String branchFilter = "";
        if (branchIds != null && !branchIds.isEmpty()) {
            p.addValue("branches", branchIds);
            branchFilter = " AND i.branch_id IN (:branches)";
        }
        jdbc.query("SELECT li.staff_id, i.branch_id, (i.issued_at AT TIME ZONE 'Asia/Kolkata')::date AS d, "
                + "SUM(li.unit_price * COALESCE(li.quantity, 1)) AS amount FROM invoices i JOIN booking_line_items li "
                + "ON li.booking_id = i.booking_id WHERE i.tenant_id = :tenant AND i.deleted_at IS NULL AND i.issued_at >= :from "
                + "AND i.issued_at < :to AND li.staff_id IS NOT NULL" + branchFilter + " GROUP BY li.staff_id, i.branch_id, d", p,
                rs -> { sink.accept(rs.getObject("staff_id", UUID.class), rs.getObject("branch_id", UUID.class),
                        rs.getDate("d").toLocalDate(), rs.getDouble("amount")); });
    }

    private Map<UUID, Branch> branchesById(UUID tenantId) {
        Map<UUID, Branch> out = new HashMap<>();
        branchRepository.findByTenantId(tenantId).forEach(b -> out.put(b.getId(), b));
        return out;
    }

    private static Shift shiftOf(Branch b) {
        return b == null ? Shift.of(null, null, null) : Shift.of(b.getOpenTime(), b.getCloseTime(), b.getAttendanceGraceMinutes());
    }

    private static boolean matches(String name, String query) {
        return query == null || query.isBlank() || (name != null && name.toLowerCase().contains(query.trim().toLowerCase()));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static double money(java.math.BigDecimal v) {
        return v == null ? 0 : v.doubleValue();
    }

    private static double pct(double part, double whole) {
        return whole <= 0 ? 0 : Math.round(part * 1000.0 / whole) / 10.0;
    }
}
